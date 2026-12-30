#pragma once

#include <stdint.h>
#include <stddef.h>
#include "elf_loader.h"

namespace lx {

// Initialize the 4KB-on-16KB guest virtual memory tracker.
// Only called when g_host_pagesz > g_guest_pagesz.
long page_emu_init();

// Register a pre-existing mapped guest range (e.g., ELF segments or guest stack)
// before seccomp is installed.
void page_emu_register_range(uint64_t start, uint64_t end, uint8_t prot);
void page_emu_register_image(const LoadedImage& img);

// Emulate 4KB-aligned guest mmap / mprotect / munmap on a larger host page size (e.g. 16KB).
long page_emu_mmap(uint64_t addr, size_t len, int prot, int flags, int fd, long off);
long page_emu_mprotect(uint64_t addr, size_t len, int prot);
long page_emu_munmap(uint64_t addr, size_t len);

} // namespace lx
