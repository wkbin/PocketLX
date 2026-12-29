#include "sigsys_handler.h"
#include "syscalls.h"
#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

static long handle_execve(int dirfd, const char* guest_path, const char* const* argv,
                          const char* const* envp, int flags) {
    char host_path[kPathMax];
    char norm_guest[kPathMax];

    if ((flags & LX_AT_EMPTY_PATH) != 0 && (!guest_path || guest_path[0] == '\0')) {
        // Resolve dirfd via /proc/self/fd/<dirfd>
        char proc_fd[64];
        lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
        char num[24];
        lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(dirfd));
        lx_strlcat(proc_fd, num, sizeof(proc_fd));
        long n = lx_sys_readlinkat(LX_AT_FDCWD, proc_fd, host_path, sizeof(host_path) - 1);
        if (n < 0) return n;
        host_path[n] = '\0';
        vfs_host_to_guest(host_path, norm_guest, sizeof(norm_guest));
    } else {
        bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
        long r = vfs_resolve_path(dirfd, guest_path, host_path, sizeof(host_path),
                                  follow, norm_guest, sizeof(norm_guest));
        if (r < 0) return r;
    }

    // Track shebang expansion (up to 4 levels)
    char cur_host[kPathMax];
    char cur_guest[kPathMax];
    lx_strlcpy(cur_host, host_path, sizeof(cur_host));
    lx_strlcpy(cur_guest, norm_guest, sizeof(cur_guest));

    constexpr size_t kMaxPrepend = 8;
    char prepend_storage[kMaxPrepend][512];
    const char* prepend_ptrs[kMaxPrepend];
    size_t num_prepend = 0;

    int script_depth = 0;
    bool is_elf = false;
    while (script_depth < 4) {
        long fd = lx_sys_openat(LX_AT_FDCWD, cur_host, LX_O_RDONLY | LX_O_CLOEXEC, 0);
        if (fd < 0) return fd;

        uint8_t hdr[256];
        long nr = lx_sys_read(static_cast<int>(fd), hdr, sizeof(hdr) - 1);
        lx_sys_close(static_cast<int>(fd));
        if (nr < 4) return -LX_ENOEXEC;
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
            if (*p == '\0') return -LX_ENOEXEC;

            char* interp = p;
            char* opt_arg = nullptr;
            while (*p && *p != ' ' && *p != '\t') ++p;
            if (*p) {
                *p++ = '\0';
                while (*p == ' ' || *p == '\t') ++p;
                if (*p) opt_arg = p;
            }

            // Build new prefix for this level: [interp, opt_arg?, cur_guest]
            if (num_prepend + 3 > kMaxPrepend) return -LX_ELOOP;
            // Save script path into prepend before overwriting cur_guest
            char script_guest[kPathMax];
            lx_strlcpy(script_guest, cur_guest, sizeof(script_guest));

            long rr = vfs_resolve_path(LX_AT_FDCWD, interp, cur_host, sizeof(cur_host),
                                       true, cur_guest, sizeof(cur_guest));
            if (rr < 0) return rr;

            // Append in reverse later; for single/nested shebang, shift existing right
            // Actually, Linux passes: [interp, opt_arg?, cur_script, orig_argv[1]...]
            // Keeping the innermost interp at front:
            size_t add = opt_arg ? 2 : 1;
            // Shift old items right by (add) to keep script_guest right before orig_argv[1]
            if (script_depth == 0) {
                lx_strlcpy(prepend_storage[0], interp, 512);
                prepend_ptrs[0] = prepend_storage[0];
                num_prepend = 1;
                if (opt_arg) {
                    lx_strlcpy(prepend_storage[num_prepend], opt_arg, 512);
                    prepend_ptrs[num_prepend] = prepend_storage[num_prepend];
                    ++num_prepend;
                }
                lx_strlcpy(prepend_storage[num_prepend], script_guest, 512);
                prepend_ptrs[num_prepend] = prepend_storage[num_prepend];
                ++num_prepend;
            } else {
                // Nested interpreter script: replace slot 0 with new interp (+ opt_arg)
                // shift existing down
                if (num_prepend + add > kMaxPrepend) return -LX_ELOOP;
                for (size_t i = num_prepend; i > 0; --i) {
                    lx_strlcpy(prepend_storage[i - 1 + add], prepend_storage[i - 1], 512);
                    prepend_ptrs[i - 1 + add] = prepend_storage[i - 1 + add];
                }
                lx_strlcpy(prepend_storage[0], interp, 512);
                prepend_ptrs[0] = prepend_storage[0];
                if (opt_arg) {
                    lx_strlcpy(prepend_storage[1], opt_arg, 512);
                    prepend_ptrs[1] = prepend_storage[1];
                }
                num_prepend += add;
            }

            ++script_depth;
            continue;
        }

        return -LX_ENOEXEC;
    }

    if (!is_elf) return -LX_ELOOP;

    // Count orig argv & envp
    size_t orig_argc = 0;
    if (argv) {
        while (orig_argc < 512 && argv[orig_argc] != nullptr) ++orig_argc;
    }
    size_t orig_envc = 0;
    if (envp) {
        while (orig_envc < 512 && envp[orig_envc] != nullptr) ++orig_envc;
    }

    // Allocate a temporary staging buffer via mmap so small thread stacks stay safe.
    constexpr size_t kStageSize = 64 * 1024;
    long mem = lx_sys_mmap(nullptr, kStageSize, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) return mem;

    auto* base = reinterpret_cast<uint8_t*>(mem);
    auto* new_argv = reinterpret_cast<const char**>(base);
    constexpr size_t kMaxNewArgv = 528;
    auto* new_envp = reinterpret_cast<const char**>(base + kMaxNewArgv * sizeof(char*));
    constexpr size_t kMaxNewEnvp = 528;
    char* str_cursor = reinterpret_cast<char*>(base + (kMaxNewArgv + kMaxNewEnvp) * sizeof(char*));
    char* str_end = reinterpret_cast<char*>(base + kStageSize);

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
    for (size_t i = 0; i < orig_envc && ne < kMaxNewEnvp - 8; ++i) {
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

    if (!e1 || !e2 || !e3 || !e4 || !e5 || !e6) {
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
    new_envp[ne] = nullptr;

    long ret = lx_raw_syscall6(NR_execve, (long)g_loader_path, (long)new_argv, (long)new_envp);

    // Only reached if kernel execve failed.
    lx_sys_munmap(base, kStageSize);
    return ret;
}

static long handle_af_unix(long nr, int sockfd, const lx_sockaddr_un* addr, uint32_t addrlen) {
    if (!addr || addrlen < sizeof(uint16_t)) {
        return lx_raw_syscall6(nr, sockfd, (long)addr, addrlen);
    }
    if (addr->sun_family != LX_AF_UNIX || addrlen <= sizeof(uint16_t) || addr->sun_path[0] == '\0') {
        // Non-AF_UNIX or abstract socket namespace -> pass straight through
        return lx_raw_syscall6(nr, sockfd, (long)addr, addrlen);
    }

    char guest_path[128];
    size_t max_copy = addrlen - sizeof(uint16_t);
    if (max_copy > sizeof(guest_path) - 1) max_copy = sizeof(guest_path) - 1;
    lx_memcpy(guest_path, addr->sun_path, max_copy);
    guest_path[max_copy] = '\0';

    char host_path[kPathMax];
    long r = vfs_resolve_path(LX_AT_FDCWD, guest_path, host_path, sizeof(host_path), false);
    if (r < 0) return r;

    size_t hlen = lx_strlen(host_path);
    if (hlen >= sizeof(addr->sun_path)) {
        // Host path exceeds 107-byte sun_path limit; try original as fallback
        return -LX_ENAMETOOLONG;
    }

    lx_sockaddr_un rewritten{};
    rewritten.sun_family = LX_AF_UNIX;
    lx_memcpy(rewritten.sun_path, host_path, hlen + 1);
    uint32_t new_len = static_cast<uint32_t>(sizeof(uint16_t) + hlen + 1);
    return lx_raw_syscall6(nr, sockfd, (long)&rewritten, new_len);
}

static long handle_getsock_or_peer(long nr, int sockfd, lx_sockaddr_un* addr, uint32_t* addrlen) {
    long r = lx_raw_syscall6(nr, sockfd, (long)addr, (long)addrlen);
    if (r < 0 || !addr || !addrlen) return r;
    if (addr->sun_family == LX_AF_UNIX && *addrlen > sizeof(uint16_t) && addr->sun_path[0] != '\0') {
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
    return r;
}

static long dispatch_syscall(long nr, uint64_t a0, uint64_t a1, uint64_t a2,
                             uint64_t a3, uint64_t a4, uint64_t a5) {
    char p1[kPathMax];
    char p2[kPathMax];

    switch (nr) {
        // ---- Path resolution ----
        case NR_openat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a2);
            int mode = static_cast<int>(a3);
            bool follow = (flags & LX_O_NOFOLLOW) == 0;
            // If O_CREAT | O_EXCL, don't follow final symlink
            if ((flags & (LX_O_CREAT | LX_O_EXCL)) == (LX_O_CREAT | LX_O_EXCL)) {
                follow = false;
            }
            long r = vfs_resolve_path(dirfd, path, p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1, flags, mode);
        }

        case NR_openat2: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            const auto* how = reinterpret_cast<const lx_open_how*>(a2);
            if (!how) return -LX_EFAULT;
            int flags = static_cast<int>(how->flags);
            int mode = static_cast<int>(how->mode);
            bool follow = (flags & LX_O_NOFOLLOW) == 0;
            long r = vfs_resolve_path(dirfd, path, p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_openat, LX_AT_FDCWD, (long)p1, flags, mode);
        }

        case NR_newfstatat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a3);
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0')) {
                return lx_raw_syscall6(NR_newfstatat, dirfd, (long)path, (long)a2, flags);
            }
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(dirfd, path, p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD, (long)p1, (long)a2, flags);
        }

        case NR_statx: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            int flags = static_cast<int>(a2);
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!path || path[0] == '\0')) {
                return lx_raw_syscall6(NR_statx, dirfd, (long)path, flags, (long)a3, (long)a4);
            }
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(dirfd, path, p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_statx, LX_AT_FDCWD, (long)p1, flags, (long)a3, (long)a4);
        }

        case NR_faccessat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), true);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_faccessat2: {
            int flags = static_cast<int>(a3);
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), follow);
            if (r < 0) return r;
            long res = lx_raw_syscall6(NR_faccessat2, LX_AT_FDCWD, (long)p1, (long)a2, flags);
            if (res == -LX_ENOSYS) {
                return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, (long)p1, (long)a2);
            }
            return res;
        }

        case NR_mkdirat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), false);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_mkdirat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_unlinkat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), false);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_unlinkat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_symlinkat: {
            // Keep target (a0) verbatim inside guest so symlinks remain portable!
            const char* target = reinterpret_cast<const char*>(a0);
            long r = vfs_resolve_path(static_cast<int>(a1), reinterpret_cast<const char*>(a2),
                                      p1, sizeof(p1), false);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_symlinkat, (long)target, LX_AT_FDCWD, (long)p1);
        }

        case NR_linkat: {
            int flags = static_cast<int>(a4);
            const char* oldpath = reinterpret_cast<const char*>(a1);
            long r2 = vfs_resolve_path(static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                       p2, sizeof(p2), false);
            if (r2 < 0) return r2;
            if ((flags & LX_AT_EMPTY_PATH) != 0 && (!oldpath || oldpath[0] == '\0')) {
                return lx_raw_syscall6(NR_linkat, (long)a0, (long)oldpath, LX_AT_FDCWD, (long)p2, flags);
            }
            bool follow = (flags & LX_AT_SYMLINK_FOLLOW) != 0;
            long r1 = vfs_resolve_path(static_cast<int>(a0), oldpath, p1, sizeof(p1), follow);
            if (r1 < 0) return r1;
            return lx_raw_syscall6(NR_linkat, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2, flags);
        }

        case NR_renameat: {
            long r1 = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                       p1, sizeof(p1), false);
            if (r1 < 0) return r1;
            long r2 = vfs_resolve_path(static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                       p2, sizeof(p2), false);
            if (r2 < 0) return r2;
            return lx_raw_syscall6(NR_renameat, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2);
        }

        case NR_renameat2: {
            long r1 = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                       p1, sizeof(p1), false);
            if (r1 < 0) return r1;
            long r2 = vfs_resolve_path(static_cast<int>(a2), reinterpret_cast<const char*>(a3),
                                       p2, sizeof(p2), false);
            if (r2 < 0) return r2;
            return lx_raw_syscall6(NR_renameat2, LX_AT_FDCWD, (long)p1, LX_AT_FDCWD, (long)p2, (long)a4);
        }

        case NR_readlinkat: {
            int dirfd = static_cast<int>(a0);
            const char* path = reinterpret_cast<const char*>(a1);
            char* buf = reinterpret_cast<char*>(a2);
            size_t bufsiz = static_cast<size_t>(a3);

            char guest_norm[kPathMax];
            long r = vfs_resolve_path(dirfd, path, p1, sizeof(p1), false,
                                      guest_norm, sizeof(guest_norm));
            if (r < 0) return r;

            // Special case: /proc/self/exe -> return guest executable path
            if (lx_strcmp(guest_norm, "/proc/self/exe") == 0) {
                size_t elen = lx_strlen(g_guest_exec);
                size_t copy = (elen < bufsiz) ? elen : bufsiz;
                lx_memcpy(buf, g_guest_exec, copy);
                return static_cast<long>(copy);
            }

            long n = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, (long)p1, (long)p2, sizeof(p2) - 1);
            if (n < 0) return n;
            p2[n] = '\0';

            char stripped[kPathMax];
            const char* out = p2;
            if (vfs_host_to_guest(p2, stripped, sizeof(stripped))) {
                out = stripped;
            }
            size_t olen = lx_strlen(out);
            size_t copy = (olen < bufsiz) ? olen : bufsiz;
            lx_memcpy(buf, out, copy);
            return static_cast<long>(copy);
        }

        case NR_getcwd: {
            char* buf = reinterpret_cast<char*>(a0);
            size_t size = static_cast<size_t>(a1);
            if (size == 0) return -LX_EINVAL;
            long n = lx_raw_syscall6(NR_getcwd, (long)p1, sizeof(p1));
            if (n < 0) return n;
            p1[sizeof(p1) - 1] = '\0';
            vfs_host_to_guest(p1, p2, sizeof(p2));
            size_t glen = lx_strlen(p2) + 1;
            if (glen > size) return -LX_ERANGE;
            lx_memcpy(buf, p2, glen);
            return static_cast<long>(glen);
        }

        case NR_chdir: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, sizeof(p1), true);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_chdir, (long)p1);
        }

        case NR_chroot: {
            // Silently succeed for rootless fake rootfs
            return 0;
        }

        case NR_statfs: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, sizeof(p1), true);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_statfs, (long)p1, (long)a1);
        }

        case NR_truncate: {
            long r = vfs_resolve_path(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                      p1, sizeof(p1), true);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_truncate, (long)p1, (long)a1);
        }

        case NR_fchmodat: {
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), true);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_fchmodat2: {
            int flags = static_cast<int>(a3);
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                      p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_fchmodat, LX_AT_FDCWD, (long)p1, (long)a2);
        }

        case NR_utimensat: {
            const char* path = reinterpret_cast<const char*>(a1);
            if (!path) {
                return lx_raw_syscall6(NR_utimensat, (long)a0, 0, (long)a2, (long)a3);
            }
            int flags = static_cast<int>(a3);
            bool follow = (flags & LX_AT_SYMLINK_NOFOLLOW) == 0;
            long r = vfs_resolve_path(static_cast<int>(a0), path, p1, sizeof(p1), follow);
            if (r < 0) return r;
            return lx_raw_syscall6(NR_utimensat, LX_AT_FDCWD, (long)p1, (long)a2, flags);
        }

        // ---- Execution ----
        case NR_execve:
            return handle_execve(LX_AT_FDCWD, reinterpret_cast<const char*>(a0),
                                 reinterpret_cast<const char* const*>(a1),
                                 reinterpret_cast<const char* const*>(a2), 0);

        case NR_execveat:
            return handle_execve(static_cast<int>(a0), reinterpret_cast<const char*>(a1),
                                 reinterpret_cast<const char* const*>(a2),
                                 reinterpret_cast<const char* const*>(a3),
                                 static_cast<int>(a4));

        // ---- AF_UNIX sockets ----
        case NR_bind:
        case NR_connect:
            return handle_af_unix(nr, static_cast<int>(a0),
                                  reinterpret_cast<const lx_sockaddr_un*>(a1),
                                  static_cast<uint32_t>(a2));

        case NR_getsockname:
        case NR_getpeername:
            return handle_getsock_or_peer(nr, static_cast<int>(a0),
                                          reinterpret_cast<lx_sockaddr_un*>(a1),
                                          reinterpret_cast<uint32_t*>(a2));

        // ---- Fake root identity ----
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
        case NR_fchownat:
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
            // Grant empty-clean success for capability queries
            if (a1) {
                lx_memset(reinterpret_cast<void*>(a1), 0, 24);
            }
            return 0;
        }

        // ---- Signal protection ----
        case NR_rt_sigaction: {
            if (static_cast<int>(a0) == LX_SIGSYS) {
                return 0; // protect lxkernel SIGSYS handler
            }
            return lx_raw_syscall6(NR_rt_sigaction, (long)a0, (long)a1, (long)a2, (long)a3);
        }

        case NR_rt_sigprocmask: {
            int how = static_cast<int>(a0);
            const uint64_t* set_ptr = reinterpret_cast<const uint64_t*>(a1);
            uint64_t old_dummy = 0;
            if (!set_ptr) {
                return lx_raw_syscall6(NR_rt_sigprocmask, how, 0, (long)a2, (long)a3);
            }
            uint64_t filtered = *set_ptr;
            // Ensure SIGSYS (bit 30) is never blocked.
            if (how == LX_SIG_SETMASK || how == 0 /* SIG_BLOCK */) {
                filtered &= ~(1ULL << (LX_SIGSYS - 1));
            }
            return lx_raw_syscall6(NR_rt_sigprocmask, how, (long)&filtered,
                                   a2 ? (long)a2 : (long)&old_dummy, (long)a3);
        }

        // ---- Android Zygote-blocked modern syscall emulation ----
        case NR_close_range: {
            unsigned int first = static_cast<unsigned int>(a0);
            unsigned int last = static_cast<unsigned int>(a1);
            if (first > last) return -LX_EINVAL;
            if (last > 4096) last = 4096;
            for (unsigned int fd = first; fd <= last; ++fd) {
                lx_sys_close(static_cast<int>(fd));
            }
            return 0;
        }

        default:
            // Graceful -ENOSYS for any Android Zygote seccomp-blocked syscall
            return -LX_ENOSYS;
    }
}

