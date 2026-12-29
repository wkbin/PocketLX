#include "nostdlib_util.h"
#include "syscalls.h"

namespace lx {

bool g_debug_log = false;

void* lx_memcpy(void* dst, const void* src, size_t n) {
    auto* d = static_cast<uint8_t*>(dst);
    const auto* s = static_cast<const uint8_t*>(src);
    for (size_t i = 0; i < n; ++i) d[i] = s[i];
    return dst;
}

void* lx_memmove(void* dst, const void* src, size_t n) {
    auto* d = static_cast<uint8_t*>(dst);
    const auto* s = static_cast<const uint8_t*>(src);
    if (d == s || n == 0) return dst;
    if (d < s) {
        for (size_t i = 0; i < n; ++i) d[i] = s[i];
    } else {
        for (size_t i = n; i > 0; --i) d[i - 1] = s[i - 1];
    }
    return dst;
}

void* lx_memset(void* dst, int c, size_t n) {
    auto* d = static_cast<uint8_t*>(dst);
    uint8_t v = static_cast<uint8_t>(c);
    for (size_t i = 0; i < n; ++i) d[i] = v;
    return dst;
}

int lx_memcmp(const void* a, const void* b, size_t n) {
    const auto* pa = static_cast<const uint8_t*>(a);
    const auto* pb = static_cast<const uint8_t*>(b);
    for (size_t i = 0; i < n; ++i) {
        if (pa[i] != pb[i]) return int(pa[i]) - int(pb[i]);
    }
    return 0;
}

size_t lx_strlen(const char* s) {
    size_t n = 0;
    while (s[n] != '\0') ++n;
    return n;
}

size_t lx_strnlen(const char* s, size_t maxn) {
    size_t n = 0;
    while (n < maxn && s[n] != '\0') ++n;
    return n;
}

int lx_strcmp(const char* a, const char* b) {
    while (*a && (*a == *b)) { ++a; ++b; }
    return int(static_cast<uint8_t>(*a)) - int(static_cast<uint8_t>(*b));
}

int lx_strncmp(const char* a, const char* b, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        if (a[i] != b[i]) return int(static_cast<uint8_t>(a[i])) - int(static_cast<uint8_t>(b[i]));
        if (a[i] == '\0') return 0;
    }
    return 0;
}

char* lx_strcpy(char* dst, const char* src) {
    char* d = dst;
    while ((*d++ = *src++) != '\0') {}
    return dst;
}

size_t lx_strlcpy(char* dst, const char* src, size_t cap) {
    size_t len = lx_strlen(src);
    if (cap > 0) {
        size_t copy = (len >= cap) ? (cap - 1) : len;
        lx_memcpy(dst, src, copy);
        dst[copy] = '\0';
    }
    return len;
}

size_t lx_strlcat(char* dst, const char* src, size_t cap) {
    size_t dlen = lx_strnlen(dst, cap);
    size_t slen = lx_strlen(src);
    if (dlen == cap) return cap + slen;
    size_t avail = cap - dlen - 1;
    size_t copy = (slen > avail) ? avail : slen;
    lx_memcpy(dst + dlen, src, copy);
    dst[dlen + copy] = '\0';
    return dlen + slen;
}

const char* lx_strchr(const char* s, int c) {
    char ch = static_cast<char>(c);
    while (*s) {
        if (*s == ch) return s;
        ++s;
    }
    return ch == '\0' ? s : nullptr;
}

const char* lx_strrchr(const char* s, int c) {
    char ch = static_cast<char>(c);
    const char* last = nullptr;
    while (*s) {
        if (*s == ch) last = s;
        ++s;
    }
    return ch == '\0' ? s : last;
}

bool lx_starts_with(const char* s, const char* prefix) {
    while (*prefix) {
        if (*s++ != *prefix++) return false;
    }
    return true;
}

