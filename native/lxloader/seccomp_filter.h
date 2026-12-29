#pragma once

namespace lx {

// Install the PocketLX seccomp-bpf traplist filter on the current process.
// Returns 0 on success or negative errno.
long install_seccomp_filter();

} // namespace lx
