#include "elf_loader.h"
#include "syscalls.h"
#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

constexpr uint16_t ET_EXEC    = 2;
constexpr uint16_t ET_DYN     = 3;

#if defined(__aarch64__)
constexpr uint16_t LX_EM_NATIVE = 183; // EM_AARCH64
#elif defined(__x86_64__)
constexpr uint16_t LX_EM_NATIVE = 62;  // EM_X86_64
#else
#error "Unsupported architecture"
#endif

constexpr uint32_t PT_LOAD   = 1;
constexpr uint32_t PT_INTERP = 3;
constexpr uint32_t PT_PHDR   = 6;

constexpr uint32_t PF_X = 0x1;
constexpr uint32_t PF_W = 0x2;
constexpr uint32_t PF_R = 0x4;

struct Elf64_Ehdr {
    uint8_t  e_ident[16];
    uint16_t e_type;
    uint16_t e_machine;
    uint32_t e_version;
    uint64_t e_entry;
    uint64_t e_phoff;
    uint64_t e_shoff;
    uint32_t e_flags;
    uint16_t e_ehsize;
    uint16_t e_phentsize;
    uint16_t e_phnum;
    uint16_t e_shentsize;
    uint16_t e_shnum;
    uint16_t e_shstrndx;
};

struct Elf64_Phdr {
    uint32_t p_type;
    uint32_t p_flags;
    uint64_t p_offset;
    uint64_t p_vaddr;
    uint64_t p_paddr;
    uint64_t p_filesz;
    uint64_t p_memsz;
    uint64_t p_align;
};

static inline uint64_t align_down(uint64_t v, uint64_t a) {
    return v & ~(a - 1);
}

static inline uint64_t align_up(uint64_t v, uint64_t a) {
    return (v + a - 1) & ~(a - 1);
}

static long read_exact(int fd, uint64_t offset, void* dst, size_t len) {
    long sr = lx_sys_lseek(fd, static_cast<long>(offset), LX_SEEK_SET);
    if (sr < 0) return sr;
    auto* p = static_cast<uint8_t*>(dst);
    size_t done = 0;
    while (done < len) {
        long n = lx_sys_read(fd, p + done, len - done);
        if (n < 0) return n;
        if (n == 0) return -LX_ENOEXEC;
        done += static_cast<size_t>(n);
    }
    return 0;
}

static int prot_from_pflags(uint32_t pf) {
    int p = 0;
    if (pf & PF_R) p |= LX_PROT_READ;
    if (pf & PF_W) p |= LX_PROT_WRITE;
    if (pf & PF_X) p |= LX_PROT_EXEC;
    return p;
}

