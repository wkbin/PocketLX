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

} // namespace lx
