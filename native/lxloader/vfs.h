#pragma once

#include <stddef.h>
#include "syscalls.h"

namespace lx {

// Immutable configuration set once before installing seccomp / entering guest.
constexpr size_t kMaxCustomMounts = 16;
constexpr size_t kCustomMountsEnvMax = 8192;
constexpr size_t kHostnameMax = 65;

struct CustomMount {
    char guest[256];
    size_t guest_len;
    char host[kPathMax];
    size_t host_len;
};

extern char g_rootfs[kPathMax];
extern size_t g_rootfs_len;
extern char g_shared_host[kPathMax];
extern size_t g_shared_host_len;
extern CustomMount g_custom_mounts[kMaxCustomMounts];
extern size_t g_num_custom_mounts;
extern char g_custom_mounts_env[kCustomMountsEnvMax];
extern char g_hostname[kHostnameMax];
extern size_t g_hostname_len;
extern char g_loader_path[kPathMax];
extern char g_guest_exec[kPathMax];
extern char g_host_exec[kPathMax];
extern bool g_seccomp_inherited;
extern uint64_t g_host_pagesz;
extern uint64_t g_guest_pagesz;

// Parse newline-separated "guest=host" mount specs into g_custom_mounts (sorted longest guest first).
void vfs_load_custom_mounts(const char* spec);

// Check if guest path is one of the passthrough mounts (/proc, /sys, /dev excluding /dev/shm).
bool vfs_is_passthrough_guest(const char* guest_norm);

// Check if guest path is inside /mnt/sdcard and a host shared directory is configured.
bool vfs_is_shared_guest(const char* guest_norm);

// Normalize an absolute guest path in-place (resolves . and .., clamps .. at /).
void vfs_normalize_guest(const char* in, char* out, size_t out_cap);

// Convert a host path to a guest path by stripping g_rootfs prefix.
// Returns true if stripped, false if path is outside g_rootfs (copies host_path as-is).
bool vfs_host_to_guest(const char* host_path, char* out_guest, size_t out_cap);

// Convert a normalized guest path to a host path (handles passthrough + /dev/shm).
void vfs_guest_to_host(const char* guest_norm, char* out_host, size_t out_cap);

// Full resolution: dirfd + guest_path -> canonical host path (+ optional guest path).
// Follows intermediate symlinks (and final symlink if follow_last == true) within g_rootfs.
// If scratch_20k != nullptr, uses caller-provided 20 KB buffer (5 * kPathMax) to keep stack < 1 KB.
// Returns 0 on success or negative errno (-ENOENT, -ELOOP, -ENAMETOOLONG, -EBADF).
long vfs_resolve_path(int dirfd, const char* guest_path,
                      char* out_host, size_t out_host_cap,
                      bool follow_last,
                      char* out_guest = nullptr, size_t out_guest_cap = 0,
                      void* scratch_20k = nullptr);

// Resolve a host directory path to canonical form via open(O_PATH|O_DIRECTORY) + readlinkat.
long vfs_canonicalize_dir(const char* path, char* out, size_t out_cap);

// Lock-free 64-slot SIGSYS scratch arena (each slot = 32 KB: p1, p2, p3, 20 KB VFS scratch).
constexpr size_t kScratchSlots    = 64;
constexpr size_t kScratchSlotSize = 32768;

struct ScratchLease {
    uint8_t* ptr = nullptr;
    int slot_idx = -1;

    bool valid() const { return ptr != nullptr; }
    char* p1() const { return reinterpret_cast<char*>(ptr); }
    char* p2() const { return reinterpret_cast<char*>(ptr + kPathMax); }
    char* p3() const { return reinterpret_cast<char*>(ptr + 2 * kPathMax); }
    void* vfs_scratch() const { return ptr + 3 * kPathMax; }
};

long vfs_init_scratch_arena();
ScratchLease vfs_acquire_scratch();
void vfs_release_scratch(ScratchLease& lease);

class ScopedScratch {
public:
    ScopedScratch() : lease_(vfs_acquire_scratch()) {}
    ~ScopedScratch() { release(); }
    ScopedScratch(const ScopedScratch&) = delete;
    ScopedScratch& operator=(const ScopedScratch&) = delete;

    bool valid() const { return lease_.valid(); }
    char* p1() const { return lease_.p1(); }
    char* p2() const { return lease_.p2(); }
    char* p3() const { return lease_.p3(); }
    void* vfs_scratch() const { return lease_.vfs_scratch(); }
    void release() { vfs_release_scratch(lease_); }

private:
    ScratchLease lease_;
};

} // namespace lx
