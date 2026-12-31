#include "sigsys_handler.h"
#include "syscalls.h"
#include "vfs.h"
#include "page_emu.h"
#include "proc_emu.h"
#include "camera_emu.h"
#include "nostdlib_util.h"

namespace lx {

static uint32_t g_host_uid = 0;
static uint32_t g_host_gid = 0;

static void sanitize_stat_ids(lx_stat* st) {
    if (!st) return;
    if (st->st_uid == g_host_uid || st->st_uid >= 10000U) {
        st->st_uid = 0;
    }
    if (st->st_gid == g_host_gid || st->st_gid >= 10000U) {
        st->st_gid = 0;
    }
}

static void sanitize_statx_ids(lx_statx* sx) {
    if (!sx) return;
    if (sx->stx_uid == g_host_uid || sx->stx_uid >= 10000U) {
        sx->stx_uid = 0;
    }
    if (sx->stx_gid == g_host_gid || sx->stx_gid >= 10000U) {
        sx->stx_gid = 0;
    }
}

static uint32_t dev_major(uint64_t dev) {
    return static_cast<uint32_t>(((dev >> 8) & 0xfffU) | ((dev >> 32) & ~0xfffU));
}

static uint32_t dev_minor(uint64_t dev) {
    return static_cast<uint32_t>((dev & 0xffU) | ((dev >> 12) & ~0xffU));
}

static void fill_statx_from_stat(lx_statx* sx, const lx_stat& st) {
    lx_memset(sx, 0, sizeof(*sx));
    sx->stx_mask = LX_STATX_BASIC_STATS;
    sx->stx_blksize = static_cast<uint32_t>(st.st_blksize);
    sx->stx_nlink = static_cast<uint32_t>(st.st_nlink);
    sx->stx_uid = st.st_uid;
    sx->stx_gid = st.st_gid;
    sx->stx_mode = static_cast<uint16_t>(st.st_mode);
    sx->stx_ino = st.st_ino;
    sx->stx_size = static_cast<uint64_t>(st.st_size);
    sx->stx_blocks = static_cast<uint64_t>(st.st_blocks);
    sx->stx_atime.tv_sec = st.st_atime;
    sx->stx_atime.tv_nsec = static_cast<uint32_t>(st.st_atime_nsec);
    sx->stx_ctime.tv_sec = st.st_ctime;
    sx->stx_ctime.tv_nsec = static_cast<uint32_t>(st.st_ctime_nsec);
    sx->stx_mtime.tv_sec = st.st_mtime;
    sx->stx_mtime.tv_nsec = static_cast<uint32_t>(st.st_mtime_nsec);
    sx->stx_rdev_major = dev_major(st.st_rdev);
    sx->stx_rdev_minor = dev_minor(st.st_rdev);
    sx->stx_dev_major = dev_major(st.st_dev);
    sx->stx_dev_minor = dev_minor(st.st_dev);
}

static long handle_execve(ScopedScratch& scratch, int dirfd, const char* guest_path,
                          const char* const* argv, const char* const* envp, int flags) {
    // Allocate a temporary staging buffer via mmap so small thread stacks stay < 1 KB.
    constexpr size_t kStageSize = 64 * 1024;
    long mem = lx_sys_mmap(nullptr, kStageSize, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) return mem;

    auto* base = reinterpret_cast<uint8_t*>(mem);
    constexpr size_t kMaxNewArgv = 528;
    constexpr size_t kMaxNewEnvp = 528;
    constexpr size_t kMaxPrepend = 8;
    constexpr size_t kPrependStrLen = 512;

    size_t off = 0;
    auto* new_argv = reinterpret_cast<const char**>(base + off);
    off += kMaxNewArgv * sizeof(char*);
    auto* new_envp = reinterpret_cast<const char**>(base + off);
    off += kMaxNewEnvp * sizeof(char*);
    auto* prepend_storage = reinterpret_cast<char(*)[kPrependStrLen]>(base + off);
    off += kMaxPrepend * kPrependStrLen;
    char* cur_host = reinterpret_cast<char*>(base + off);
    off += kPathMax;
    char* cur_guest = reinterpret_cast<char*>(base + off);
    off += kPathMax;
    char* script_guest = reinterpret_cast<char*>(base + off);
    off += kPathMax;
    char* str_cursor = reinterpret_cast<char*>(base + off);
    char* str_end = reinterpret_cast<char*>(base + kStageSize);

    if ((flags & LX_AT_EMPTY_PATH) != 0 && (!guest_path || guest_path[0] == '\0')) {
        // Resolve dirfd via /proc/self/fd/<dirfd>
        char proc_fd[64];
        lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
        char num[24];
        lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(static_cast<unsigned int>(dirfd)));
        lx_strlcat(proc_fd, num, sizeof(proc_fd));
        long n = lx_sys_readlinkat(LX_AT_FDCWD, proc_fd, cur_host, kPathMax - 1);
        if (n < 0) {
            lx_sys_munmap(base, kStageSize);
            return n;
        }
        cur_host[n] = '\0';
        if (lx_strcmp(cur_host, g_loader_path) == 0 && g_host_exec[0] != '\0' && g_guest_exec[0] != '\0') {
            lx_strlcpy(cur_host, g_host_exec, kPathMax);
            lx_strlcpy(cur_guest, g_guest_exec, kPathMax);
        } else {
            vfs_host_to_guest(cur_host, cur_guest, kPathMax);
        }
    } else {
        bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
        long r = vfs_resolve_path(dirfd, guest_path, cur_host, kPathMax,
                                  follow, cur_guest, kPathMax, scratch.vfs_scratch());
        if (r < 0) {
            lx_sys_munmap(base, kStageSize);
            return r;
        }
    }

    // Track shebang expansion (up to 4 levels)
    const char* prepend_ptrs[kMaxPrepend];
    size_t num_prepend = 0;

    int script_depth = 0;
    bool is_elf = false;
    while (script_depth < 4) {
        long fd = lx_sys_openat(LX_AT_FDCWD, cur_host, LX_O_RDONLY | LX_O_CLOEXEC, 0);
        if (fd < 0) {
            lx_sys_munmap(base, kStageSize);
            return fd;
        }

        uint8_t hdr[256];
        long nr = lx_sys_read(static_cast<int>(fd), hdr, sizeof(hdr) - 1);
        lx_sys_close(static_cast<int>(fd));
        if (nr < 4) {
            lx_sys_munmap(base, kStageSize);
            return -LX_ENOEXEC;
        }
        hdr[nr] = '\0';

        // ELF magic
        if (hdr[0] == 0x7f && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F') {
            is_elf = true;
            break;
        }

        // Shebang script (#!)
        if (hdr[0] == '#' && hdr[1] == '!') {
            char* p = reinterpret_cast<char*>(hdr + 2);
            while (*p == ' ' || *p == '\t') ++p;
            char* end = p;
            while (*end && *end != '\n' && *end != '\r') ++end;
            *end = '\0';
            // Trim trailing whitespace
            while (end > p && (end[-1] == ' ' || end[-1] == '\t')) {
                *--end = '\0';
            }
            if (*p == '\0') {
                lx_sys_munmap(base, kStageSize);
                return -LX_ENOEXEC;
            }

            char* interp = p;
            char* opt_arg = nullptr;
            while (*p && *p != ' ' && *p != '\t') ++p;
            if (*p) {
                *p++ = '\0';
                while (*p == ' ' || *p == '\t') ++p;
                if (*p) opt_arg = p;
            }

            // Build new prefix for this level: [interp, opt_arg?, cur_guest]
            if (num_prepend + 3 > kMaxPrepend) {
                lx_sys_munmap(base, kStageSize);
                return -LX_ELOOP;
            }
            lx_strlcpy(script_guest, cur_guest, kPathMax);

            long rr = vfs_resolve_path(LX_AT_FDCWD, interp, cur_host, kPathMax,
                                       true, cur_guest, kPathMax, scratch.vfs_scratch());
            if (rr < 0) {
                lx_sys_munmap(base, kStageSize);
                return rr;
            }

            size_t add = opt_arg ? 2 : 1;
            if (script_depth == 0) {
                lx_strlcpy(prepend_storage[0], interp, kPrependStrLen);
                prepend_ptrs[0] = prepend_storage[0];
                num_prepend = 1;
                if (opt_arg) {
                    lx_strlcpy(prepend_storage[num_prepend], opt_arg, kPrependStrLen);
                    prepend_ptrs[num_prepend] = prepend_storage[num_prepend];
                    ++num_prepend;
                }
                lx_strlcpy(prepend_storage[num_prepend], script_guest, kPrependStrLen);
                prepend_ptrs[num_prepend] = prepend_storage[num_prepend];
                ++num_prepend;
            } else {
                if (num_prepend + add > kMaxPrepend) {
                    lx_sys_munmap(base, kStageSize);
                    return -LX_ELOOP;
                }
                for (size_t i = num_prepend; i > 0; --i) {
                    lx_strlcpy(prepend_storage[i - 1 + add], prepend_storage[i - 1], kPrependStrLen);
                    prepend_ptrs[i - 1 + add] = prepend_storage[i - 1 + add];
                }
                lx_strlcpy(prepend_storage[0], interp, kPrependStrLen);
                prepend_ptrs[0] = prepend_storage[0];
                if (opt_arg) {
                    lx_strlcpy(prepend_storage[1], opt_arg, kPrependStrLen);
                    prepend_ptrs[1] = prepend_storage[1];
                }
                num_prepend += add;
            }

            ++script_depth;
            continue;
        }

        lx_sys_munmap(base, kStageSize);
        return -LX_ENOEXEC;
    }

    if (!is_elf) {
        lx_sys_munmap(base, kStageSize);
        return -LX_ELOOP;
    }

    // Count orig argv & envp
    size_t orig_argc = 0;
    if (argv) {
        while (orig_argc < 512 && argv[orig_argc] != nullptr) ++orig_argc;
    }
    size_t orig_envc = 0;
    if (envp) {
        while (orig_envc < 512 && envp[orig_envc] != nullptr) ++orig_envc;
    }

    auto push_str = [&](const char* s) -> const char* {
        size_t len = lx_strlen(s) + 1;
        if (str_cursor + len > str_end) return nullptr;
        lx_memcpy(str_cursor, s, len);
        const char* p = str_cursor;
        str_cursor += len;
        return p;
    };

    auto push_kv = [&](const char* k, const char* v) -> const char* {
        size_t klen = lx_strlen(k);
        size_t vlen = lx_strlen(v);
        if (str_cursor + klen + 1 + vlen + 1 > str_end) return nullptr;
        char* p = str_cursor;
        lx_memcpy(str_cursor, k, klen);
        str_cursor += klen;
        *str_cursor++ = '=';
        lx_memcpy(str_cursor, v, vlen);
        str_cursor += vlen;
        *str_cursor++ = '\0';
        return p;
    };

    // Build new_argv passed to liblxloader.so:
    //   new_argv[0] = g_loader_path
    //   new_argv[1..] = guest argv
    size_t na = 0;
    new_argv[na++] = g_loader_path;

    const char* guest_argv0 = nullptr;
    if (num_prepend > 0) {
        guest_argv0 = prepend_ptrs[0];
        for (size_t i = 0; i < num_prepend && na < kMaxNewArgv - 1; ++i) {
            new_argv[na++] = prepend_ptrs[i];
        }
        for (size_t i = 1; i < orig_argc && na < kMaxNewArgv - 1; ++i) {
            new_argv[na++] = argv[i];
        }
    } else {
        guest_argv0 = (orig_argc > 0 && argv[0]) ? argv[0] : cur_guest;
        for (size_t i = 0; i < orig_argc && na < kMaxNewArgv - 1; ++i) {
            new_argv[na++] = argv[i];
        }
        if (orig_argc == 0) {
            new_argv[na++] = cur_guest;
        }
    }
    new_argv[na] = nullptr;

