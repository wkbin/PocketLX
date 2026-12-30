    .text
    .align 16
    .global _start
    .type _start, @function
_start:
    // Save original kernel stack pointer (argc, argv, envp, auxv)
    movq %rsp, %r12

    // Guarantee 16-byte stack alignment before SysV ABI calls
    andq $-16, %rsp

    // Compute runtime load bias via __ehdr_start (vaddr 0 in PIE) and _DYNAMIC
    leaq __ehdr_start(%rip), %rdi
    leaq _DYNAMIC(%rip), %rsi
    call lx_self_relocate

    // Enter C++ main with original kernel stack pointer
    movq %r12, %rdi
    call lx_main

    // Should never return: exit_group(127)
    movq $231, %rax
    movq $127, %rdi
    syscall
1:
    hlt
    jmp  1b

    .size _start, . - _start

// ---------------------------------------------------------------------------
// Fixed-VA raw syscall trampoline (copied into 0x6e00000000 page).
// SysV AMD64 args: (nr=%rdi, a0=%rsi, a1=%rdx, a2=%rcx, a3=%r8, a4=%r9, a5=8(%rsp))
// Linux x86_64 syscall: rax=nr, rdi=a0, rsi=a1, rdx=a2, r10=a3, r8=a4, r9=a5
// ---------------------------------------------------------------------------
    .align 16
    .global lx_trampoline_code_start
    .global lx_trampoline_code_end
lx_trampoline_code_start:
    movq %rdi, %rax
    movq %rsi, %rdi
    movq %rdx, %rsi
    movq %rcx, %rdx
    movq %r8,  %r10
    movq %r9,  %r8
    movq 8(%rsp), %r9
    syscall
    ret
lx_trampoline_code_end:

// ---------------------------------------------------------------------------
// Jump cleanly into guest ELF entry point.
// void lx_enter_guest(uint64_t entry_pc /*%rdi*/, uint64_t new_sp /*%rsi*/)
// ---------------------------------------------------------------------------
    .align 16
    .global lx_enter_guest
    .type lx_enter_guest, @function
lx_enter_guest:
    movq %rdi, %r11
    movq %rsi, %rsp

    // Clear general-purpose registers matching Linux kernel start_thread().
    // Crucially %rdx = 0 so glibc _start does not register garbage rtld_fini.
    xorl %eax, %eax
    xorl %ebx, %ebx
    xorl %ecx, %ecx
    xorl %edx, %edx
    xorl %esi, %esi
    xorl %edi, %edi
    xorl %ebp, %ebp
    xorl %r8d, %r8d
    xorl %r9d, %r9d
    xorl %r10d, %r10d
    xorl %r12d, %r12d
    xorl %r13d, %r13d
    xorl %r14d, %r14d
    xorl %r15d, %r15d

    jmpq *%r11
    .size lx_enter_guest, . - lx_enter_guest

// ---------------------------------------------------------------------------
// x86_64 has hardware-coherent instruction cache.
// void lx_clear_icache(void* start, void* end)
// ---------------------------------------------------------------------------
    .align 16
    .global lx_clear_icache
    .type lx_clear_icache, @function
lx_clear_icache:
    ret
    .size lx_clear_icache, . - lx_clear_icache

// ---------------------------------------------------------------------------
// x86_64 rt_sigreturn restorer (required by SA_RESTORER on x86_64 rt_sigaction).
// ---------------------------------------------------------------------------
    .align 16
    .global lx_rt_sigreturn
    .type lx_rt_sigreturn, @function
lx_rt_sigreturn:
    movq $15, %rax
    syscall
    .size lx_rt_sigreturn, . - lx_rt_sigreturn

// Avoid executable stack marking
    .section .note.GNU-stack,"",@progbits
