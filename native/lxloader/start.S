    .text
    .align 2
    .global _start
    .type _start, %function
_start:
    // Save original kernel stack pointer (argc, argv, envp, auxv)
    mov x19, sp

    // Compute runtime load bias: &_start_runtime - link_time_addr(_start)
    // With -pie and -Wl,-e,_start, adrp/add gives runtime address of _start
    // while ldr =_start uses a literal/GOT; instead use hidden _GLOBAL_OFFSET_TABLE_
    // or subtract the linker symbol __ehdr_start which has vaddr 0 in PIE.
    adrp x20, __ehdr_start
    add  x20, x20, :lo12:__ehdr_start

    adrp x21, _DYNAMIC
    add  x21, x21, :lo12:_DYNAMIC

    // Apply R_AARCH64_RELATIVE self-relocations before calling C++ code
    mov  x0, x20
    mov  x1, x21
    bl   lx_self_relocate

    // Enter C++ main with original stack pointer
    mov  x0, x19
    bl   lx_main

    // Should never return
    mov  x8, #94
    mov  x0, #127
    svc  #0
    b    .

    .size _start, . - _start

// ---------------------------------------------------------------------------
// Fixed-VA raw syscall trampoline (copied into 0x6e00000000 page).
// Signature: long raw_syscall6(long nr, long a0, long a1, long a2, long a3, long a4, long a5)
// ---------------------------------------------------------------------------
    .align 4
    .global lx_trampoline_code_start
    .global lx_trampoline_code_end
lx_trampoline_code_start:
    mov x8, x0
    mov x0, x1
    mov x1, x2
    mov x2, x3
    mov x3, x4
    mov x4, x5
    mov x5, x6
    svc #0
    ret
lx_trampoline_code_end:

// ---------------------------------------------------------------------------
// Jump cleanly into guest ELF entry point.
// void lx_enter_guest(uint64_t entry_pc, uint64_t new_sp)
// ---------------------------------------------------------------------------
    .align 2
    .global lx_enter_guest
    .type lx_enter_guest, %function
lx_enter_guest:
    mov x16, x0
    mov sp,  x1

    // Clear general-purpose registers matching Linux kernel start_thread()
    mov x0,  xzr
    mov x1,  xzr
    mov x2,  xzr
    mov x3,  xzr
    mov x4,  xzr
    mov x5,  xzr
    mov x6,  xzr
    mov x7,  xzr
    mov x8,  xzr
    mov x9,  xzr
    mov x10, xzr
    mov x11, xzr
    mov x12, xzr
    mov x13, xzr
    mov x14, xzr
    mov x15, xzr
    mov x17, xzr
    mov x18, xzr
    mov x19, xzr
    mov x20, xzr
    mov x21, xzr
    mov x22, xzr
    mov x23, xzr
    mov x24, xzr
    mov x25, xzr
    mov x26, xzr
    mov x27, xzr
    mov x28, xzr
    mov x29, xzr
    mov x30, xzr

    br  x16
    .size lx_enter_guest, . - lx_enter_guest

// ---------------------------------------------------------------------------
// ARM64 instruction/data cache coherency flush for newly loaded executable pages.
// void lx_clear_icache(void* start, void* end)
// ---------------------------------------------------------------------------
    .align 2
    .global lx_clear_icache
    .type lx_clear_icache, %function
lx_clear_icache:
    mrs x2, ctr_el0
    // dcache line size: 4 << ((ctr_el0 >> 16) & 0xf)
    ubfx x3, x2, #16, #4
    mov  x4, #4
    lsl  x4, x4, x3
    sub  x5, x4, #1
    bic  x6, x0, x5
1:
    cmp  x6, x1
    b.hs 2f
    dc   cvau, x6
    add  x6, x6, x4
    b    1b
2:
    dsb  ish

    // icache line size: 4 << (ctr_el0 & 0xf)
    and  x3, x2, #0xf
    mov  x4, #4
    lsl  x4, x4, x3
    sub  x5, x4, #1
    bic  x6, x0, x5
3:
    cmp  x6, x1
    b.hs 4f
    ic   ivau, x6
    add  x6, x6, x4
    b    3b
4:
    dsb  ish
    isb
    ret
    .size lx_clear_icache, . - lx_clear_icache

// Avoid executable stack marking
    .section .note.GNU-stack,"",@progbits
