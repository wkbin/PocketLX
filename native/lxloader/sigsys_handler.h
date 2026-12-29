#pragma once

namespace lx {

// Register the async-signal-safe SIGSYS handler (lxkernel).
long install_sigsys_handler();

} // namespace lx