    // Build new_envp, dropping any stale __POCKETLX_* vars and injecting fresh ones.
    size_t ne = 0;
    for (size_t i = 0; i < orig_envc && ne < kMaxNewEnvp - 12; ++i) {
        if (lx_starts_with(envp[i], "__POCKETLX_")) continue;
        new_envp[ne++] = envp[i];
    }

    const char* e1 = push_kv("__POCKETLX_ROOTFS", g_rootfs);
    const char* e2 = push_kv("__POCKETLX_ELF", cur_guest);
    const char* e3 = push_kv("__POCKETLX_HOST_ELF", cur_host);
    const char* e4 = push_kv("__POCKETLX_LOADER", g_loader_path);
    const char* e5 = push_kv("__POCKETLX_SECCOMP", "1");
    const char* e6 = push_kv("__POCKETLX_ARGV0", guest_argv0 ? guest_argv0 : cur_guest);
    const char* e7 = g_debug_log ? push_str("__POCKETLX_DEBUG=1") : nullptr;
    const char* e8 = (g_shared_host_len > 0) ? push_kv("__POCKETLX_SHARED_HOST", g_shared_host) : nullptr;
    const char* e9 = (g_custom_mounts_env[0] != '\0') ? push_kv("__POCKETLX_MOUNTS", g_custom_mounts_env) : nullptr;
    const char* e10 = (g_hostname_len > 0) ? push_kv("__POCKETLX_HOSTNAME", g_hostname) : nullptr;

    if (!e1 || !e2 || !e3 || !e4 || !e5 || !e6 ||
        (g_shared_host_len > 0 && !e8) ||
        (g_custom_mounts_env[0] != '\0' && !e9) ||
        (g_hostname_len > 0 && !e10)) {
        lx_sys_munmap(base, kStageSize);
        return -LX_E2BIG;
    }

    new_envp[ne++] = e1;
    new_envp[ne++] = e2;
    new_envp[ne++] = e3;
    new_envp[ne++] = e4;
    new_envp[ne++] = e5;
    new_envp[ne++] = e6;
    if (e7) new_envp[ne++] = e7;
    if (e8) new_envp[ne++] = e8;
    if (e9) new_envp[ne++] = e9;
    if (e10) new_envp[ne++] = e10;
    new_envp[ne] = nullptr;

    // Release scratch slot before execve so vfork() children never leak parent bitmap bits.
    scratch.release();

    long ret = lx_raw_syscall6(NR_execve, (long)g_loader_path, (long)new_argv, (long)new_envp);

    // Only reached if kernel execve failed.
    lx_sys_munmap(base, kStageSize);
    return ret;
}

// ---------------------------------------------------------------------------
// Long AF_UNIX sun_path (> 104 bytes) -> abstract Unix socket mapping
// ---------------------------------------------------------------------------
struct AbstractUnixMapEntry {
    bool    valid;
    uint8_t abs_len;
    uint8_t guest_len;
    char    abs_name[64];
    char    guest_path[128];
};

constexpr size_t kMaxAbstractMap = 64;
static AbstractUnixMapEntry g_unix_map[kMaxAbstractMap] = {};
static size_t g_unix_map_next = 0;
static volatile uint32_t g_unix_map_lock = 0;

static void record_abstract_unix_map(const char* abs_name, size_t abs_len,
                                     const char* guest_path, size_t guest_len) {
    if (abs_len > sizeof(g_unix_map[0].abs_name) ||
        guest_len >= sizeof(g_unix_map[0].guest_path)) {
        return;
    }
    lx_spin_lock(&g_unix_map_lock);
    for (size_t i = 0; i < kMaxAbstractMap; ++i) {
        if (g_unix_map[i].valid && g_unix_map[i].abs_len == abs_len &&
            lx_memcmp(g_unix_map[i].abs_name, abs_name, abs_len) == 0) {
            lx_memcpy(g_unix_map[i].guest_path, guest_path, guest_len + 1);
            g_unix_map[i].guest_len = static_cast<uint8_t>(guest_len);
            lx_spin_unlock(&g_unix_map_lock);
            return;
        }
    }
    auto& e = g_unix_map[g_unix_map_next % kMaxAbstractMap];
    g_unix_map_next = (g_unix_map_next + 1) % kMaxAbstractMap;
    e.valid = true;
    e.abs_len = static_cast<uint8_t>(abs_len);
    e.guest_len = static_cast<uint8_t>(guest_len);
    lx_memcpy(e.abs_name, abs_name, abs_len);
    lx_memcpy(e.guest_path, guest_path, guest_len + 1);
    lx_spin_unlock(&g_unix_map_lock);
}

static bool lookup_abstract_unix_map(const char* abs_name, size_t abs_len,
                                     char* out_guest, size_t out_cap, size_t* out_len) {
    lx_spin_lock(&g_unix_map_lock);
    for (size_t i = 0; i < kMaxAbstractMap; ++i) {
        if (g_unix_map[i].valid && g_unix_map[i].abs_len == abs_len &&
            lx_memcmp(g_unix_map[i].abs_name, abs_name, abs_len) == 0) {
            size_t glen = g_unix_map[i].guest_len;
            size_t copy = (glen + 1 < out_cap) ? (glen + 1) : out_cap;
            if (copy > 0) lx_memcpy(out_guest, g_unix_map[i].guest_path, copy);
            *out_len = glen;
            lx_spin_unlock(&g_unix_map_lock);
            return true;
        }
    }
    lx_spin_unlock(&g_unix_map_lock);
    return false;
}

static long handle_af_unix(ScopedScratch& scratch, long nr, int sockfd,
                           const lx_sockaddr_un* addr, uint32_t addrlen) {
    if (!addr || addrlen < sizeof(uint16_t)) {
        return lx_raw_syscall6(nr, sockfd, (long)addr, addrlen);
    }
    if (addr->sun_family != LX_AF_UNIX || addrlen <= sizeof(uint16_t) || addr->sun_path[0] == '\0') {
        // Non-AF_UNIX or abstract socket namespace -> pass straight through
        return lx_raw_syscall6(nr, sockfd, (long)addr, addrlen);
    }

    char* guest_path = scratch.p1();
    size_t max_copy = addrlen - sizeof(uint16_t);
    if (max_copy > 108) max_copy = 108;
    lx_memcpy(guest_path, addr->sun_path, max_copy);
    guest_path[max_copy] = '\0';

    char* host_path = scratch.p2();
    char* norm_guest = scratch.p3();
    bool is_bind = (nr == NR_bind);
    bool follow = !is_bind;
    long r = vfs_resolve_path(LX_AT_FDCWD, guest_path, host_path, kPathMax,
                              follow, norm_guest, kPathMax, scratch.vfs_scratch());
    if (r < 0) return r;

    size_t hlen = lx_strlen(host_path);
    lx_sockaddr_un rewritten{};
    rewritten.sun_family = LX_AF_UNIX;

    if (hlen <= 104) {
        lx_memcpy(rewritten.sun_path, host_path, hlen + 1);
        uint32_t new_len = static_cast<uint32_t>(sizeof(uint16_t) + hlen + 1);
        return lx_raw_syscall6(nr, sockfd, (long)&rewritten, new_len);
    }

    // Host path > 104 bytes: rewrite to deterministic abstract socket:
    // "\0pocketlx:" + fnv1a_64_hex(norm_guest) + ":" + last_24_chars(norm_guest)
    size_t glen = lx_strlen(norm_guest);
    uint64_t hash = lx_fnv1a_64(norm_guest, glen);
    char hex[20];
    lx_fmt_hex64(hex, sizeof(hex), hash);

    char abs_name[64];
    abs_name[0] = '\0';
    lx_strlcpy(abs_name + 1, "pocketlx:", sizeof(abs_name) - 1);
    lx_strlcat(abs_name + 1, hex, sizeof(abs_name) - 1);
    lx_strlcat(abs_name + 1, ":", sizeof(abs_name) - 1);
    const char* tail = (glen > 24) ? (norm_guest + glen - 24) : norm_guest;
    lx_strlcat(abs_name + 1, tail, sizeof(abs_name) - 1);
    size_t abs_len = 1 + lx_strlen(abs_name + 1);

    record_abstract_unix_map(abs_name, abs_len, norm_guest, glen);

    lx_memcpy(rewritten.sun_path, abs_name, abs_len);
    uint32_t new_len = static_cast<uint32_t>(sizeof(uint16_t) + abs_len);
    return lx_raw_syscall6(nr, sockfd, (long)&rewritten, new_len);
}

static long handle_getsock_or_peer(long nr, int sockfd, lx_sockaddr_un* addr, uint32_t* addrlen) {
    uint32_t caller_cap = addrlen ? *addrlen : 0;
    long r = lx_raw_syscall6(nr, sockfd, (long)addr, (long)addrlen);
    if (r < 0 || !addr || !addrlen) return r;
    if (addr->sun_family == LX_AF_UNIX && *addrlen > sizeof(uint16_t)) {
        if (addr->sun_path[0] == '\0') {
            size_t alen = *addrlen - sizeof(uint16_t);
            if (alen > 10 && lx_strncmp(addr->sun_path + 1, "pocketlx:", 9) == 0) {
                char guest_buf[128];
                size_t glen = 0;
                if (lookup_abstract_unix_map(addr->sun_path, alen, guest_buf, sizeof(guest_buf), &glen)) {
                    size_t avail = (caller_cap > sizeof(uint16_t)) ? (caller_cap - sizeof(uint16_t)) : 0;
                    size_t copy = (glen + 1 < avail) ? (glen + 1) : avail;
                    if (copy > 0) lx_memcpy(addr->sun_path, guest_buf, copy);
                    *addrlen = static_cast<uint32_t>(sizeof(uint16_t) + glen + 1);
                }
            }
        } else {
            char host_buf[128];
            size_t max_copy = *addrlen - sizeof(uint16_t);
            if (max_copy > sizeof(host_buf) - 1) max_copy = sizeof(host_buf) - 1;
            lx_memcpy(host_buf, addr->sun_path, max_copy);
            host_buf[max_copy] = '\0';

            char guest_buf[128];
            if (vfs_host_to_guest(host_buf, guest_buf, sizeof(guest_buf))) {
                size_t glen = lx_strlen(guest_buf);
                if (glen < sizeof(addr->sun_path)) {
                    lx_memcpy(addr->sun_path, guest_buf, glen + 1);
                    *addrlen = static_cast<uint32_t>(sizeof(uint16_t) + glen + 1);
                }
            }
        }
    }
    return r;
}

// ---------------------------------------------------------------------------
// Cross-process SysV SHM emulation (<rootfs>/dev/shm/.sysvshm_<shmid>)
// ---------------------------------------------------------------------------
constexpr long kLxEintr = 4;
constexpr int kLockSh = 1;
constexpr int kLockEx = 2;
constexpr int kLockUn = 8;
constexpr uint32_t kRenameNoreplace = 1U;
constexpr int kSigBlock = 0;
constexpr int kSigUnblock = 1;
constexpr int kFGetFd = 1;
constexpr int kFSetFd = 2;
constexpr int kFdCloexec = 1;
constexpr unsigned int kCloseRangeUnshare = 2U;
constexpr unsigned int kCloseRangeCloexec = 4U;

struct ShmAttachEntry {
    bool     valid;
    uint64_t addr;
    size_t   size;
    int      shmid;
};

