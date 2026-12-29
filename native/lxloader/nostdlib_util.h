#pragma once

#include <stddef.h>
#include <stdint.h>

namespace lx {

extern bool g_debug_log;

void* lx_memcpy(void* dst, const void* src, size_t n);
void* lx_memmove(void* dst, const void* src, size_t n);
void* lx_memset(void* dst, int c, size_t n);
int lx_memcmp(const void* a, const void* b, size_t n);

size_t lx_strlen(const char* s);
size_t lx_strnlen(const char* s, size_t maxn);
int lx_strcmp(const char* a, const char* b);
int lx_strncmp(const char* a, const char* b, size_t n);
char* lx_strcpy(char* dst, const char* src);
size_t lx_strlcpy(char* dst, const char* src, size_t cap);
size_t lx_strlcat(char* dst, const char* src, size_t cap);
const char* lx_strchr(const char* s, int c);
const char* lx_strrchr(const char* s, int c);
bool lx_starts_with(const char* s, const char* prefix);

// Safe minimal formatting for fd 2 (stderr)
void lx_write_str(const char* s);
void lx_write_hex(uint64_t val);
void lx_write_dec(long val);
void lx_fatal(const char* msg, long code = 0) __attribute__((noreturn));
void lx_dbg(const char* msg);
void lx_dbg_kv(const char* key, const char* val);
void lx_dbg_num(const char* key, long val);

// Format unsigned int into decimal buffer; returns length written.
size_t lx_fmt_uint(char* out, size_t cap, uint64_t v);
// Format 64-bit value as 16 lowercase hex chars; returns length written.
size_t lx_fmt_hex64(char* out, size_t cap, uint64_t v);
// FNV-1a 64-bit hash.
uint64_t lx_fnv1a_64(const void* data, size_t len);
// Parse signed decimal integer; returns true if valid non-empty digits.
bool lx_parse_int(const char* s, long* out);

// Freestanding ARMv8-A atomic helpers (avoids -moutline-atomics __aarch64_* runtime calls)
static inline uint64_t lx_atomic_load_acq64(const volatile uint64_t* ptr) {
    uint64_t v;
    asm volatile("ldar %0, [%1]" : "=r"(v) : "r"(ptr) : "memory");
    return v;
}

static inline void lx_atomic_store_rel64(volatile uint64_t* ptr, uint64_t val) {
    asm volatile("stlr %1, [%0]" :: "r"(ptr), "r"(val) : "memory");
}

static inline uint32_t lx_atomic_load_acq32(const volatile uint32_t* ptr) {
    uint32_t v;
    asm volatile("ldar %w0, [%1]" : "=r"(v) : "r"(ptr) : "memory");
    return v;
}

static inline void lx_atomic_store_rel32(volatile uint32_t* ptr, uint32_t val) {
    asm volatile("stlr %w1, [%0]" :: "r"(ptr), "r"(val) : "memory");
}

static inline uint64_t lx_atomic_fetch_or_acqrel64(volatile uint64_t* ptr, uint64_t val) {
    uint64_t old_val, new_val;
    uint32_t status;
    asm volatile(
        "1:\n"
        "ldaxr %0, [%3]\n"
        "orr   %1, %0, %4\n"
        "stlxr %w2, %1, [%3]\n"
        "cbnz  %w2, 1b\n"
        : "=&r"(old_val), "=&r"(new_val), "=&r"(status)
        : "r"(ptr), "r"(val)
        : "memory");
    return old_val;
}

static inline uint64_t lx_atomic_fetch_and_rel64(volatile uint64_t* ptr, uint64_t val) {
    uint64_t old_val, new_val;
    uint32_t status;
    asm volatile(
        "1:\n"
        "ldxr  %0, [%3]\n"
        "and   %1, %0, %4\n"
        "stlxr %w2, %1, [%3]\n"
        "cbnz  %w2, 1b\n"
        : "=&r"(old_val), "=&r"(new_val), "=&r"(status)
        : "r"(ptr), "r"(val)
        : "memory");
    return old_val;
}

static inline bool lx_atomic_cas_acqrel32(volatile uint32_t* ptr, uint32_t* expected, uint32_t desired) {
    uint32_t exp = *expected;
    uint32_t old_val, status, ok;
    asm volatile(
        "1:\n"
        "ldaxr %w0, [%3]\n"
        "cmp   %w0, %w4\n"
        "b.ne  2f\n"
        "stlxr %w1, %w5, [%3]\n"
        "cbnz  %w1, 1b\n"
        "mov   %w2, #1\n"
        "b     3f\n"
        "2:\n"
        "clrex\n"
        "mov   %w2, #0\n"
        "3:\n"
        : "=&r"(old_val), "=&r"(status), "=&r"(ok)
        : "r"(ptr), "r"(exp), "r"(desired)
        : "cc", "memory");
    if (!ok) *expected = old_val;
    return ok != 0;
}

static inline uint32_t lx_atomic_fetch_add_relaxed32(volatile uint32_t* ptr, uint32_t val) {
    uint32_t old_val, new_val, status;
    asm volatile(
        "1:\n"
        "ldxr %w0, [%3]\n"
        "add  %w1, %w0, %w4\n"
        "stxr %w2, %w1, [%3]\n"
        "cbnz %w2, 1b\n"
        : "=&r"(old_val), "=&r"(new_val), "=&r"(status)
        : "r"(ptr), "r"(val)
        : "memory");
    return old_val;
}

static inline void lx_spin_lock(volatile uint32_t* lock) {
    uint32_t expected = 0;
    while (!lx_atomic_cas_acqrel32(lock, &expected, 1U)) {
        expected = 0;
        asm volatile("yield" ::: "memory");
    }
}

static inline void lx_spin_unlock(volatile uint32_t* lock) {
    lx_atomic_store_rel32(lock, 0U);
}

} // namespace lx