static void sigsys_handler(int /*signo*/, lx_siginfo* info, void* ucontext_raw) {
    if (!info || !ucontext_raw) return;
    if (info->si_code != LX_SYS_SECCOMP) return;

    auto* uc = reinterpret_cast<lx_ucontext*>(ucontext_raw);
    uint64_t* regs = uc->uc_mcontext.regs;

    long nr = static_cast<long>(regs[8]);
    uint64_t a0 = regs[0];
    uint64_t a1 = regs[1];
    uint64_t a2 = regs[2];
    uint64_t a3 = regs[3];
    uint64_t a4 = regs[4];
    uint64_t a5 = regs[5];

    long ret = dispatch_syscall(nr, a0, a1, a2, a3, a4, a5);
    regs[0] = static_cast<uint64_t>(ret);
}

long install_sigsys_handler() {
    lx_sigaction act{};
    act.sa_handler_or_sigaction = reinterpret_cast<void*>(&sigsys_handler);
    act.sa_flags = LX_SA_SIGINFO | LX_SA_NODEFER;
    act.sa_restorer = nullptr; // ARM64 kernel supplies vdso sigreturn automatically
    act.sa_mask = 0;

    long r = lx_sys_rt_sigaction(LX_SIGSYS, &act, nullptr);
    if (r < 0) {
        lx_dbg_num("rt_sigaction(SIGSYS) failed", r);
    }
    return r;
}

} // namespace lx