struct ShmCtlState {
    uint32_t attach_cnt;
    uint32_t rmid;
};

constexpr size_t kMaxShmAttach = 512;
static ShmAttachEntry g_shm_attach[kMaxShmAttach] = {};
static volatile uint32_t g_shm_lock = 0;
static volatile uint32_t g_shm_seq = 1;

static void shm_format_id_path(char* out, size_t cap, int shmid) {
    lx_strlcpy(out, g_rootfs, cap);
    lx_strlcat(out, "/dev/shm/.sysvshm_", cap);
    char num[24];
    lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(static_cast<unsigned int>(shmid)));
    lx_strlcat(out, num, cap);
}

static void shm_format_ctl_path(char* out, size_t cap, int shmid) {
    shm_format_id_path(out, cap, shmid);
    lx_strlcat(out, ".ctl", cap);
}

static void shm_format_key_path(char* out, size_t cap, int key) {
    lx_strlcpy(out, g_rootfs, cap);
    lx_strlcat(out, "/dev/shm/.sysvkey_", cap);
    char hex[20];
    lx_fmt_hex64(hex, sizeof(hex), static_cast<uint64_t>(static_cast<uint32_t>(key)));
    lx_strlcat(out, hex + 8, cap); // 8 hex chars for 32-bit key
}

static void shm_ensure_dir(char* tmp) {
    lx_strlcpy(tmp, g_rootfs, kPathMax);
    lx_strlcat(tmp, "/dev", kPathMax);
    lx_raw_syscall6(NR_mkdirat, LX_AT_FDCWD, (long)tmp, 0777);
    lx_strlcat(tmp, "/shm", kPathMax);
    lx_raw_syscall6(NR_mkdirat, LX_AT_FDCWD, (long)tmp, 0777);
}

static long lx_flock_retry(int fd, int op) {
    long r;
    do {
        r = lx_raw_syscall6(NR_flock, fd, op);
    } while (r == -kLxEintr);
    return r;
}

static long lx_pread_all(int fd, void* buf, size_t count, long off) {
    size_t got = 0;
    auto* p = static_cast<uint8_t*>(buf);
    while (got < count) {
        long r = lx_raw_syscall6(NR_pread64, fd, reinterpret_cast<long>(p + got),
                                 static_cast<long>(count - got), off + static_cast<long>(got));
        if (r == -kLxEintr) continue;
        if (r <= 0) return (r < 0) ? r : static_cast<long>(got);
        got += static_cast<size_t>(r);
    }
    return static_cast<long>(got);
}

static long lx_pwrite_all(int fd, const void* buf, size_t count, long off) {
    size_t put = 0;
    const auto* p = static_cast<const uint8_t*>(buf);
    while (put < count) {
        long r = lx_raw_syscall6(NR_pwrite64, fd, reinterpret_cast<long>(p + put),
                                 static_cast<long>(count - put), off + static_cast<long>(put));
        if (r == -kLxEintr) continue;
        if (r <= 0) return (r < 0) ? r : -5L;
        put += static_cast<size_t>(r);
    }
    return static_cast<long>(put);
}

static long handle_shmget(ScopedScratch& scratch, int key, size_t size, int shmflg) {
    char* key_path = scratch.p1();
    char* shm_path = scratch.p2();
    char* tmp = scratch.p3();

    if (key != LX_IPC_PRIVATE) {
        shm_format_key_path(key_path, kPathMax, key);
        long kfd = lx_sys_openat(LX_AT_FDCWD, key_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
        if (kfd >= 0) {
            char buf[32];
            long nr = lx_sys_read(static_cast<int>(kfd), buf, sizeof(buf) - 1);
            lx_sys_close(static_cast<int>(kfd));
            if (nr > 0) {
                buf[nr] = '\0';
                long existing_id = 0;
                if (lx_parse_int(buf, &existing_id) && existing_id > 0) {
                    shm_format_id_path(shm_path, kPathMax, static_cast<int>(existing_id));
                    shm_format_ctl_path(tmp, kPathMax, static_cast<int>(existing_id));
                    bool alive = false;
                    long cfd = lx_sys_openat(LX_AT_FDCWD, tmp, LX_O_RDONLY | LX_O_CLOEXEC, 0);
                    if (cfd >= 0) {
                        lx_flock_retry(static_cast<int>(cfd), kLockSh);
                        lx_stat cst{};
                        ShmCtlState state{};
                        if (lx_sys_fstat(static_cast<int>(cfd), &cst) == 0 && cst.st_nlink > 0 &&
                            lx_pread_all(static_cast<int>(cfd), &state, sizeof(state), 0) == sizeof(state) &&
                            state.rmid == 0) {
                            alive = true;
                        }
                        lx_flock_retry(static_cast<int>(cfd), kLockUn);
                        lx_sys_close(static_cast<int>(cfd));
                    }
                    if (alive) {
                        long sfd = lx_sys_openat(LX_AT_FDCWD, shm_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
                        if (sfd >= 0) {
                            lx_stat st{};
                            long fs = lx_sys_fstat(static_cast<int>(sfd), &st);
                            lx_sys_close(static_cast<int>(sfd));
                            if ((shmflg & (LX_IPC_CREAT | LX_IPC_EXCL)) == (LX_IPC_CREAT | LX_IPC_EXCL)) {
                                return -LX_EEXIST;
                            }
                            if (fs == 0 && size > 0 && size > static_cast<size_t>(st.st_size)) {
                                return -LX_EINVAL;
                            }
                            return existing_id;
                        }
                    }
                }
            }
            // Stale key file (segment removed or incomplete)
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)key_path, 0);
        }
        if ((shmflg & LX_IPC_CREAT) == 0) {
            return -LX_ENOENT;
        }
    }

    if (size == 0) return -LX_EINVAL;
    uint64_t pagesz = g_host_pagesz ? g_host_pagesz : kPageSize;
    uint64_t aligned = (size + pagesz - 1) & ~(pagesz - 1);
    if (aligned < size) return -LX_EINVAL;

    uint32_t cur_pid = static_cast<uint32_t>(lx_sys_getpid());
    int mode = (shmflg & 0777);
    if ((mode & 0600) != 0600) mode |= 0600;

    int shmid = 0;
    long sfd = -1;
    for (int attempt = 0; attempt < 8; ++attempt) {
        uint32_t seq = lx_atomic_fetch_add_relaxed32(&g_shm_seq, 1U);
        shmid = static_cast<int>(((cur_pid & 0xFFFFU) << 15) | (seq & 0x7FFFU));
        if (shmid <= 0) shmid = 1;
        shm_format_id_path(shm_path, kPathMax, shmid);

        sfd = lx_sys_openat(LX_AT_FDCWD, shm_path,
                            LX_O_RDWR | LX_O_CREAT | LX_O_EXCL | LX_O_CLOEXEC, mode);
        if (sfd == -LX_ENOENT) {
            shm_ensure_dir(tmp);
            sfd = lx_sys_openat(LX_AT_FDCWD, shm_path,
                                LX_O_RDWR | LX_O_CREAT | LX_O_EXCL | LX_O_CLOEXEC, mode);
        }
        if (sfd >= 0 || sfd != -LX_EEXIST) break;
    }
    if (sfd < 0) return sfd;

    long fr = lx_sys_ftruncate(static_cast<int>(sfd), static_cast<long>(aligned));
    lx_sys_close(static_cast<int>(sfd));
    if (fr < 0) {
        lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
        return fr;
    }

    // Create sidecar .ctl file initialized to {attach_cnt = 0, rmid = 0}.
    shm_format_ctl_path(tmp, kPathMax, shmid);
    long cfd = lx_sys_openat(LX_AT_FDCWD, tmp,
                             LX_O_RDWR | LX_O_CREAT | LX_O_EXCL | LX_O_CLOEXEC, 0666);
    if (cfd < 0) {
        lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
        return cfd;
    }
    ShmCtlState init_state{0U, 0U};
    long cw = lx_pwrite_all(static_cast<int>(cfd), &init_state, sizeof(init_state), 0);
    lx_sys_close(static_cast<int>(cfd));
    if (cw != sizeof(init_state)) {
        lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
        lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
        return (cw < 0) ? cw : -LX_EINVAL;
    }

    if (key != LX_IPC_PRIVATE) {
        // Atomically publish key file via temp file + renameat2(RENAME_NOREPLACE) (or linkat)
        // so concurrent processes never observe a 0-byte .sysvkey_<key> file.
        uint32_t kseq = lx_atomic_fetch_add_relaxed32(&g_shm_seq, 1U);
        lx_strlcpy(tmp, key_path, kPathMax);
        lx_strlcat(tmp, ".tmp_", kPathMax);
        char pbuf[24];
        lx_fmt_uint(pbuf, sizeof(pbuf), static_cast<uint64_t>(cur_pid));
        lx_strlcat(tmp, pbuf, kPathMax);
        lx_strlcat(tmp, "_", kPathMax);
        lx_fmt_uint(pbuf, sizeof(pbuf), static_cast<uint64_t>(kseq));
        lx_strlcat(tmp, pbuf, kPathMax);

        long tfd = lx_sys_openat(LX_AT_FDCWD, tmp,
                                 LX_O_WRONLY | LX_O_CREAT | LX_O_EXCL | LX_O_CLOEXEC, 0666);
        if (tfd < 0) {
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
            shm_format_ctl_path(tmp, kPathMax, shmid);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            return tfd;
        }
        char id_buf[24];
        size_t len = lx_fmt_uint(id_buf, sizeof(id_buf), static_cast<uint64_t>(shmid));
        long wr = lx_sys_write(static_cast<int>(tfd), id_buf, len);
        lx_sys_close(static_cast<int>(tfd));
        if (wr != static_cast<long>(len)) {
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
            shm_format_ctl_path(tmp, kPathMax, shmid);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            return (wr < 0) ? wr : -LX_EINVAL;
        }

        long rr = lx_raw_syscall6(NR_renameat2, LX_AT_FDCWD, (long)tmp,
                                  LX_AT_FDCWD, (long)key_path, kRenameNoreplace);
        if (rr == -LX_ENOSYS || rr == -LX_EINVAL) {
            rr = lx_raw_syscall6(NR_linkat, LX_AT_FDCWD, (long)tmp,
                                 LX_AT_FDCWD, (long)key_path, 0);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
        }
        if (rr == -LX_EEXIST) {
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
            shm_format_ctl_path(tmp, kPathMax, shmid);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            if ((shmflg & LX_IPC_EXCL) != 0) return -LX_EEXIST;
            long rfd = lx_sys_openat(LX_AT_FDCWD, key_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
            if (rfd < 0) return rfd;
            char buf[32];
            long nr = lx_sys_read(static_cast<int>(rfd), buf, sizeof(buf) - 1);
            lx_sys_close(static_cast<int>(rfd));
            if (nr > 0) {
                buf[nr] = '\0';
                long winner_id = 0;
                if (lx_parse_int(buf, &winner_id) && winner_id > 0) return winner_id;
            }
            return -LX_EEXIST;
        } else if (rr < 0) {
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
            shm_format_ctl_path(tmp, kPathMax, shmid);
            lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)tmp, 0);
            return rr;
        }
    }

    return shmid;
}

