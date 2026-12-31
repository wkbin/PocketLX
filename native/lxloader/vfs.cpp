#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

char g_rootfs[kPathMax] = {};
size_t g_rootfs_len = 0;
char g_shared_host[kPathMax] = {};
size_t g_shared_host_len = 0;
CustomMount g_custom_mounts[kMaxCustomMounts] = {};
size_t g_num_custom_mounts = 0;
char g_custom_mounts_env[kCustomMountsEnvMax] = {};
char g_hostname[kHostnameMax] = {};
size_t g_hostname_len = 0;
char g_loader_path[kPathMax] = {};
char g_guest_exec[kPathMax] = {};
char g_host_exec[kPathMax] = {};
bool g_seccomp_inherited = false;
uint64_t g_host_pagesz = 4096;
uint64_t g_guest_pagesz = 4096;

static volatile uint64_t g_arena_base_u64 = 0;
static volatile uint64_t g_arena_bitmap = 0;
static volatile uint32_t g_arena_owner_pid[kScratchSlots] = {};

long vfs_init_scratch_arena() {
    if (lx_atomic_load_acq64(&g_arena_base_u64) != 0) {
        return 0;
    }
    constexpr size_t kArenaBytes = kScratchSlots * kScratchSlotSize; // 2 MB
    long mem = lx_sys_mmap(nullptr, kArenaBytes, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) return mem;
    lx_atomic_store_rel64(&g_arena_bitmap, 0ULL);
    for (size_t i = 0; i < kScratchSlots; ++i) {
        lx_atomic_store_rel32(&g_arena_owner_pid[i], 0U);
    }
    lx_atomic_store_rel64(&g_arena_base_u64, static_cast<uint64_t>(mem));
    return 0;
}

static bool is_proc_self_exe(const char* guest_path) {
    if (lx_strcmp(guest_path, "/proc/self/exe") == 0 ||
        lx_strcmp(guest_path, "/proc/thread-self/exe") == 0) {
        return true;
    }
    if (lx_starts_with(guest_path, "/proc/")) {
        char pid_exe[48];
        lx_strlcpy(pid_exe, "/proc/", sizeof(pid_exe));
        char pid_num[24];
        lx_fmt_uint(pid_num, sizeof(pid_num), static_cast<uint64_t>(lx_sys_getpid()));
        lx_strlcat(pid_exe, pid_num, sizeof(pid_exe));
        lx_strlcat(pid_exe, "/exe", sizeof(pid_exe));
        return lx_strcmp(guest_path, pid_exe) == 0;
    }
    return false;
}

ScratchLease vfs_acquire_scratch() {
    uint64_t arena_u64 = lx_atomic_load_acq64(&g_arena_base_u64);
    if (arena_u64 != 0) {
        auto* arena = reinterpret_cast<uint8_t*>(arena_u64);
        uint32_t cur_pid = static_cast<uint32_t>(lx_sys_getpid());

        // Fast path: claim any free bit (0 -> 1) in the 64-bit atomic bitmap.
        uint64_t mask = lx_atomic_load_acq64(&g_arena_bitmap);
        while (mask != ~0ULL) {
            int bit = __builtin_ctzll(~mask);
            uint64_t bit_mask = 1ULL << bit;
            uint64_t prev = lx_atomic_fetch_or_acqrel64(&g_arena_bitmap, bit_mask);
            if ((prev & bit_mask) == 0) {
                lx_atomic_store_rel32(&g_arena_owner_pid[bit], cur_pid);
                return ScratchLease{arena + static_cast<size_t>(bit) * kScratchSlotSize, bit};
            }
            mask = prev;
        }

        // All 64 slots appear busy: lazily reclaim any slot leaked by a parent across fork().
        for (int i = 0; i < static_cast<int>(kScratchSlots); ++i) {
            uint32_t opid = lx_atomic_load_acq32(&g_arena_owner_pid[i]);
            if (opid != 0 && opid != cur_pid) {
                if (lx_atomic_cas_acqrel32(&g_arena_owner_pid[i], &opid, cur_pid)) {
                    return ScratchLease{arena + static_cast<size_t>(i) * kScratchSlotSize, i};
                }
            }
        }

        // Retry free-bit check once in case a concurrent thread just released a slot.
        mask = lx_atomic_load_acq64(&g_arena_bitmap);
        while (mask != ~0ULL) {
            int bit = __builtin_ctzll(~mask);
            uint64_t bit_mask = 1ULL << bit;
            uint64_t prev = lx_atomic_fetch_or_acqrel64(&g_arena_bitmap, bit_mask);
            if ((prev & bit_mask) == 0) {
                lx_atomic_store_rel32(&g_arena_owner_pid[bit], cur_pid);
                return ScratchLease{arena + static_cast<size_t>(bit) * kScratchSlotSize, bit};
            }
            mask = prev;
        }
    }

    // Fallback: >64 threads in the same process trapped simultaneously (or pre-arena init).
    long mem = lx_sys_mmap(nullptr, kScratchSlotSize, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) return ScratchLease{nullptr, -1};
    return ScratchLease{reinterpret_cast<uint8_t*>(mem), -1};
}

