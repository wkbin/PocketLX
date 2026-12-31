#include "syscalls.h"
#include "nostdlib_util.h"
#include "vfs.h"
#include "seccomp_filter.h"
#include "sigsys_handler.h"
#include "elf_loader.h"
#include "page_emu.h"

namespace lx {

RawSyscall6Fn g_trampoline_syscall6 = nullptr;

// Minimal ELF64 dynamic relocation types for self-relocation in _start
struct Elf64_Dyn {
    int64_t d_tag;
    uint64_t d_val;
};

struct Elf64_Rela {
    uint64_t r_offset;
    uint64_t r_info;
    int64_t  r_addend;
};

constexpr int64_t  LX_DT_NULL    = 0;
constexpr int64_t  LX_DT_RELA    = 7;
constexpr int64_t  LX_DT_RELASZ  = 8;
constexpr int64_t  LX_DT_RELAENT = 9;
#if defined(__aarch64__)
constexpr uint32_t LX_R_RELATIVE = 1027; // R_AARCH64_RELATIVE
#elif defined(__x86_64__)
constexpr uint32_t LX_R_RELATIVE = 8;    // R_X86_64_RELATIVE
#else
#error "Unsupported architecture"
#endif

// Linux auxiliary vector IDs
constexpr uint64_t LX_AT_NULL         = 0;
constexpr uint64_t LX_AT_PHDR         = 3;
constexpr uint64_t LX_AT_PHENT        = 4;
constexpr uint64_t LX_AT_PHNUM        = 5;
constexpr uint64_t LX_AT_PAGESZ       = 6;
constexpr uint64_t LX_AT_BASE         = 7;
constexpr uint64_t LX_AT_FLAGS        = 8;
constexpr uint64_t LX_AT_ENTRY        = 9;
constexpr uint64_t LX_AT_UID          = 11;
constexpr uint64_t LX_AT_EUID         = 12;
constexpr uint64_t LX_AT_GID          = 13;
constexpr uint64_t LX_AT_EGID         = 14;
constexpr uint64_t LX_AT_PLATFORM     = 15;
constexpr uint64_t LX_AT_HWCAP        = 16;
constexpr uint64_t LX_AT_CLKTCK       = 17;
constexpr uint64_t LX_AT_SECURE       = 23;
constexpr uint64_t LX_AT_RANDOM       = 25;
constexpr uint64_t LX_AT_HWCAP2       = 26;
constexpr uint64_t LX_AT_EXECFN       = 31;
constexpr uint64_t LX_AT_SYSINFO_EHDR = 33;

struct HostAuxInfo {
    uint64_t pagesz = 4096;
    uint64_t hwcap = 0;
    uint64_t hwcap2 = 0;
    uint64_t clktck = 100;
    uint64_t sysinfo_ehdr = 0;
    bool has_hwcap = false;
    bool has_hwcap2 = false;
    bool has_clktck = false;
    bool has_sysinfo_ehdr = false;
};

static const char* find_env(char** envp, const char* key) {
    size_t klen = lx_strlen(key);
    for (size_t i = 0; envp[i] != nullptr; ++i) {
        if (lx_strncmp(envp[i], key, klen) == 0 && envp[i][klen] == '=') {
            return envp[i] + klen + 1;
        }
    }
    return nullptr;
}

static long map_trampoline() {
    size_t code_sz = static_cast<size_t>(
        reinterpret_cast<uintptr_t>(&lx_trampoline_code_end) -
        reinterpret_cast<uintptr_t>(&lx_trampoline_code_start));
    if (code_sz == 0 || code_sz > kTrampolineSize) return -LX_EINVAL;

    // Align mmap/mprotect length to g_host_pagesz (e.g. 16384 on ps16k), while keeping
    // kTrampolineSize (0x1000) as the BPF instruction_pointer whitelist range since code is at offset 0.
    size_t map_sz = g_host_pagesz ? static_cast<size_t>(g_host_pagesz)
                                  : static_cast<size_t>(kTrampolineSize);
    if (map_sz < kTrampolineSize) map_sz = static_cast<size_t>(kTrampolineSize);

    // Attempt MAP_FIXED_NOREPLACE first. On re-exec, the address is completely fresh.
    long addr = lx_bootstrap_syscall6(
        NR_mmap, static_cast<long>(kTrampolineBase), static_cast<long>(map_sz),
        LX_PROT_READ | LX_PROT_WRITE,
        LX_MAP_PRIVATE | LX_MAP_ANONYMOUS | LX_MAP_FIXED_NOREPLACE, -1, 0);
    if (addr < 0) return addr;
    if (static_cast<uint64_t>(addr) != kTrampolineBase) return -LX_ENOMEM;

    lx_memcpy(reinterpret_cast<void*>(kTrampolineBase),
              reinterpret_cast<const void*>(&lx_trampoline_code_start), code_sz);

    lx_clear_icache(reinterpret_cast<void*>(kTrampolineBase),
                    reinterpret_cast<void*>(kTrampolineBase + code_sz));

    long mr = lx_bootstrap_syscall6(
        NR_mprotect, static_cast<long>(kTrampolineBase), static_cast<long>(map_sz),
        LX_PROT_READ | LX_PROT_EXEC, 0, 0, 0);
    if (mr < 0) return mr;

    g_trampoline_syscall6 = reinterpret_cast<RawSyscall6Fn>(kTrampolineBase);
    return 0;
}

static HostAuxInfo read_host_auxv(uint64_t* auxv) {
    HostAuxInfo info{};
    while (auxv[0] != LX_AT_NULL) {
        if (auxv[0] == LX_AT_PAGESZ && auxv[1] >= 4096) {
            info.pagesz = auxv[1];
        } else if (auxv[0] == LX_AT_HWCAP) {
            info.hwcap = auxv[1];
            info.has_hwcap = true;
        } else if (auxv[0] == LX_AT_HWCAP2) {
            info.hwcap2 = auxv[1];
            info.has_hwcap2 = true;
        } else if (auxv[0] == LX_AT_CLKTCK) {
            info.clktck = auxv[1];
            info.has_clktck = true;
        } else if (auxv[0] == LX_AT_SYSINFO_EHDR && auxv[1] != 0) {
            info.sysinfo_ehdr = auxv[1];
            info.has_sysinfo_ehdr = true;
        }
        auxv += 2;
    }
    return info;
}

static uint64_t build_guest_stack(int guest_argc, char** guest_argv,
                                  char** clean_envp, int clean_envc,
                                  const LoadedImage& main_img,
                                  const LoadedImage* interp_img,
                                  const char* execfn_guest,
                                  const HostAuxInfo& host_aux,
                                  uint64_t* out_stack_base,
                                  size_t* out_stack_size) {
    constexpr size_t kStackSize = 8 * 1024 * 1024;
    long mem = lx_sys_mmap(nullptr, kStackSize, LX_PROT_READ | LX_PROT_WRITE,
                           LX_MAP_PRIVATE | LX_MAP_ANONYMOUS, -1, 0);
    if (mem < 0) lx_fatal("guest stack mmap failed", mem);

    // Guard page at bottom of stack
    lx_sys_mprotect(reinterpret_cast<void*>(mem), g_host_pagesz, LX_PROT_NONE);
    if (out_stack_base) *out_stack_base = static_cast<uint64_t>(mem);
    if (out_stack_size) *out_stack_size = kStackSize;

    uint64_t sp = static_cast<uint64_t>(mem) + kStackSize;

    auto push_bytes = [&](const void* src, size_t len) -> uint64_t {
        sp -= len;
        lx_memcpy(reinterpret_cast<void*>(sp), src, len);
        return sp;
    };

    // 1. Random bytes for AT_RANDOM
    uint8_t rand16[16];
    long rr = lx_sys_getrandom(rand16, sizeof(rand16), 0);
    if (rr != 16) {
        for (size_t i = 0; i < 16; ++i) rand16[i] = static_cast<uint8_t>(i * 37 + 0x5a);
    }
    uint64_t random_addr = push_bytes(rand16, 16);

    // 2. AT_PLATFORM & AT_EXECFN strings
#if defined(__aarch64__)
    uint64_t platform_addr = push_bytes("aarch64", 8);
#elif defined(__x86_64__)
    uint64_t platform_addr = push_bytes("x86_64", 7);
#endif
    uint64_t execfn_addr = push_bytes(execfn_guest, lx_strlen(execfn_guest) + 1);

    // 3. Copy argv strings onto guest stack
    constexpr int kMaxArgs = 512;
    if (guest_argc > kMaxArgs) guest_argc = kMaxArgs;
    uint64_t argv_addrs[kMaxArgs];
    for (int i = guest_argc - 1; i >= 0; --i) {
        argv_addrs[i] = push_bytes(guest_argv[i], lx_strlen(guest_argv[i]) + 1);
    }

    // 4. Copy envp strings onto guest stack
    constexpr int kMaxEnvs = 512;
    if (clean_envc > kMaxEnvs) clean_envc = kMaxEnvs;
    uint64_t envp_addrs[kMaxEnvs];
    for (int i = clean_envc - 1; i >= 0; --i) {
        envp_addrs[i] = push_bytes(clean_envp[i], lx_strlen(clean_envp[i]) + 1);
    }

    // Align down to 16 bytes before pushing pointer arrays + auxv
    sp &= ~0xFULL;

    // 5. Auxv entries (up to 31 entries + AT_NULL)
    struct AuxPair { uint64_t k, v; };
    AuxPair aux[32];
    size_t na = 0;
    auto push_aux = [&](uint64_t k, uint64_t v) {
        if (na < 31) {
            aux[na++] = {k, v};
        }
    };

    push_aux(LX_AT_PHDR,     main_img.phdr);
    push_aux(LX_AT_PHENT,    main_img.phent);
    push_aux(LX_AT_PHNUM,    main_img.phnum);
    push_aux(LX_AT_PAGESZ,   g_guest_pagesz);
    push_aux(LX_AT_BASE,     interp_img ? interp_img->base : 0);
    push_aux(LX_AT_FLAGS,    0);
    push_aux(LX_AT_ENTRY,    main_img.entry);
    push_aux(LX_AT_UID,      0);
    push_aux(LX_AT_EUID,     0);
    push_aux(LX_AT_GID,      0);
    push_aux(LX_AT_EGID,     0);
    push_aux(LX_AT_PLATFORM, platform_addr);
    if (host_aux.has_hwcap)  push_aux(LX_AT_HWCAP, host_aux.hwcap);
    push_aux(LX_AT_CLKTCK,   host_aux.has_clktck ? host_aux.clktck : 100);
    push_aux(LX_AT_SECURE,   0);
    push_aux(LX_AT_RANDOM,   random_addr);
    if (host_aux.has_hwcap2) push_aux(LX_AT_HWCAP2, host_aux.hwcap2);
    push_aux(LX_AT_EXECFN,   execfn_addr);
    if (host_aux.has_sysinfo_ehdr) push_aux(LX_AT_SYSINFO_EHDR, host_aux.sysinfo_ehdr);
    aux[na++] = {LX_AT_NULL, 0};

    // Total qwords: 1 (argc) + (guest_argc + 1) + (clean_envc + 1) + (na * 2)
    size_t total_qwords = 1 + static_cast<size_t>(guest_argc) + 1 +
                          static_cast<size_t>(clean_envc) + 1 + (na * 2);
    // Ensure final sp is 16-byte aligned!
    if ((total_qwords & 1) != 0) {
        sp -= 8;
    }

    auto push_u64 = [&](uint64_t v) {
        sp -= 8;
        *reinterpret_cast<uint64_t*>(sp) = v;
    };

    for (size_t i = na; i > 0; --i) {
        push_u64(aux[i - 1].v);
        push_u64(aux[i - 1].k);
    }

    push_u64(0);
    for (int i = clean_envc - 1; i >= 0; --i) {
        push_u64(envp_addrs[i]);
    }

    push_u64(0);
    for (int i = guest_argc - 1; i >= 0; --i) {
        push_u64(argv_addrs[i]);
    }

    push_u64(static_cast<uint64_t>(guest_argc));
    return sp;
}

} // namespace lx