size_t lx_fmt_uint(char* out, size_t cap, uint64_t v) {
    char tmp[32];
    size_t n = 0;
    if (v == 0) {
        tmp[n++] = '0';
    } else {
        while (v > 0) {
            tmp[n++] = char('0' + (v % 10));
            v /= 10;
        }
    }
    if (cap == 0) return n;
    size_t w = (n >= cap) ? (cap - 1) : n;
    for (size_t i = 0; i < w; ++i) out[i] = tmp[n - 1 - i];
    out[w] = '\0';
    return w;
}

size_t lx_fmt_hex64(char* out, size_t cap, uint64_t v) {
    static const char kHex[] = "0123456789abcdef";
    if (cap == 0) return 16;
    size_t w = (cap - 1 < 16) ? (cap - 1) : 16;
    for (size_t i = 0; i < w; ++i) {
        out[i] = kHex[(v >> ((15 - i) * 4)) & 0xf];
    }
    out[w] = '\0';
    return w;
}

uint64_t lx_fnv1a_64(const void* data, size_t len) {
    const auto* p = static_cast<const uint8_t*>(data);
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; ++i) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

bool lx_parse_int(const char* s, long* out) {
    if (!s || !out) return false;
    bool neg = false;
    if (*s == '-') {
        neg = true;
        ++s;
    } else if (*s == '+') {
        ++s;
    }
    if (*s < '0' || *s > '9') return false;
    uint64_t val = 0;
    while (*s >= '0' && *s <= '9') {
        val = val * 10 + static_cast<uint64_t>(*s - '0');
        ++s;
    }
    *out = neg ? -static_cast<long>(val) : static_cast<long>(val);
    return true;
}

void lx_write_str(const char* s) {
    lx_sys_write(2, s, lx_strlen(s));
}

void lx_write_hex(uint64_t val) {
    static const char kHex[] = "0123456789abcdef";
    char buf[18];
    buf[0] = '0';
    buf[1] = 'x';
    for (int i = 0; i < 16; ++i) {
        buf[2 + i] = kHex[(val >> ((15 - i) * 4)) & 0xf];
    }
    lx_sys_write(2, buf, 18);
}

void lx_write_dec(long val) {
    char buf[32];
    size_t idx = 0;
    uint64_t u;
    if (val < 0) {
        buf[idx++] = '-';
        u = static_cast<uint64_t>(-val);
    } else {
        u = static_cast<uint64_t>(val);
    }
    size_t len = lx_fmt_uint(buf + idx, sizeof(buf) - idx, u);
    lx_sys_write(2, buf, idx + len);
}

void lx_fatal(const char* msg, long code) {
    lx_write_str("[lxloader FATAL] ");
    lx_write_str(msg);
    if (code != 0) {
        lx_write_str(" (code=");
        lx_write_dec(code);
        lx_write_str(")");
    }
    lx_write_str("\n");
    lx_sys_exit_group(127);
}

void lx_dbg(const char* msg) {
    if (!g_debug_log) return;
    lx_write_str("[lx] ");
    lx_write_str(msg);
    lx_write_str("\n");
}

void lx_dbg_kv(const char* key, const char* val) {
    if (!g_debug_log) return;
    lx_write_str("[lx] ");
    lx_write_str(key);
    lx_write_str("=");
    lx_write_str(val ? val : "(null)");
    lx_write_str("\n");
}

void lx_dbg_num(const char* key, long val) {
    if (!g_debug_log) return;
    lx_write_str("[lx] ");
    lx_write_str(key);
    lx_write_str("=");
    lx_write_dec(val);
    lx_write_str("\n");
}

} // namespace lx

// Compiler-emitted freestanding helpers
extern "C" {
void* memcpy(void* dst, const void* src, size_t n) { return lx::lx_memcpy(dst, src, n); }
void* memmove(void* dst, const void* src, size_t n) { return lx::lx_memmove(dst, src, n); }
void* memset(void* dst, int c, size_t n) { return lx::lx_memset(dst, c, n); }
int memcmp(const void* a, const void* b, size_t n) { return lx::lx_memcmp(a, b, n); }
}