void vfs_release_scratch(ScratchLease& lease) {
    if (!lease.ptr) return;
    if (lease.slot_idx >= 0 && lease.slot_idx < static_cast<int>(kScratchSlots)) {
        int bit = lease.slot_idx;
        lx_atomic_store_rel32(&g_arena_owner_pid[bit], 0U);
        lx_atomic_fetch_and_rel64(&g_arena_bitmap, ~(1ULL << bit));
    } else {
        lx_sys_munmap(lease.ptr, kScratchSlotSize);
    }
    lease.ptr = nullptr;
    lease.slot_idx = -1;
}

static bool matches_mount(const char* path, const char* mount) {
    size_t mlen = lx_strlen(mount);
    if (lx_strncmp(path, mount, mlen) != 0) return false;
    return path[mlen] == '\0' || path[mlen] == '/';
}

static bool has_virtual_power_supply() {
    if (g_rootfs_len == 0) return false;
    char buf[512];
    lx_strlcpy(buf, g_rootfs, sizeof(buf));
    if (lx_strlcat(buf, "/run/pocketlx/power_supply", sizeof(buf)) >= sizeof(buf)) {
        return false;
    }
    return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, reinterpret_cast<long>(buf), LX_F_OK) == 0;
}

bool vfs_is_passthrough_guest(const char* guest_norm) {
    if (matches_mount(guest_norm, "/proc")) return true;
    if (matches_mount(guest_norm, "/sys")) {
        if (matches_mount(guest_norm, "/sys/class/power_supply") && has_virtual_power_supply()) {
            return false;
        }
        return true;
    }
    if (matches_mount(guest_norm, "/dev")) {
        // Keep /dev/shm inside guest rootfs so POSIX shm works without Android restrictions.
        if (matches_mount(guest_norm, "/dev/shm")) return false;
        return true;
    }
    return false;
}

static bool is_protected_mount_target(const char* guest_norm) {
    if (guest_norm[0] != '/' || guest_norm[1] == '\0') return true;
    static const char* const kProtected[] = {
        "/proc", "/sys", "/dev", "/etc", "/usr", "/lib", "/lib64", "/bin", "/sbin", "/mnt/sdcard"
    };
    for (size_t i = 0; i < sizeof(kProtected) / sizeof(kProtected[0]); ++i) {
        if (matches_mount(guest_norm, kProtected[i])) return true;
    }
    return false;
}

static const CustomMount* find_custom_mount_for_guest(const char* guest_norm) {
    for (size_t i = 0; i < g_num_custom_mounts; ++i) {
        const auto& m = g_custom_mounts[i];
        if (m.guest_len > 0 && matches_mount(guest_norm, m.guest)) {
            return &m;
        }
    }
    return nullptr;
}

