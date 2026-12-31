#include "seccomp_filter.h"
#include "syscalls.h"
#include "vfs.h"
#include "nostdlib_util.h"

namespace lx {

// Classic BPF opcodes (linux/filter.h)
constexpr uint16_t LX_BPF_LD   = 0x00;
constexpr uint16_t LX_BPF_W    = 0x00;
constexpr uint16_t LX_BPF_ABS  = 0x20;
constexpr uint16_t LX_BPF_ALU  = 0x04;
constexpr uint16_t LX_BPF_AND  = 0x50;
constexpr uint16_t LX_BPF_JMP  = 0x05;
constexpr uint16_t LX_BPF_JEQ  = 0x10;
constexpr uint16_t LX_BPF_JGE  = 0x30;
constexpr uint16_t LX_BPF_K    = 0x00;
constexpr uint16_t LX_BPF_RET  = 0x06;

static inline lx_sock_filter bpf_stmt(uint16_t code, uint32_t k) {
    return lx_sock_filter{code, 0, 0, k};
}

static inline lx_sock_filter bpf_jump(uint16_t code, uint32_t k, uint8_t jt, uint8_t jf) {
    return lx_sock_filter{code, jt, jf, k};
}

// Offsets inside struct seccomp_data on little-endian 64-bit Linux:
//   0: int nr
//   4: uint32_t arch
//   8: uint64_t instruction_pointer (lo at 8, hi at 12)
//  16: uint64_t args[0] (lo at 16, hi at 20)
//  24: uint64_t args[1] (lo at 24, hi at 28)
constexpr uint32_t kOffNr   = 0;
constexpr uint32_t kOffArch = 4;
constexpr uint32_t kOffIpLo = 8;
constexpr uint32_t kOffIpHi = 12;
constexpr uint32_t kOffArg0Lo = 16;
constexpr uint32_t kOffArg0Hi = 20;
constexpr uint32_t kOffArg1Lo = 24;
constexpr uint32_t kOffArg1Hi = 28;
constexpr uint32_t kOffArg2Lo = 32;

long install_seccomp_filter() {
    static const uint32_t kTrappedSyscalls[] = {
        NR_getxattr,
        NR_lgetxattr,
        NR_listxattr,
        NR_llistxattr,
        NR_getcwd,
        NR_inotify_add_watch,
        NR_mkdirat,
        NR_unlinkat,
        NR_symlinkat,
        NR_linkat,
        NR_renameat,
        NR_renameat2,
        NR_statfs,
        NR_truncate,
        NR_faccessat,
        NR_faccessat2,
        NR_chdir,
        NR_chroot,
        NR_fchmodat,
        NR_fchmodat2,
        NR_fchownat,
        NR_fchown,
        NR_openat,
        NR_openat2,
        NR_readlinkat,
        NR_newfstatat,
        NR_fstat,
        NR_statx,
        NR_utimensat,
        NR_execve,
        NR_execveat,
        NR_shmget,
        NR_shmctl,
        NR_shmat,
        NR_shmdt,
        NR_bind,
        NR_accept,
        NR_connect,
        NR_getsockname,
        NR_getpeername,
        NR_getsockopt,
        NR_sendmsg,
        NR_recvmsg,
        NR_getuid,
        NR_geteuid,
        NR_getgid,
        NR_getegid,
        NR_getresuid,
        NR_getresgid,
        NR_setuid,
        NR_setreuid,
        NR_setresuid,
        NR_setfsuid,
        NR_setgid,
        NR_setregid,
        NR_setresgid,
        NR_setfsgid,
        NR_getgroups,
        NR_setgroups,
        NR_uname,
        NR_capget,
        NR_capset,
        NR_fanotify_mark,
        NR_clone3,
        NR_close_range,
#if defined(__x86_64__)
        NR_open,
        NR_stat,
        NR_lstat,
        NR_access,
        NR_readlink,
        NR_unlink,
        NR_mkdir,
        NR_rmdir,
        NR_creat,
        NR_rename,
        NR_chmod,
        NR_chown,
        NR_lchown,
        NR_symlink,
        NR_link,
        NR_utimes,
        NR_futimesat,
        NR_utime,
#endif
    };

    constexpr size_t kNumTrapped = sizeof(kTrappedSyscalls) / sizeof(kTrappedSyscalls[0]);
    static_assert(kNumTrapped < 200, "BPF traplist exceeds uint8_t jump range");

    lx_sock_filter filter[256];
    size_t n = 0;

    auto emit = [&](lx_sock_filter insn) {
        if (n < 256) filter[n++] = insn;
    };

    // We'll place RET_ALLOW and RET_TRAP at the end, and fix up placeholder jumps.
    size_t trap_jumps[kNumTrapped + 8];
    size_t num_trap_jumps = 0;
    auto record_trap_jt  = [&]() { trap_jumps[num_trap_jumps++] = n; };

    uint32_t tramp_hi = static_cast<uint32_t>(kTrampolineBase >> 32);
    uint32_t tramp_lo = static_cast<uint32_t>(kTrampolineBase & 0xFFFFFFFFULL);
    uint32_t tramp_end_lo = static_cast<uint32_t>((kTrampolineBase + kTrampolineSize) & 0xFFFFFFFFULL);

    // 1. Check arch == LX_AUDIT_ARCH_NATIVE; if not, ALLOW immediately.
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArch));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, LX_AUDIT_ARCH_NATIVE, 1, 0));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

    // 2. Whitelist instruction_pointer in [kTrampolineBase, kTrampolineBase + kTrampolineSize).
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffIpHi));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, tramp_hi, 0, 4));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffIpLo));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JGE | LX_BPF_K, tramp_lo, 0, 2));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JGE | LX_BPF_K, tramp_end_lo, 1, 0));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

    // 3. Load syscall number.
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffNr));

    // 4. Special case: rt_sigaction(SIGSYS, ...) -> TRAP; other signals -> ALLOW.
    //    If nr != rt_sigaction, jf=4 skips: ld arg0, jeq SIGSYS, ret allow, ret trap.
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_rt_sigaction, 0, 4));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg0Lo));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, LX_SIGSYS, 1, 0));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));

    // 5. Special case: rt_sigprocmask(..., non-null set, ...) -> TRAP; query-only -> ALLOW.
    //    If nr != rt_sigprocmask, jf=6 skips: ld lo, jeq 0, ld hi, jeq 0, ret trap, ret allow.
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_rt_sigprocmask, 0, 6));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg1Lo));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0, 0, 2)); // lo != 0 -> TRAP
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg1Hi));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0, 1, 0)); // hi == 0 -> ALLOW
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

    // 5b. Special case: lseek(fd, 0, SEEK_SET) -> TRAP so synthetic /proc memfds
    //     refresh live telemetry on rewind. All other lseeks pass straight through.
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_lseek, 0, 8));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg1Lo));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0, 0, 5));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg1Hi));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0, 0, 3));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg2Lo));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0, 0, 1));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

