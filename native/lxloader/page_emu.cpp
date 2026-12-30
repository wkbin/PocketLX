#include "page_emu.h"
#include "syscalls.h"
#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

namespace {

struct GuestVma {
    uint64_t start; // 4KB-aligned
    uint64_t end;   // 4KB-aligned, start < end
    uint8_t  prot;  // LX_PROT_READ | LX_PROT_WRITE | LX_PROT_EXEC
};

constexpr size_t kInitialVmaCap = 4096;
constexpr uint64_t kGuestPageMask = 4095ULL;
constexpr uint64_t kGuestPageSize = 4096ULL;

static GuestVma* g_vmas = nullptr;
static size_t g_vma_count = 0;
static size_t g_vma_cap = 0;
static volatile uint32_t g_page_lock = 0;

static inline uint64_t align_down_u64(uint64_t v, uint64_t a) {
    return v & ~(a - 1);
}

static inline uint64_t align_up_u64(uint64_t v, uint64_t a) {
    return (v + a - 1) & ~(a - 1);
}

static bool ensure_vma_capacity(size_t need_extra) {
    if (g_vmas && g_vma_count + need_extra <= g_vma_cap) {
        return true;
    }
    size_t new_cap = g_vma_cap ? (g_vma_cap * 2) : kInitialVmaCap;
    while (new_cap < g_vma_count + need_extra) {
        new_cap *= 2;
    }
    uint64_t host_pg = g_host_pagesz ? g_host_pagesz : 16384ULL;
    size_t bytes = static_cast<size_t>(align_up_u64(new_cap * sizeof(GuestVma), host_pg));
    long mem = lx_sys_mmap(nullptr, bytes, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) return false;
    auto* new_arr = reinterpret_cast<GuestVma*>(mem);
    if (g_vmas) {
        lx_memcpy(new_arr, g_vmas, g_vma_count * sizeof(GuestVma));
        size_t old_bytes = static_cast<size_t>(align_up_u64(g_vma_cap * sizeof(GuestVma), host_pg));
        lx_sys_munmap(g_vmas, old_bytes);
    }
    g_vmas = new_arr;
    g_vma_cap = bytes / sizeof(GuestVma);
    return true;
}

// Returns first index i such that g_vmas[i].end > addr, or g_vma_count.
static size_t vma_lower_bound(uint64_t addr) {
    size_t lo = 0;
    size_t hi = g_vma_count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (g_vmas[mid].end <= addr) {
            lo = mid + 1;
        } else {
            hi = mid;
        }
    }
    return lo;
}

static void vma_insert_at(size_t idx, GuestVma v) {
    if (idx < g_vma_count) {
        lx_memmove(&g_vmas[idx + 1], &g_vmas[idx], (g_vma_count - idx) * sizeof(GuestVma));
    }
    g_vmas[idx] = v;
    ++g_vma_count;
}

static void vma_erase_range(size_t first, size_t count) {
    if (count == 0) return;
    if (first + count < g_vma_count) {
        lx_memmove(&g_vmas[first], &g_vmas[first + count],
                   (g_vma_count - (first + count)) * sizeof(GuestVma));
    }
    g_vma_count -= count;
}

static void vma_coalesce_around(size_t hint_idx) {
    if (g_vma_count <= 1) return;
    size_t start = (hint_idx > 1) ? (hint_idx - 2) : 0;
    size_t i = start;
    while (i + 1 < g_vma_count && i <= hint_idx + 4) {
        if (g_vmas[i].end == g_vmas[i + 1].start && g_vmas[i].prot == g_vmas[i + 1].prot) {
            g_vmas[i].end = g_vmas[i + 1].end;
            vma_erase_range(i + 1, 1);
        } else {
            ++i;
        }
    }
}

static bool vma_overlaps(uint64_t start, uint64_t end) {
    size_t i = vma_lower_bound(start);
    return (i < g_vma_count && g_vmas[i].start < end);
}

static uint8_t vma_host_page_prot(uint64_t h_start, uint64_t h_end, bool* out_any) {
    size_t i = vma_lower_bound(h_start);
    bool any = false;
    uint8_t acc = 0;
    while (i < g_vma_count && g_vmas[i].start < h_end) {
        any = true;
        acc |= g_vmas[i].prot;
        ++i;
    }
    if (out_any) *out_any = any;
    return acc;
}

