#include <algorithm>
#include <cctype>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <string>

#include "../display/pocketlx_gpu_proto.h"

#define CHECK(cond)                                                                     \
    do {                                                                                \
        if (!(cond)) {                                                                  \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__,     \
                         #cond);                                                        \
            std::abort();                                                               \
        }                                                                               \
    } while (0)

// Compile-time wire layout contracts shared between host and guest ICD.
static_assert(sizeof(PocketLxGpuHandshake) == 16, "PocketLxGpuHandshake must be 16 bytes");
static_assert(sizeof(GpuCmdHeader) == 16, "GpuCmdHeader must be 16 bytes");
static_assert(sizeof(PocketLxRingCtrl) == 192, "PocketLxRingCtrl must be 3 cachelines (192 bytes)");
static_assert(sizeof(PocketLxRingCtrl) <= POCKETLX_GPU_CTRL_SIZE, "PocketLxRingCtrl must fit in 4KB ctrl region");
static_assert(offsetof(PocketLxRingCtrl, req_head) == 64, "req_head must start at cacheline 1");
static_assert(offsetof(PocketLxRingCtrl, resp_seq) == 128, "resp_seq must start at cacheline 2");
static_assert(sizeof(GpuCmdStreamPacket) == 8, "GpuCmdStreamPacket must be 8 bytes");
static_assert(sizeof(GpuMemRange) == 24, "GpuMemRange must be 24 bytes");
static_assert(sizeof(GpuAllocMemoryReq) == 32, "GpuAllocMemoryReq must be 32 bytes");
static_assert(sizeof(GpuAllocMemoryResp) == 16, "GpuAllocMemoryResp must be 16 bytes");
static_assert(sizeof(GpuCreateSwapchainReq) == 40, "GpuCreateSwapchainReq must be 40 bytes");
static_assert(sizeof(GpuCreateSwapchainResp) == 24, "GpuCreateSwapchainResp must be 24 bytes");
static_assert(sizeof(GpuSwapchainImageInfo) == 16, "GpuSwapchainImageInfo must be 16 bytes");
static_assert(sizeof(GpuAcquireNextImageReq) == 40, "GpuAcquireNextImageReq must be 40 bytes");
static_assert(sizeof(GpuAcquireNextImageResp) == 8, "GpuAcquireNextImageResp must be 8 bytes");
static_assert(sizeof(GpuQueuePresentReq) == 24, "GpuQueuePresentReq must be 24 bytes");
static_assert(sizeof(GpuQueuePresentResp) == 16, "GpuQueuePresentResp must be 16 bytes");
static_assert(OP_RESET_QUERY_POOL == 99, "OP_RESET_QUERY_POOL must be 99");

namespace {

std::string read_file_normalized_lf(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    CHECK(in.is_open());
    std::string raw((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    std::string out;
    out.reserve(raw.size());
    for (char c : raw) {
        if (c != '\r') out.push_back(c);
    }
    return out;
}

void test_proto_headers_identical_and_no_vnc_or_sw() {
    const std::string host_header_path =
        std::string(POCKETLX_REPO_ROOT) + "/native/display/pocketlx_gpu_proto.h";
    const std::string guest_header_path =
        std::string(POCKETLX_REPO_ROOT) + "/rootfs/ubuntu-noble/guest-icd/pocketlx_gpu_proto.h";

    std::string host_hdr = read_file_normalized_lf(host_header_path);
    std::string guest_hdr = read_file_normalized_lf(guest_header_path);
    CHECK(!host_hdr.empty());
    CHECK(host_hdr == guest_hdr);

    std::string lower = host_hdr;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });

    const char* forbidden[] = {
        "vnc",
        "rfb",
        "llvmpipe",
        "softpipe",
        "swiftshader",
        "lavapipe"
    };
    for (const char* tok : forbidden) {
        CHECK(lower.find(tok) == std::string::npos);
    }

    std::cout << "[PASS] test_proto_headers_identical_and_no_vnc_or_sw\n";
}

void test_ring_offsets_and_constants() {
    CHECK(POCKETLX_GPU_HANDSHAKE_MAGIC == 0x504C5847u);
    CHECK(POCKETLX_GPU_RING_MAGIC == 0x504C5852u);
    CHECK(POCKETLX_GPU_PROTO_VERSION == 1u);
    CHECK(POCKETLX_GPU_RING_BYTES == 4194304u);
    CHECK(POCKETLX_GPU_MAX_PAYLOAD == 1048576u);

    CHECK(POCKETLX_GPU_CTRL_OFFSET == 0u);
    CHECK(POCKETLX_GPU_CTRL_SIZE == 4096u);
    CHECK(POCKETLX_GPU_CTRL_OFFSET + POCKETLX_GPU_CTRL_SIZE <= POCKETLX_GPU_REQ_OFFSET);
    CHECK(POCKETLX_GPU_REQ_OFFSET + POCKETLX_GPU_REQ_SIZE <= POCKETLX_GPU_RESP_OFFSET);
    CHECK(POCKETLX_GPU_RESP_OFFSET + POCKETLX_GPU_RESP_SIZE == POCKETLX_GPU_RING_BYTES);

    CHECK(POCKETLX_GPU_MAX_PAYLOAD <= POCKETLX_GPU_REQ_SIZE);
    CHECK(POCKETLX_GPU_MAX_PAYLOAD <= POCKETLX_GPU_RESP_SIZE);

    CHECK(sizeof(PocketLxGpuHandshake) == 16u);
    CHECK(sizeof(GpuCmdHeader) == 16u);
    CHECK(sizeof(PocketLxRingCtrl) == 192u);
    CHECK(OP_RESET_QUERY_POOL == 99);

    std::cout << "[PASS] test_ring_offsets_and_constants\n";
}

} // namespace

int main() {
    test_proto_headers_identical_and_no_vnc_or_sw();
    test_ring_offsets_and_constants();
    return 0;
}