#if defined(__aarch64__)
    // 5c. On 4KB ARM64 (39-bit VA) hosts, selectively trap mmap(addr >= 512 GiB)
    //     so V8 sandboxes and MAP_SHARED regions are placed safely without overhead
    //     on normal mmaps.
    if (g_host_pagesz <= g_guest_pagesz) {
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_mmap, 0, 4));
        emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg0Hi));
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JGE | LX_BPF_K, 0x80U, 0, 1));
        emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));
        emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));
    }
#endif

    // 5d. Special case: V4L2 camera ioctl ('V' magic: (cmd & 0xFF00) == 0x5600) -> TRAP.
    //     All other ioctls pass straight through at native speed.
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_ioctl, 0, 5));
    emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg1Lo));
    emit(bpf_stmt(LX_BPF_ALU | LX_BPF_AND | LX_BPF_K, 0xFF00U));
    emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, 0x5600U, 0, 1));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

    // 6. Standard traplist checks (A register still holds nr because we only got here
    //    if nr != rt_sigaction && nr != rt_sigprocmask && nr != lseek && nr != ioctl [&& nr != mmap]).
    for (size_t i = 0; i < kNumTrapped; ++i) {
        record_trap_jt();
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, kTrappedSyscalls[i], 0, 0));
    }

    // 6b. On ps16k with 4KB-aligned guest ELFs, trap mmap / mprotect / munmap,
    //     EXCEPT allow bootstrap map_trampoline() at arg0 == kTrampolineBase so
    //     re-execve'd children can remap 0x6e00000000 before SIGSYS is reinstalled.
    if (g_host_pagesz > g_guest_pagesz) {
        record_trap_jt();
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_munmap, 0, 0));

        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_mmap, 1, 0));
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, NR_mprotect, 0, 5));
        emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg0Hi));
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, tramp_hi, 0, 2));
        emit(bpf_stmt(LX_BPF_LD | LX_BPF_W | LX_BPF_ABS, kOffArg0Lo));
        emit(bpf_jump(LX_BPF_JMP | LX_BPF_JEQ | LX_BPF_K, tramp_lo, 1, 0));
        emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));
    }

    // 7. Default return: ALLOW (hot-path zero overhead!)
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_ALLOW));

    // 8. Trap target
    size_t trap_idx = n;
    emit(bpf_stmt(LX_BPF_RET | LX_BPF_K, LX_SECCOMP_RET_TRAP));

    // Patch placeholder jumps (verify uint8_t jump distance <= 255)
    for (size_t i = 0; i < num_trap_jumps; ++i) {
        size_t idx = trap_jumps[i];
        size_t dist = trap_idx - idx - 1;
        if (dist > 255) return -LX_EINVAL;
        filter[idx].jt = static_cast<uint8_t>(dist);
    }

    // Ensure PR_SET_NO_NEW_PRIVS is enabled so unprivileged seccomp succeeds.
    long p = lx_raw_syscall6(NR_prctl, LX_PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    if (p < 0) {
        lx_dbg_num("prctl(NO_NEW_PRIVS) failed", p);
        return p;
    }

    lx_sock_fprog prog{};
    prog.len = static_cast<uint16_t>(n);
    prog.filter = filter;

    long r = lx_raw_syscall6(NR_seccomp, LX_SECCOMP_SET_MODE_FILTER, 0, (long)&prog);
    if (r < 0) {
        lx_dbg_num("seccomp(SET_MODE_FILTER) failed", r);
    } else {
        lx_dbg_num("seccomp filter installed, insns", static_cast<long>(n));
    }
    return r;
}

} // namespace lx