static long handle_shmat(ScopedScratch& scratch, int shmid, const void* shmaddr, int shmflg) {
    if (shmid <= 0) return -LX_EINVAL;
    char* shm_path = scratch.p1();
    char* ctl_path = scratch.p2();
    int open_flags = ((shmflg & LX_SHM_RDONLY) ? LX_O_RDONLY : LX_O_RDWR) | LX_O_CLOEXEC;

    shm_format_id_path(shm_path, kPathMax, shmid);
    shm_format_ctl_path(ctl_path, kPathMax, shmid);

    long ctl_fd = lx_sys_openat(LX_AT_FDCWD, ctl_path, LX_O_RDWR | LX_O_CLOEXEC, 0);
    if (ctl_fd < 0) return -LX_EINVAL;
    lx_flock_retry(static_cast<int>(ctl_fd), kLockEx);

    lx_stat cst{};
    ShmCtlState state{};
    if (lx_sys_fstat(static_cast<int>(ctl_fd), &cst) < 0 || cst.st_nlink == 0 ||
        lx_pread_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0) != sizeof(state) ||
        (state.rmid != 0 && state.attach_cnt == 0)) {
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return -LX_EINVAL;
    }

    long fd = lx_sys_openat(LX_AT_FDCWD, shm_path, open_flags, 0);
    if (fd < 0) {
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return -LX_EINVAL;
    }

    lx_stat st{};
    long fs = lx_sys_fstat(static_cast<int>(fd), &st);
    if (fs < 0 || st.st_size <= 0) {
        lx_sys_close(static_cast<int>(fd));
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return -LX_EINVAL;
    }

    size_t sz = static_cast<size_t>(st.st_size);
    int prot = (shmflg & LX_SHM_RDONLY) ? LX_PROT_READ : (LX_PROT_READ | LX_PROT_WRITE);
    if (shmflg & LX_SHM_EXEC) prot |= LX_PROT_EXEC;

    void* target = const_cast<void*>(shmaddr);
    int mflags = LX_MAP_SHARED;
    if (target != nullptr) {
        if (shmflg & LX_SHM_RND) {
            uint64_t pagesz = g_host_pagesz ? g_host_pagesz : kPageSize;
            target = reinterpret_cast<void*>(reinterpret_cast<uintptr_t>(target) & ~(pagesz - 1));
        }
        mflags |= (shmflg & LX_SHM_REMAP) ? LX_MAP_FIXED : LX_MAP_FIXED_NOREPLACE;
    }

    long mapped = lx_sys_mmap(target, sz, prot, mflags, static_cast<int>(fd), 0);
    lx_sys_close(static_cast<int>(fd));
    if (mapped < 0) {
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return (mapped == -LX_EEXIST) ? -LX_EINVAL : mapped;
    }

    lx_spin_lock(&g_shm_lock);
    bool recorded = false;
    for (size_t i = 0; i < kMaxShmAttach; ++i) {
        if (!g_shm_attach[i].valid) {
            g_shm_attach[i] = {true, static_cast<uint64_t>(mapped), sz, shmid};
            recorded = true;
            break;
        }
    }
    lx_spin_unlock(&g_shm_lock);
    if (!recorded) {
        lx_sys_munmap(reinterpret_cast<void*>(mapped), sz);
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return -LX_ENOMEM;
    }

    state.attach_cnt++;
    lx_pwrite_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0);
    lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
    lx_sys_close(static_cast<int>(ctl_fd));
    return mapped;
}

static long handle_shmdt(ScopedScratch& scratch, const void* shmaddr) {
    if (!shmaddr) return -LX_EINVAL;
    uint64_t addr_u = reinterpret_cast<uint64_t>(shmaddr);
    size_t sz = 0;
    int shmid = 0;
    bool found = false;

    lx_spin_lock(&g_shm_lock);
    for (size_t i = 0; i < kMaxShmAttach; ++i) {
        if (g_shm_attach[i].valid && g_shm_attach[i].addr == addr_u) {
            sz = g_shm_attach[i].size;
            shmid = g_shm_attach[i].shmid;
            g_shm_attach[i].valid = false;
            found = true;
            break;
        }
    }
    lx_spin_unlock(&g_shm_lock);

    if (!found) return -LX_EINVAL;
    long mr = lx_sys_munmap(const_cast<void*>(shmaddr), sz);

    char* shm_path = scratch.p1();
    char* ctl_path = scratch.p2();
    shm_format_id_path(shm_path, kPathMax, shmid);
    shm_format_ctl_path(ctl_path, kPathMax, shmid);

    long ctl_fd = lx_sys_openat(LX_AT_FDCWD, ctl_path, LX_O_RDWR | LX_O_CLOEXEC, 0);
    if (ctl_fd >= 0) {
        lx_flock_retry(static_cast<int>(ctl_fd), kLockEx);
        lx_stat cst{};
        ShmCtlState state{};
        if (lx_sys_fstat(static_cast<int>(ctl_fd), &cst) == 0 && cst.st_nlink > 0 &&
            lx_pread_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0) == sizeof(state)) {
            if (state.attach_cnt > 0) state.attach_cnt--;
            lx_pwrite_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0);
            if (state.attach_cnt == 0 && state.rmid != 0) {
                lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
                lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)ctl_path, 0);
            }
        }
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
    }
    return mr;
}

static long handle_shmctl(ScopedScratch& scratch, int shmid, int cmd, void* buf) {
    if (shmid <= 0) return -LX_EINVAL;
    int base_cmd = cmd & ~LX_IPC_64;
    char* shm_path = scratch.p1();
    char* ctl_path = scratch.p2();
    shm_format_id_path(shm_path, kPathMax, shmid);
    shm_format_ctl_path(ctl_path, kPathMax, shmid);

    if (base_cmd == LX_IPC_RMID) {
        long ctl_fd = lx_sys_openat(LX_AT_FDCWD, ctl_path, LX_O_RDWR | LX_O_CLOEXEC, 0);
        if (ctl_fd < 0) return -LX_EINVAL;
        lx_flock_retry(static_cast<int>(ctl_fd), kLockEx);
        lx_stat cst{};
        ShmCtlState state{};
        long rc = 0;
        if (lx_sys_fstat(static_cast<int>(ctl_fd), &cst) < 0 || cst.st_nlink == 0 ||
            lx_pread_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0) != sizeof(state)) {
            rc = -LX_EINVAL;
        } else {
            state.rmid = 1U;
            lx_pwrite_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0);
            if (state.attach_cnt == 0) {
                lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)shm_path, 0);
                lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)ctl_path, 0);
            }
        }
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        return rc;
    }

    if (base_cmd == LX_IPC_STAT) {
        if (!buf) return -LX_EFAULT;
        long ctl_fd = lx_sys_openat(LX_AT_FDCWD, ctl_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
        if (ctl_fd < 0) return -LX_EINVAL;
        lx_flock_retry(static_cast<int>(ctl_fd), kLockSh);
        lx_stat cst{};
        ShmCtlState state{};
        bool ok = (lx_sys_fstat(static_cast<int>(ctl_fd), &cst) == 0 && cst.st_nlink > 0 &&
                   lx_pread_all(static_cast<int>(ctl_fd), &state, sizeof(state), 0) == sizeof(state));
        lx_flock_retry(static_cast<int>(ctl_fd), kLockUn);
        lx_sys_close(static_cast<int>(ctl_fd));
        if (!ok) return -LX_EINVAL;

        long fd = lx_sys_openat(LX_AT_FDCWD, shm_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
        if (fd < 0) return -LX_EINVAL;

        lx_stat st{};
        long fs = lx_sys_fstat(static_cast<int>(fd), &st);
        lx_sys_close(static_cast<int>(fd));
        if (fs < 0) return fs;

        auto* ds = reinterpret_cast<lx_shmid64_ds*>(buf);
        lx_memset(ds, 0, sizeof(*ds));
        ds->shm_perm.key = 0;
        ds->shm_perm.uid = 0;
        ds->shm_perm.gid = 0;
        ds->shm_perm.cuid = 0;
        ds->shm_perm.cgid = 0;
        ds->shm_perm.mode = st.st_mode & 0777U;
        ds->shm_perm.seq = static_cast<uint16_t>(shmid & 0xFFFF);
        ds->shm_segsz = static_cast<uint64_t>(st.st_size);
        ds->shm_atime = st.st_atime;
        ds->shm_dtime = 0;
        ds->shm_ctime = st.st_ctime;
        ds->shm_cpid = (shmid >> 15) & 0xFFFF;
        ds->shm_lpid = static_cast<int32_t>(lx_sys_getpid());
        ds->shm_nattch = static_cast<uint64_t>(state.attach_cnt);
        return 0;
    }

    if (base_cmd == LX_IPC_SET) {
        long ar = lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)shm_path, LX_F_OK);
        return (ar == 0) ? 0 : -LX_EINVAL;
    }

    if (base_cmd == 11 /* SHM_LOCK */ || base_cmd == 12 /* SHM_UNLOCK */) {
        return 0;
    }

    return -LX_EINVAL;
}

static inline uint64_t uc_get_sigmask(const lx_ucontext* uc) {
    uint64_t m = 0;
    lx_memcpy(&m, uc->uc_sigmask, sizeof(m));
    return m;
}

static inline void uc_set_sigmask(lx_ucontext* uc, uint64_t m) {
    lx_memcpy(uc->uc_sigmask, &m, sizeof(m));
}

#if defined(__aarch64__)
static inline long uc_get_nr(const lx_ucontext* uc) {
    return static_cast<long>(uc->uc_mcontext.regs[8]);
}
static inline uint64_t uc_get_arg(const lx_ucontext* uc, int idx) {
    return uc->uc_mcontext.regs[idx];
}
static inline void uc_set_ret(lx_ucontext* uc, long ret) {
    uc->uc_mcontext.regs[0] = static_cast<uint64_t>(ret);
}
#elif defined(__x86_64__)
static inline long uc_get_nr(const lx_ucontext* uc) {
    return static_cast<long>(uc->uc_mcontext.gregs[LX_REG_RAX]);
}
static inline uint64_t uc_get_arg(const lx_ucontext* uc, int idx) {
    switch (idx) {
        case 0: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_RDI]);
        case 1: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_RSI]);
        case 2: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_RDX]);
        case 3: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_R10]);
        case 4: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_R8]);
        case 5: return static_cast<uint64_t>(uc->uc_mcontext.gregs[LX_REG_R9]);
        default: return 0;
    }
}
static inline void uc_set_ret(lx_ucontext* uc, long ret) {
    uc->uc_mcontext.gregs[LX_REG_RAX] = static_cast<uint64_t>(ret);
}
#endif