extern "C" void lx_self_relocate(uint64_t load_bias, const void* dynamic_section) {
    const auto* dyn = static_cast<const lx::Elf64_Dyn*>(dynamic_section);
    const lx::Elf64_Rela* rela = nullptr;
    uint64_t relasz = 0;
    uint64_t relaent = sizeof(lx::Elf64_Rela);

    for (; dyn->d_tag != lx::LX_DT_NULL; ++dyn) {
        if (dyn->d_tag == lx::LX_DT_RELA) {
            rela = reinterpret_cast<const lx::Elf64_Rela*>(load_bias + dyn->d_val);
        } else if (dyn->d_tag == lx::LX_DT_RELASZ) {
            relasz = dyn->d_val;
        } else if (dyn->d_tag == lx::LX_DT_RELAENT) {
            relaent = dyn->d_val;
        }
    }

    if (!rela || relaent == 0) return;

    size_t count = relasz / relaent;
    for (size_t i = 0; i < count; ++i) {
        const auto& entry = *reinterpret_cast<const lx::Elf64_Rela*>(
            reinterpret_cast<uintptr_t>(rela) + i * relaent);
        uint32_t type = static_cast<uint32_t>(entry.r_info & 0xFFFFFFFFULL);
        if (type == lx::LX_R_RELATIVE) {
            auto* slot = reinterpret_cast<uint64_t*>(load_bias + entry.r_offset);
            *slot = load_bias + static_cast<uint64_t>(entry.r_addend);
        }
    }
}