static void vma_set_range(uint64_t start, uint64_t end, uint8_t prot) {
    if (start >= end) return;
    if (!ensure_vma_capacity(4)) return;

    size_t i = vma_lower_bound(start);
    if (i < g_vma_count && g_vmas[i].start < start && g_vmas[i].end > end) {
        if (g_vmas[i].prot == prot) return;
        GuestVma right{end, g_vmas[i].end, g_vmas[i].prot};
        g_vmas[i].end = start;
        vma_insert_at(i + 1, GuestVma{start, end, prot});
        vma_insert_at(i + 2, right);
        return;
    }

    if (i < g_vma_count && g_vmas[i].start < start && g_vmas[i].end > start) {
        g_vmas[i].end = start;
        ++i;
    }

    size_t del_first = i;
    size_t del_count = 0;
    while (i + del_count < g_vma_count && g_vmas[i + del_count].end <= end) {
        ++del_count;
    }
    if (del_count > 0) {
        vma_erase_range(del_first, del_count);
    }

    if (del_first < g_vma_count && g_vmas[del_first].start < end) {
        g_vmas[del_first].start = end;
    }

    vma_insert_at(del_first, GuestVma{start, end, prot});
    vma_coalesce_around(del_first);
}

static void vma_remove_range(uint64_t start, uint64_t end) {
    if (start >= end) return;
    if (!ensure_vma_capacity(2)) return;

    size_t i = vma_lower_bound(start);
    if (i < g_vma_count && g_vmas[i].start < start && g_vmas[i].end > end) {
        GuestVma right{end, g_vmas[i].end, g_vmas[i].prot};
        g_vmas[i].end = start;
        vma_insert_at(i + 1, right);
        return;
    }

    if (i < g_vma_count && g_vmas[i].start < start && g_vmas[i].end > start) {
        g_vmas[i].end = start;
        ++i;
    }

    size_t del_first = i;
    size_t del_count = 0;
    while (i + del_count < g_vma_count && g_vmas[i + del_count].end <= end) {
        ++del_count;
    }
    if (del_count > 0) {
        vma_erase_range(del_first, del_count);
    }

    if (del_first < g_vma_count && g_vmas[del_first].start < end) {
        g_vmas[del_first].start = end;
    }
}

static void vma_update_prot(uint64_t start, uint64_t end, uint8_t prot) {
    if (start >= end) return;
    if (!ensure_vma_capacity(4)) return;

    size_t first_touched = vma_lower_bound(start);
    size_t i = first_touched;
    while (i < g_vma_count && g_vmas[i].start < end) {
        GuestVma& cur = g_vmas[i];
        if (cur.prot == prot) {
            ++i;
            continue;
        }
        if (cur.start < start && cur.end > end) {
            GuestVma right{end, cur.end, cur.prot};
            cur.end = start;
            if (!ensure_vma_capacity(2)) return;
            vma_insert_at(i + 1, GuestVma{start, end, prot});
            vma_insert_at(i + 2, right);
            i += 3;
        } else if (cur.start < start && cur.end > start) {
            uint64_t overlap_end = cur.end;
            cur.end = start;
            if (!ensure_vma_capacity(1)) return;
            vma_insert_at(i + 1, GuestVma{start, overlap_end, prot});
            i += 2;
        } else if (cur.start >= start && cur.end <= end) {
            cur.prot = prot;
            ++i;
        } else {
            // cur.start >= start && cur.start < end && cur.end > end
            uint64_t orig_start = cur.start;
            cur.start = end;
            if (!ensure_vma_capacity(1)) return;
            vma_insert_at(i, GuestVma{orig_start, end, prot});
            i += 2;
        }
    }

    // Coalesce across modified span
    size_t k = (first_touched > 0) ? (first_touched - 1) : 0;
    while (k + 1 < g_vma_count && g_vmas[k].start < end) {
        if (g_vmas[k].end == g_vmas[k + 1].start && g_vmas[k].prot == g_vmas[k + 1].prot) {
            g_vmas[k].end = g_vmas[k + 1].end;
            vma_erase_range(k + 1, 1);
        } else {
            ++k;
        }
    }
}

static long pread_into_guest(int fd, void* dst, size_t count, long off) {
    auto* p = static_cast<uint8_t*>(dst);
    size_t got = 0;
    while (got < count) {
        long r = lx_raw_syscall6(NR_pread64, fd, reinterpret_cast<long>(p + got),
                                 static_cast<long>(count - got), off + static_cast<long>(got));
        if (r == -4L /* EINTR */) continue;
        if (r < 0) return r;
        if (r == 0) {
            // Zero-fill remainder past EOF
            lx_memset(p + got, 0, count - got);
            return 0;
        }
        got += static_cast<size_t>(r);
    }
    return 0;
}