void vfs_load_custom_mounts(const char* spec) {
    g_num_custom_mounts = 0;
    g_custom_mounts_env[0] = '\0';
    if (!spec || !spec[0]) return;

    char line[kPathMax];
    char norm_guest[256];
    char canon_host[kPathMax];

    const char* p = spec;
    while (*p && g_num_custom_mounts < kMaxCustomMounts) {
        while (*p == '\n' || *p == '\r') ++p;
        if (*p == '\0') break;

        size_t len = 0;
        while (*p && *p != '\n' && *p != '\r') {
            if (len < sizeof(line) - 1) line[len++] = *p;
            ++p;
        }
        line[len] = '\0';

        const char* eq = lx_strchr(line, '=');
        if (!eq || eq == line || eq[1] == '\0') continue;

        size_t g_raw_len = static_cast<size_t>(eq - line);
        char g_raw[256];
        if (g_raw_len >= sizeof(g_raw)) continue;
        lx_memcpy(g_raw, line, g_raw_len);
        g_raw[g_raw_len] = '\0';

        vfs_normalize_guest(g_raw, norm_guest, sizeof(norm_guest));
        if (is_protected_mount_target(norm_guest)) continue;

        const char* h_raw = eq + 1;
        if (vfs_canonicalize_dir(h_raw, canon_host, sizeof(canon_host)) != 0) continue;

        CustomMount& dst = g_custom_mounts[g_num_custom_mounts];
        lx_strlcpy(dst.guest, norm_guest, sizeof(dst.guest));
        dst.guest_len = lx_strlen(dst.guest);
        lx_strlcpy(dst.host, canon_host, sizeof(dst.host));
        dst.host_len = lx_strlen(dst.host);

        // Skip duplicate guest mountpoints (keep first)
        bool dup = false;
        for (size_t i = 0; i < g_num_custom_mounts; ++i) {
            if (lx_strcmp(g_custom_mounts[i].guest, dst.guest) == 0) {
                dup = true;
                break;
            }
        }
        if (dup) continue;
        ++g_num_custom_mounts;
    }

    // Sort by guest_len descending so longest-prefix matches win
    for (size_t i = 1; i < g_num_custom_mounts; ++i) {
        CustomMount key = g_custom_mounts[i];
        size_t j = i;
        while (j > 0 && g_custom_mounts[j - 1].guest_len < key.guest_len) {
            g_custom_mounts[j] = g_custom_mounts[j - 1];
            --j;
        }
        g_custom_mounts[j] = key;
    }

    // Rebuild canonical spec string for child execve propagation
    for (size_t i = 0; i < g_num_custom_mounts; ++i) {
        const auto& m = g_custom_mounts[i];
        size_t cur_len = lx_strlen(g_custom_mounts_env);
        size_t need = (cur_len > 0 ? 1 : 0) + m.guest_len + 1 + m.host_len;
        if (cur_len + need >= sizeof(g_custom_mounts_env)) break;
        if (cur_len > 0) lx_strlcat(g_custom_mounts_env, "\n", sizeof(g_custom_mounts_env));
        lx_strlcat(g_custom_mounts_env, m.guest, sizeof(g_custom_mounts_env));
        lx_strlcat(g_custom_mounts_env, "=", sizeof(g_custom_mounts_env));
        lx_strlcat(g_custom_mounts_env, m.host, sizeof(g_custom_mounts_env));
    }
}

bool vfs_is_shared_guest(const char* guest_norm) {
    if (find_custom_mount_for_guest(guest_norm) != nullptr) return true;
    return g_shared_host_len > 0 && matches_mount(guest_norm, "/mnt/sdcard");
}

void vfs_normalize_guest(const char* in, char* out, size_t out_cap) {
    if (out_cap < 2) {
        if (out_cap == 1) out[0] = '\0';
        return;
    }

    size_t out_len = 1;
    out[0] = '/';
    out[1] = '\0';

    const char* p = in;
    while (*p) {
        while (*p == '/') ++p;
        if (*p == '\0') break;

        const char* start = p;
        while (*p && *p != '/') ++p;
        size_t len = static_cast<size_t>(p - start);

        if (len == 1 && start[0] == '.') {
            continue;
        }
        if (len == 2 && start[0] == '.' && start[1] == '.') {
            if (out_len > 1) {
                while (out_len > 1 && out[out_len - 1] != '/') --out_len;
                if (out_len > 1) --out_len;
                out[out_len] = '\0';
            }
            continue;
        }

        size_t need_slash = (out_len > 1) ? 1 : 0;
        if (out_len + need_slash + len >= out_cap) break;
        if (need_slash) out[out_len++] = '/';
        lx_memcpy(out + out_len, start, len);
        out_len += len;
        out[out_len] = '\0';
    }
}

