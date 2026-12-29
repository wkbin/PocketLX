#pragma once

#include <stddef.h>
#include "syscalls.h"

namespace lx {

// Immutable configuration set once before installing seccomp / entering guest.
extern char g_rootfs[kPathMax];
extern size_t g_rootfs_len;
extern char g_loader_path[kPathMax];
extern char g_guest_exec[kPathMax];
extern char g_host_exec[kPathMax];
extern bool g_seccomp_inherited;
extern uint64_t g_host_pagesz;

// Check if guest path is one of the passthrough mounts (/proc, /sys, /dev excluding /dev/shm).
bool vfs_is_passthrough_guest(const char* guest_norm);

// Normalize an absolute guest path in-place (resolves . and .., clamps .. at /).
void vfs_normalize_guest(const char* in, char* out, size_t out_cap);

// Convert a host path to a guest path by stripping g_rootfs prefix.
// Returns true if stripped, false if path is outside g_rootfs (copies host_path as-is).
bool vfs_host_to_guest(const char* host_path, char* out_guest, size_t out_cap);

// Convert a normalized guest path to a host path (handles passthrough + /dev/shm).
void vfs_guest_to_host(const char* guest_norm, char* out_host, size_t out_cap);

// Full resolution: dirfd + guest_path -> canonical host path (+ optional guest path).
// Follows intermediate symlinks (and final symlink if follow_last == true) within g_rootfs.
// Returns 0 on success or negative errno (-ENOENT, -ELOOP, -ENAMETOOLONG, -EBADF).
long vfs_resolve_path(int dirfd, const char* guest_path,
                      char* out_host, size_t out_host_cap,
                      bool follow_last,
                      char* out_guest = nullptr, size_t out_guest_cap = 0);

// Resolve a host directory path to canonical form via open(O_PATH|O_DIRECTORY) + readlinkat.
long vfs_canonicalize_dir(const char* path, char* out, size_t out_cap);

} // namespace lx