static long apply_host_prot(uint64_t h_start, uint64_t h_len, int prot) {
    long mr = lx_raw_syscall6(NR_mprotect, static_cast<long>(h_start), static_cast<long>(h_len), prot);
    if (mr == 0 && (prot & LX_PROT_EXEC)) {
        lx_clear_icache(reinterpret_cast<void*>(h_start),
                        reinterpret_cast<void*>(h_start + h_len));
    }
    return mr;
}

} // namespace

long page_emu_init() {
    lx_spin_lock(&g_page_lock);
    bool ok = ensure_vma_capacity(kInitialVmaCap);
    lx_spin_unlock(&g_page_lock);
    return ok ? 0 : -LX_ENOMEM;
}

void page_emu_register_range(uint64_t start, uint64_t end, uint8_t prot) {
    uint64_t s = align_down_u64(start, kGuestPageSize);
    uint64_t e = align_up_u64(end, kGuestPageSize);
    if (s >= e) return;
    lx_spin_lock(&g_page_lock);
    vma_set_range(s, e, prot & 0x7);
    lx_spin_unlock(&g_page_lock);
}

void page_emu_register_image(const LoadedImage& img) {
    lx_spin_lock(&g_page_lock);
    vma_set_range(align_down_u64(img.map_start, kGuestPageSize),
                  align_up_u64(img.map_end, kGuestPageSize),
                  LX_PROT_NONE);
    for (size_t i = 0; i < img.nsegs; ++i) {
        vma_set_range(img.segs[i].start_4k, img.segs[i].end_4k, img.segs[i].prot & 0x7);
    }
    lx_spin_unlock(&g_page_lock);
}