extern "C" void __attribute__((noreturn)) lx_main(uint64_t* initial_sp) {
    using namespace lx;

    int argc = static_cast<int>(initial_sp[0]);
    char** argv = reinterpret_cast<char**>(initial_sp + 1);
    char** envp = argv + argc + 1;

    char** env_end = envp;
    while (*env_end != nullptr) ++env_end;
    uint64_t* auxv = reinterpret_cast<uint64_t*>(env_end + 1);
    HostAuxInfo host_aux = read_host_auxv(auxv);
    g_host_pagesz = host_aux.pagesz;

    // Check debug flag before mapping anything
    const char* dbg = find_env(envp, "__POCKETLX_DEBUG");
    if (dbg && dbg[0] == '1') {
        g_debug_log = true;
    }

    // 1. Map fixed-VA syscall trampoline page FIRST so every subsequent syscall is allowed.
    long tr = map_trampoline();
    if (tr < 0) lx_fatal("failed to map fixed-VA trampoline at 0x6e00000000", tr);

    // 1b. Allocate 64-slot SIGSYS scratch arena (2 MB) before any VFS / SIGSYS work.
    long ar = vfs_init_scratch_arena();
    if (ar < 0) lx_fatal("failed to allocate SIGSYS scratch arena", ar);

    // 2. Parse configuration from env (re-exec path) or CLI (--rootfs <dir> <guest_elf> [args...]).
    const char* env_rootfs  = find_env(envp, "__POCKETLX_ROOTFS");
    const char* env_shared  = find_env(envp, "__POCKETLX_SHARED_HOST");
    const char* env_mounts  = find_env(envp, "__POCKETLX_MOUNTS");
    const char* env_hostname = find_env(envp, "__POCKETLX_HOSTNAME");
    const char* env_elf     = find_env(envp, "__POCKETLX_ELF");
    const char* env_hostelf = find_env(envp, "__POCKETLX_HOST_ELF");
    const char* env_loader  = find_env(envp, "__POCKETLX_LOADER");
    const char* env_seccomp = find_env(envp, "__POCKETLX_SECCOMP");
    const char* env_argv0   = find_env(envp, "__POCKETLX_ARGV0");

    g_seccomp_inherited = (env_seccomp && env_seccomp[0] == '1');

    // Determine host loader path (for re-execve)
    if (env_loader && env_loader[0]) {
        lx_strlcpy(g_loader_path, env_loader, sizeof(g_loader_path));
    } else {
        long n = lx_sys_readlinkat(LX_AT_FDCWD, "/proc/self/exe",
                                   g_loader_path, sizeof(g_loader_path) - 1);
        if (n > 0) {
            g_loader_path[n] = '\0';
        } else if (argc > 0 && argv[0]) {
            lx_strlcpy(g_loader_path, argv[0], sizeof(g_loader_path));
        } else {
            lx_fatal("cannot determine liblxloader.so path");
        }
    }

    const char* raw_rootfs = env_rootfs;
    const char* guest_elf = env_elf;
    int guest_argc = 0;
    char** guest_argv = nullptr;
    char* synthetic_argv[512];

    if (raw_rootfs && guest_elf) {
        // Re-exec path from SIGSYS execve handler
        guest_argc = argc - 1;
        guest_argv = argv + 1;
        if (guest_argc <= 0) {
            synthetic_argv[0] = const_cast<char*>(env_argv0 ? env_argv0 : guest_elf);
            guest_argv = synthetic_argv;
            guest_argc = 1;
        }
    } else {
        // Initial CLI invocation: liblxloader.so --rootfs <dir> <guest_elf> [args...]
        int idx = 1;
        while (idx < argc) {
            if (lx_strcmp(argv[idx], "--rootfs") == 0 && idx + 1 < argc) {
                raw_rootfs = argv[idx + 1];
                idx += 2;
            } else if (lx_strcmp(argv[idx], "--debug") == 0) {
                g_debug_log = true;
                ++idx;
            } else {
                break;
            }
        }
        if (!raw_rootfs || idx >= argc) {
            lx_fatal("usage: liblxloader.so --rootfs <dir> <guest_elf> [args...]");
        }
        guest_elf = argv[idx];
        guest_argc = argc - idx;
        guest_argv = argv + idx;
    }

    // 3. Canonicalize rootfs path
    long cr = vfs_canonicalize_dir(raw_rootfs, g_rootfs, sizeof(g_rootfs));
    if (cr < 0) lx_fatal("failed to open rootfs directory", cr);
    g_rootfs_len = lx_strlen(g_rootfs);

    if (env_shared && env_shared[0]) {
        if (vfs_canonicalize_dir(env_shared, g_shared_host, sizeof(g_shared_host)) == 0) {
            g_shared_host_len = lx_strlen(g_shared_host);
        } else {
            g_shared_host[0] = '\0';
            g_shared_host_len = 0;
        }
    }
    if (env_mounts && env_mounts[0]) {
        vfs_load_custom_mounts(env_mounts);
    }
    if (env_hostname && env_hostname[0]) {
        lx_strlcpy(g_hostname, env_hostname, sizeof(g_hostname));
        g_hostname_len = lx_strlen(g_hostname);
    }

    // Ensure cwd is inside g_rootfs
    char cwd_buf[kPathMax];
    if (lx_sys_getcwd(cwd_buf, sizeof(cwd_buf)) < 0 ||
        lx_strncmp(cwd_buf, g_rootfs, g_rootfs_len) != 0) {
        lx_sys_chdir(g_rootfs);
    }

    // 4. Resolve guest executable to host path
    if (env_hostelf && env_hostelf[0]) {
        lx_strlcpy(g_host_exec, env_hostelf, sizeof(g_host_exec));
        lx_strlcpy(g_guest_exec, guest_elf, sizeof(g_guest_exec));
    } else {
        long rr = vfs_resolve_path(LX_AT_FDCWD, guest_elf,
                                   g_host_exec, sizeof(g_host_exec), true,
                                   g_guest_exec, sizeof(g_guest_exec));
        if (rr < 0) lx_fatal("failed to resolve guest executable", rr);
    }

    lx_dbg_kv("rootfs", g_rootfs);
    lx_dbg_kv("loader", g_loader_path);
    lx_dbg_kv("guest_elf", g_guest_exec);
    lx_dbg_kv("host_elf", g_host_exec);

    // 5. Load guest ELF64 (and PT_INTERP dynamic linker if present)
    LoadedImage main_img{};
    long lr = load_elf64(g_host_exec, &main_img);
    if (lr < 0) lx_fatal("failed to load guest ELF", lr);

    LoadedImage interp_img{};
    LoadedImage* interp_ptr = nullptr;
    if (main_img.has_interp) {
        char interp_host[kPathMax];
        long ir = vfs_resolve_path(LX_AT_FDCWD, main_img.interp,
                                   interp_host, sizeof(interp_host), true);
        if (ir < 0) lx_fatal("failed to resolve PT_INTERP", ir);
        lr = load_elf64(interp_host, &interp_img);
        if (lr < 0) lx_fatal("failed to load PT_INTERP ELF", lr);
        interp_ptr = &interp_img;
        lx_dbg_kv("interp_host", interp_host);
    }

    // 6. Determine guest page size (4KB on x86_64 or 4KB-aligned ELFs even on ps16k hosts)
    g_guest_pagesz = g_host_pagesz;
    if (g_host_pagesz > 4096) {
#if defined(__x86_64__)
        g_guest_pagesz = 4096;
#else
        if (main_img.has_4k_palign || (interp_ptr && interp_ptr->has_4k_palign)) {
            g_guest_pagesz = 4096;
        }
#endif
    }

    // 7. Strip internal __POCKETLX_* vars from guest-visible envp
    char* clean_envp[512];
    int clean_envc = 0;
    for (int i = 0; envp[i] != nullptr && clean_envc < 511; ++i) {
        if (lx_starts_with(envp[i], "__POCKETLX_")) continue;
        clean_envp[clean_envc++] = envp[i];
    }
    clean_envp[clean_envc] = nullptr;

    // 8. Build fresh aligned guest stack
    uint64_t stack_base = 0;
    size_t stack_size = 0;
    uint64_t guest_sp = build_guest_stack(guest_argc, guest_argv, clean_envp, clean_envc,
                                          main_img, interp_ptr, g_guest_exec, host_aux,
                                          &stack_base, &stack_size);
    uint64_t entry_pc = interp_ptr ? interp_ptr->entry : main_img.entry;

    // 8b. Initialize 4KB-on-16KB page tracker when guest page size < host page size
    if (g_host_pagesz > g_guest_pagesz) {
        if (page_emu_init() < 0) lx_fatal("failed to init 4K-on-16K page tracker");
        page_emu_register_image(main_img);
        if (interp_ptr) page_emu_register_image(*interp_ptr);
        page_emu_register_range(stack_base, stack_base + g_host_pagesz, LX_PROT_NONE);
        page_emu_register_range(stack_base + g_host_pagesz, stack_base + stack_size,
                                LX_PROT_READ | LX_PROT_WRITE);
    }

    // 9. Install SIGSYS handler (always per-execve because execve resets signal handlers).
    long sr = install_sigsys_handler();
    if (sr < 0) lx_fatal("failed to install SIGSYS handler", sr);

    // 10. Install seccomp-bpf traplist once per process tree.
    if (!g_seccomp_inherited) {
        long br = install_seccomp_filter();
        if (br < 0) lx_fatal("failed to install seccomp filter", br);
    }

    lx_dbg("entering guest!");
    lx_enter_guest(entry_pc, guest_sp);
}
