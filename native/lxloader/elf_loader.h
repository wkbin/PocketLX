#pragma once

#include <stdint.h>
#include <stddef.h>

namespace lx {

struct LoadedImage {
    uint64_t base;        // load bias (for ET_DYN) or 0 (for ET_EXEC)
    uint64_t entry;       // resolved runtime entry point
    uint64_t phdr;        // runtime address of program headers
    uint16_t phent;       // size of each program header
    uint16_t phnum;       // number of program headers
    char interp[256];     // PT_INTERP path if present
    bool has_interp;
};

// Load a native ELF64 binary (ARM64 or x86_64) into anonymous memory using
// W^X-compliant mmap(RW) -> mprotect(final_prot) + icache invalidation.
long load_elf64(const char* host_path, LoadedImage* out);

} // namespace lx