long page_emu_mmap(uint64_t addr, size_t len, int prot, int flags, int fd, long off) {
    if (len == 0) return -LX_EINVAL;
    if ((static_cast<uint64_t>(off) & kGuestPageMask) != 0) return -LX_EINVAL;

    uint64_t len_4k_u64 = align_up_u64(static_cast<uint64_t>(len), kGuestPageSize);
    if (len_4k_u64 < len) return -LX_ENOMEM;
    size_t len_4k = static_cast<size_t>(len_4k_u64);

    bool is_fixed = (flags & LX_MAP_FIXED) != 0;
    bool is_noreplace = (flags & LX_MAP_FIXED_NOREPLACE) != 0;
    bool is_anon = (flags & LX_MAP_ANONYMOUS) != 0;
    bool is_shared = (flags & LX_MAP_SHARED) != 0;
    uint64_t H = g_host_pagesz;
    uint8_t guest_prot = static_cast<uint8_t>(prot & 0x7);

    if (is_fixed || is_noreplace) {
        if ((addr & kGuestPageMask) != 0) return -LX_EINVAL;
        uint64_t req_start = addr;
        uint64_t req_end = req_start + len_4k_u64;
        if (req_end < req_start) return -LX_ENOMEM;
        if (req_start < kTrampolineBase + H && req_end > kTrampolineBase) {
            return is_noreplace ? -LX_EEXIST : -LX_ENOMEM;
        }

        lx_spin_lock(&g_page_lock);

        if (is_noreplace && vma_overlaps(req_start, req_end)) {
            lx_spin_unlock(&g_page_lock);
            return -LX_EEXIST;
        }

        // Fast path: 16KB-aligned range & (anonymous or MAP_SHARED with 16KB-aligned file offset).
        // Note: MAP_PRIVATE file-backed segments stay anonymous+pread64 so tail/BSS beyond EOF
        // never triggers SIGBUS and subsequent 4KB subpage mprotect never hits SELinux execmod.
        if ((req_start & (H - 1)) == 0 && (req_end & (H - 1)) == 0 &&
            (is_anon || (is_shared && (static_cast<uint64_t>(off) & (H - 1)) == 0))) {
            long r = lx_raw_syscall6(NR_mmap, static_cast<long>(req_start), static_cast<long>(len_4k),
                                     prot, flags, fd, off);
            if (g_debug_log && r < 0) {
                lx_write_str("[page_emu] fast MAP_FIXED failed: "); lx_write_dec(r); lx_write_str("\n");
            }
            if (r >= 0) {
                vma_set_range(req_start, req_end, guest_prot);
            }
            lx_spin_unlock(&g_page_lock);
            return r;
        }

        // General 4KB-on-16KB MAP_FIXED / MAP_FIXED_NOREPLACE path.
        uint64_t host_start = align_down_u64(req_start, H);
        uint64_t host_end = align_up_u64(req_end, H);
        if (host_end < req_end) {
            lx_spin_unlock(&g_page_lock);
            return -LX_ENOMEM;
        }

        for (uint64_t h = host_start; h < host_end; h += H) {
            bool any_mapped = false;
            uint8_t cur_host_prot = vma_host_page_prot(h, h + H, &any_mapped);

            if (!any_mapped) {
                long mr = lx_raw_syscall6(NR_mmap, static_cast<long>(h), static_cast<long>(H),
                                          LX_PROT_READ | LX_PROT_WRITE,
                                          LX_MAP_PRIVATE | LX_MAP_ANONYMOUS | LX_MAP_FIXED_NOREPLACE,
                                          -1, 0);
                if (mr < 0) {
                    if (g_debug_log) {
                        lx_write_str("[page_emu] MAP_FIXED alloc failed at "); lx_write_hex(h);
                        lx_write_str(" err="); lx_write_dec(mr); lx_write_str("\n");
                    }
                    lx_spin_unlock(&g_page_lock);
                    return (mr == -LX_EEXIST && !is_noreplace) ? -LX_ENOMEM : mr;
                }
            } else {
                // Never combine PROT_WRITE | PROT_EXEC in tmp_prot (Android W^X / SELinux).
                int tmp_prot = LX_PROT_READ | LX_PROT_WRITE;
                if (tmp_prot != cur_host_prot) {
                    long pr = lx_raw_syscall6(NR_mprotect, static_cast<long>(h), static_cast<long>(H),
                                              tmp_prot);
                    if (pr < 0) {
                        if (g_debug_log) {
                            lx_write_str("[page_emu] tmp mprotect failed at "); lx_write_hex(h);
                            lx_write_str(" err="); lx_write_dec(pr); lx_write_str("\n");
                        }
                        lx_spin_unlock(&g_page_lock);
                        return pr;
                    }
                }
            }

            uint64_t sub_start = (h > req_start) ? h : req_start;
            uint64_t sub_end = ((h + H) < req_end) ? (h + H) : req_end;
            size_t sub_len = static_cast<size_t>(sub_end - sub_start);

            if (is_anon) {
                lx_memset(reinterpret_cast<void*>(sub_start), 0, sub_len);
            } else {
                long file_off = off + static_cast<long>(sub_start - req_start);
                long pr = pread_into_guest(fd, reinterpret_cast<void*>(sub_start), sub_len, file_off);
                if (pr < 0) {
                    if (g_debug_log) {
                        lx_write_str("[page_emu] pread failed fd="); lx_write_dec(fd);
                        lx_write_str(" err="); lx_write_dec(pr); lx_write_str("\n");
                    }
                    if (!any_mapped) {
                        lx_raw_syscall6(NR_munmap, static_cast<long>(h), static_cast<long>(H));
                    } else {
                        apply_host_prot(h, H, cur_host_prot);
                    }
                    lx_spin_unlock(&g_page_lock);
                    return pr;
                }
            }

            vma_set_range(sub_start, sub_end, guest_prot);
            uint8_t final_prot = vma_host_page_prot(h, h + H, nullptr);
            apply_host_prot(h, H, final_prot);
        }

        lx_spin_unlock(&g_page_lock);
        return static_cast<long>(req_start);
    }

    // Non-MAP_FIXED mapping
    uint64_t hint = addr ? align_down_u64(addr, H) : 0ULL;
    size_t host_len = static_cast<size_t>(align_up_u64(len_4k_u64, H));
    if (host_len < len_4k) return -LX_ENOMEM;

    // 1. PROT_NONE file/anon reservation: map anonymous PROT_NONE directly (0 bytes read).
    if (!is_anon && !is_shared && guest_prot == LX_PROT_NONE) {
        long r = lx_raw_syscall6(NR_mmap, static_cast<long>(hint), static_cast<long>(host_len),
                                 LX_PROT_NONE, LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
        if (r < 0) return r;
        uint64_t mapped = static_cast<uint64_t>(r);
        lx_spin_lock(&g_page_lock);
        vma_set_range(mapped, mapped + len_4k_u64, guest_prot);
        lx_spin_unlock(&g_page_lock);
        return static_cast<long>(mapped);
    }

    // 2. MAP_PRIVATE file-backed mappings (up to 512 MB, covering libgallium/libLLVM):
    //    populate an anonymous 16KB-aligned region via pread64 so tail/BSS subpages beyond
    //    file EOF never raise SIGBUS and subsequent 4KB MAP_FIXED / mprotect never hit
    //    Android SELinux execmod on file-backed pages.
    if (!is_anon && !is_shared && len_4k <= 512ULL * 1024 * 1024) {
        long r = lx_raw_syscall6(NR_mmap, static_cast<long>(hint), static_cast<long>(host_len),
                                 LX_PROT_READ | LX_PROT_WRITE,
                                 LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
        if (r < 0) return r;
        uint64_t mapped = static_cast<uint64_t>(r);
        long pr = pread_into_guest(fd, reinterpret_cast<void*>(mapped), len_4k, off);
        if (pr == 0) {
            long mr = apply_host_prot(mapped, host_len, guest_prot);
            if (mr < 0) {
                lx_raw_syscall6(NR_munmap, static_cast<long>(mapped), static_cast<long>(host_len));
                return mr;
            }
            lx_spin_lock(&g_page_lock);
            vma_set_range(mapped, mapped + len_4k_u64, guest_prot);
            lx_spin_unlock(&g_page_lock);
            return static_cast<long>(mapped);
        }
        lx_raw_syscall6(NR_munmap, static_cast<long>(mapped), static_cast<long>(host_len));
        if ((static_cast<uint64_t>(off) & (H - 1)) != 0) {
            return pr;
        }
        // Fallback to direct kernel mmap only if fd is non-preadable (e.g. -ESPIPE) with 16K off.
    }

    // 3. MAP_SHARED with non-16KB-aligned file offset: preserve true shared mapping by aligning
    //    file offset down to H and returning mapped + (off - off_aligned).
    if (!is_anon && is_shared && (static_cast<uint64_t>(off) & (H - 1)) != 0) {
        uint64_t off_u = static_cast<uint64_t>(off);
        uint64_t off_aligned = align_down_u64(off_u, H);
        uint64_t extra = off_u - off_aligned;
        uint64_t total_u64 = align_up_u64(extra + len_4k_u64, H);
        if (total_u64 < len_4k_u64) return -LX_ENOMEM;
        long r = lx_raw_syscall6(NR_mmap, static_cast<long>(hint), static_cast<long>(total_u64),
                                 prot, flags, fd, static_cast<long>(off_aligned));
        if (r < 0) return r;
        uint64_t ret_addr = static_cast<uint64_t>(r) + extra;
        lx_spin_lock(&g_page_lock);
        vma_set_range(ret_addr, ret_addr + len_4k_u64, guest_prot);
        lx_spin_unlock(&g_page_lock);
        return static_cast<long>(ret_addr);
    }

    if (is_anon || (static_cast<uint64_t>(off) & (H - 1)) == 0) {
        long r = lx_raw_syscall6(NR_mmap, static_cast<long>(hint), static_cast<long>(host_len),
                                 prot, flags, fd, off);
        if (r < 0) return r;
        uint64_t mapped = static_cast<uint64_t>(r);
        lx_spin_lock(&g_page_lock);
        vma_set_range(mapped, mapped + len_4k_u64, guest_prot);
        lx_spin_unlock(&g_page_lock);
        return r;
    }

    // Non-MAP_FIXED MAP_PRIVATE file-backed > 512 MB with non-16KB-aligned file offset
    long r = lx_raw_syscall6(NR_mmap, static_cast<long>(hint), static_cast<long>(host_len),
                             LX_PROT_READ | LX_PROT_WRITE,
                             LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (r < 0) return r;
    uint64_t mapped = static_cast<uint64_t>(r);
    long pr = pread_into_guest(fd, reinterpret_cast<void*>(mapped), len_4k, off);
    if (pr < 0) {
        lx_raw_syscall6(NR_munmap, static_cast<long>(mapped), static_cast<long>(host_len));
        return pr;
    }
    long mr = apply_host_prot(mapped, host_len, guest_prot);
    if (mr < 0) {
        lx_raw_syscall6(NR_munmap, static_cast<long>(mapped), static_cast<long>(host_len));
        return mr;
    }
    lx_spin_lock(&g_page_lock);
    vma_set_range(mapped, mapped + len_4k_u64, guest_prot);
    lx_spin_unlock(&g_page_lock);
    return static_cast<long>(mapped);
}

long page_emu_mprotect(uint64_t addr, size_t len, int prot) {
    if ((addr & kGuestPageMask) != 0) return -LX_EINVAL;
    if (len == 0) return 0;

    uint64_t len_4k_u64 = align_up_u64(static_cast<uint64_t>(len), kGuestPageSize);
    if (len_4k_u64 < len) return -LX_ENOMEM;
    uint64_t req_start = addr;
    uint64_t req_end = req_start + len_4k_u64;
    if (req_end < req_start) return -LX_ENOMEM;

    uint64_t H = g_host_pagesz;
    if (req_start < kTrampolineBase + H && req_end > kTrampolineBase) {
        return -LX_EINVAL;
    }
    uint8_t guest_prot = static_cast<uint8_t>(prot & 0x7);

    lx_spin_lock(&g_page_lock);
    uint64_t host_start = align_down_u64(req_start, H);
    uint64_t host_end = align_up_u64(req_end, H);
    if (host_end < req_end) {
        lx_spin_unlock(&g_page_lock);
        return -LX_ENOMEM;
    }

    // If completely outside tracked VMAs (e.g., kernel brk() heap), delegate to host kernel.
    if (!vma_overlaps(host_start, host_end)) {
        lx_spin_unlock(&g_page_lock);
        return apply_host_prot(host_start, host_end - host_start, guest_prot);
    }

    vma_update_prot(req_start, req_end, guest_prot);

    long last_err = 0;
    for (uint64_t h = host_start; h < host_end; h += H) {
        bool any = false;
        uint8_t final_prot = vma_host_page_prot(h, h + H, &any);
        if (!any) {
            // Subrange not tracked (e.g., kernel brk); apply requested prot directly.
            final_prot = guest_prot;
        }
        long mr = apply_host_prot(h, H, final_prot);
        if (mr < 0) last_err = mr;
    }

    lx_spin_unlock(&g_page_lock);
    return last_err;
}

long page_emu_munmap(uint64_t addr, size_t len) {
    if ((addr & kGuestPageMask) != 0 || len == 0) return -LX_EINVAL;

    uint64_t len_4k_u64 = align_up_u64(static_cast<uint64_t>(len), kGuestPageSize);
    if (len_4k_u64 < len) return -LX_EINVAL;
    uint64_t req_start = addr;
    uint64_t req_end = req_start + len_4k_u64;
    if (req_end < req_start) return -LX_EINVAL;

    uint64_t H = g_host_pagesz;
    if (req_start < kTrampolineBase + H && req_end > kTrampolineBase) {
        return -LX_EINVAL;
    }

    lx_spin_lock(&g_page_lock);
    uint64_t host_start = align_down_u64(req_start, H);
    uint64_t host_end = align_up_u64(req_end, H);
    if (host_end < req_end) {
        lx_spin_unlock(&g_page_lock);
        return -LX_EINVAL;
    }

    if (!vma_overlaps(host_start, host_end)) {
        lx_spin_unlock(&g_page_lock);
        if ((req_start & (H - 1)) == 0 && (req_end & (H - 1)) == 0) {
            return lx_raw_syscall6(NR_munmap, static_cast<long>(req_start),
                                   static_cast<long>(req_end - req_start));
        }
        return 0;
    }

    vma_remove_range(req_start, req_end);

    long last_err = 0;
    uint64_t unmap_run_start = 0;
    uint64_t unmap_run_end = 0;
    auto flush_unmap = [&]() {
        if (unmap_run_end > unmap_run_start) {
            long ur = lx_raw_syscall6(NR_munmap, static_cast<long>(unmap_run_start),
                                      static_cast<long>(unmap_run_end - unmap_run_start));
            if (ur < 0) last_err = ur;
            unmap_run_start = 0;
            unmap_run_end = 0;
        }
    };

    for (uint64_t h = host_start; h < host_end; h += H) {
        bool any = false;
        uint8_t rem_prot = vma_host_page_prot(h, h + H, &any);
        if (!any) {
            if (unmap_run_end == h) {
                unmap_run_end = h + H;
            } else {
                flush_unmap();
                unmap_run_start = h;
                unmap_run_end = h + H;
            }
        } else {
            flush_unmap();
            apply_host_prot(h, H, rem_prot);
        }
    }
    flush_unmap();

    lx_spin_unlock(&g_page_lock);
    return last_err;
}

} // namespace lx