static long handle_linkat(ScopedScratch& scratch, int olddirfd, const char* oldpath,
                          int newdirfd, const char* newpath, int flags) {
    char* p1 = scratch.p1();
    char* p2 = scratch.p2();
    char* p3 = scratch.p3();
    void* vs = scratch.vfs_scratch();

    long r2 = vfs_resolve_path(newdirfd, newpath, p2, kPathMax, false, nullptr, 0, vs);
    if (r2 < 0) return r2;
    bool empty_old = (flags & LX_AT_EMPTY_PATH) != 0 && (!oldpath || oldpath[0] == '\0');
    bool follow = (flags & LX_AT_SYMLINK_FOLLOW) != 0;
    long res;
    if (empty_old) {
        res = lx_raw_syscall6(NR_linkat, olddirfd, (long)oldpath, LX_AT_FDCWD, (long)p2, flags);
    } else {
        long r1 = vfs_resolve_path(olddirfd, oldpath, p1, kPathMax, follow, nullptr, 0, vs);
        if (r1 < 0) return r1;
        res = lx_raw_syscall6(NR_linkat, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2, flags);
    }
    if (res == -LX_EACCES || res == -LX_EPERM) {
        lx_stat st2{};
        if (lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p2, (long)&st2, LX_AT_SYMLINK_NOFOLLOW) == 0) {
            return -LX_EEXIST;
        }
        lx_stat st1{};
        long sr1 = empty_old
            ? lx_raw_syscall6(NR_newfstatat, olddirfd, (long)"", (long)&st1, LX_AT_EMPTY_PATH)
            : lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)&st1,
                              follow ? 0 : LX_AT_SYMLINK_NOFOLLOW);
        if (sr1 < 0) return sr1;

        uint32_t ftype = st1.st_mode & 0170000U;
        if (ftype == 0120000U) {
            if (empty_old) return res;
            long ln = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, (long)p1, (long)p3, kPathMax - 1);
            if (ln < 0) return ln;
            p3[ln] = '\0';
            return lx_raw_syscall6(NR_symlinkat, (long)p3, LX_AT_FDCWD, (long)p2);
        }
        if (ftype == 0100000U) {
            long in_fd;
            if (empty_old) {
                char proc_fd[64];
                lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
                char num[24];
                lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(static_cast<unsigned int>(olddirfd)));
                lx_strlcat(proc_fd, num, sizeof(proc_fd));
                in_fd = lx_sys_openat(LX_AT_FDCWD, proc_fd, LX_O_RDONLY | LX_O_CLOEXEC, 0);
            } else {
                in_fd = lx_sys_openat(LX_AT_FDCWD, p1, LX_O_RDONLY | LX_O_CLOEXEC, 0);
            }
            if (in_fd < 0) return in_fd;

            int create_mode = static_cast<int>((st1.st_mode & 0777U) | 0600U);
            long out_fd = lx_sys_openat(LX_AT_FDCWD, p2,
                                        LX_O_WRONLY | LX_O_CREAT | LX_O_EXCL | LX_O_CLOEXEC,
                                        create_mode);
            if (out_fd < 0) {
                lx_sys_close(static_cast<int>(in_fd));
                return out_fd;
            }
            long copy_rc = 0;
            for (;;) {
                long nr_read = lx_sys_read(static_cast<int>(in_fd), p3, kPathMax);
                if (nr_read == 0) break;
                if (nr_read < 0) {
                    if (nr_read == -kLxEintr) continue;
                    copy_rc = nr_read;
                    break;
                }
                long off = 0;
                while (off < nr_read) {
                    long nw = lx_sys_write(static_cast<int>(out_fd), p3 + off,
                                           static_cast<size_t>(nr_read - off));
                    if (nw < 0) {
                        if (nw == -kLxEintr) continue;
                        copy_rc = nw;
                        break;
                    }
                    if (nw == 0) {
                        copy_rc = -5L;
                        break;
                    }
                    off += nw;
                }
                if (copy_rc < 0) break;
            }
            lx_sys_close(static_cast<int>(in_fd));
            lx_sys_close(static_cast<int>(out_fd));
            if (copy_rc < 0) {
                lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)p2, 0);
                return copy_rc;
            }
            return 0;
        }
    }
    return res;
}

static long handle_readlinkat(ScopedScratch& scratch, int dirfd, const char* path,
                              char* buf, size_t bufsiz) {
    char* p1 = scratch.p1();
    char* p2 = scratch.p2();
    char* p3 = scratch.p3();
    void* vs = scratch.vfs_scratch();

    long r = vfs_resolve_path(dirfd, path, p1, kPathMax, false, p3, kPathMax, vs);
    if (r < 0) return r;

    // Special cases: /proc/self/exe, /proc/thread-self/exe, /proc/<self_pid>/exe
    bool is_self_exe = (lx_strcmp(p3, "/proc/self/exe") == 0 ||
                        lx_strcmp(p3, "/proc/thread-self/exe") == 0);
    if (!is_self_exe && lx_starts_with(p3, "/proc/")) {
        char pid_exe[48];
        lx_strlcpy(pid_exe, "/proc/", sizeof(pid_exe));
        char pid_num[24];
        lx_fmt_uint(pid_num, sizeof(pid_num), static_cast<uint64_t>(lx_sys_getpid()));
        lx_strlcat(pid_exe, pid_num, sizeof(pid_exe));
        lx_strlcat(pid_exe, "/exe", sizeof(pid_exe));
        if (lx_strcmp(p3, pid_exe) == 0) {
            is_self_exe = true;
        }
    }
    if (is_self_exe) {
        size_t elen = lx_strlen(g_guest_exec);
        size_t copy = (elen < bufsiz) ? elen : bufsiz;
        lx_memcpy(buf, g_guest_exec, copy);
        return static_cast<long>(copy);
    }

    long n = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, (long)p1, (long)p2, kPathMax - 1);
    if (n < 0) return n;
    p2[n] = '\0';

    const char* out = p2;
    if (vfs_host_to_guest(p2, p3, kPathMax)) {
        out = p3;
    }
    size_t olen = lx_strlen(out);
    size_t copy = (olen < bufsiz) ? olen : bufsiz;
    lx_memcpy(buf, out, copy);
    return static_cast<long>(copy);
}

#if defined(__aarch64__)
// On 39-bit VA ARM64 Android kernels (512 GiB user address space), V8 (Chromium /
// Electron / Node) proposes sandbox & shared-memory addresses above 512 GiB and
// rejects shared memory mapped below its sandbox reservation. Re-place sandboxes
// low and MAP_SHARED regions high (avoiding kTrampolineBase) when needed.
static long handle_far_mmap(uint64_t addr, size_t size, int prot, int flags, int fd, long off) {
    constexpr uint64_t kGiB = 1ULL << 30;
    constexpr uint64_t kTop = 512ULL * kGiB;

    long r = lx_raw_syscall6(NR_mmap, static_cast<long>(addr), static_cast<long>(size),
                             prot, flags, fd, off);
    if ((r < 0 && r > -4096) || static_cast<uint64_t>(r) == addr ||
        (flags & (LX_MAP_FIXED | LX_MAP_FIXED_NOREPLACE)) != 0) {
        return r;
    }

    if (size >= 64ULL * kGiB && fd < 0 && prot == LX_PROT_NONE) {
        if (static_cast<uint64_t>(r) > 128ULL * kGiB) {
            for (uint64_t at = 4ULL * kGiB; at + size <= 384ULL * kGiB; at += 4ULL * kGiB) {
                long x = lx_raw_syscall6(NR_mmap, static_cast<long>(at), static_cast<long>(size),
                                         prot, flags | LX_MAP_FIXED_NOREPLACE, fd, off);
                if (!(x < 0 && x > -4096)) {
                    lx_raw_syscall6(NR_munmap, r, static_cast<long>(size));
                    return x;
                }
            }
        }
    } else if (fd >= 0 && (flags & LX_MAP_SHARED) != 0 && size < 8ULL * kGiB) {
        uint64_t s = addr >> 12;
        for (uint64_t room = 32ULL * kGiB; room >= kGiB && room > size; room >>= 1) {
            for (int i = 0; i < 2; ++i) {
                s = s * 6364136223846793005ULL + 1442695040888963407ULL;
                uint64_t span = room - size;
                uint64_t cand = (kTop - room + ((s >> 8) % span)) & ~0xFFFFULL;
                // Never overlap the fixed syscall trampoline page.
                if (cand < kTrampolineBase + kTrampolineSize && cand + size > kTrampolineBase) {
                    continue;
                }
                long x = lx_raw_syscall6(NR_mmap, static_cast<long>(cand), static_cast<long>(size),
                                         prot, flags | LX_MAP_FIXED_NOREPLACE, fd, off);
                if (!(x < 0 && x > -4096)) {
                    lx_raw_syscall6(NR_munmap, r, static_cast<long>(size));
                    return x;
                }
            }
        }
    }
    return r;
}
#endif

