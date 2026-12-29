#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

char g_rootfs[kPathMax] = {};
size_t g_rootfs_len = 0;
char g_loader_path[kPathMax] = {};
char g_guest_exec[kPathMax] = {};
char g_host_exec[kPathMax] = {};
bool g_seccomp_inherited = false;
uint64_t g_host_pagesz = 4096;

static bool matches_mount(const char* path, const char* mount) {
    size_t mlen = lx_strlen(mount);
    if (lx_strncmp(path, mount, mlen) != 0) return false;
    return path[mlen] == '\0' || path[mlen] == '/';
}

bool vfs_is_passthrough_guest(const char* guest_norm) {
    if (matches_mount(guest_norm, "/proc")) return true;
    if (matches_mount(guest_norm, "/sys")) return true;
    if (matches_mount(guest_norm, "/dev")) {
        // Keep /dev/shm inside guest rootfs so POSIX shm works without Android restrictions.
        if (matches_mount(guest_norm, "/dev/shm")) return false;
        return true;
    }
    return false;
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
    lx_strlcpy(out_guest, host_path, out_cap);
    return false;
}

void vfs_guest_to_host(const char* guest_norm, char* out_host, size_t out_cap) {
    if (vfs_is_passthrough_guest(guest_norm)) {
        lx_strlcpy(out_host, guest_norm, out_cap);
        return;
    }
    if (guest_norm[0] == '/' && guest_norm[1] == '\0') {
        lx_strlcpy(out_host, g_rootfs, out_cap);
        return;
    }
    lx_strlcpy(out_host, g_rootfs, out_cap);
    lx_strlcat(out_host, guest_norm, out_cap);
}

static long get_base_guest_dir(int dirfd, char* out_guest, size_t out_cap) {
    char host_buf[kPathMax];
    if (dirfd == LX_AT_FDCWD) {
        long r = lx_sys_getcwd(host_buf, sizeof(host_buf));
        if (r < 0) return r;
        host_buf[sizeof(host_buf) - 1] = '\0';
    } else {
        char proc_fd[64];
        lx_strlcpy(proc_fd, "/proc/self/fd/", sizeof(proc_fd));
        char num[24];
        lx_fmt_uint(num, sizeof(num), static_cast<uint64_t>(dirfd));
        lx_strlcat(proc_fd, num, sizeof(proc_fd));
        long r = lx_sys_readlinkat(LX_AT_FDCWD, proc_fd, host_buf, sizeof(host_buf) - 1);
        if (r < 0) return r;
        host_buf[r] = '\0';
    }
    vfs_host_to_guest(host_buf, out_guest, out_cap);
    return 0;
}

long vfs_resolve_path(int dirfd, const char* guest_path,
                      char* out_host, size_t out_host_cap,
                      bool follow_last,
                      char* out_guest, size_t out_guest_cap) {
    if (!guest_path) return -LX_EFAULT;
    if (guest_path[0] == '\0') return -LX_ENOENT;

    // Build initial pending path (remaining components to walk).
    char pending[kPathMax];
    char resolved[kPathMax];
    size_t res_len = 1;
    resolved[0] = '/';
    resolved[1] = '\0';

    if (guest_path[0] == '/') {
        if (lx_strlcpy(pending, guest_path, sizeof(pending)) >= sizeof(pending)) {
            return -LX_ENAMETOOLONG;
        }
    } else {
        long br = get_base_guest_dir(dirfd, resolved, sizeof(resolved));
        if (br < 0) return br;
        // Normalize base dir just in case
        char base_norm[kPathMax];
        vfs_normalize_guest(resolved, base_norm, sizeof(base_norm));
        lx_strlcpy(resolved, base_norm, sizeof(resolved));
        res_len = lx_strlen(resolved);
        if (lx_strlcpy(pending, guest_path, sizeof(pending)) >= sizeof(pending)) {
            return -LX_ENAMETOOLONG;
        }
    }

    int symlink_depth = 0;
    const int kMaxSymlinks = 40;

    char* p = pending;
    while (*p) {
        while (*p == '/') ++p;
        if (*p == '\0') break;

        // If we already entered a passthrough mount (/proc, /sys, /dev except /dev/shm),
        // let the host kernel handle the remaining path directly.
        if (vfs_is_passthrough_guest(resolved)) {
            size_t need = (res_len > 1 ? 1 : 0) + lx_strlen(p);
            if (res_len + need >= sizeof(resolved)) return -LX_ENAMETOOLONG;
            if (res_len > 1) resolved[res_len++] = '/';
            lx_strlcpy(resolved + res_len, p, sizeof(resolved) - res_len);
            // Strip trailing slashes only if not root
            char norm[kPathMax];
            vfs_normalize_guest(resolved, norm, sizeof(norm));
            lx_strlcpy(resolved, norm, sizeof(resolved));
            break;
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
        if (res_len + need_slash + comp_len >= sizeof(resolved)) {
            return -LX_ENAMETOOLONG;
        }
        if (need_slash) resolved[res_len++] = '/';
        lx_memcpy(resolved + res_len, start, comp_len);
        res_len += comp_len;
        resolved[res_len] = '\0';

        // Should we check if this component is a symlink?
        bool should_follow = !is_last || follow_last || had_trailing_slash;
        if (should_follow && !vfs_is_passthrough_guest(resolved)) {
            char cur_host[kPathMax];
            vfs_guest_to_host(resolved, cur_host, sizeof(cur_host));

            char linkbuf[kPathMax];
            long lr = lx_sys_readlinkat(LX_AT_FDCWD, cur_host, linkbuf, sizeof(linkbuf) - 1);
            if (lr >= 0) {
                if (++symlink_depth > kMaxSymlinks) return -LX_ELOOP;
                linkbuf[lr] = '\0';

                char next_pending[kPathMax];
                if (lx_strlcpy(next_pending, linkbuf, sizeof(next_pending)) >= sizeof(next_pending)) {
                    return -LX_ENAMETOOLONG;
                }
                if (!is_last) {
                    lx_strlcat(next_pending, "/", sizeof(next_pending));
                    lx_strlcat(next_pending, after, sizeof(next_pending));
                } else if (had_trailing_slash) {
                    lx_strlcat(next_pending, "/", sizeof(next_pending));
                }

                if (lx_strlcpy(pending, next_pending, sizeof(pending)) >= sizeof(pending)) {
                    return -LX_ENAMETOOLONG;
                }
                p = pending;

                if (linkbuf[0] == '/') {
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
