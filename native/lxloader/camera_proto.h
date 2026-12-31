#pragma once

#include <stdint.h>

namespace plxcam {

constexpr uint64_t kPlxCamMagic      = 0x6D6163786C70ULL; // "plxcam"
constexpr uint32_t kPlxCamBufs       = 8U;
constexpr uint32_t kPlxCamDataOffset = 16384U; // 16KB aligned for both 4KB & 16KB Android pages
constexpr const char* kPlxCamSocketRel = "/run/pocketlx/camera";

constexpr uint32_t kCamStateMine   = 0U;
constexpr uint32_t kCamStateQueued = 1U;
constexpr uint32_t kCamStateDone   = 2U;

constexpr uint32_t kFourccYuv420 = 0x32315559U; // 'YU12' (I420)
constexpr uint32_t kFourccNv12   = 0x3231564EU; // 'NV12'
constexpr uint32_t kFourccYuyv   = 0x56595559U; // 'YUYV'

struct PlxCameraSlot {
    volatile uint32_t state;
    volatile uint32_t order;
    volatile uint32_t sequence;
    uint32_t pad;
    volatile uint64_t timestamp_us;
};

struct PlxCameraShared {
    uint64_t magic;
    uint32_t cam;      // 0 = front (/dev/video0), 1 = back (/dev/video1)
    uint32_t w;
    uint32_t h;
    uint32_t fourcc;
    uint32_t line;
    uint32_t size;
    uint32_t step;
    uint32_t count;
    volatile uint32_t gen;
    volatile uint32_t streaming;
    volatile uint32_t served;
    volatile uint32_t bell;
    volatile uint32_t pictures;
    volatile uint32_t order;
    uint64_t pad0;
    volatile uint64_t beat_ms;
    PlxCameraSlot b[kPlxCamBufs];
};

static_assert(sizeof(PlxCameraShared) < kPlxCamDataOffset, "PlxCameraShared exceeds offset");

} // namespace plxcam