static long dispatch_syscall(long nr, uint64_t a0, uint64_t a1, uint64_t a2,
                             uint64_t a3, uint64_t a4, uint64_t a5,
                             lx_ucontext* uc) {
    // Fast-path syscalls that do not need a scratch buffer at all
    switch (nr) {
        case NR_fanotify_mark:
            return -LX_ENOSYS;

        case NR_clone3:
            // Prevent CLONE_CLEAR_SIGHAND from resetting our SIGSYS handler;
            // glibc __clone_internal falls back cleanly to clone() + per-signal rt_sigaction.
            return -LX_ENOSYS;

        case NR_chroot:
        case NR_getuid:
        case NR_geteuid:
        case NR_getgid:
        case NR_getegid:
        case NR_setuid:
        case NR_setreuid:
        case NR_setresuid:
        case NR_setfsuid:
        case NR_setgid:
        case NR_setregid:
        case NR_setresgid:
        case NR_setfsgid:
        case NR_fchown:
        case NR_setgroups:
        case NR_capset:
            return 0;

        case NR_getresuid:
        case NR_getresgid: {
            if (a0) *reinterpret_cast<uint32_t*>(a0) = 0;
            if (a1) *reinterpret_cast<uint32_t*>(a1) = 0;
            if (a2) *reinterpret_cast<uint32_t*>(a2) = 0;
            return 0;
        }

        case NR_getgroups: {
            int size = static_cast<int>(a0);
            if (size == 0) return 1;
            if (size < 0) return -LX_EINVAL;
            if (a1) reinterpret_cast<uint32_t*>(a1)[0] = 0;
            return 1;
        }

        case NR_capget: {
            if (a1) {
                lx_memset(reinterpret_cast<void*>(a1), 0, 24);
            }
            return 0;
        }

        case NR_getsockopt: {
            long r = lx_raw_syscall6(NR_getsockopt, (long)a0, (long)a1, (long)a2, (long)a3, (long)a4);
            if (r == 0 && static_cast<int>(a1) == LX_SOL_SOCKET && static_cast<int>(a2) == LX_SO_PEERCRED) {
                auto* optlen = reinterpret_cast<uint32_t*>(a4);
                if (a3 && optlen && *optlen >= sizeof(lx_ucred)) {
                    auto* cred = reinterpret_cast<lx_ucred*>(a3);
                    cred->uid = 0;
                    cred->gid = 0;
                }
            }
            return r;
        }

        case NR_getsockname:
        case NR_getpeername:
            return handle_getsock_or_peer(nr, static_cast<int>(a0),
                                          reinterpret_cast<lx_sockaddr_un*>(a1),
                                          reinterpret_cast<uint32_t*>(a2));

        case NR_accept:
            return lx_raw_syscall6(NR_accept4, static_cast<long>(a0),
                                   static_cast<long>(a1), static_cast<long>(a2), 0);

        case NR_recvmsg: {
            auto* msg = reinterpret_cast<lx_msghdr*>(a1);
            long res = lx_raw_syscall6(NR_recvmsg, static_cast<long>(a0),
                                       static_cast<long>(a1), static_cast<long>(a2));
            if (res >= 0 && msg != nullptr && msg->msg_control != nullptr &&
                msg->msg_controllen >= sizeof(lx_cmsghdr)) {
                auto* ctrl = reinterpret_cast<uint8_t*>(msg->msg_control);
                size_t ctrl_len = msg->msg_controllen;
                size_t off = 0;
                while (off + sizeof(lx_cmsghdr) <= ctrl_len) {
                    auto* cmsg = reinterpret_cast<lx_cmsghdr*>(ctrl + off);
                    if (cmsg->cmsg_len < sizeof(lx_cmsghdr) || cmsg->cmsg_len > ctrl_len - off) {
                        break;
                    }
                    if (cmsg->cmsg_level == LX_SOL_SOCKET &&
                        cmsg->cmsg_type == LX_SCM_CREDENTIALS &&
                        cmsg->cmsg_len >= sizeof(lx_cmsghdr) + sizeof(lx_ucred)) {
                        auto* cred = reinterpret_cast<lx_ucred*>(ctrl + off + sizeof(lx_cmsghdr));
                        cred->uid = 0;
                        cred->gid = 0;
                    }
                    size_t step = (cmsg->cmsg_len + sizeof(size_t) - 1) & ~(sizeof(size_t) - 1);
                    if (step < sizeof(lx_cmsghdr) || step > ctrl_len - off) {
                        break;
                    }
                    off += step;
                }
            }
            return res;
        }

        case NR_sendmsg: {
            const auto* msg = reinterpret_cast<const lx_msghdr*>(a1);
            if (!msg || !msg->msg_control ||
                msg->msg_controllen < sizeof(lx_cmsghdr) ||
                msg->msg_controllen > kPathMax) {
                return lx_raw_syscall6(NR_sendmsg, static_cast<long>(a0),
                                       static_cast<long>(a1), static_cast<long>(a2));
            }
            break;
        }

        case NR_rt_sigaction: {
            if (static_cast<int>(a0) == LX_SIGSYS) {
                if (a2 != 0) {
                    lx_memset(reinterpret_cast<void*>(a2), 0, sizeof(lx_sigaction));
                }
                return 0; // protect lxkernel SIGSYS handler
            }
            return lx_raw_syscall6(NR_rt_sigaction, (long)a0, (long)a1, (long)a2, (long)a3);
        }

        case NR_rt_sigprocmask: {
            int how = static_cast<int>(a0);
            const uint64_t* set_ptr = reinterpret_cast<const uint64_t*>(a1);
            uint64_t* oldset_ptr = reinterpret_cast<uint64_t*>(a2);
            size_t sigsetsize = static_cast<size_t>(a3);
            if (sigsetsize != sizeof(uint64_t)) {
                return -LX_EINVAL;
            }
            if (!uc) {
                return -LX_EFAULT;
            }

            uint64_t old_mask = uc_get_sigmask(uc);

            if (set_ptr != nullptr) {
                uint64_t new_set = 0;
                lx_memcpy(&new_set, set_ptr, sizeof(new_set));
                uint64_t next_mask = old_mask;
                if (how == kSigBlock) {
                    next_mask |= new_set;
                } else if (how == kSigUnblock) {
                    next_mask &= ~new_set;
                } else if (how == LX_SIG_SETMASK) {
                    next_mask = new_set;
                } else {
                    return -LX_EINVAL;
                }
                // Never allow SIGSYS (31), SIGKILL (9), or SIGSTOP (19) to be blocked,
                // and persist into uc->uc_sigmask so rt_sigreturn keeps the change.
                next_mask &= ~((1ULL << (LX_SIGSYS - 1)) |
                               (1ULL << (9 - 1)) |
                               (1ULL << (19 - 1)));
                uc_set_sigmask(uc, next_mask);
            }
            if (oldset_ptr != nullptr) {
                lx_memcpy(oldset_ptr, &old_mask, sizeof(old_mask));
            }
            return 0;
        }

        case NR_close_range: {
            unsigned int first = static_cast<unsigned int>(a0);
            unsigned int last = static_cast<unsigned int>(a1);
            unsigned int flags = static_cast<unsigned int>(a2);
            if ((flags & ~(kCloseRangeUnshare | kCloseRangeCloexec)) != 0) {
                return -LX_EINVAL;
            }
            if (first > last) return -LX_EINVAL;

            long r = lx_raw_syscall6(NR_close_range, static_cast<long>(first),
                                     static_cast<long>(last), static_cast<long>(flags));
            if (r == 0) return 0;
            if (r != -LX_ENOSYS && !(r == -LX_EINVAL && (flags & kCloseRangeCloexec) != 0)) {
                return r;
            }

            if (last > 4096) last = 4096;
            if ((flags & kCloseRangeCloexec) != 0) {
                for (unsigned int fd = first; fd <= last; ++fd) {
                    long cur = lx_raw_syscall6(NR_fcntl, static_cast<long>(fd), kFGetFd, 0);
                    if (cur >= 0 && (cur & kFdCloexec) == 0) {
                        lx_raw_syscall6(NR_fcntl, static_cast<long>(fd), kFSetFd, cur | kFdCloexec);
                    }
                }
            } else {
                for (unsigned int fd = first; fd <= last; ++fd) {
                    lx_sys_close(static_cast<int>(fd));
                }
            }
            return 0;
        }

        case NR_fstat: {
            auto* st = reinterpret_cast<lx_stat*>(a1);
            int cam = camera_emu_match_fd(static_cast<int>(a0));
            if (cam >= 0) {
                if (!st) return -LX_EFAULT;
                camera_emu_fill_stat(st, cam);
                return 0;
            }
#if defined(__x86_64__)
            long res = lx_raw_syscall6(NR_newfstatat, static_cast<long>(a0),
                                       reinterpret_cast<long>(""),
                                       reinterpret_cast<long>(st), LX_AT_EMPTY_PATH);
#else
            long res = lx_raw_syscall6(NR_fstat, static_cast<long>(a0), reinterpret_cast<long>(st));
#endif
            if (res == 0) {
                sanitize_stat_ids(st);
            }
            return res;
        }

#if defined(__x86_64__)
        // ---- Android Zygote-blocked legacy x86_64 non-path syscalls ----
        case NR_pipe:
            return lx_raw_syscall6(NR_pipe2, static_cast<long>(a0), 0);

        case NR_dup2: {
            int oldfd = static_cast<int>(a0);
            int newfd = static_cast<int>(a1);
            if (oldfd == newfd) {
                long f = lx_raw_syscall6(NR_fcntl, oldfd, kFGetFd, 0);
                return (f < 0) ? -LX_EBADF : static_cast<long>(newfd);
            }
            return lx_raw_syscall6(NR_dup3, oldfd, newfd, 0);
        }

        case NR_poll: {
            int timeout_ms = static_cast<int>(a2);
            if (timeout_ms >= 0) {
                lx_timespec ts{timeout_ms / 1000L, (timeout_ms % 1000L) * 1000000L};
                return lx_raw_syscall6(NR_ppoll, static_cast<long>(a0), static_cast<long>(a1),
                                       reinterpret_cast<long>(&ts), 0, 8);
            }
            return lx_raw_syscall6(NR_ppoll, static_cast<long>(a0), static_cast<long>(a1),
                                   0, 0, 8);
        }

        case NR_select: {
            auto* tv = reinterpret_cast<lx_timeval*>(a4);
            if (!tv) {
                return lx_raw_syscall6(NR_pselect6, static_cast<long>(a0), static_cast<long>(a1),
                                       static_cast<long>(a2), static_cast<long>(a3), 0, 0);
            }
            if (tv->tv_sec < 0 || tv->tv_usec < 0) return -LX_EINVAL;
            lx_timespec ts{
                tv->tv_sec + (tv->tv_usec / 1000000L),
                (tv->tv_usec % 1000000L) * 1000L
            };
            long r = lx_raw_syscall6(NR_pselect6, static_cast<long>(a0), static_cast<long>(a1),
                                     static_cast<long>(a2), static_cast<long>(a3),
                                     reinterpret_cast<long>(&ts), 0);
            tv->tv_sec = ts.tv_sec;
            tv->tv_usec = ts.tv_nsec / 1000L;
            return r;
        }

        case NR_inotify_init:
            return lx_raw_syscall6(NR_inotify_init1, 0);

        case NR_epoll_create:
            if (static_cast<int>(a0) <= 0) return -LX_EINVAL;
            return lx_raw_syscall6(NR_epoll_create1, 0);

        case NR_epoll_wait:
            return lx_raw_syscall6(NR_epoll_pwait, static_cast<long>(a0), static_cast<long>(a1),
                                   static_cast<long>(a2), static_cast<long>(a3), 0, 8);

        case NR_eventfd:
            return lx_raw_syscall6(NR_eventfd2, static_cast<long>(a0), 0);

        case NR_signalfd:
            return lx_raw_syscall6(NR_signalfd4, static_cast<long>(a0), static_cast<long>(a1),
                                   static_cast<long>(a2), 0);

        case NR_fork:
        case NR_vfork:
            return lx_raw_syscall6(NR_clone, 17 /* SIGCHLD */, 0, 0, 0, 0);

        case NR_pause:
            return lx_raw_syscall6(NR_ppoll, 0, 0, 0, 0, 8);

        case NR_alarm: {
            lx_itimerval new_it{};
            lx_itimerval old_it{};
            new_it.it_value.tv_sec = static_cast<long>(static_cast<unsigned int>(a0));
            long r = lx_raw_syscall6(NR_setitimer, 0 /* ITIMER_REAL */,
                                     reinterpret_cast<long>(&new_it),
                                     reinterpret_cast<long>(&old_it));
            if (r < 0) return r;
            long rem = old_it.it_value.tv_sec;
            if (old_it.it_value.tv_usec > 0) rem += 1;
            return rem;
        }

        case NR_getpgrp:
            return lx_raw_syscall6(NR_getpgid, 0);

        case NR_time: {
            lx_timeval tv{};
            long r = lx_raw_syscall6(NR_gettimeofday, reinterpret_cast<long>(&tv), 0);
            if (r < 0) return r;
            if (a0) {
                *reinterpret_cast<long*>(a0) = tv.tv_sec;
            }
            return tv.tv_sec;
        }

        case NR_getdents: {
            long n = lx_raw_syscall6(NR_getdents64, static_cast<long>(a0),
                                     static_cast<long>(a1), static_cast<long>(a2));
            if (n <= 0) return n;
            auto* buf = reinterpret_cast<uint8_t*>(a1);
            long off = 0;
            while (off + 20 <= n) {
                uint8_t* ent = buf + off;
                uint16_t reclen = *reinterpret_cast<const uint16_t*>(ent + 16);
                if (reclen < 20 || off + reclen > n) break;
                uint8_t d_type = ent[18];
                size_t max_name = reclen - 19;
                size_t namelen = lx_strnlen(reinterpret_cast<const char*>(ent + 19), max_name);
                if (namelen >= max_name) namelen = max_name - 1;
                lx_memmove(ent + 18, ent + 19, namelen + 1);
                size_t pad_start = 18 + namelen + 1;
                if (pad_start < static_cast<size_t>(reclen - 1)) {
                    lx_memset(ent + pad_start, 0, static_cast<size_t>(reclen - 1) - pad_start);
                }
                ent[reclen - 1] = d_type;
                off += reclen;
            }
            return n;
        }
#endif

        case NR_mmap:
            if (g_host_pagesz > g_guest_pagesz) {
                return page_emu_mmap(a0, static_cast<size_t>(a1), static_cast<int>(a2),
                                     static_cast<int>(a3), static_cast<int>(a4),
                                     static_cast<long>(a5));
            }
#if defined(__aarch64__)
            if (a0 >= (512ULL << 30)) {
                return handle_far_mmap(a0, static_cast<size_t>(a1), static_cast<int>(a2),
                                       static_cast<int>(a3), static_cast<int>(a4),
                                       static_cast<long>(a5));
            }
#endif
            return lx_raw_syscall6(NR_mmap, static_cast<long>(a0), static_cast<long>(a1),
                                   static_cast<long>(a2), static_cast<long>(a3),
                                   static_cast<long>(a4), static_cast<long>(a5));

        case NR_lseek: {
            if (a1 == 0 && static_cast<int>(a2) == LX_SEEK_SET && proc_emu_has_opened()) {
                ScopedScratch lscratch;
                if (lscratch.valid()) {
                    proc_emu_on_rewind(static_cast<int>(a0), lscratch.p2(), kPathMax);
                }
            }
            return lx_raw_syscall6(NR_lseek, static_cast<long>(a0),
                                   static_cast<long>(a1), static_cast<long>(a2));
        }

        case NR_ioctl: {
            uint32_t cmd = static_cast<uint32_t>(a1);
            if ((cmd & 0xFF00U) == 0x5600U) {
                return camera_emu_ioctl(static_cast<int>(a0), cmd,
                                        reinterpret_cast<void*>(a2), uc_get_sigmask(uc));
            }
            return lx_raw_syscall6(NR_ioctl, static_cast<long>(a0),
                                   static_cast<long>(a1), static_cast<long>(a2));
        }

        case NR_mprotect:
            if (g_host_pagesz > g_guest_pagesz) {
                return page_emu_mprotect(a0, static_cast<size_t>(a1), static_cast<int>(a2));
            }
            return lx_raw_syscall6(NR_mprotect, static_cast<long>(a0), static_cast<long>(a1),
                                   static_cast<long>(a2));

        case NR_munmap:
            if (g_host_pagesz > g_guest_pagesz) {
                return page_emu_munmap(a0, static_cast<size_t>(a1));
            }
            return lx_raw_syscall6(NR_munmap, static_cast<long>(a0), static_cast<long>(a1));

        case NR_uname: {
            auto* uts = reinterpret_cast<lx_utsname*>(a0);
            long r = lx_raw_syscall6(NR_uname, static_cast<long>(a0));
            if (r == 0 && uts && g_hostname_len > 0) {
                lx_memset(uts->nodename, 0, sizeof(uts->nodename));
                lx_strlcpy(uts->nodename, g_hostname, sizeof(uts->nodename));
            }
            return r;
        }

        default:
            break;
    }

    // Acquire 32 KB scratch slot (lock-free 64-slot arena or mmap fallback) -> < 1 KB stack!
    ScopedScratch scratch;
    if (!scratch.valid()) return -LX_ENOMEM;
    char* p1 = scratch.p1();
    char* p2 = scratch.p2();
    void* vs = scratch.vfs_scratch();

    switch (nr) {
        // ---- Path resolution ----
        case NR_openat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a2);
            int mode = static_cast<int>(a3);
            bool follow = (flags & LX_O_NOFOLLOW) == 0;
            if ((flags & (LX_O_CREAT | LX_O_EXCL)) == (LX_O_CREAT | LX_O_EXCL)) {
                follow = false;
            }
            long r = vfs_resolve_path(dirfd, path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            int cam = camera_emu_match_path(p1);
            if (cam >= 0) return camera_emu_open(cam, flags);
            long fd = lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1, flags, mode);
            if (fd == -LX_EACCES) {
                long synth = proc_emu_try_open(p1, flags, p2, kPathMax);
                if (synth >= 0) return synth;
                long dupfd = proc_emu_try_reopen_memfd(p1, flags);
                if (dupfd >= 0) return dupfd;
            }
            return fd;
        }

        case NR_openat2: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            const auto* how = reinterpret_cast<const lx_open_how*>(a2);
            if (!how) return -LX_EFAULT;
            int flags = static_cast<int>(how->flags);
            int mode = static_cast<int>(how->mode);
            bool follow = (flags & LX_O_NOFOLLOW) == 0;
            if ((flags & (LX_O_CREAT | LX_O_EXCL)) == (LX_O_CREAT | LX_O_EXCL)) {
                follow = false;
            }
            long r = vfs_resolve_path(dirfd, path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            int cam = camera_emu_match_path(p1);
            if (cam >= 0) return camera_emu_open(cam, flags);
            long fd = lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1, flags, mode);
            if (fd == -LX_EACCES) {
                long synth = proc_emu_try_open(p1, flags, p2, kPathMax);
                if (synth >= 0) return synth;
                long dupfd = proc_emu_try_reopen_memfd(p1, flags);
                if (dupfd >= 0) return dupfd;
            }
            return fd;
        }

        case NR_newfstatat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            auto* st = reinterpret_cast<lx_stat*>(a2);
            int flags = static_cast<int>(a3);
            long res;
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0')) {
                int cam = camera_emu_match_fd(dirfd);
                if (cam >= 0) {
                    if (!st) return -LX_EFAULT;
                    camera_emu_fill_stat(st, cam);
                    return 0;
                }
                res = lx_raw_syscall6(NR_newfstatat, dirfd, (long)path, (long)st, flags);
            } else {
                bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
                long r = vfs_resolve_path(dirfd, path, p1, kPathMax, follow, nullptr, 0, vs);
                if (r < 0) return r;
                int cam = camera_emu_match_path(p1);
                if (cam >= 0) {
                    camera_emu_fill_stat(st, cam);
                    return 0;
                }
                res = lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)st, flags);
            }
            if (res == 0) {
                sanitize_stat_ids(st);
            }
            return res;
        }

        case NR_statx: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a2);
            unsigned int mask = static_cast<unsigned int>(a3);
            auto* sx = reinterpret_cast<lx_statx*>(a4);
            bool empty_path = (flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0');
            long res;
            if (empty_path) {
                int cam = camera_emu_match_fd(dirfd);
                if (cam >= 0) {
                    if (!sx) return -LX_EFAULT;
                    camera_emu_fill_statx(sx, cam);
                    return 0;
                }
                res = lx_raw_syscall6(NR_statx, dirfd, (long)path, flags, (long)mask, (long)sx);
            } else {
                bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
                long r = vfs_resolve_path(dirfd, path, p1, kPathMax, follow, nullptr, 0, vs);
                if (r < 0) return r;
                int cam = camera_emu_match_path(p1);
                if (cam >= 0) {
                    camera_emu_fill_statx(sx, cam);
                    return 0;
                }
                res = lx_raw_syscall6(NR_statx, LX_AT_FDCWD, (long)p1, flags, (long)mask, (long)sx);
            }
            if (res == 0) {
                sanitize_statx_ids(sx);
                return 0;
            }
            if (res == -LX_ENOSYS) {
                if (!sx) return -LX_EFAULT;
                lx_stat st{};
                int fstat_flags = flags & (LX_AT_EMPTY_PATH | LX_AT_SYMLINK_NOFOLLOW);
                long sr = empty_path
                    ? lx_raw_syscall6(NR_newfstatat, dirfd, (long)path, (long)&st, fstat_flags)
                    : lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)&st, fstat_flags);
                if (sr < 0) return sr;
                sanitize_stat_ids(&st);
                fill_statx_from_stat(sx, st);
                return 0;
            }
            return res;
        }

        case NR_faccessat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            if (camera_emu_match_path(p1) >= 0) return 0;
            return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_faccessat2: {
            int flags = static_cast<int>(a3);
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            if (camera_emu_match_path(p1) >= 0) return 0;
            long res = lx_raw_syscall6(NR_faccessat2, LX_AT_FDCWD, (long)p1, (long)a2, flags);
            if (res == -LX_ENOSYS) {
                return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, (long)a2);
            }
            return res;
        }

        case NR_inotify_add_watch: {
            uint32_t mask = static_cast<uint32_t>(a2);
            bool follow = (mask & LX_IN_DONT_FOLLOW) == 0;
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_inotify_add_watch, static_cast<long>(a0),
                                   reinterpret_cast<long>(p1), static_cast<long>(mask));
        }

        case NR_mkdirat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_mkdirat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_unlinkat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_symlinkat: {
            const char* target = reinterpret_cast<const char*>(a0);
            long r = vfs_resolve_path(static_cast<int>(a1), reinterpret_cast<const char*>(a2),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_symlinkat, (long)target, LX_AT_FDCWD, (long)p1);
        }

        case NR_linkat:
            return handle_linkat(scratch, static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                 static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                 static_cast<int>(a4));

        case NR_getxattr:
        case NR_lgetxattr: {
            bool follow = (nr == NR_getxattr);
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            long res = lx_raw_syscall6(nr, (long)p1, (long)a1, (long)a2, (long)a3);
            if (res == -LX_EACCES) return -LX_ENODATA;
            return res;
        }

        case NR_listxattr:
        case NR_llistxattr: {
            bool follow = (nr == NR_listxattr);
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            long res = lx_raw_syscall6(nr, (long)p1, (long)a1, (long)a2);
            if (res == -LX_EACCES) return -LX_ENODATA;
            return res;
        }

        case NR_renameat: {
            long r1 = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                       p1, kPathMax, false, nullptr, 0, vs);
            if (r1 < 0) return r1;
            long r2 = vfs_resolve_path(static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                       p2, kPathMax, false, nullptr, 0, vs);
            if (r2 < 0) return r2;
            return lx_raw_syscall6(NR_renameat, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2);
        }

        case NR_renameat2: {
            long r1 = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                       p1, kPathMax, false, nullptr, 0, vs);
            if (r1 < 0) return r1;
            long r2 = vfs_resolve_path(static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                       p2, kPathMax, false, nullptr, 0, vs);
            if (r2 < 0) return r2;
            return lx_raw_syscall6(NR_renameat2, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2, (long)a4);
        }

        case NR_readlinkat:
            return handle_readlinkat(scratch, static_cast<int>(a0),
                                     reinterpret_cast<const char*>(a1),
                                     reinterpret_cast<char*>(a2),
                                     static_cast<size_t>(a3));

        case NR_getcwd: {
            char* buf = reinterpret_cast<char*>(a0);
            size_t size = static_cast<size_t>(a1);
            if (size == 0) return -LX_EINVAL;
            long n = lx_raw_syscall6(NR_getcwd, (long)p1, kPathMax);
            if (n < 0) return n;
            p1[kPathMax - 1] = '\0';
            vfs_host_to_guest(p1, p2, kPathMax);
            size_t glen = lx_strlen(p2) + 1;
            if (glen > size) return -LX_ERANGE;
            lx_memcpy(buf, p2, glen);
            return static_cast<long>(glen);
        }

        case NR_chdir: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_chdir, (long)p1);
        }

        case NR_statfs: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_statfs, (long)p1, (long)a1);
        }

        case NR_truncate: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_truncate, (long)p1, (long)a1);
        }

        case NR_fchmodat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_fchmodat2: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int mode = static_cast<int>(a2);
            int flags = static_cast<int>(a3);
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0')) {
                char proc_fd[64];
                lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
                char num[24];
                lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(static_cast<unsigned int>(dirfd)));
                lx_strlcat(proc_fd, num, sizeof(proc_fd));
                long n = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, (long)proc_fd, (long)p1, kPathMax - 1);
                if (n < 0) return n;
                p1[n] = '\0';
                return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, mode);
            }
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(dirfd, path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            if (flags != 0) {
                long res = lx_raw_syscall6(NR_fchmodat2, LX_AT_FDCWD, (long)p1, mode, flags);
                if (res != -LX_ENOSYS) return res;
            }
            return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, mode);
        }

        case NR_fchownat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a4);
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0')) {
                lx_stat st{};
                long sr = lx_raw_syscall6(NR_newfstatat, dirfd, (long)"", (long)&st, LX_AT_EMPTY_PATH);
                return (sr < 0) ? sr : 0;
            }
            bool no_follow = (flags & LX_AT_SYMLINK_NOFOLLOW) != 0;
            long r = vfs_resolve_path(dirfd, path, p1, kPathMax, !no_follow, nullptr, 0, vs);
            if (r < 0) return r;
            if (no_follow) {
                lx_stat st{};
                long sr = lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)&st, LX_AT_SYMLINK_NOFOLLOW);
                return (sr < 0) ? sr : 0;
            }
            long ar = lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, LX_F_OK);
            return (ar < 0) ? ar : 0;
        }

        case NR_utimensat: {
            const char* path = reinterpret_cast<const char*>(a1);
            if (!path) {
                return lx_raw_syscall6(NR_utimensat, (long)a0, 0, (long)a2, (long)a3);
            }
            int flags = static_cast<int>(a3);
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(static_cast<int>(a0), path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, (long)a2, flags);
        }

