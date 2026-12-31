#pragma once

#include <stddef.h>

namespace lx {

// Fast atomic check whether any synthetic /proc memfd has been opened in this process.
bool proc_emu_has_opened();

// Synthesize /proc/stat, /proc/uptime, /proc/loadavg, /proc/swaps via memfd_create
// when Android SELinux denies access (-EACCES). Returns new fd or -LX_EACCES.
long proc_emu_try_open(const char* host_path, int flags, char* out_buf, size_t out_cap);

// Fallback for openat("/proc/self/fd/<N>") on a memfd when Android SELinux returns -EACCES.
// Excludes /memfd:shared-memory-region so Chromium's own probe behaves natively.
// Returns duplicated fd or -LX_EACCES.
long proc_emu_try_reopen_memfd(const char* host_path, int flags);

// Refresh a previously opened synthetic /proc memfd when rewound with lseek(fd, 0, SEEK_SET).
void proc_emu_on_rewind(int fd, char* out_buf, size_t out_cap);

} // namespace lx