long load_elf64(const char* host_path, LoadedImage* out) {
    lx_memset(out, 0, sizeof(*out));

    long fd = lx_sys_openat(LX_AT_FDCWD, host_path, LX_O_RDONLY | LX_O_CLOEXEC, 0);
    if (fd < 0) return fd;

    Elf64_Ehdr ehdr{};
    long r = read_exact(static_cast<int>(fd), 0, &ehdr, sizeof(ehdr));
    if (r < 0) {
        lx_sys_close(static_cast<int>(fd));
        return r;
    }

    if (ehdr.e_ident[0] != 0x7f || ehdr.e_ident[1] != 'E' ||
        ehdr.e_ident[2] != 'L'  || ehdr.e_ident[3] != 'F' ||
        ehdr.e_ident[4] != 2    || ehdr.e_machine != LX_EM_NATIVE ||
        (ehdr.e_type != ET_EXEC && ehdr.e_type != ET_DYN) ||
        ehdr.e_phnum == 0 || ehdr.e_phnum > 64 ||
        ehdr.e_phentsize != sizeof(Elf64_Phdr)) {
        lx_sys_close(static_cast<int>(fd));
        return -LX_ENOEXEC;
    }

    Elf64_Phdr phdrs[64];
    r = read_exact(static_cast<int>(fd), ehdr.e_phoff, phdrs,
                   static_cast<size_t>(ehdr.e_phnum) * sizeof(Elf64_Phdr));
    if (r < 0) {
        lx_sys_close(static_cast<int>(fd));
        return r;
    }

    uint64_t pagesz = g_host_pagesz ? g_host_pagesz : kPageSize;
    uint64_t min_vaddr = ~0ULL;
    uint64_t max_vaddr = 0;

    for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
        const auto& ph = phdrs[i];
        if (ph.p_type == PT_LOAD) {
            if (ph.p_align > 0 && ph.p_align <= 4096) {
                out->has_4k_palign = true;
            }
            uint64_t lo = align_down(ph.p_vaddr, pagesz);
            uint64_t hi = align_up(ph.p_vaddr + ph.p_memsz, pagesz);
            if (lo < min_vaddr) min_vaddr = lo;
            if (hi > max_vaddr) max_vaddr = hi;
        } else if (ph.p_type == PT_INTERP && ph.p_filesz > 0 && ph.p_filesz < sizeof(out->interp)) {
            r = read_exact(static_cast<int>(fd), ph.p_offset, out->interp, ph.p_filesz);
            if (r < 0) {
                lx_sys_close(static_cast<int>(fd));
                return r;
            }
            out->interp[ph.p_filesz] = '\0';
            out->has_interp = true;
        }
    }

    if (min_vaddr >= max_vaddr) {
        lx_sys_close(static_cast<int>(fd));
        return -LX_ENOEXEC;
    }

    uint64_t span = max_vaddr - min_vaddr;
    uint64_t load_bias = 0;

    if (ehdr.e_type == ET_DYN) {
        long map = lx_sys_mmap(nullptr, span, LX_PROT_NONE,
                               LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
        if (map < 0) {
            lx_sys_close(static_cast<int>(fd));
            return map;
        }
        load_bias = static_cast<uint64_t>(map) - min_vaddr;
    } else {
        long map = lx_sys_mmap(reinterpret_cast<void*>(min_vaddr), span, LX_PROT_NONE,
                               LX_MAP_PRIVATE | LX_MAP_ANONYMOUS | LX_MAP_FIXED, -1, 0);
        if (map < 0) {
            lx_sys_close(static_cast<int>(fd));
            return map;
        }
        load_bias = 0;
    }

    struct SegInfo {
        uint64_t start;
        uint64_t end;
        uint64_t vaddr;
        uint64_t offset;
        uint64_t filesz;
        uint64_t memsz;
        uint32_t pflags;
    };

    SegInfo segs[64];
    size_t nsegs = 0;

    for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
        const auto& ph = phdrs[i];
        if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
        SegInfo s{};
        s.start  = align_down(load_bias + ph.p_vaddr, pagesz);
        s.end    = align_up(load_bias + ph.p_vaddr + ph.p_memsz, pagesz);
        s.vaddr  = ph.p_vaddr;
        s.offset = ph.p_offset;
        s.filesz = ph.p_filesz;
        s.memsz  = ph.p_memsz;
        s.pflags = ph.p_flags;
        segs[nsegs++] = s;
    }

    // Sort PT_LOAD segments by p_vaddr ascending so BSS zeroing never clobbers a later segment.
    for (size_t i = 1; i < nsegs; ++i) {
        SegInfo key = segs[i];
        size_t j = i;
        while (j > 0 && segs[j - 1].vaddr > key.vaddr) {
            segs[j] = segs[j - 1];
            --j;
        }
        segs[j] = key;
    }

    // Phase 1: Load all PT_LOAD segments into PROT_READ | PROT_WRITE first.
    for (size_t i = 0; i < nsegs; ++i) {
        const auto& seg = segs[i];
        long mr = lx_sys_mprotect(reinterpret_cast<void*>(seg.start), seg.end - seg.start,
                                  LX_PROT_READ | LX_PROT_WRITE);
        if (mr < 0) {
            lx_sys_close(static_cast<int>(fd));
            return mr;
        }

        if (seg.filesz > 0) {
            r = read_exact(static_cast<int>(fd), seg.offset,
                           reinterpret_cast<void*>(load_bias + seg.vaddr), seg.filesz);
            if (r < 0) {
                lx_sys_close(static_cast<int>(fd));
                return r;
            }
        }

        // Anonymous memory is already zeroed, and explicit zeroing keeps edge-cases clean.
        if (seg.memsz > seg.filesz) {
            uint64_t bss_start = load_bias + seg.vaddr + seg.filesz;
            size_t bss_tail = static_cast<size_t>(seg.memsz - seg.filesz);
            uint64_t page_end = align_up(bss_start, pagesz);
            if (page_end > bss_start) {
                size_t to_zero = static_cast<size_t>(page_end - bss_start);
                if (to_zero > bss_tail) to_zero = bss_tail;
                lx_memset(reinterpret_cast<void*>(bss_start), 0, to_zero);
            }
        }
    }

    // Phase 2: Accumulate bitwise-OR of PF_R|PF_W|PF_X across overlapping page boundaries,
    // flush icache for executable runs, and apply final mprotect() per distinct page run.
    uint64_t bounds[128];
    size_t nbounds = 0;
    for (size_t i = 0; i < nsegs; ++i) {
        bounds[nbounds++] = segs[i].start;
        bounds[nbounds++] = segs[i].end;
    }

    for (size_t i = 1; i < nbounds; ++i) {
        uint64_t key = bounds[i];
        size_t j = i;
        while (j > 0 && bounds[j - 1] > key) {
            bounds[j] = bounds[j - 1];
            --j;
        }
        bounds[j] = key;
    }

    size_t nuniq = 0;
    for (size_t i = 0; i < nbounds; ++i) {
        if (nuniq == 0 || bounds[i] != bounds[nuniq - 1]) {
            bounds[nuniq++] = bounds[i];
        }
    }

    uint64_t run_start = 0;
    uint64_t run_end = 0;
    uint32_t run_pf = 0;
    bool run_active = false;

    auto flush_run = [&]() -> long {
        if (!run_active) return 0;
        int final_prot = prot_from_pflags(run_pf);
        if (final_prot & LX_PROT_EXEC) {
            lx_clear_icache(reinterpret_cast<void*>(run_start), reinterpret_cast<void*>(run_end));
        }
        long mr = lx_sys_mprotect(reinterpret_cast<void*>(run_start), run_end - run_start, final_prot);
        run_active = false;
        return mr;
    };

    for (size_t k = 0; k + 1 < nuniq; ++k) {
        uint64_t r_start = bounds[k];
        uint64_t r_end = bounds[k + 1];
        if (r_start >= r_end) continue;

        uint32_t acc_pf = 0;
        bool covered = false;
        for (size_t i = 0; i < nsegs; ++i) {
            if (segs[i].start <= r_start && r_end <= segs[i].end) {
                acc_pf |= segs[i].pflags;
                covered = true;
            }
        }

        if (!covered) {
            long mr = flush_run();
            if (mr < 0) {
                lx_sys_close(static_cast<int>(fd));
                return mr;
            }
            continue;
        }

        if (run_active && acc_pf == run_pf && r_start == run_end) {
            run_end = r_end;
        } else {
            long mr = flush_run();
            if (mr < 0) {
                lx_sys_close(static_cast<int>(fd));
                return mr;
            }
            run_start = r_start;
            run_end = r_end;
            run_pf = acc_pf;
            run_active = true;
        }
    }

    long mr = flush_run();
    if (mr < 0) {
        lx_sys_close(static_cast<int>(fd));
        return mr;
    }

    lx_sys_close(static_cast<int>(fd));

    // Determine runtime AT_PHDR address.
    uint64_t phdr_addr = 0;
    for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
        if (phdrs[i].p_type == PT_PHDR) {
            phdr_addr = load_bias + phdrs[i].p_vaddr;
            break;
        }
    }
    if (phdr_addr == 0) {
        for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
            const auto& ph = phdrs[i];
            if (ph.p_type == PT_LOAD &&
                ehdr.e_phoff >= ph.p_offset &&
                ehdr.e_phoff < ph.p_offset + ph.p_filesz) {
                phdr_addr = load_bias + ph.p_vaddr + (ehdr.e_phoff - ph.p_offset);
                break;
            }
        }
    }

    out->base = load_bias;
    out->entry = load_bias + ehdr.e_entry;
    out->phdr = phdr_addr;
    out->phent = ehdr.e_phentsize;
    out->phnum = ehdr.e_phnum;
    out->map_start = load_bias + min_vaddr;
    out->map_end = load_bias + max_vaddr;
    out->nsegs = nsegs;
    for (size_t i = 0; i < nsegs; ++i) {
        out->segs[i].start_4k = align_down(load_bias + segs[i].vaddr, 4096ULL);
        out->segs[i].end_4k   = align_up(load_bias + segs[i].vaddr + segs[i].memsz, 4096ULL);
        out->segs[i].prot     = static_cast<uint8_t>(prot_from_pflags(segs[i].pflags));
    }
    return 0;
}

} // namespace lx