#if defined(__x86_64__)
        // ---- Legacy x86_64 path syscalls ----
        case NR_open: {
            const char* path = reinterpret_cast<const char*>(a0);
            int flags = static_cast<int>(a1);
            int mode = static_cast<int>(a2);
            bool follow = (flags & LX_O_NOFOLLOW) == 0;
            if ((flags & (LX_O_CREAT | LX_O_EXCL)) == (LX_O_CREAT | LX_O_EXCL)) {
                follow = false;
            }
            long r = vfs_resolve_path(LX_AT_FDCWD, path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            int cam = camera_emu_match_path(p1);
            if (cam >= 0) return camera_emu_open(cam, flags);
            long fd = lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1, flags, mode);
            if (fd == -LX_EACCES) {
                long synth = proc_emu_try_open(p1, flags, p2, kPathMax);
                if (synth >= 0) return synth;
                long dupfd = proc_emu_try_reopen_memfd(p1, flags);
                if (dupfd >= 0) return dupfd;
            }
            return fd;
        }

        case NR_creat: {
            const char* path = reinterpret_cast<const char*>(a0);
            int mode = static_cast<int>(a1);
            long r = vfs_resolve_path(LX_AT_FDCWD, path, p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1,
                                   LX_O_CREAT | LX_O_WRONLY | LX_O_TRUNC, mode);
        }

        case NR_stat:
        case NR_lstat: {
            const char* path = reinterpret_cast<const char*>(a0);
            auto* st = reinterpret_cast<lx_stat*>(a1);
            bool follow = (nr == NR_stat);
            int flags = follow ? 0 : LX_AT_SYMLINK_NOFOLLOW;
            long r = vfs_resolve_path(LX_AT_FDCWD, path, p1, kPathMax, follow, nullptr, 0, vs);
            if (r < 0) return r;
            int cam = camera_emu_match_path(p1);
            if (cam >= 0) {
                camera_emu_fill_stat(st, cam);
                return 0;
            }
            long res = lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)st, flags);
            if (res == 0) {
                sanitize_stat_ids(st);
            }
            return res;
        }

        case NR_access: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, (long)a1);
        }

        case NR_readlink:
            return handle_readlinkat(scratch, LX_AT_FDCWD,
                                     reinterpret_cast<const char*>(a0),
                                     reinterpret_cast<char*>(a1),
                                     static_cast<size_t>(a2));

        case NR_unlink: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)p1, 0);
        }

        case NR_mkdir: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_mkdirat, LX_AT_FDCWD, (long)p1, (long)a1);
        }

        case NR_rmdir: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)p1, LX_AT_REMOVEDIR);
        }

        case NR_rename: {
            long r1 = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                       p1, kPathMax, false, nullptr, 0, vs);
            if (r1 < 0) return r1;
            long r2 = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a1),
                                       p2, kPathMax, false, nullptr, 0, vs);
            if (r2 < 0) return r2;
            return lx_raw_syscall6(NR_renameat, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2);
        }

        case NR_chmod: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, (long)a1);
        }

        case NR_chown: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            long ar = lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, LX_F_OK);
            return (ar < 0) ? ar : 0;
        }

        case NR_lchown: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            lx_stat st{};
            long sr = lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)&st, LX_AT_SYMLINK_NOFOLLOW);
            return (sr < 0) ? sr : 0;
        }

        case NR_symlink: {
            const char* target = reinterpret_cast<const char*>(a0);
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a1),
                                      p1, kPathMax, false, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_symlinkat, (long)target, LX_AT_FDCWD, (long)p1);
        }

        case NR_link:
            return handle_linkat(scratch, LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                 LX_AT_FDCWD, reinterpret_cast<const char*>(a1), 0);

        case NR_utimes: {
            const char* path = reinterpret_cast<const char*>(a0);
            const auto* tv = reinterpret_cast<const lx_timeval*>(a1);
            long r = vfs_resolve_path(LX_AT_FDCWD, path, p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            if (!tv) {
                return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, 0, 0);
            }
            if (tv[0].tv_usec < 0 || tv[0].tv_usec >= 1000000L ||
                tv[1].tv_usec < 0 || tv[1].tv_usec >= 1000000L) {
                return -LX_EINVAL;
            }
            lx_timespec ts[2];
            ts[0] = {tv[0].tv_sec, tv[0].tv_usec * 1000L};
            ts[1] = {tv[1].tv_sec, tv[1].tv_usec * 1000L};
            return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, (long)ts, 0);
        }

        case NR_futimesat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            const auto* tv = reinterpret_cast<const lx_timeval*>(a2);
            lx_timespec ts[2];
            const lx_timespec* ts_ptr = nullptr;
            if (tv) {
                if (tv[0].tv_usec < 0 || tv[0].tv_usec >= 1000000L ||
                    tv[1].tv_usec < 0 || tv[1].tv_usec >= 1000000L) {
                    return -LX_EINVAL;
                }
                ts[0] = {tv[0].tv_sec, tv[0].tv_usec * 1000L};
                ts[1] = {tv[1].tv_sec, tv[1].tv_usec * 1000L};
                ts_ptr = ts;
            }
            if (!path) {
                return lx_raw_syscall6(NR_utimensat, dirfd, 0, reinterpret_cast<long>(ts_ptr), 0);
            }
            long r = vfs_resolve_path(dirfd, path, p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, reinterpret_cast<long>(ts_ptr), 0);
        }

        case NR_utime: {
            const char* path = reinterpret_cast<const char*>(a0);
            const auto* ut = reinterpret_cast<const lx_utimbuf*>(a1);
            long r = vfs_resolve_path(LX_AT_FDCWD, path, p1, kPathMax, true, nullptr, 0, vs);
            if (r < 0) return r;
            if (!ut) {
                return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, 0, 0);
            }
            lx_timespec ts[2];
            ts[0] = {ut->actime, 0};
            ts[1] = {ut->modtime, 0};
            return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, (long)ts, 0);
        }
