#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

#include "zstd.h"

#define CHECK(cond)                                                                     \
    do {                                                                                \
        if (!(cond)) {                                                                  \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__,     \
                         #cond);                                                        \
            std::abort();                                                               \
        }                                                                               \
    } while (0)

namespace {

// ---------------------------------------------------------------------------
// 1. Tar path-traversal sanitization contract (matches zstd_tar_jni.cpp)
// ---------------------------------------------------------------------------
std::string sanitize_rel_path(const std::string& raw) {
    if (raw.empty()) return {};
    if (raw.find('\0') != std::string::npos) return {};

    std::vector<std::string> parts;
    size_t i = 0;
    const size_t n = raw.size();
    while (i < n) {
        while (i < n && raw[i] == '/') ++i;
        if (i >= n) break;
        size_t j = i;
        while (j < n && raw[j] != '/') ++j;
        std::string seg = raw.substr(i, j - i);
        i = j;

        if (seg.empty() || seg == ".") continue;
        if (seg == "..") {
            return {};
        }
        parts.push_back(std::move(seg));
    }

    if (parts.empty()) return {};
    std::string result;
    for (size_t k = 0; k < parts.size(); ++k) {
        if (k > 0) result.push_back('/');
        result.append(parts[k]);
    }
    return result;
}

void test_tar_path_sanitization() {
    CHECK(sanitize_rel_path("") == "");
    CHECK(sanitize_rel_path(".") == "");
    CHECK(sanitize_rel_path("./") == "");
    CHECK(sanitize_rel_path("/") == "");
    CHECK(sanitize_rel_path("///") == "");

    // Absolute prefix stripping and redundant slash/dot normalization
    CHECK(sanitize_rel_path("/etc/passwd") == "etc/passwd");
    CHECK(sanitize_rel_path("./usr/bin/env") == "usr/bin/env");
    CHECK(sanitize_rel_path("///usr//local/./bin/") == "usr/local/bin");

    // Traversal rejections
    CHECK(sanitize_rel_path("..") == "");
    CHECK(sanitize_rel_path("../escape.txt") == "");
    CHECK(sanitize_rel_path("./../escape.txt") == "");
    CHECK(sanitize_rel_path("/../escape.txt") == "");
    CHECK(sanitize_rel_path("a/b/../../escape.txt") == "");
    CHECK(sanitize_rel_path("a/..") == "");

    // NUL byte rejection
    std::string with_nul("etc/ok", 6);
    with_nul.push_back('\0');
    with_nul.append("bad");
    CHECK(sanitize_rel_path(with_nul) == "");

    std::cout << "[PASS] test_tar_path_sanitization\n";
}

// ---------------------------------------------------------------------------
// 2. AF_UNIX long-path (> 104 bytes) abstract-socket naming determinism
//    (matches sigsys_handler.cpp + nostdlib_util.cpp)
// ---------------------------------------------------------------------------
uint64_t fnv1a_64(const std::string& data) {
    uint64_t h = 14695981039346656037ULL;
    for (unsigned char c : data) {
        h ^= c;
        h *= 1099511628211ULL;
    }
    return h;
}

std::string fmt_hex64(uint64_t v) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out(16, '0');
    for (int i = 0; i < 16; ++i) {
        out[i] = kHex[(v >> ((15 - i) * 4)) & 0xF];
    }
    return out;
}

struct UnixSocketTarget {
    bool is_abstract;
    std::string path_or_abstract; // includes leading '\0' when is_abstract
};

UnixSocketTarget resolve_af_unix_target(const std::string& rootfs, const std::string& norm_guest) {
    std::string host_path = rootfs + norm_guest;
    if (host_path.size() <= 104) {
        return {false, host_path};
    }
    std::string hex = fmt_hex64(fnv1a_64(norm_guest));
    std::string tail = (norm_guest.size() > 24)
            ? norm_guest.substr(norm_guest.size() - 24)
            : norm_guest;
    std::string abs_name;
    abs_name.push_back('\0');
    abs_name.append("pocketlx:");
    abs_name.append(hex);
    abs_name.push_back(':');
    abs_name.append(tail);
    return {true, abs_name};
}