bool vfs_host_to_guest(const char* host_path, char* out_guest, size_t out_cap) {
    if (g_rootfs_len > 0 && lx_strncmp(host_path, g_rootfs, g_rootfs_len) == 0) {
        char next = host_path[g_rootfs_len];
        if (next == '\0') {
            lx_strlcpy(out_guest, "/", out_cap);
            return true;
        }
        if (next == '/') {
            lx_strlcpy(out_guest, host_path + g_rootfs_len, out_cap);
            return true;
        }
    }
    const CustomMount* best_mount = nullptr;
    for (size_t i = 0; i < g_num_custom_mounts; ++i) {
        const auto& m = g_custom_mounts[i];
        if (m.host_len > 0 && lx_strncmp(host_path, m.host, m.host_len) == 0) {
            char next = host_path[m.host_len];
            if (next == '\0' || next == '/') {
                if (!best_mount || m.host_len > best_mount->host_len) {
                    best_mount = &m;
                }
            }
        }
    }
    if (best_mount != nullptr) {
        lx_strlcpy(out_guest, best_mount->guest, out_cap);
        if (host_path[best_mount->host_len] == '/') {
            lx_strlcat(out_guest, host_path + best_mount->host_len, out_cap);
        }
        return true;
    }
    if (g_shared_host_len > 0 && lx_strncmp(host_path, g_shared_host, g_shared_host_len) == 0) {
        char next = host_path[g_shared_host_len];
        if (next == '\0') {
            lx_strlcpy(out_guest, "/mnt/sdcard", out_cap);
            return true;
        }
        if (next == '/') {
            lx_strlcpy(out_guest, "/mnt/sdcard", out_cap);
            lx_strlcat(out_guest, host_path + g_shared_host_len, out_cap);
            return true;
        }
    }
    lx_strlcpy(out_guest, host_path, out_cap);
    return false;
}

void vfs_guest_to_host(const char* guest_norm, char* out_host, size_t out_cap) {
    if (g_hostname_len > 0 && lx_strcmp(guest_norm, "/proc/sys/kernel/hostname") == 0) {
        lx_strlcpy(out_host, g_rootfs, out_cap);
        lx_strlcat(out_host, "/etc/hostname", out_cap);
        return;
    }
    if (matches_mount(guest_norm, "/sys/class/power_supply") && has_virtual_power_supply()) {
        lx_strlcpy(out_host, g_rootfs, out_cap);
        lx_strlcat(out_host, "/run/pocketlx/power_supply", out_cap);
        const char* suffix = guest_norm + 23; // strlen("/sys/class/power_supply")
        if (*suffix != '\0') {
            lx_strlcat(out_host, suffix, out_cap);
        }
        return;
    }
    if (vfs_is_passthrough_guest(guest_norm)) {
        lx_strlcpy(out_host, guest_norm, out_cap);
        return;
    }
    const CustomMount* cm = find_custom_mount_for_guest(guest_norm);
    if (cm != nullptr) {
        lx_strlcpy(out_host, cm->host, out_cap);
        const char* suffix = guest_norm + cm->guest_len;
        if (*suffix != '\0') {
            lx_strlcat(out_host, suffix, out_cap);
        }
        return;
    }
    if (g_shared_host_len > 0 && matches_mount(guest_norm, "/mnt/sdcard")) {
        lx_strlcpy(out_host, g_shared_host, out_cap);
        const char* suffix = guest_norm + 11; // strlen("/mnt/sdcard")
        if (*suffix != '\0') {
            lx_strlcat(out_host, suffix, out_cap);
        }
        return;
    }
    if (guest_norm[0] == '/' && guest_norm[1] == '\0') {
        lx_strlcpy(out_host, g_rootfs, out_cap);
        return;
    }
    lx_strlcpy(out_host, g_rootfs, out_cap);
    lx_strlcat(out_host, guest_norm, out_cap);
}