#endif

        // ---- Execution ----
        case NR_execve:
            return handle_execve(scratch, LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                 reinterpret_cast<const char* const*>(a1),
                                 reinterpret_cast<const char* const*>(a2), 0);

        case NR_execveat:
            return handle_execve(scratch, static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                 reinterpret_cast<const char* const*>(a2),
                                 reinterpret_cast<const char* const*>(a3),
                                 static_cast<int>(a4));

        // ---- AF_UNIX sockets ----
        case NR_sendmsg: {
            const auto* msg = reinterpret_cast<const lx_msghdr*>(a1);
            lx_msghdr local_msg{};
            lx_memcpy(&local_msg, msg, sizeof(local_msg));
            size_t ctrl_len = local_msg.msg_controllen;
            lx_memcpy(p1, local_msg.msg_control, ctrl_len);
            local_msg.msg_control = p1;

            size_t off = 0;
            while (off + sizeof(lx_cmsghdr) <= ctrl_len) {
                auto* cmsg = reinterpret_cast<lx_cmsghdr*>(p1 + off);
                if (cmsg->cmsg_len < sizeof(lx_cmsghdr) || cmsg->cmsg_len > ctrl_len - off) {
                    break;
                }
                if (cmsg->cmsg_level == LX_SOL_SOCKET &&
                    cmsg->cmsg_type == LX_SCM_CREDENTIALS &&
                    cmsg->cmsg_len >= sizeof(lx_cmsghdr) + sizeof(lx_ucred)) {
                    auto* cred = reinterpret_cast<lx_ucred*>(p1 + off + sizeof(lx_cmsghdr));
                    cred->uid = g_host_uid;
                    cred->gid = g_host_gid;
                }
                size_t step = (cmsg->cmsg_len + sizeof(size_t) - 1) & ~(sizeof(size_t) - 1);
                if (step < sizeof(lx_cmsghdr) || step > ctrl_len - off) {
                    break;
                }
                off += step;
            }
            return lx_raw_syscall6(NR_sendmsg, static_cast<long>(a0),
                                   reinterpret_cast<long>(&local_msg), static_cast<long>(a2));
        }

        case NR_bind:
        case NR_connect:
            return handle_af_unix(scratch, nr, static_cast<int>(a0),
                                  reinterpret_cast<const lx_sockaddr_un*>(a1),
                                  static_cast<uint32_t>(a2));

        // ---- Cross-process SysV SHM ----
        case NR_shmget:
            return handle_shmget(scratch, static_cast<int>(a0), static_cast<size_t>(a1), static_cast<int>(a2));

        case NR_shmctl:
            return handle_shmctl(scratch, static_cast<int>(a0), static_cast<int>(a1),
                                 reinterpret_cast<void*>(a2));

        case NR_shmat:
            return handle_shmat(scratch, static_cast<int>(a0),
                                reinterpret_cast<const void*>(a1), static_cast<int>(a2));

        case NR_shmdt:
            return handle_shmdt(scratch, reinterpret_cast<const void*>(a0));

        default:
            // Graceful -ENOSYS for any Android Zygote seccomp-blocked syscall
            return -LX_ENOSYS;
    }
}

static void sigsys_handler(int /*signo*/, lx_siginfo* info, void* ucontext_raw) {
    if (!info || !ucontext_raw) return;
    if (info->si_code != LX_SYS_SECCOMP) return;

    auto* uc = reinterpret_cast<lx_ucontext*>(ucontext_raw);

    // Zygote-trap infinite recursion guard:
    // If host Android Zygote's seccomp filter trapped a syscall originating from our
    // own trampoline page, return -ENOSYS immediately without re-entering dispatch_syscall().
    uint64_t call_addr = reinterpret_cast<uint64_t>(info->si_call_addr);
    if (call_addr >= kTrampolineBase && call_addr < kTrampolineBase + kTrampolineSize) {
        uc_set_ret(uc, -LX_ENOSYS);
        return;
    }

    long nr = uc_get_nr(uc);
    uint64_t a0 = uc_get_arg(uc, 0);
    uint64_t a1 = uc_get_arg(uc, 1);
    uint64_t a2 = uc_get_arg(uc, 2);
    uint64_t a3 = uc_get_arg(uc, 3);
    uint64_t a4 = uc_get_arg(uc, 4);
    uint64_t a5 = uc_get_arg(uc, 5);

    long ret = dispatch_syscall(nr, a0, a1, a2, a3, a4, a5, uc);
    uc_set_ret(uc, ret);
}

long install_sigsys_handler() {
    long uid = lx_raw_syscall6(NR_getuid);
    long gid = lx_raw_syscall6(NR_getgid);
    g_host_uid = (uid >= 0) ? static_cast<uint32_t>(uid) : 0U;
    g_host_gid = (gid >= 0) ? static_cast<uint32_t>(gid) : 0U;

    lx_sigaction act{};
    act.sa_handler_or_sigaction = reinterpret_cast<void*>(&sigsys_handler);
#if defined(__x86_64__)
    act.sa_flags = LX_SA_SIGINFO | LX_SA_NODEFER | LX_SA_RESTORER;
    act.sa_restorer = &lx_rt_sigreturn;
#else
    act.sa_flags = LX_SA_SIGINFO | LX_SA_NODEFER;
    act.sa_restorer = nullptr; // ARM64 kernel supplies vdso sigreturn automatically
#endif
    act.sa_mask = 0;

    long r = lx_sys_rt_sigaction(LX_SIGSYS, &act, nullptr);
    if (r < 0) {
        lx_dbg_num("rt_sigaction(SIGSYS) failed", r);
    }
    return r;
}

} // namespace lx