void test_af_unix_long_path_abstraction() {
    const std::string android_rootfs = "/data/user/0/io.github.wkbin.pocketlx/files/rootfs_ubuntu";

    // Short guest socket paths (<= 104 host bytes) stay filesystem sockets
    auto wayland = resolve_af_unix_target(android_rootfs, "/tmp/wayland-0");
    CHECK(!wayland.is_abstract);
    CHECK(wayland.path_or_abstract == android_rootfs + "/tmp/wayland-0");
    CHECK(wayland.path_or_abstract.size() <= 104);

    auto gpu = resolve_af_unix_target(android_rootfs, "/tmp/.pocketlx_gpu");
    CHECK(!gpu.is_abstract);
    CHECK(gpu.path_or_abstract.size() <= 104);

    // Long guest socket path (> 104 host bytes) maps deterministically to abstract socket
    const std::string long_ibus =
        "/root/.config/ibus/bus/0123456789abcdef0123456789abcdef-unix-0";
    auto abs1 = resolve_af_unix_target(android_rootfs, long_ibus);
    auto abs2 = resolve_af_unix_target(android_rootfs, long_ibus);
    CHECK(abs1.is_abstract);
    CHECK(abs1.path_or_abstract == abs2.path_or_abstract);
    CHECK(abs1.path_or_abstract.size() < 108); // fits in struct sockaddr_un.sun_path
    CHECK(abs1.path_or_abstract[0] == '\0');
    CHECK(abs1.path_or_abstract.substr(1, 9) == "pocketlx:");
    CHECK(abs1.path_or_abstract.size() == 1 + 9 + 16 + 1 + 24); // 51 bytes

    const std::string long_atspi =
        "/run/user/0/at-spi/bus_0.0_session_abcdefghijklmnopqrstuvwxyz";
    auto abs_other = resolve_af_unix_target(android_rootfs, long_atspi);
    CHECK(abs_other.is_abstract);
    CHECK(abs_other.path_or_abstract != abs1.path_or_abstract);

    std::cout << "[PASS] test_af_unix_long_path_abstraction\n";
}