static long get_base_guest_dir(int dirfd, char* out_guest, size_t out_cap,
                               char* scratch_host_buf) {
    if (dirfd == LX_AT_FDCWD) {
        long r = lx_sys_getcwd(scratch_host_buf, kPathMax);
        if (r < 0) return r;
        scratch_host_buf[kPathMax - 1] = '\0';
    } else {
        char proc_fd[64];
        lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
        char num[24];
        lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(static_cast<unsigned int>(dirfd)));
        lx_strlcat(proc_fd, num, sizeof(proc_fd));
        long r = lx_sys_readlinkat(LX_AT_FDCWD, proc_fd, scratch_host_buf, kPathMax - 1);
        if (r < 0) return r;
        scratch_host_buf[r] = '\0';
    }
    vfs_host_to_guest(scratch_host_buf, out_guest, out_cap);
    return 0;
}

long vfs_resolve_path(int dirfd, const char* guest_path,
                      char* out_host, size_t out_host_cap,
                      bool follow_last,
                      char* out_guest, size_t out_guest_cap,
                      void* scratch_20k) {
    if (!guest_path) return -LX_EFAULT;
    if (guest_path[0] == '\0') return -LX_ENOENT;

    ScratchLease local_lease{};
    char* s_base = static_cast<char*>(scratch_20k);
    if (!s_base) {
        local_lease = vfs_acquire_scratch();
        if (!local_lease.valid()) return -LX_ENOMEM;
        s_base = static_cast<char*>(local_lease.vfs_scratch());
    }
    auto release_local = [&]() {
        if (local_lease.valid()) vfs_release_scratch(local_lease);
    };

    // 5 disjoint 4096-byte scratch slices (zero 4KB arrays on stack)
    char* pending  = s_base;
    char* resolved = s_base + kPathMax;
    char* temp_a   = s_base + 2 * kPathMax;
    char* temp_b   = s_base + 3 * kPathMax;
    char* temp_c   = s_base + 4 * kPathMax;

    size_t res_len = 1;
    resolved[0] = '/';
    resolved[1] = '\0';

    if (guest_path[0] == '/') {
        if (lx_strlcpy(pending, guest_path, kPathMax) >= kPathMax) {
            release_local();
            return -LX_ENAMETOOLONG;
        }
    } else {
        long br = get_base_guest_dir(dirfd, resolved, kPathMax, temp_a);
        if (br < 0) {
            release_local();
            return br;
        }
        // Normalize base dir just in case
        vfs_normalize_guest(resolved, temp_b, kPathMax);
        lx_strlcpy(resolved, temp_b, kPathMax);
        res_len = lx_strlen(resolved);
        if (lx_strlcpy(pending, guest_path, kPathMax) >= kPathMax) {
            release_local();
            return -LX_ENAMETOOLONG;
        }
    }

    int symlink_depth = 0;
    const int kMaxSymlinks = 40;

    char* p = pending;
    while (*p) {
        while (*p == '/') ++p;
        if (*p == '\0') break;

        // If we already entered /mnt/sdcard (host shared dir), normalize remaining path.
        if (vfs_is_shared_guest(resolved)) {
            size_t p_len = lx_strlen(p);
            size_t need = (res_len > 1 ? 1 : 0) + p_len;
            if (res_len + need >= kPathMax) {
                release_local();
                return -LX_ENAMETOOLONG;
            }
            bool trailing_slash = (p_len > 0 && p[p_len - 1] == '/');
            lx_strlcpy(temp_b, resolved, kPathMax);
            if (res_len > 1) lx_strlcat(temp_b, "/", kPathMax);
            lx_strlcat(temp_b, p, kPathMax);

            vfs_normalize_guest(temp_b, temp_a, kPathMax);
            if (vfs_is_shared_guest(temp_a)) {
                lx_strlcpy(resolved, temp_a, kPathMax);
                break;
            }
            res_len = 1;
            resolved[0] = '/';
            resolved[1] = '\0';
            lx_strlcpy(pending, temp_a, kPathMax);
            if (trailing_slash && lx_strcmp(temp_a, "/") != 0 && lx_strlen(pending) + 1 < kPathMax) {
                lx_strlcat(pending, "/", kPathMax);
            }
            p = pending;
            continue;
        }

        // If we already entered a passthrough mount (/proc, /sys, /dev except /dev/shm),
        // let the host kernel handle the remaining path directly—unless '..' escapes
        // back into guest rootfs or enters /dev/shm.
        if (vfs_is_passthrough_guest(resolved)) {
            size_t p_len = lx_strlen(p);
            size_t need = (res_len > 1 ? 1 : 0) + p_len;
            if (res_len + need >= kPathMax) {
                release_local();
                return -LX_ENAMETOOLONG;
            }
            bool trailing_slash = (p_len > 0 && p[p_len - 1] == '/');
            lx_strlcpy(temp_b, resolved, kPathMax);
            if (res_len > 1) lx_strlcat(temp_b, "/", kPathMax);
            lx_strlcat(temp_b, p, kPathMax);

            vfs_normalize_guest(temp_b, temp_a, kPathMax);
            if (vfs_is_passthrough_guest(temp_a)) {
                if (follow_last && is_proc_self_exe(temp_a) && g_guest_exec[0] != '\0') {
                    if (++symlink_depth > kMaxSymlinks) {
                        release_local();
                        return -LX_ELOOP;
                    }
                    res_len = 1;
                    resolved[0] = '/';
                    resolved[1] = '\0';
                    if (lx_strlcpy(pending, g_guest_exec, kPathMax) >= kPathMax) {
                        release_local();
                        return -LX_ENAMETOOLONG;
                    }
                    p = pending;
                    continue;
                }
                lx_strlcpy(resolved, temp_a, kPathMax);
                break;
            }

            if (matches_mount(temp_a, "/sys/class/power_supply") && has_virtual_power_supply()) {
                lx_strlcpy(resolved, temp_a, kPathMax);
                break;
            }

            if (matches_mount(temp_a, "/dev/shm")) {
                lx_strlcpy(resolved, "/dev/shm", kPathMax);
                res_len = 8;
                const char* rest = temp_a + 8;
                while (*rest == '/') ++rest;
                if (*rest != '\0') {
                    lx_strlcpy(pending, rest, kPathMax);
                    if (trailing_slash && lx_strlen(pending) + 1 < kPathMax) {
                        lx_strlcat(pending, "/", kPathMax);
                    }
                } else {
                    pending[0] = '\0';
                }
                p = pending;

                if (*rest != '\0' || follow_last || trailing_slash) {
                    vfs_guest_to_host(resolved, temp_a, kPathMax);
                    long lr = lx_sys_readlinkat(LX_AT_FDCWD, temp_a, temp_b, kPathMax - 1);
                    if (lr >= 0) {
                        if (++symlink_depth > kMaxSymlinks) {
                            release_local();
                            return -LX_ELOOP;
                        }
                        temp_b[lr] = '\0';
                        if (lx_strlcpy(temp_c, temp_b, kPathMax) >= kPathMax) {
                            release_local();
                            return -LX_ENAMETOOLONG;
                        }
                        if (*p != '\0') {
                            if (lx_strlcat(temp_c, "/", kPathMax) >= kPathMax ||
                                lx_strlcat(temp_c, p, kPathMax) >= kPathMax) {
                                release_local();
                                return -LX_ENAMETOOLONG;
                            }
                        } else if (trailing_slash) {
                            if (lx_strlcat(temp_c, "/", kPathMax) >= kPathMax) {
                                release_local();
                                return -LX_ENAMETOOLONG;
                            }
                        }
                        lx_strlcpy(pending, temp_c, kPathMax);
                        p = pending;
                        if (temp_b[0] == '/') {
                            res_len = 1;
                            resolved[0] = '/';
                            resolved[1] = '\0';
                        } else {
                            res_len = 4;
                            resolved[4] = '\0';
                        }
                    }
                }
                continue;
            }

            // '..' escaped passthrough back into guest rootfs (e.g. /dev/../etc/abs_link):
            // continue full symlink resolution on the normalized guest path.
            res_len = 1;
            resolved[0] = '/';
            resolved[1] = '\0';
            lx_strlcpy(pending, temp_a, kPathMax);
            if (trailing_slash && lx_strcmp(temp_a, "/") != 0 && lx_strlen(pending) + 1 < kPathMax) {
                lx_strlcat(pending, "/", kPathMax);
            }
            p = pending;
            continue;
        }

        char* start = p;
        while (*p && *p != '/') ++p;
        size_t comp_len = static_cast<size_t>(p - start);

        // Peek ahead to know whether this is the final component
        char* after = p;
        while (*after == '/') ++after;
        bool is_last = (*after == '\0');
        bool had_trailing_slash = (*p == '/' && is_last);

        if (comp_len == 1 && start[0] == '.') {
            continue;
        }
        if (comp_len == 2 && start[0] == '.' && start[1] == '.') {
            if (res_len > 1) {
                while (res_len > 1 && resolved[res_len - 1] != '/') --res_len;
                if (res_len > 1) --res_len;
                resolved[res_len] = '\0';
            }
            continue;
        }

        size_t prev_len = res_len;
        size_t need_slash = (res_len > 1) ? 1 : 0;
        if (res_len + need_slash + comp_len >= kPathMax) {
            release_local();
            return -LX_ENAMETOOLONG;
        }
        if (need_slash) resolved[res_len++] = '/';
        lx_memcpy(resolved + res_len, start, comp_len);
        res_len += comp_len;
        resolved[res_len] = '\0';

        // Should we check if this component is a symlink?
        bool should_follow = !is_last || follow_last || had_trailing_slash;
        if (should_follow && !vfs_is_passthrough_guest(resolved) && !vfs_is_shared_guest(resolved)) {
            vfs_guest_to_host(resolved, temp_a, kPathMax);

            long lr = lx_sys_readlinkat(LX_AT_FDCWD, temp_a, temp_b, kPathMax - 1);
            if (lr >= 0) {
                if (++symlink_depth > kMaxSymlinks) {
                    release_local();
                    return -LX_ELOOP;
                }
                temp_b[lr] = '\0';

                if (lx_strlcpy(temp_c, temp_b, kPathMax) >= kPathMax) {
                    release_local();
                    return -LX_ENAMETOOLONG;
                }
                if (!is_last) {
                    lx_strlcat(temp_c, "/", kPathMax);
                    lx_strlcat(temp_c, after, kPathMax);
                } else if (had_trailing_slash) {
                    lx_strlcat(temp_c, "/", kPathMax);
                }

                if (lx_strlcpy(pending, temp_c, kPathMax) >= kPathMax) {
                    release_local();
                    return -LX_ENAMETOOLONG;
                }
                p = pending;

                if (temp_b[0] == '/') {
                    res_len = 1;
                    resolved[0] = '/';
                    resolved[1] = '\0';
                } else {
                    res_len = prev_len;
                    resolved[res_len] = '\0';
                }
                continue;
            }
        }
    }

    // If the input path had a trailing slash and resolved to non-root, keep it normalized.
    vfs_guest_to_host(resolved, out_host, out_host_cap);
    if (out_guest && out_guest_cap > 0) {
        lx_strlcpy(out_guest, resolved, out_guest_cap);
    }
    release_local();
    return 0;
}

long vfs_canonicalize_dir(const char* path, char* out, size_t out_cap) {
    long fd = lx_sys_openat(LX_AT_FDCWD, path, LX_O_PATH | LX_O_DIRECTORY | LX_O_CLOEXEC, 0);
    if (fd < 0) return fd;

    char proc_fd[64];
    lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
    char num[24];
    lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(fd));
    lx_strlcat(proc_fd, num, sizeof(proc_fd));

    long n = lx_sys_readlinkat(LX_AT_FDCWD, proc_fd, out, out_cap - 1);
    lx_sys_close(static_cast<int>(fd));
    if (n < 0) return n;
    out[n] = '\0';

    // Strip trailing slash unless "/"
    while (n > 1 && out[n - 1] == '/') {
        out[--n] = '\0';
    }
    return 0;
}

} // namespace lx