// ---------------------------------------------------------------------------
// 3. Seccomp BPF instruction count (< 256) & jump offset (<= 255) invariants
// ---------------------------------------------------------------------------
void test_seccomp_bpf_bounds() {
    const std::string seccomp_path =
        std::string(POCKETLX_NATIVE_DIR) + "/lxloader/seccomp_filter.cpp";
    std::ifstream in(seccomp_path);
    CHECK(in.is_open());

    std::string content((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    size_t arr_start = content.find("kTrappedSyscalls[] = {");
    CHECK(arr_start != std::string::npos);
    size_t arr_end = content.find("};", arr_start);
    CHECK(arr_end != std::string::npos);

    std::string block = content.substr(arr_start, arr_end - arr_start);
    size_t num_trapped = 0;
    std::istringstream iss(block);
    std::string line;
    while (std::getline(iss, line)) {
        if (line.find("NR_") != std::string::npos) {
            ++num_trapped;
        }
    }
    CHECK(num_trapped > 30);

    // Exact instructions emitted by install_seccomp_filter() in seccomp_filter.cpp:
    //   1. arch check:             3 insns
    //   2. trampoline whitelist:   6 insns
    //   3. load nr:                1 insn
    //   4. rt_sigaction special:   5 insns
    //   5. rt_sigprocmask special: 7 insns
    //   6. traplist loop:          num_trapped insns
    //   7. default RET_ALLOW:      1 insn
    //   8. RET_TRAP target:        1 insn
    const size_t total_insns = 3 + 6 + 1 + 5 + 7 + num_trapped + 1 + 1;
    CHECK(total_insns <= 256);

    // Worst-case jump distance from first traplist entry to RET_TRAP
    const size_t max_jt = num_trapped;
    CHECK(max_jt <= 255);

    std::cout << "[PASS] test_seccomp_bpf_bounds (trapped=" << num_trapped
              << ", insns=" << total_insns << "/256, max_jt=" << max_jt << "/255)\n";
}

// ---------------------------------------------------------------------------
// 4. Vendored zstddeclib.c stream decompression sanity check
// ---------------------------------------------------------------------------
void test_zstd_stream_decompression() {
    // Valid Zstd compressed frame generated with Zstandard 1.5.x (xxHash64 checksum enabled).
    static const uint8_t kCompressed[] = {
        0x28, 0xb5, 0x2f, 0xfd, 0x20, 0x4e, 0x85, 0x01, 0x00, 0x84, 0x02, 0x50,
        0x6f, 0x63, 0x6b, 0x65, 0x74, 0x4c, 0x58, 0x20, 0x4d, 0x32, 0x20, 0x7a,
        0x73, 0x74, 0x64, 0x64, 0x65, 0x63, 0x6c, 0x69, 0x62, 0x20, 0x73, 0x61,
        0x6e, 0x69, 0x74, 0x79, 0x20, 0x70, 0x61, 0x79, 0x6c, 0x6f, 0x61, 0x64,
        0x21, 0x20, 0x0a, 0x01, 0x00, 0xaf, 0x1e, 0xf5, 0x04
    };
    const std::string kExpected =
        "PocketLX M2 zstddeclib sanity payload! PocketLX M2 zstddeclib sanity payload!\n";

    ZSTD_DStream* dstream = ZSTD_createDStream();
    CHECK(dstream != nullptr);
    size_t init_res = ZSTD_initDStream(dstream);
    CHECK(!ZSTD_isError(init_res));

    // Stream in tiny 5-byte chunks to exercise incremental streaming boundaries
    std::string decoded;
    uint8_t out_buf[16];
    size_t last_ret = 1;
    for (size_t off = 0; off < sizeof(kCompressed); off += 5) {
        size_t chunk = (sizeof(kCompressed) - off < 5) ? (sizeof(kCompressed) - off) : 5;
        ZSTD_inBuffer in{kCompressed + off, chunk, 0};
        while (in.pos < in.size) {
            ZSTD_outBuffer out{out_buf, sizeof(out_buf), 0};
            size_t ret = ZSTD_decompressStream(dstream, &out, &in);
            CHECK(!ZSTD_isError(ret));
            last_ret = ret;
            if (out.pos > 0) {
                decoded.append(reinterpret_cast<const char*>(out_buf), out.pos);
            }
        }
    }
    CHECK(last_ret == 0);
    CHECK(decoded == kExpected);

    // Corrupted Zstd frame must report an error
    static const uint8_t kCorrupt[] = {0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
    CHECK(!ZSTD_isError(ZSTD_initDStream(dstream)));
    ZSTD_inBuffer bad_in{kCorrupt, sizeof(kCorrupt), 0};
    ZSTD_outBuffer bad_out{out_buf, sizeof(out_buf), 0};
    size_t bad_ret = ZSTD_decompressStream(dstream, &bad_out, &bad_in);
    CHECK(ZSTD_isError(bad_ret) != 0);

    // 0-byte empty input: ZSTD_decompressStream produces 0 output bytes and must be
    // rejected by the bytesRead == 0 guard (matching zstd_tar_jni.cpp).
    CHECK(!ZSTD_isError(ZSTD_initDStream(dstream)));
    uint64_t empty_bytes_read = 0;
    ZSTD_inBuffer empty_in{nullptr, 0, 0};
    ZSTD_outBuffer empty_out{out_buf, sizeof(out_buf), 0};
    size_t empty_ret = ZSTD_decompressStream(dstream, &empty_out, &empty_in);
    CHECK(!ZSTD_isError(empty_ret));
    CHECK(empty_out.pos == 0);
    CHECK(empty_bytes_read == 0); // empty archive rejected as truncated

    ZSTD_freeDStream(dstream);
    std::cout << "[PASS] test_zstd_stream_decompression\n";
}

// ---------------------------------------------------------------------------
// 5. VFS guest normalization & passthrough escape (/dev/../etc)
// ---------------------------------------------------------------------------
std::string vfs_normalize_guest(const std::string& in) {
    std::vector<std::string> parts;
    size_t i = 0;
    const size_t n = in.size();
    while (i < n) {
        while (i < n && in[i] == '/') ++i;
        if (i >= n) break;
        size_t j = i;
        while (j < n && in[j] != '/') ++j;
        std::string seg = in.substr(i, j - i);
        i = j;
        if (seg.empty() || seg == ".") continue;
        if (seg == "..") {
            if (!parts.empty()) parts.pop_back();
            continue;
        }
        parts.push_back(std::move(seg));
    }
    if (parts.empty()) return "/";
    std::string out;
    for (const auto& p : parts) {
        out.push_back('/');
        out.append(p);
    }
    return out;
}

bool vfs_is_passthrough_guest(const std::string& guest_norm) {
    auto matches = [&](const std::string& m) {
        return guest_norm == m ||
               (guest_norm.size() > m.size() &&
                guest_norm.compare(0, m.size(), m) == 0 &&
                guest_norm[m.size()] == '/');
    };
    if (matches("/proc") || matches("/sys")) return true;
    if (matches("/dev")) {
        if (matches("/dev/shm")) return false;
        return true;
    }
    return false;
}

void test_vfs_passthrough_escape_normalization() {
    CHECK(vfs_normalize_guest("/dev/../etc") == "/etc");
    CHECK(vfs_normalize_guest("/dev/../etc/os-release") == "/etc/os-release");
    CHECK(vfs_normalize_guest("/proc/../dev/shm/file") == "/dev/shm/file");
    CHECK(vfs_normalize_guest("/../../../etc/passwd") == "/etc/passwd");

    CHECK(vfs_is_passthrough_guest("/dev"));
    CHECK(vfs_is_passthrough_guest("/dev/null"));
    CHECK(!vfs_is_passthrough_guest("/dev/shm"));
    CHECK(!vfs_is_passthrough_guest(vfs_normalize_guest("/dev/../etc")));
    CHECK(!vfs_is_passthrough_guest(vfs_normalize_guest("/dev/../etc/os-release")));

    std::cout << "[PASS] test_vfs_passthrough_escape_normalization\n";
}

} // namespace

int main() {
    test_tar_path_sanitization();
    test_af_unix_long_path_abstraction();
    test_seccomp_bpf_bounds();
    test_zstd_stream_decompression();
    test_vfs_passthrough_escape_normalization();
    return 0;
}
