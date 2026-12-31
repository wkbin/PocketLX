#include "gpu_presenter.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl32.h>
#include <GLES2/gl2ext.h>
#include <android/log.h>

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <sstream>
#include <unordered_set>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_Display", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PocketLX_Display", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_Display", __VA_ARGS__)

namespace pocketlx {

namespace {

constexpr uint32_t kMaxFramesInFlight = 2;
constexpr size_t kMaxCachedTextures = 64;

struct QuadPushConstants {
    float dstRect[4]; // x0, y0, x1, y1 in NDC
    float srcRect[4]; // u0, v0, u1, v1
    float tint[4];    // x=alpha, y=opaqueForce, z=bgraSwap, w=0
};
static_assert(sizeof(QuadPushConstants) == 48);

// Compiled and validated with NDK 29 glslc --target-env=vulkan1.1 + spirv-val
alignas(4) constexpr uint32_t kQuadVertSpv[] = {
    0x07230203,0x00010300,0x000d000a,0x00000067,
    0x00000000,0x00020011,0x00000001,0x0006000b,
    0x00000001,0x4c534c47,0x6474732e,0x3035342e,
    0x00000000,0x0003000e,0x00000000,0x00000001,
    0x0008000f,0x00000000,0x00000004,0x6e69616d,
    0x00000000,0x0000000b,0x00000055,0x0000005f,
    0x00040047,0x0000000b,0x0000000b,0x0000002a,
    0x00050048,0x00000020,0x00000000,0x00000023,
    0x00000000,0x00050048,0x00000020,0x00000001,
    0x00000023,0x00000010,0x00050048,0x00000020,
    0x00000002,0x00000023,0x00000020,0x00030047,
    0x00000020,0x00000002,0x00050048,0x00000053,
    0x00000000,0x0000000b,0x00000000,0x00050048,
    0x00000053,0x00000001,0x0000000b,0x00000001,
    0x00050048,0x00000053,0x00000002,0x0000000b,
    0x00000003,0x00050048,0x00000053,0x00000003,
    0x0000000b,0x00000004,0x00030047,0x00000053,
    0x00000002,0x00040047,0x0000005f,0x0000001e,
    0x00000000,0x00020013,0x00000002,0x00030021,
    0x00000003,0x00000002,0x00040015,0x00000006,
    0x00000020,0x00000000,0x00040015,0x00000009,
    0x00000020,0x00000001,0x00040020,0x0000000a,
    0x00000001,0x00000009,0x0004003b,0x0000000a,
    0x0000000b,0x00000001,0x0004002b,0x00000006,
    0x0000000e,0x00000001,0x00030016,0x00000015,
    0x00000020,0x0004002b,0x00000006,0x00000019,
    0x00000000,0x00020014,0x0000001a,0x00040017,
    0x0000001f,0x00000015,0x00000004,0x0005001e,
    0x00000020,0x0000001f,0x0000001f,0x0000001f,
    0x00040020,0x00000021,0x00000009,0x00000020,
    0x0004003b,0x00000021,0x00000022,0x00000009,
    0x0004002b,0x00000009,0x00000023,0x00000000,
    0x00040020,0x00000024,0x00000009,0x00000015,
    0x0004002b,0x00000006,0x00000028,0x00000002,
    0x0004002b,0x00000006,0x00000035,0x00000003,
    0x0004002b,0x00000009,0x0000003f,0x00000001,
    0x0004001c,0x00000052,0x00000015,0x0000000e,
    0x0006001e,0x00000053,0x0000001f,0x00000015,
    0x00000052,0x00000052,0x00040020,0x00000054,
    0x00000003,0x00000053,0x0004003b,0x00000054,
    0x00000055,0x00000003,0x0004002b,0x00000015,
    0x00000058,0x00000000,0x0004002b,0x00000015,
    0x00000059,0x3f800000,0x00040020,0x0000005b,
    0x00000003,0x0000001f,0x00040017,0x0000005d,
    0x00000015,0x00000002,0x00040020,0x0000005e,
    0x00000003,0x0000005d,0x0004003b,0x0000005e,
    0x0000005f,0x00000003,0x00050036,0x00000002,
    0x00000004,0x00000000,0x00000003,0x000200f8,
    0x00000005,0x0004003d,0x00000009,0x0000000c,
    0x0000000b,0x0004007c,0x00000006,0x0000000d,
    0x0000000c,0x000500c7,0x00000006,0x0000000f,
    0x0000000d,0x0000000e,0x000500c2,0x00000006,
    0x00000013,0x0000000d,0x0000000e,0x000500c7,
    0x00000006,0x00000014,0x00000013,0x0000000e,
    0x000500aa,0x0000001a,0x0000001b,0x0000000f,
    0x00000019,0x000300f7,0x0000001e,0x00000000,
    0x000400fa,0x0000001b,0x0000001d,0x00000027,
    0x000200f8,0x0000001d,0x00060041,0x00000024,
    0x00000025,0x00000022,0x00000023,0x00000019,
    0x0004003d,0x00000015,0x00000026,0x00000025,
    0x000200f9,0x0000001e,0x000200f8,0x00000027,
    0x00060041,0x00000024,0x00000029,0x00000022,
    0x00000023,0x00000028,0x0004003d,0x00000015,
    0x0000002a,0x00000029,0x000200f9,0x0000001e,
    0x000200f8,0x0000001e,0x000700f5,0x00000015,
    0x00000063,0x00000026,0x0000001d,0x0000002a,
    0x00000027,0x000500aa,0x0000001a,0x0000002e,
    0x00000014,0x00000019,0x000300f7,0x00000031,
    0x00000000,0x000400fa,0x0000002e,0x00000030,
    0x00000034,0x000200f8,0x00000030,0x00060041,
    0x00000024,0x00000032,0x00000022,0x00000023,
    0x0000000e,0x0004003d,0x00000015,0x00000033,
    0x00000032,0x000200f9,0x00000031,0x000200f8,
    0x00000034,0x00060041,0x00000024,0x00000036,
    0x00000022,0x00000023,0x00000035,0x0004003d,
    0x00000015,0x00000037,0x00000036,0x000200f9,
    0x00000031,0x000200f8,0x00000031,0x000700f5,
    0x00000015,0x00000064,0x00000033,0x00000030,
    0x00000037,0x00000034,0x000300f7,0x0000003e,
    0x00000000,0x000400fa,0x0000001b,0x0000003d,
    0x00000042,0x000200f8,0x0000003d,0x00060041,
    0x00000024,0x00000040,0x00000022,0x0000003f,
    0x00000019,0x0004003d,0x00000015,0x00000041,
    0x00000040,0x000200f9,0x0000003e,0x000200f8,
    0x00000042,0x00060041,0x00000024,0x00000043,
    0x00000022,0x0000003f,0x00000028,0x0004003d,
    0x00000015,0x00000044,0x00000043,0x000200f9,
    0x0000003e,0x000200f8,0x0000003e,0x000700f5,
    0x00000015,0x00000065,0x00000041,0x0000003d,
    0x00000044,0x00000042,0x000300f7,0x0000004b,
    0x00000000,0x000400fa,0x0000002e,0x0000004a,
    0x0000004e,0x000200f8,0x0000004a,0x00060041,
    0x00000024,0x0000004c,0x00000022,0x0000003f,
    0x0000000e,0x0004003d,0x00000015,0x0000004d,
    0x0000004c,0x000200f9,0x0000004b,0x000200f8,
    0x0000004e,0x00060041,0x00000024,0x0000004f,
    0x00000022,0x0000003f,0x00000035,0x0004003d,
    0x00000015,0x00000050,0x0000004f,0x000200f9,
    0x0000004b,0x000200f8,0x0000004b,0x000700f5,
    0x00000015,0x00000066,0x0000004d,0x0000004a,
    0x00000050,0x0000004e,0x00070050,0x0000001f,
    0x0000005a,0x00000063,0x00000064,0x00000058,
    0x00000059,0x00050041,0x0000005b,0x0000005c,
    0x00000055,0x00000023,0x0003003e,0x0000005c,
    0x0000005a,0x00050050,0x0000005d,0x00000062,
    0x00000065,0x00000066,0x0003003e,0x0000005f,
    0x00000062,0x000100fd,0x00010038
};

alignas(4) constexpr uint32_t kQuadFragSpv[] = {
    0x07230203,0x00010300,0x000d000a,0x00000045,
    0x00000000,0x00020011,0x00000001,0x0006000b,
    0x00000001,0x4c534c47,0x6474732e,0x3035342e,
    0x00000000,0x0003000e,0x00000000,0x00000001,
    0x0007000f,0x00000004,0x00000004,0x6e69616d,
    0x00000000,0x00000011,0x00000035,0x00030010,
    0x00000004,0x00000007,0x00040047,0x0000000d,
    0x00000022,0x00000000,0x00040047,0x0000000d,
    0x00000021,0x00000000,0x00040047,0x00000011,
    0x0000001e,0x00000000,0x00050048,0x00000014,
    0x00000000,0x00000023,0x00000000,0x00050048,
    0x00000014,0x00000001,0x00000023,0x00000010,
    0x00050048,0x00000014,0x00000002,0x00000023,
    0x00000020,0x00030047,0x00000014,0x00000002,
    0x00040047,0x00000035,0x0000001e,0x00000000,
    0x00020013,0x00000002,0x00030021,0x00000003,
    0x00000002,0x00030016,0x00000006,0x00000020,
    0x00040017,0x00000007,0x00000006,0x00000004,
    0x00090019,0x0000000a,0x00000006,0x00000001,
    0x00000000,0x00000000,0x00000000,0x00000001,
    0x00000000,0x0003001b,0x0000000b,0x0000000a,
    0x00040020,0x0000000c,0x00000000,0x0000000b,
    0x0004003b,0x0000000c,0x0000000d,0x00000000,
    0x00040017,0x0000000f,0x00000006,0x00000002,
    0x00040020,0x00000010,0x00000001,0x0000000f,
    0x0004003b,0x00000010,0x00000011,0x00000001,
    0x0005001e,0x00000014,0x00000007,0x00000007,
    0x00000007,0x00040020,0x00000015,0x00000009,
    0x00000014,0x0004003b,0x00000015,0x00000016,
    0x00000009,0x00040015,0x00000017,0x00000020,
    0x00000001,0x0004002b,0x00000017,0x00000018,
    0x00000002,0x00040015,0x00000019,0x00000020,
    0x00000000,0x0004002b,0x00000019,0x0000001a,
    0x00000002,0x00040020,0x0000001b,0x00000009,
    0x00000006,0x0004002b,0x00000006,0x0000001e,
    0x3f000000,0x00020014,0x0000001f,0x0004002b,
    0x00000019,0x00000027,0x00000001,0x0004002b,
    0x00000006,0x0000002e,0x3f800000,0x00040020,
    0x00000034,0x00000003,0x00000007,0x0004003b,
    0x00000034,0x00000035,0x00000003,0x0004002b,
    0x00000019,0x0000003a,0x00000000,0x00050036,
    0x00000002,0x00000004,0x00000000,0x00000003,
    0x000200f8,0x00000005,0x0004003d,0x0000000b,
    0x0000000e,0x0000000d,0x0004003d,0x0000000f,
    0x00000012,0x00000011,0x00050057,0x00000007,
    0x00000013,0x0000000e,0x00000012,0x00060041,
    0x0000001b,0x0000001c,0x00000016,0x00000018,
    0x0000001a,0x0004003d,0x00000006,0x0000001d,
    0x0000001c,0x000500ba,0x0000001f,0x00000020,
    0x0000001d,0x0000001e,0x000300f7,0x00000022,
    0x00000000,0x000400fa,0x00000020,0x00000021,
    0x00000022,0x000200f8,0x00000021,0x0009004f,
    0x00000007,0x00000024,0x00000013,0x00000013,
    0x00000002,0x00000001,0x00000000,0x00000003,
    0x000200f9,0x00000022,0x000200f8,0x00000022,
    0x000700f5,0x00000007,0x00000043,0x00000013,
    0x00000005,0x00000024,0x00000021,0x00060041,
    0x0000001b,0x00000028,0x00000016,0x00000018,
    0x00000027,0x0004003d,0x00000006,0x00000029,
    0x00000028,0x000500ba,0x0000001f,0x0000002a,
    0x00000029,0x0000001e,0x000300f7,0x0000002d,
    0x00000000,0x000400fa,0x0000002a,0x0000002c,
    0x0000002f,0x000200f8,0x0000002c,0x000200f9,
    0x0000002d,0x000200f8,0x0000002f,0x00050051,
    0x00000006,0x00000032,0x00000043,0x00000003,
    0x000200f9,0x0000002d,0x000200f8,0x0000002d,
    0x000700f5,0x00000006,0x00000044,0x0000002e,
    0x0000002c,0x00000032,0x0000002f,0x00060041,
    0x0000001b,0x0000003b,0x00000016,0x00000018,
    0x0000003a,0x0004003d,0x00000006,0x0000003c,
    0x0000003b,0x00050085,0x00000006,0x0000003d,
    0x00000044,0x0000003c,0x00050051,0x00000006,
    0x0000003e,0x00000043,0x00000000,0x00050051,
    0x00000006,0x0000003f,0x00000043,0x00000001,
    0x00050051,0x00000006,0x00000040,0x00000043,
    0x00000002,0x00070050,0x00000007,0x00000041,
    0x0000003e,0x0000003f,0x00000040,0x0000003d,
    0x0003003e,0x00000035,0x00000041,0x000100fd,
    0x00010038
};

const char* kGlesVertSrc = R"(#version 300 es
precision highp float;
uniform vec4 uDstRect;
uniform vec4 uSrcRect;
out vec2 vUv;
void main() {
    uint ix = uint(gl_VertexID) & 1u;
    uint iy = (uint(gl_VertexID) >> 1u) & 1u;
    float px = (ix == 0u) ? uDstRect.x : uDstRect.z;
    float py = (iy == 0u) ? uDstRect.y : uDstRect.w;
    float u  = (ix == 0u) ? uSrcRect.x : uSrcRect.z;
    float v  = (iy == 0u) ? uSrcRect.y : uSrcRect.w;
    gl_Position = vec4(px, py, 0.0, 1.0);
    vUv = vec2(u, v);
}
)";

const char* kGlesFragSrc = R"(#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform vec4 uTint;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec4 c = texture(uTex, vUv);
    if (uTint.z > 0.5) {
        c = c.bgra;
    }
    float a = (uTint.y > 0.5) ? 1.0 : c.a;
    outColor = vec4(c.rgb, a * uTint.x);
}
)";

bool containsCaseInsensitive(const std::string& haystack, const char* needle) {
    if (!needle || !*needle) return true;
    std::string h = haystack;
    std::string n = needle;
    for (auto& c : h) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    for (auto& c : n) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return h.find(n) != std::string::npos;
}

bool isSoftwareDeviceName(const std::string& name) {
    return containsCaseInsensitive(name, "swiftshader") ||
           containsCaseInsensitive(name, "llvmpipe") ||
           containsCaseInsensitive(name, "softpipe") ||
           containsCaseInsensitive(name, "lavapipe");
}

std::string vendorNameFromId(uint32_t vendorId) {
    switch (vendorId) {
        case 0x13B5: return "ARM";
        case 0x5143: return "Qualcomm";
        case 0x1010: return "ImgTec";
        case 0x10DE: return "NVIDIA";
        case 0x1002: return "AMD";
        case 0x8086: return "Intel";
        default: {
            char buf[32];
            std::snprintf(buf, sizeof(buf), "0x%04X", vendorId);
            return std::string(buf);
        }
    }
}

std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

uint32_t findMemoryType(const VkPhysicalDeviceMemoryProperties& memProps, uint32_t typeBits, VkMemoryPropertyFlags required) {
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1u << i)) && ((memProps.memoryTypes[i].propertyFlags & required) == required)) {
            return i;
        }
    }
    return UINT32_MAX;
}

} // namespace

struct VkCachedTexture {
    uint64_t key = 0;
    uint64_t lastUsedFrame = 0;
    bool isAhb = false;
    AHardwareBuffer* ahb = nullptr;
    uint32_t width = 0;
    uint32_t height = 0;
    VkFormat format = VK_FORMAT_R8G8B8A8_UNORM;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    VkDescriptorSet descSet = VK_NULL_HANDLE;
    VkBuffer stagingBuf = VK_NULL_HANDLE;
    VkDeviceMemory stagingMem = VK_NULL_HANDLE;
    void* stagingMapped = nullptr;
    size_t stagingSize = 0;
    bool stagingCoherent = true;
    uint64_t uploadedGeneration = 0;
    VkImageLayout currentLayout = VK_IMAGE_LAYOUT_UNDEFINED;
};

struct GlCachedTexture {
    uint64_t key = 0;
    uint64_t lastUsedFrame = 0;
    bool isAhb = false;
    AHardwareBuffer* ahb = nullptr;
    EGLImageKHR eglImage = EGL_NO_IMAGE_KHR;
    GLuint texId = 0;
    uint32_t width = 0;
    uint32_t height = 0;
};

struct DisplayTarget {
    int displayId = 0;
    ANativeWindow* window = nullptr;
    int width = 0;
    int height = 0;
    int logicalWidth = 0;
    int logicalHeight = 0;
    int dpi = 160;
    float refreshHz = 60.0f;
    float scale = 1.0f;
    float panX = 0.0f;
    float panY = 0.0f;

    // Vulkan swapchain state
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkFormat swapchainFormat = VK_FORMAT_R8G8B8A8_UNORM;
    VkExtent2D swapchainExtent{0, 0};
    std::vector<VkImage> swapchainImages;
    std::vector<VkImageView> swapchainViews;
    std::vector<VkFramebuffer> framebuffers;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    std::vector<VkCommandBuffer> cmdBufs;
    VkSemaphore imageAvailableSem[kMaxFramesInFlight]{VK_NULL_HANDLE, VK_NULL_HANDLE};
    std::vector<VkSemaphore> renderFinishedSem;
    std::vector<VkFence> imagesInFlight;
    VkFence inFlightFence[kMaxFramesInFlight]{VK_NULL_HANDLE, VK_NULL_HANDLE};
    uint32_t currentFrame = 0;
    bool needsRecreate = false;

    // GLES/EGL state
    EGLSurface eglSurface = EGL_NO_SURFACE;
};

struct GpuPresenter::Impl {
    GpuBackendType backend = GpuBackendType::NONE;
    bool initialized = false;
    std::string vendor;
    std::string deviceName;
    std::string driverInfo;
    std::string errorMsg;

    mutable std::mutex targetsMutex;
    std::unordered_map<int, std::unique_ptr<DisplayTarget>> targets;

    // Vulkan core & compositor state
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physDevice = VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memProps{};
    VkDevice device = VK_NULL_HANDLE;
    VkQueue graphicsQueue = VK_NULL_HANDLE;
    uint32_t graphicsQueueFamily = 0;
    std::mutex queueMutex;
    std::vector<std::string> enabledDeviceExts;
    bool imagelessFramebufferEnabled = false;
    bool dynamicRenderingEnabled = false;
    bool timelineSemaphoreEnabled = false;
    bool synchronization2Enabled = false;
    bool scalarBlockLayoutEnabled = false;
    bool shaderDrawParametersEnabled = false;
    bool storage8BitEnabled = false;
    bool storage16BitEnabled = false;
    bool uniformBufferStandardLayoutEnabled = false;
    bool separateDepthStencilLayoutsEnabled = false;
    bool samplerYcbcrConversionEnabled = false;

    PFN_vkCreateAndroidSurfaceKHR pfnCreateAndroidSurfaceKHR = nullptr;
    PFN_vkDestroySurfaceKHR pfnDestroySurfaceKHR = nullptr;
    PFN_vkGetPhysicalDeviceSurfaceSupportKHR pfnGetPhysicalDeviceSurfaceSupportKHR = nullptr;
    PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR pfnGetPhysicalDeviceSurfaceCapabilitiesKHR = nullptr;
    PFN_vkGetPhysicalDeviceSurfaceFormatsKHR pfnGetPhysicalDeviceSurfaceFormatsKHR = nullptr;
    PFN_vkGetPhysicalDeviceSurfacePresentModesKHR pfnGetPhysicalDeviceSurfacePresentModesKHR = nullptr;
    PFN_vkCreateSwapchainKHR pfnCreateSwapchainKHR = nullptr;
    PFN_vkDestroySwapchainKHR pfnDestroySwapchainKHR = nullptr;
    PFN_vkGetSwapchainImagesKHR pfnGetSwapchainImagesKHR = nullptr;
    PFN_vkAcquireNextImageKHR pfnAcquireNextImageKHR = nullptr;
    PFN_vkQueuePresentKHR pfnQueuePresentKHR = nullptr;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID pfnGetAhbProps = nullptr;
    PFN_vkGetMemoryAndroidHardwareBufferANDROID pfnGetMemAhb = nullptr;

    VkRenderPass renderPass = VK_NULL_HANDLE;
    VkFormat renderPassFormat = VK_FORMAT_UNDEFINED;
    VkDescriptorSetLayout descSetLayout = VK_NULL_HANDLE;
    VkPipelineLayout pipelineLayout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkSampler linearSampler = VK_NULL_HANDLE;
    VkDescriptorPool descPool = VK_NULL_HANDLE;
    VkCommandPool uploadCmdPool = VK_NULL_HANDLE;
    VkCommandBuffer uploadCmdBuf = VK_NULL_HANDLE;
    VkFence uploadFence = VK_NULL_HANDLE;

    std::unordered_map<uint64_t, VkCachedTexture> vkCache;
    uint64_t frameCounter = 0;

    // EGL / GLES 3.2 state
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLConfig eglConfig = nullptr;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglDummySurface = EGL_NO_SURFACE;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC pfnEglGetNativeClientBufferANDROID = nullptr;
    PFNEGLCREATEIMAGEKHRPROC pfnEglCreateImageKHR = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC pfnEglDestroyImageKHR = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC pfnGlEGLImageTargetTexture2DOES = nullptr;
    GLuint glProgram = 0;
    GLuint glVao = 0;
    GLint glLocDstRect = -1;
    GLint glLocSrcRect = -1;
    GLint glLocTint = -1;
    GLint glLocTex = -1;
    std::mutex eglMutex;
    std::unordered_map<uint64_t, GlCachedTexture> glCache;

    bool initVulkan();
    void shutdownVulkan();
    bool ensureVkRenderPassAndPipeline(VkFormat fmt);
    bool createVkDisplayResources(DisplayTarget& t);
    void destroyVkDisplayResources(DisplayTarget& t);
    bool compositeVulkan(DisplayTarget& t, const std::vector<CompositeLayer>& layers);
    VkCachedTexture* getOrUpdateVkAhbTexture(const CompositeLayer& layer);
    bool shmLayerNeedsUpload(const CompositeLayer& layer) const;
    VkCachedTexture* getOrUpdateVkShmTexture(const CompositeLayer& layer, VkCommandBuffer cmd);
    void destroyVkCachedTexture(VkCachedTexture& tex);
    void evictVkCacheIfNeeded();

    bool initGles32();
    void shutdownGles32();
    bool createGlDisplayResources(DisplayTarget& t);
    void destroyGlDisplayResources(DisplayTarget& t);
    bool compositeGles32(DisplayTarget& t, const std::vector<CompositeLayer>& layers);
    GlCachedTexture* getOrUpdateGlAhbTexture(const CompositeLayer& layer);
    GlCachedTexture* getOrUpdateGlShmTexture(const CompositeLayer& layer);
    void destroyGlCachedTexture(GlCachedTexture& tex);
    void evictGlCacheIfNeeded();
};

bool GpuPresenter::Impl::initVulkan() {
    uint32_t instExtCount = 0;
    if (vkEnumerateInstanceExtensionProperties(nullptr, &instExtCount, nullptr) != VK_SUCCESS || instExtCount == 0) {
        errorMsg = "Vulkan: vkEnumerateInstanceExtensionProperties failed or empty";
        return false;
    }
    std::vector<VkExtensionProperties> instExts(instExtCount);
    vkEnumerateInstanceExtensionProperties(nullptr, &instExtCount, instExts.data());
    std::unordered_set<std::string> availInstExts;
    for (const auto& e : instExts) availInstExts.insert(e.extensionName);

    if (!availInstExts.count(VK_KHR_SURFACE_EXTENSION_NAME) ||
        !availInstExts.count(VK_KHR_ANDROID_SURFACE_EXTENSION_NAME)) {
        errorMsg = "Vulkan: missing VK_KHR_surface or VK_KHR_android_surface";
        return false;
    }

    std::vector<const char*> reqInstExts = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
    };
    const char* optionalInstExts[] = {
        VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME,
        VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME,
        VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME,
    };
    for (const char* ext : optionalInstExts) {
        if (availInstExts.count(ext)) reqInstExts.push_back(ext);
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PocketLX";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.pEngineName = "PocketLX_Display";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;
    instCi.enabledExtensionCount = static_cast<uint32_t>(reqInstExts.size());
    instCi.ppEnabledExtensionNames = reqInstExts.data();

    VkResult res = vkCreateInstance(&instCi, nullptr, &instance);
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        errorMsg = "Vulkan: vkCreateInstance failed (" + std::to_string(res) + ")";
        return false;
    }

    pfnCreateAndroidSurfaceKHR = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(
        vkGetInstanceProcAddr(instance, "vkCreateAndroidSurfaceKHR"));
    pfnDestroySurfaceKHR = reinterpret_cast<PFN_vkDestroySurfaceKHR>(
        vkGetInstanceProcAddr(instance, "vkDestroySurfaceKHR"));
    pfnGetPhysicalDeviceSurfaceSupportKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceSupportKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceSupportKHR"));
    pfnGetPhysicalDeviceSurfaceCapabilitiesKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"));
    pfnGetPhysicalDeviceSurfaceFormatsKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceFormatsKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceFormatsKHR"));
    pfnGetPhysicalDeviceSurfacePresentModesKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfacePresentModesKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfacePresentModesKHR"));

    if (!pfnCreateAndroidSurfaceKHR || !pfnDestroySurfaceKHR || !pfnGetPhysicalDeviceSurfaceSupportKHR ||
        !pfnGetPhysicalDeviceSurfaceCapabilitiesKHR || !pfnGetPhysicalDeviceSurfaceFormatsKHR ||
        !pfnGetPhysicalDeviceSurfacePresentModesKHR) {
        errorMsg = "Vulkan: failed to load KHR surface proc addresses";
        shutdownVulkan();
        return false;
    }

    uint32_t devCount = 0;
    if (vkEnumeratePhysicalDevices(instance, &devCount, nullptr) != VK_SUCCESS || devCount == 0) {
        errorMsg = "Vulkan: no physical devices found";
        shutdownVulkan();
        return false;
    }
    std::vector<VkPhysicalDevice> devs(devCount);
    vkEnumeratePhysicalDevices(instance, &devCount, devs.data());

    int bestScore = -1;
    VkPhysicalDevice chosen = VK_NULL_HANDLE;
    uint32_t chosenQueueFam = 0;
    VkPhysicalDeviceProperties chosenProps{};
    std::unordered_set<std::string> chosenAvailDevExts;

    for (VkPhysicalDevice pd : devs) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(pd, &props);

        // Strictly reject CPU / software Vulkan devices
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) {
            LOGW("Skipping CPU Vulkan device: %s", props.deviceName);
            continue;
        }
        if (isSoftwareDeviceName(props.deviceName)) {
            LOGW("Skipping software Vulkan device: %s", props.deviceName);
            continue;
        }
        if (props.apiVersion < VK_API_VERSION_1_1) {
            LOGW("Skipping Vulkan <1.1 device: %s", props.deviceName);
            continue;
        }

        uint32_t qCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &qCount, qProps.data());
        int gfxQueueIdx = -1;
        for (uint32_t i = 0; i < qCount; ++i) {
            if (qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
                gfxQueueIdx = static_cast<int>(i);
                break;
            }
        }
        if (gfxQueueIdx < 0) continue;

        uint32_t extCount = 0;
        vkEnumerateDeviceExtensionProperties(pd, nullptr, &extCount, nullptr);
        std::vector<VkExtensionProperties> devExts(extCount);
        vkEnumerateDeviceExtensionProperties(pd, nullptr, &extCount, devExts.data());
        std::unordered_set<std::string> availDevExts;
        for (const auto& e : devExts) availDevExts.insert(e.extensionName);

        if (!availDevExts.count(VK_KHR_SWAPCHAIN_EXTENSION_NAME) ||
            !availDevExts.count(VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)) {
            LOGW("Device %s lacks swapchain or AHB external memory extension", props.deviceName);
            continue;
        }

        int score = 10;
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) score += 1000;
        else if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) score += 500;
        if (score > bestScore) {
            bestScore = score;
            chosen = pd;
            chosenQueueFam = static_cast<uint32_t>(gfxQueueIdx);
            chosenProps = props;
            chosenAvailDevExts = std::move(availDevExts);
        }
    }

    if (chosen == VK_NULL_HANDLE) {
        errorMsg = "Vulkan: no hardware GPU supporting VK_KHR_swapchain + VK_ANDROID_external_memory_android_hardware_buffer";
        shutdownVulkan();
        return false;
    }

    physDevice = chosen;
    graphicsQueueFamily = chosenQueueFam;
    vkGetPhysicalDeviceMemoryProperties(physDevice, &memProps);

    std::vector<const char*> reqDevExts = {
        VK_KHR_SWAPCHAIN_EXTENSION_NAME,
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
    };
    const char* extraDevExts[] = {
        VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
        VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME,
        VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME,
        VK_KHR_BIND_MEMORY_2_EXTENSION_NAME,
        VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME,
        VK_KHR_MAINTENANCE1_EXTENSION_NAME,
        VK_KHR_MAINTENANCE2_EXTENSION_NAME,
        VK_KHR_MAINTENANCE3_EXTENSION_NAME,
        VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
        VK_EXT_EXTENDED_DYNAMIC_STATE_2_EXTENSION_NAME,
        VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME,
        VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME,
        VK_KHR_DRIVER_PROPERTIES_EXTENSION_NAME,
        VK_KHR_CREATE_RENDERPASS_2_EXTENSION_NAME,
        VK_KHR_DEPTH_STENCIL_RESOLVE_EXTENSION_NAME,
        VK_EXT_PROVOKING_VERTEX_EXTENSION_NAME,
        VK_EXT_TRANSFORM_FEEDBACK_EXTENSION_NAME,
        VK_EXT_CUSTOM_BORDER_COLOR_EXTENSION_NAME,
        VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME,
        VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
        VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME,
        VK_EXT_SHADER_STENCIL_EXPORT_EXTENSION_NAME,
        VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME,
        VK_KHR_STORAGE_BUFFER_STORAGE_CLASS_EXTENSION_NAME,
        VK_KHR_8BIT_STORAGE_EXTENSION_NAME,
        VK_KHR_16BIT_STORAGE_EXTENSION_NAME,
        VK_KHR_RELAXED_BLOCK_LAYOUT_EXTENSION_NAME,
        VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME,
        VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME,
        VK_KHR_SPIRV_1_4_EXTENSION_NAME,
        VK_KHR_SHADER_FLOAT_CONTROLS_EXTENSION_NAME,
    };
    auto addReqExtUnique = [&reqDevExts](const char* ext) {
        for (const char* existing : reqDevExts) {
            if (std::strcmp(existing, ext) == 0) return;
        }
        reqDevExts.push_back(ext);
    };
    for (const char* ext : extraDevExts) {
        if (chosenAvailDevExts.count(ext)) {
            addReqExtUnique(ext);
        }
    }

    VkPhysicalDeviceFeatures availFeatures{};
    vkGetPhysicalDeviceFeatures(physDevice, &availFeatures);

    auto pfnGetPhysDevFeats2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2"));
    if (!pfnGetPhysDevFeats2) {
        pfnGetPhysDevFeats2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
            vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2KHR"));
    }

    VkPhysicalDeviceExtendedDynamicStateFeaturesEXT edsQuery{};
    edsQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT;
    VkPhysicalDeviceTimelineSemaphoreFeatures tlQuery{};
    tlQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES;
    VkPhysicalDeviceHostQueryResetFeatures hqQuery{};
    hqQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_HOST_QUERY_RESET_FEATURES;
    VkPhysicalDeviceRobustness2FeaturesEXT rob2Query{};
    rob2Query.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
    VkPhysicalDeviceImagelessFramebufferFeatures ilfQuery{};
    ilfQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGELESS_FRAMEBUFFER_FEATURES;
    VkPhysicalDeviceDynamicRenderingFeatures dynRenQuery{};
    dynRenQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES;
    VkPhysicalDeviceSynchronization2Features sync2Query{};
    sync2Query.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES;
    VkPhysicalDeviceScalarBlockLayoutFeatures scalarQuery{};
    scalarQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES;
    VkPhysicalDeviceShaderDrawParametersFeatures sdpQuery{};
    sdpQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES;
    VkPhysicalDevice8BitStorageFeatures s8Query{};
    s8Query.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES;
    VkPhysicalDevice16BitStorageFeatures s16Query{};
    s16Query.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES;
    VkPhysicalDeviceUniformBufferStandardLayoutFeatures ubslQuery{};
    ubslQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_UNIFORM_BUFFER_STANDARD_LAYOUT_FEATURES;
    VkPhysicalDeviceSeparateDepthStencilLayoutsFeatures sdslQuery{};
    sdslQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SEPARATE_DEPTH_STENCIL_LAYOUTS_FEATURES;
    VkPhysicalDeviceSamplerYcbcrConversionFeatures ycbcrQuery{};
    ycbcrQuery.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES;

    const bool hasEdsExt = chosenAvailDevExts.count(VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME) > 0;
    const bool hasTlExt = chosenAvailDevExts.count(VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME) > 0;
    const bool hasHqExt = chosenAvailDevExts.count(VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME) > 0;
    const bool hasRob2Ext = chosenAvailDevExts.count(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) > 0;
    const bool hasIlfExt = chosenAvailDevExts.count(VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME) > 0;
    const bool hasDynRenExt = chosenAvailDevExts.count(VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) > 0;
    const bool hasSync2Ext = chosenAvailDevExts.count(VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME) > 0;
    const bool hasScalarExt = chosenAvailDevExts.count(VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME) > 0;
    const bool hasSdpExt = chosenAvailDevExts.count(VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME) > 0;
    const bool hasS8Ext = chosenAvailDevExts.count(VK_KHR_8BIT_STORAGE_EXTENSION_NAME) > 0;
    const bool hasS16Ext = chosenAvailDevExts.count(VK_KHR_16BIT_STORAGE_EXTENSION_NAME) > 0;
    const bool hasUbslExt = chosenAvailDevExts.count(VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME) > 0;
    const bool hasSdslExt = chosenAvailDevExts.count(VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME) > 0;
    const bool hasYcbcrExt = chosenAvailDevExts.count(VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME) > 0;

    if (pfnGetPhysDevFeats2) {
        VkPhysicalDeviceFeatures2 feats2{};
        feats2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        void** pNextTail = &feats2.pNext;
        if (hasEdsExt || chosenProps.apiVersion >= VK_API_VERSION_1_3) {
            *pNextTail = &edsQuery;
            pNextTail = &edsQuery.pNext;
        }
        if (hasTlExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &tlQuery;
            pNextTail = &tlQuery.pNext;
        }
        if (hasHqExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &hqQuery;
            pNextTail = &hqQuery.pNext;
        }
        if (hasRob2Ext) {
            *pNextTail = &rob2Query;
            pNextTail = &rob2Query.pNext;
        }
        if (hasIlfExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &ilfQuery;
            pNextTail = &ilfQuery.pNext;
        }
        if (hasDynRenExt || chosenProps.apiVersion >= VK_API_VERSION_1_3) {
            *pNextTail = &dynRenQuery;
            pNextTail = &dynRenQuery.pNext;
        }
        if (hasSync2Ext || chosenProps.apiVersion >= VK_API_VERSION_1_3) {
            *pNextTail = &sync2Query;
            pNextTail = &sync2Query.pNext;
        }
        if (hasScalarExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &scalarQuery;
            pNextTail = &scalarQuery.pNext;
        }
        if (hasSdpExt || chosenProps.apiVersion >= VK_API_VERSION_1_1) {
            *pNextTail = &sdpQuery;
            pNextTail = &sdpQuery.pNext;
        }
        if (hasS8Ext || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &s8Query;
            pNextTail = &s8Query.pNext;
        }
        if (hasS16Ext || chosenProps.apiVersion >= VK_API_VERSION_1_1) {
            *pNextTail = &s16Query;
            pNextTail = &s16Query.pNext;
        }
        if (hasUbslExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &ubslQuery;
            pNextTail = &ubslQuery.pNext;
        }
        if (hasSdslExt || chosenProps.apiVersion >= VK_API_VERSION_1_2) {
            *pNextTail = &sdslQuery;
            pNextTail = &sdslQuery.pNext;
        }
        if (hasYcbcrExt || chosenProps.apiVersion >= VK_API_VERSION_1_1) {
            *pNextTail = &ycbcrQuery;
            pNextTail = &ycbcrQuery.pNext;
        }
        pfnGetPhysDevFeats2(physDevice, &feats2);
    }

    VkPhysicalDeviceExtendedDynamicStateFeaturesEXT edsEnable{};
    edsEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT;
    edsEnable.extendedDynamicState = VK_TRUE;

    VkPhysicalDeviceTimelineSemaphoreFeatures tlEnable{};
    tlEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES;
    tlEnable.timelineSemaphore = VK_TRUE;

    VkPhysicalDeviceHostQueryResetFeatures hqEnable{};
    hqEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_HOST_QUERY_RESET_FEATURES;
    hqEnable.hostQueryReset = VK_TRUE;

    VkPhysicalDeviceRobustness2FeaturesEXT rob2Enable{};
    rob2Enable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
    rob2Enable.robustBufferAccess2 = rob2Query.robustBufferAccess2;
    rob2Enable.robustImageAccess2 = rob2Query.robustImageAccess2;
    rob2Enable.nullDescriptor = rob2Query.nullDescriptor;

    VkPhysicalDeviceImagelessFramebufferFeatures ilfEnable{};
    ilfEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGELESS_FRAMEBUFFER_FEATURES;
    ilfEnable.imagelessFramebuffer = VK_TRUE;

    VkPhysicalDeviceDynamicRenderingFeatures dynRenEnable{};
    dynRenEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES;
    dynRenEnable.dynamicRendering = VK_TRUE;

    VkPhysicalDeviceSynchronization2Features sync2Enable{};
    sync2Enable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES;
    sync2Enable.synchronization2 = VK_TRUE;

    VkPhysicalDeviceScalarBlockLayoutFeatures scalarEnable{};
    scalarEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES;
    scalarEnable.scalarBlockLayout = VK_TRUE;

    VkPhysicalDeviceShaderDrawParametersFeatures sdpEnable{};
    sdpEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES;
    sdpEnable.shaderDrawParameters = VK_TRUE;

    VkPhysicalDevice8BitStorageFeatures s8Enable{};
    s8Enable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES;
    s8Enable.storageBuffer8BitAccess = s8Query.storageBuffer8BitAccess;
    s8Enable.uniformAndStorageBuffer8BitAccess = s8Query.uniformAndStorageBuffer8BitAccess;
    s8Enable.storagePushConstant8 = s8Query.storagePushConstant8;

    VkPhysicalDevice16BitStorageFeatures s16Enable{};
    s16Enable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES;
    s16Enable.storageBuffer16BitAccess = s16Query.storageBuffer16BitAccess;
    s16Enable.uniformAndStorageBuffer16BitAccess = s16Query.uniformAndStorageBuffer16BitAccess;
    s16Enable.storagePushConstant16 = s16Query.storagePushConstant16;
    s16Enable.storageInputOutput16 = s16Query.storageInputOutput16;

    VkPhysicalDeviceUniformBufferStandardLayoutFeatures ubslEnable{};
    ubslEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_UNIFORM_BUFFER_STANDARD_LAYOUT_FEATURES;
    ubslEnable.uniformBufferStandardLayout = VK_TRUE;

    VkPhysicalDeviceSeparateDepthStencilLayoutsFeatures sdslEnable{};
    sdslEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SEPARATE_DEPTH_STENCIL_LAYOUTS_FEATURES;
    sdslEnable.separateDepthStencilLayouts = VK_TRUE;

    VkPhysicalDeviceSamplerYcbcrConversionFeatures ycbcrEnable{};
    ycbcrEnable.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES;
    ycbcrEnable.samplerYcbcrConversion = VK_TRUE;

    imagelessFramebufferEnabled = false;
    dynamicRenderingEnabled = false;
    timelineSemaphoreEnabled = false;
    synchronization2Enabled = false;
    scalarBlockLayoutEnabled = false;
    shaderDrawParametersEnabled = false;
    storage8BitEnabled = false;
    storage16BitEnabled = false;
    uniformBufferStandardLayoutEnabled = false;
    separateDepthStencilLayoutsEnabled = false;
    samplerYcbcrConversionEnabled = false;

    void* devPNext = nullptr;
    void** devPNextTail = &devPNext;
    if (edsQuery.extendedDynamicState == VK_TRUE) {
        if (hasEdsExt) addReqExtUnique(VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME);
        *devPNextTail = &edsEnable;
        devPNextTail = &edsEnable.pNext;
    }
    if (tlQuery.timelineSemaphore == VK_TRUE) {
        if (hasTlExt) addReqExtUnique(VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME);
        *devPNextTail = &tlEnable;
        devPNextTail = &tlEnable.pNext;
        timelineSemaphoreEnabled = true;
    }
    if (hqQuery.hostQueryReset == VK_TRUE) {
        if (hasHqExt) addReqExtUnique(VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME);
        *devPNextTail = &hqEnable;
        devPNextTail = &hqEnable.pNext;
    }
    if (hasRob2Ext && rob2Query.nullDescriptor == VK_TRUE) {
        addReqExtUnique(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME);
        *devPNextTail = &rob2Enable;
        devPNextTail = &rob2Enable.pNext;
    }
    if (ilfQuery.imagelessFramebuffer == VK_TRUE) {
        *devPNextTail = &ilfEnable;
        devPNextTail = &ilfEnable.pNext;
        imagelessFramebufferEnabled = true;
    }
    if (dynRenQuery.dynamicRendering == VK_TRUE) {
        *devPNextTail = &dynRenEnable;
        devPNextTail = &dynRenEnable.pNext;
        dynamicRenderingEnabled = true;
    }
    if (sync2Query.synchronization2 == VK_TRUE) {
        *devPNextTail = &sync2Enable;
        devPNextTail = &sync2Enable.pNext;
        synchronization2Enabled = true;
    }
    if (scalarQuery.scalarBlockLayout == VK_TRUE) {
        if (hasScalarExt) addReqExtUnique(VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME);
        *devPNextTail = &scalarEnable;
        devPNextTail = &scalarEnable.pNext;
        scalarBlockLayoutEnabled = true;
    }
    if (sdpQuery.shaderDrawParameters == VK_TRUE) {
        if (hasSdpExt) addReqExtUnique(VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME);
        *devPNextTail = &sdpEnable;
        devPNextTail = &sdpEnable.pNext;
        shaderDrawParametersEnabled = true;
    }
    if (s8Query.storageBuffer8BitAccess == VK_TRUE ||
        s8Query.uniformAndStorageBuffer8BitAccess == VK_TRUE ||
        s8Query.storagePushConstant8 == VK_TRUE) {
        if (hasS8Ext) addReqExtUnique(VK_KHR_8BIT_STORAGE_EXTENSION_NAME);
        *devPNextTail = &s8Enable;
        devPNextTail = &s8Enable.pNext;
        storage8BitEnabled = true;
    }
    if (s16Query.storageBuffer16BitAccess == VK_TRUE ||
        s16Query.uniformAndStorageBuffer16BitAccess == VK_TRUE ||
        s16Query.storagePushConstant16 == VK_TRUE ||
        s16Query.storageInputOutput16 == VK_TRUE) {
        if (hasS16Ext) addReqExtUnique(VK_KHR_16BIT_STORAGE_EXTENSION_NAME);
        *devPNextTail = &s16Enable;
        devPNextTail = &s16Enable.pNext;
        storage16BitEnabled = true;
    }
    if (ubslQuery.uniformBufferStandardLayout == VK_TRUE) {
        if (hasUbslExt) addReqExtUnique(VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME);
        *devPNextTail = &ubslEnable;
        devPNextTail = &ubslEnable.pNext;
        uniformBufferStandardLayoutEnabled = true;
    }
    if (sdslQuery.separateDepthStencilLayouts == VK_TRUE) {
        if (hasSdslExt) addReqExtUnique(VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME);
        *devPNextTail = &sdslEnable;
        devPNextTail = &sdslEnable.pNext;
        separateDepthStencilLayoutsEnabled = true;
    }
    if (ycbcrQuery.samplerYcbcrConversion == VK_TRUE) {
        if (hasYcbcrExt) addReqExtUnique(VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME);
        *devPNextTail = &ycbcrEnable;
        devPNextTail = &ycbcrEnable.pNext;
        samplerYcbcrConversionEnabled = true;
    }

    float queuePrio = 1.0f;
    VkDeviceQueueCreateInfo qCi{};
    qCi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qCi.queueFamilyIndex = graphicsQueueFamily;
    qCi.queueCount = 1;
    qCi.pQueuePriorities = &queuePrio;

    VkDeviceCreateInfo devCi{};
    devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    devCi.pNext = devPNext;
    devCi.queueCreateInfoCount = 1;
    devCi.pQueueCreateInfos = &qCi;
    devCi.enabledExtensionCount = static_cast<uint32_t>(reqDevExts.size());
    devCi.ppEnabledExtensionNames = reqDevExts.data();
    devCi.pEnabledFeatures = &availFeatures;

    res = vkCreateDevice(physDevice, &devCi, nullptr, &device);
    if (res != VK_SUCCESS || device == VK_NULL_HANDLE) {
        errorMsg = "Vulkan: vkCreateDevice failed (" + std::to_string(res) + ")";
        shutdownVulkan();
        return false;
    }

    enabledDeviceExts.clear();
    for (const char* ext : reqDevExts) enabledDeviceExts.emplace_back(ext);
    LOGI("Enabled Vulkan host features: ilf=%d dynRen=%d tl=%d sync2=%d scalar=%d sdp=%d s8=%d s16=%d ubsl=%d sdsl=%d ycbcr=%d exts=%zu",
         imagelessFramebufferEnabled ? 1 : 0,
         dynamicRenderingEnabled ? 1 : 0,
         timelineSemaphoreEnabled ? 1 : 0,
         synchronization2Enabled ? 1 : 0,
         scalarBlockLayoutEnabled ? 1 : 0,
         shaderDrawParametersEnabled ? 1 : 0,
         storage8BitEnabled ? 1 : 0,
         storage16BitEnabled ? 1 : 0,
         uniformBufferStandardLayoutEnabled ? 1 : 0,
         separateDepthStencilLayoutsEnabled ? 1 : 0,
         samplerYcbcrConversionEnabled ? 1 : 0,
         enabledDeviceExts.size());

    vkGetDeviceQueue(device, graphicsQueueFamily, 0, &graphicsQueue);

    pfnCreateSwapchainKHR = reinterpret_cast<PFN_vkCreateSwapchainKHR>(vkGetDeviceProcAddr(device, "vkCreateSwapchainKHR"));
    pfnDestroySwapchainKHR = reinterpret_cast<PFN_vkDestroySwapchainKHR>(vkGetDeviceProcAddr(device, "vkDestroySwapchainKHR"));
    pfnGetSwapchainImagesKHR = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(vkGetDeviceProcAddr(device, "vkGetSwapchainImagesKHR"));
    pfnAcquireNextImageKHR = reinterpret_cast<PFN_vkAcquireNextImageKHR>(vkGetDeviceProcAddr(device, "vkAcquireNextImageKHR"));
    pfnQueuePresentKHR = reinterpret_cast<PFN_vkQueuePresentKHR>(vkGetDeviceProcAddr(device, "vkQueuePresentKHR"));
    pfnGetAhbProps = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
        vkGetDeviceProcAddr(device, "vkGetAndroidHardwareBufferPropertiesANDROID"));
    pfnGetMemAhb = reinterpret_cast<PFN_vkGetMemoryAndroidHardwareBufferANDROID>(
        vkGetDeviceProcAddr(device, "vkGetMemoryAndroidHardwareBufferANDROID"));

    if (!pfnCreateSwapchainKHR || !pfnDestroySwapchainKHR || !pfnGetSwapchainImagesKHR ||
        !pfnAcquireNextImageKHR || !pfnQueuePresentKHR || !pfnGetAhbProps) {
        errorMsg = "Vulkan: failed to resolve swapchain or AHB device proc addresses";
        shutdownVulkan();
        return false;
    }

    // Shared sampler, descriptor layout, descriptor pool, pipeline layout, upload cmd pool
    VkSamplerCreateInfo sampCi{};
    sampCi.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    sampCi.magFilter = VK_FILTER_LINEAR;
    sampCi.minFilter = VK_FILTER_LINEAR;
    sampCi.mipmapMode = VK_SAMPLER_MIPMAP_MODE_LINEAR;
    sampCi.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sampCi.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sampCi.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sampCi.maxLod = 1.0f;
    if (vkCreateSampler(device, &sampCi, nullptr, &linearSampler) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreateSampler failed";
        shutdownVulkan();
        return false;
    }

    VkDescriptorSetLayoutBinding binding{};
    binding.binding = 0;
    binding.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    binding.descriptorCount = 1;
    binding.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;

    VkDescriptorSetLayoutCreateInfo dslCi{};
    dslCi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    dslCi.bindingCount = 1;
    dslCi.pBindings = &binding;
    if (vkCreateDescriptorSetLayout(device, &dslCi, nullptr, &descSetLayout) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreateDescriptorSetLayout failed";
        shutdownVulkan();
        return false;
    }

    VkPushConstantRange pcRange{};
    pcRange.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
    pcRange.offset = 0;
    pcRange.size = sizeof(QuadPushConstants);

    VkPipelineLayoutCreateInfo plCi{};
    plCi.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plCi.setLayoutCount = 1;
    plCi.pSetLayouts = &descSetLayout;
    plCi.pushConstantRangeCount = 1;
    plCi.pPushConstantRanges = &pcRange;
    if (vkCreatePipelineLayout(device, &plCi, nullptr, &pipelineLayout) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreatePipelineLayout failed";
        shutdownVulkan();
        return false;
    }

    VkDescriptorPoolSize poolSize{};
    poolSize.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    poolSize.descriptorCount = 256;
    VkDescriptorPoolCreateInfo dpCi{};
    dpCi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpCi.flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT;
    dpCi.maxSets = 256;
    dpCi.poolSizeCount = 1;
    dpCi.pPoolSizes = &poolSize;
    if (vkCreateDescriptorPool(device, &dpCi, nullptr, &descPool) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreateDescriptorPool failed";
        shutdownVulkan();
        return false;
    }

    VkCommandPoolCreateInfo cpCi{};
    cpCi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpCi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpCi.queueFamilyIndex = graphicsQueueFamily;
    if (vkCreateCommandPool(device, &cpCi, nullptr, &uploadCmdPool) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreateCommandPool failed";
        shutdownVulkan();
        return false;
    }
    VkCommandBufferAllocateInfo cbAi{};
    cbAi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbAi.commandPool = uploadCmdPool;
    cbAi.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbAi.commandBufferCount = 1;
    if (vkAllocateCommandBuffers(device, &cbAi, &uploadCmdBuf) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkAllocateCommandBuffers failed";
        shutdownVulkan();
        return false;
    }
    VkFenceCreateInfo fCi{};
    fCi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence(device, &fCi, nullptr, &uploadFence) != VK_SUCCESS) {
        errorMsg = "Vulkan: vkCreateFence failed";
        shutdownVulkan();
        return false;
    }

    vendor = vendorNameFromId(chosenProps.vendorID);
    deviceName = chosenProps.deviceName;
    char drvBuf[64];
    std::snprintf(drvBuf, sizeof(drvBuf), "Vulkan %u.%u.%u (drv 0x%x)",
                  VK_VERSION_MAJOR(chosenProps.apiVersion),
                  VK_VERSION_MINOR(chosenProps.apiVersion),
                  VK_VERSION_PATCH(chosenProps.apiVersion),
                  chosenProps.driverVersion);
    driverInfo = drvBuf;
    backend = GpuBackendType::VULKAN;
    errorMsg.clear();
    LOGI("Initialized hardware Vulkan presenter: vendor=%s device=%s %s",
         vendor.c_str(), deviceName.c_str(), driverInfo.c_str());
    return true;
}

bool GpuPresenter::Impl::ensureVkRenderPassAndPipeline(VkFormat fmt) {
    if (renderPass != VK_NULL_HANDLE && pipeline != VK_NULL_HANDLE && renderPassFormat == fmt) {
        return true;
    }
    if (pipeline != VK_NULL_HANDLE) {
        vkDestroyPipeline(device, pipeline, nullptr);
        pipeline = VK_NULL_HANDLE;
    }
    if (renderPass != VK_NULL_HANDLE) {
        vkDestroyRenderPass(device, renderPass, nullptr);
        renderPass = VK_NULL_HANDLE;
    }

    VkAttachmentDescription colorAtt{};
    colorAtt.format = fmt;
    colorAtt.samples = VK_SAMPLE_COUNT_1_BIT;
    colorAtt.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    colorAtt.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    colorAtt.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    colorAtt.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    colorAtt.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    colorAtt.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

    VkAttachmentReference colorRef{};
    colorRef.attachment = 0;
    colorRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

    VkSubpassDescription subpass{};
    subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount = 1;
    subpass.pColorAttachments = &colorRef;

    VkSubpassDependency dep{};
    dep.srcSubpass = VK_SUBPASS_EXTERNAL;
    dep.dstSubpass = 0;
    dep.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;

    VkRenderPassCreateInfo rpCi{};
    rpCi.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
    rpCi.attachmentCount = 1;
    rpCi.pAttachments = &colorAtt;
    rpCi.subpassCount = 1;
    rpCi.pSubpasses = &subpass;
    rpCi.dependencyCount = 1;
    rpCi.pDependencies = &dep;
    if (vkCreateRenderPass(device, &rpCi, nullptr, &renderPass) != VK_SUCCESS) {
        return false;
    }
    renderPassFormat = fmt;

    VkShaderModule vertMod = VK_NULL_HANDLE;
    VkShaderModule fragMod = VK_NULL_HANDLE;
    VkShaderModuleCreateInfo smCi{};
    smCi.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    smCi.codeSize = sizeof(kQuadVertSpv);
    smCi.pCode = kQuadVertSpv;
    if (vkCreateShaderModule(device, &smCi, nullptr, &vertMod) != VK_SUCCESS) return false;
    smCi.codeSize = sizeof(kQuadFragSpv);
    smCi.pCode = kQuadFragSpv;
    if (vkCreateShaderModule(device, &smCi, nullptr, &fragMod) != VK_SUCCESS) {
        vkDestroyShaderModule(device, vertMod, nullptr);
        return false;
    }

    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[0].module = vertMod;
    stages[0].pName = "main";
    stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    stages[1].module = fragMod;
    stages[1].pName = "main";

    VkPipelineVertexInputStateCreateInfo vi{};
    vi.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;

    VkPipelineInputAssemblyStateCreateInfo ia{};
    ia.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
    ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;

    VkPipelineViewportStateCreateInfo vp{};
    vp.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
    vp.viewportCount = 1;
    vp.scissorCount = 1;

    VkPipelineRasterizationStateCreateInfo rs{};
    rs.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
    rs.polygonMode = VK_POLYGON_MODE_FILL;
    rs.cullMode = VK_CULL_MODE_NONE;
    rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
    rs.lineWidth = 1.0f;

    VkPipelineMultisampleStateCreateInfo ms{};
    ms.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
    ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

    VkPipelineColorBlendAttachmentState cbAtt{};
    cbAtt.blendEnable = VK_TRUE;
    cbAtt.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
    cbAtt.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    cbAtt.colorBlendOp = VK_BLEND_OP_ADD;
    cbAtt.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
    cbAtt.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    cbAtt.alphaBlendOp = VK_BLEND_OP_ADD;
    cbAtt.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                           VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;

    VkPipelineColorBlendStateCreateInfo cb{};
    cb.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
    cb.attachmentCount = 1;
    cb.pAttachments = &cbAtt;

    VkDynamicState dynStates[2] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
    VkPipelineDynamicStateCreateInfo dyn{};
    dyn.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
    dyn.dynamicStateCount = 2;
    dyn.pDynamicStates = dynStates;

    VkGraphicsPipelineCreateInfo gpCi{};
    gpCi.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
    gpCi.stageCount = 2;
    gpCi.pStages = stages;
    gpCi.pVertexInputState = &vi;
    gpCi.pInputAssemblyState = &ia;
    gpCi.pViewportState = &vp;
    gpCi.pRasterizationState = &rs;
    gpCi.pMultisampleState = &ms;
    gpCi.pColorBlendState = &cb;
    gpCi.pDynamicState = &dyn;
    gpCi.layout = pipelineLayout;
    gpCi.renderPass = renderPass;
    gpCi.subpass = 0;

    VkResult res = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &gpCi, nullptr, &pipeline);
    vkDestroyShaderModule(device, vertMod, nullptr);
    vkDestroyShaderModule(device, fragMod, nullptr);
    return res == VK_SUCCESS;
}

bool GpuPresenter::Impl::createVkDisplayResources(DisplayTarget& t) {
    if (!t.window || t.width <= 0 || t.height <= 0) return false;

    if (t.surface == VK_NULL_HANDLE) {
        VkAndroidSurfaceCreateInfoKHR surfCi{};
        surfCi.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
        surfCi.window = t.window;
        if (pfnCreateAndroidSurfaceKHR(instance, &surfCi, nullptr, &t.surface) != VK_SUCCESS) {
            LOGE("vkCreateAndroidSurfaceKHR failed for display %d", t.displayId);
            return false;
        }
        VkBool32 supported = VK_FALSE;
        pfnGetPhysicalDeviceSurfaceSupportKHR(physDevice, graphicsQueueFamily, t.surface, &supported);
        if (!supported) {
            LOGE("Surface not supported by graphics queue on display %d", t.displayId);
            pfnDestroySurfaceKHR(instance, t.surface, nullptr);
            t.surface = VK_NULL_HANDLE;
            return false;
        }
    }

    VkSurfaceCapabilitiesKHR caps{};
    if (pfnGetPhysicalDeviceSurfaceCapabilitiesKHR(physDevice, t.surface, &caps) != VK_SUCCESS) {
        return false;
    }

    uint32_t fmtCount = 0;
    pfnGetPhysicalDeviceSurfaceFormatsKHR(physDevice, t.surface, &fmtCount, nullptr);
    if (fmtCount == 0) return false;
    std::vector<VkSurfaceFormatKHR> fmts(fmtCount);
    pfnGetPhysicalDeviceSurfaceFormatsKHR(physDevice, t.surface, &fmtCount, fmts.data());

    VkSurfaceFormatKHR chosenFmt = fmts[0];
    for (const auto& f : fmts) {
        if ((f.format == VK_FORMAT_R8G8B8A8_UNORM || f.format == VK_FORMAT_B8G8R8A8_UNORM) &&
            f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
            chosenFmt = f;
            break;
        }
    }

    VkSurfaceTransformFlagBitsKHR preTransform =
        (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
            : caps.currentTransform;

    VkExtent2D extent{};
    if (preTransform == VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR && t.width > 0 && t.height > 0) {
        extent.width = std::clamp(static_cast<uint32_t>(t.width), caps.minImageExtent.width, caps.maxImageExtent.width);
        extent.height = std::clamp(static_cast<uint32_t>(t.height), caps.minImageExtent.height, caps.maxImageExtent.height);
    } else if (caps.currentExtent.width != UINT32_MAX && caps.currentExtent.width > 0) {
        extent = caps.currentExtent;
    } else {
        extent.width = std::clamp(static_cast<uint32_t>(t.width), caps.minImageExtent.width, caps.maxImageExtent.width);
        extent.height = std::clamp(static_cast<uint32_t>(t.height), caps.minImageExtent.height, caps.maxImageExtent.height);
    }

    if (!ensureVkRenderPassAndPipeline(chosenFmt.format)) {
        return false;
    }

    uint32_t imageCount = std::max(caps.minImageCount, 2u);
    if (caps.maxImageCount > 0 && imageCount > caps.maxImageCount) {
        imageCount = caps.maxImageCount;
    }

    VkCompositeAlphaFlagBitsKHR compAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    if (!(caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)) {
        compAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    }

    VkSwapchainKHR oldSwapchain = t.swapchain;
    if (oldSwapchain != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device);
    }
    VkSwapchainCreateInfoKHR scCi{};
    scCi.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    scCi.surface = t.surface;
    scCi.minImageCount = imageCount;
    scCi.imageFormat = chosenFmt.format;
    scCi.imageColorSpace = chosenFmt.colorSpace;
    scCi.imageExtent = extent;
    scCi.imageArrayLayers = 1;
    scCi.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    scCi.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    scCi.preTransform = preTransform;
    scCi.compositeAlpha = compAlpha;
    scCi.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    scCi.clipped = VK_TRUE;
    scCi.oldSwapchain = oldSwapchain;

    VkSwapchainKHR newSwapchain = VK_NULL_HANDLE;
    VkResult scRes = pfnCreateSwapchainKHR(device, &scCi, nullptr, &newSwapchain);
    if (scRes != VK_SUCCESS &&
        caps.currentExtent.width != UINT32_MAX && caps.currentExtent.width > 0 &&
        (extent.width != caps.currentExtent.width || extent.height != caps.currentExtent.height)) {
        LOGW("Swapchain create failed (%d) for %ux%u preTransform=%u; retrying with currentExtent=%ux%u currentTransform=%u",
             scRes, extent.width, extent.height, preTransform,
             caps.currentExtent.width, caps.currentExtent.height, caps.currentTransform);
        scCi.imageExtent = caps.currentExtent;
        scCi.preTransform = caps.currentTransform;
        extent = scCi.imageExtent;
        scRes = pfnCreateSwapchainKHR(device, &scCi, nullptr, &newSwapchain);
    }
    if (scRes != VK_SUCCESS) {
        LOGE("vkCreateSwapchainKHR failed (%d) for display %d", scRes, t.displayId);
        return false;
    }
    LOGI("Swapchain created displayId=%d view=%dx%d logical=%dx%d extent=%ux%u capsExtent=%ux%u preTransform=%u currentTransform=%u",
         t.displayId, t.width, t.height, t.logicalWidth, t.logicalHeight,
         extent.width, extent.height, caps.currentExtent.width, caps.currentExtent.height,
         scCi.preTransform, caps.currentTransform);

    // Cleanup old views/framebuffers/swapchain
    for (auto fb : t.framebuffers) vkDestroyFramebuffer(device, fb, nullptr);
    t.framebuffers.clear();
    for (auto iv : t.swapchainViews) vkDestroyImageView(device, iv, nullptr);
    t.swapchainViews.clear();
    if (oldSwapchain != VK_NULL_HANDLE) {
        pfnDestroySwapchainKHR(device, oldSwapchain, nullptr);
    }

    t.swapchain = newSwapchain;
    t.swapchainFormat = chosenFmt.format;
    t.swapchainExtent = extent;

    uint32_t scImgCount = 0;
    pfnGetSwapchainImagesKHR(device, t.swapchain, &scImgCount, nullptr);
    t.swapchainImages.resize(scImgCount);
    pfnGetSwapchainImagesKHR(device, t.swapchain, &scImgCount, t.swapchainImages.data());

    t.swapchainViews.resize(scImgCount);
    t.framebuffers.resize(scImgCount);
    for (uint32_t i = 0; i < scImgCount; ++i) {
        VkImageViewCreateInfo ivCi{};
        ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        ivCi.image = t.swapchainImages[i];
        ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ivCi.format = t.swapchainFormat;
        ivCi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        if (vkCreateImageView(device, &ivCi, nullptr, &t.swapchainViews[i]) != VK_SUCCESS) {
            return false;
        }

        VkFramebufferCreateInfo fbCi{};
        fbCi.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fbCi.renderPass = renderPass;
        fbCi.attachmentCount = 1;
        fbCi.pAttachments = &t.swapchainViews[i];
        fbCi.width = t.swapchainExtent.width;
        fbCi.height = t.swapchainExtent.height;
        fbCi.layers = 1;
        if (vkCreateFramebuffer(device, &fbCi, nullptr, &t.framebuffers[i]) != VK_SUCCESS) {
            return false;
        }
    }

    for (VkSemaphore sem : t.renderFinishedSem) {
        if (sem != VK_NULL_HANDLE) vkDestroySemaphore(device, sem, nullptr);
    }
    t.renderFinishedSem.assign(scImgCount, VK_NULL_HANDLE);
    t.imagesInFlight.assign(scImgCount, VK_NULL_HANDLE);
    VkSemaphoreCreateInfo rfSemCi{};
    rfSemCi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    for (uint32_t i = 0; i < scImgCount; ++i) {
        if (vkCreateSemaphore(device, &rfSemCi, nullptr, &t.renderFinishedSem[i]) != VK_SUCCESS) {
            return false;
        }
    }

    if (t.cmdPool == VK_NULL_HANDLE) {
        VkCommandPoolCreateInfo cpCi{};
        cpCi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        cpCi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        cpCi.queueFamilyIndex = graphicsQueueFamily;
        if (vkCreateCommandPool(device, &cpCi, nullptr, &t.cmdPool) != VK_SUCCESS) return false;

        t.cmdBufs.resize(kMaxFramesInFlight);
        VkCommandBufferAllocateInfo cbAi{};
        cbAi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        cbAi.commandPool = t.cmdPool;
        cbAi.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cbAi.commandBufferCount = kMaxFramesInFlight;
        if (vkAllocateCommandBuffers(device, &cbAi, t.cmdBufs.data()) != VK_SUCCESS) return false;

        VkSemaphoreCreateInfo sCi{};
        sCi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        VkFenceCreateInfo fCi{};
        fCi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        fCi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
        for (uint32_t i = 0; i < kMaxFramesInFlight; ++i) {
            vkCreateSemaphore(device, &sCi, nullptr, &t.imageAvailableSem[i]);
            vkCreateFence(device, &fCi, nullptr, &t.inFlightFence[i]);
        }
    }

    t.needsRecreate = false;
    return true;
}

void GpuPresenter::Impl::destroyVkDisplayResources(DisplayTarget& t) {
    if (device != VK_NULL_HANDLE) {
        std::lock_guard<std::mutex> qlk(queueMutex);
        vkDeviceWaitIdle(device);
    }
    for (uint32_t i = 0; i < kMaxFramesInFlight; ++i) {
        if (t.inFlightFence[i] != VK_NULL_HANDLE) vkDestroyFence(device, t.inFlightFence[i], nullptr);
        if (t.imageAvailableSem[i] != VK_NULL_HANDLE) vkDestroySemaphore(device, t.imageAvailableSem[i], nullptr);
        t.inFlightFence[i] = VK_NULL_HANDLE;
        t.imageAvailableSem[i] = VK_NULL_HANDLE;
    }
    for (VkSemaphore sem : t.renderFinishedSem) {
        if (sem != VK_NULL_HANDLE) vkDestroySemaphore(device, sem, nullptr);
    }
    t.renderFinishedSem.clear();
    t.imagesInFlight.clear();
    if (t.cmdPool != VK_NULL_HANDLE) {
        vkDestroyCommandPool(device, t.cmdPool, nullptr);
        t.cmdPool = VK_NULL_HANDLE;
        t.cmdBufs.clear();
    }
    for (auto fb : t.framebuffers) vkDestroyFramebuffer(device, fb, nullptr);
    t.framebuffers.clear();
    for (auto iv : t.swapchainViews) vkDestroyImageView(device, iv, nullptr);
    t.swapchainViews.clear();
    t.swapchainImages.clear();
    if (t.swapchain != VK_NULL_HANDLE) {
        pfnDestroySwapchainKHR(device, t.swapchain, nullptr);
        t.swapchain = VK_NULL_HANDLE;
    }
    if (t.surface != VK_NULL_HANDLE) {
        pfnDestroySurfaceKHR(instance, t.surface, nullptr);
        t.surface = VK_NULL_HANDLE;
    }
}

void GpuPresenter::Impl::destroyVkCachedTexture(VkCachedTexture& tex) {
    if (tex.descSet != VK_NULL_HANDLE && descPool != VK_NULL_HANDLE) {
        vkFreeDescriptorSets(device, descPool, 1, &tex.descSet);
        tex.descSet = VK_NULL_HANDLE;
    }
    if (tex.view != VK_NULL_HANDLE) vkDestroyImageView(device, tex.view, nullptr);
    if (tex.image != VK_NULL_HANDLE) vkDestroyImage(device, tex.image, nullptr);
    if (tex.memory != VK_NULL_HANDLE) vkFreeMemory(device, tex.memory, nullptr);
    if (tex.stagingMapped && tex.stagingMem != VK_NULL_HANDLE) {
        vkUnmapMemory(device, tex.stagingMem);
    }
    if (tex.stagingBuf != VK_NULL_HANDLE) vkDestroyBuffer(device, tex.stagingBuf, nullptr);
    if (tex.stagingMem != VK_NULL_HANDLE) vkFreeMemory(device, tex.stagingMem, nullptr);
    if (tex.ahb) {
        AHardwareBuffer_release(tex.ahb);
    }
    tex = {};
}

void GpuPresenter::Impl::evictVkCacheIfNeeded() {
    if (vkCache.size() <= kMaxCachedTextures) return;
    // Safe idle wait before evicting oldest unused textures
    vkQueueWaitIdle(graphicsQueue);
    while (vkCache.size() > kMaxCachedTextures) {
        auto oldest = vkCache.begin();
        for (auto it = vkCache.begin(); it != vkCache.end(); ++it) {
            if (it->second.lastUsedFrame < oldest->second.lastUsedFrame) {
                oldest = it;
            }
        }
        destroyVkCachedTexture(oldest->second);
        vkCache.erase(oldest);
    }
}

VkCachedTexture* GpuPresenter::Impl::getOrUpdateVkAhbTexture(const CompositeLayer& layer) {
    if (!layer.ahb) return nullptr;
    uint64_t key = layer.bufferId ? layer.bufferId : reinterpret_cast<uint64_t>(layer.ahb);
    auto it = vkCache.find(key);
    if (it != vkCache.end() && it->second.isAhb && it->second.ahb == layer.ahb) {
        it->second.lastUsedFrame = frameCounter;
        return &it->second;
    }
    if (it != vkCache.end()) {
        vkQueueWaitIdle(graphicsQueue);
        destroyVkCachedTexture(it->second);
        vkCache.erase(it);
    }
    evictVkCacheIfNeeded();

    AHardwareBuffer_Desc ahbDesc{};
    AHardwareBuffer_describe(layer.ahb, &ahbDesc);

    VkAndroidHardwareBufferFormatPropertiesANDROID ahbFmtProps{};
    ahbFmtProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;

    VkAndroidHardwareBufferPropertiesANDROID ahbProps{};
    ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    ahbProps.pNext = &ahbFmtProps;

    if (pfnGetAhbProps(device, layer.ahb, &ahbProps) != VK_SUCCESS) {
        LOGE("vkGetAndroidHardwareBufferPropertiesANDROID failed");
        return nullptr;
    }

    VkFormat vkFmt = (ahbFmtProps.format != VK_FORMAT_UNDEFINED) ? ahbFmtProps.format : VK_FORMAT_R8G8B8A8_UNORM;

    VkExternalMemoryImageCreateInfo extImgCi{};
    extImgCi.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    extImgCi.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

    VkImageCreateInfo imgCi{};
    imgCi.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imgCi.pNext = &extImgCi;
    imgCi.imageType = VK_IMAGE_TYPE_2D;
    imgCi.format = vkFmt;
    imgCi.extent = {ahbDesc.width, ahbDesc.height, 1};
    imgCi.mipLevels = 1;
    imgCi.arrayLayers = 1;
    imgCi.samples = VK_SAMPLE_COUNT_1_BIT;
    imgCi.tiling = VK_IMAGE_TILING_OPTIMAL;
    imgCi.usage = VK_IMAGE_USAGE_SAMPLED_BIT;
    imgCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imgCi.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkCachedTexture tex{};
    tex.key = key;
    tex.lastUsedFrame = frameCounter;
    tex.isAhb = true;
    tex.ahb = layer.ahb;
    AHardwareBuffer_acquire(tex.ahb);
    tex.width = ahbDesc.width;
    tex.height = ahbDesc.height;
    tex.format = vkFmt;

    if (vkCreateImage(device, &imgCi, nullptr, &tex.image) != VK_SUCCESS) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }

    uint32_t memTypeIdx = findMemoryType(memProps, ahbProps.memoryTypeBits, 0);
    if (memTypeIdx == UINT32_MAX) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }

    VkMemoryDedicatedAllocateInfo dedAlloc{};
    dedAlloc.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    dedAlloc.image = tex.image;

    VkImportAndroidHardwareBufferInfoANDROID impAhb{};
    impAhb.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
    impAhb.pNext = &dedAlloc;
    impAhb.buffer = layer.ahb;

    VkMemoryAllocateInfo memAi{};
    memAi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    memAi.pNext = &impAhb;
    memAi.allocationSize = ahbProps.allocationSize;
    memAi.memoryTypeIndex = memTypeIdx;

    if (vkAllocateMemory(device, &memAi, nullptr, &tex.memory) != VK_SUCCESS) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }
    if (vkBindImageMemory(device, tex.image, tex.memory, 0) != VK_SUCCESS) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }

    VkImageViewCreateInfo ivCi{};
    ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivCi.image = tex.image;
    ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ivCi.format = vkFmt;
    ivCi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (vkCreateImageView(device, &ivCi, nullptr, &tex.view) != VK_SUCCESS) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }

    VkDescriptorSetAllocateInfo dsAi{};
    dsAi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsAi.descriptorPool = descPool;
    dsAi.descriptorSetCount = 1;
    dsAi.pSetLayouts = &descSetLayout;
    if (vkAllocateDescriptorSets(device, &dsAi, &tex.descSet) != VK_SUCCESS) {
        destroyVkCachedTexture(tex);
        return nullptr;
    }

    VkDescriptorImageInfo diInfo{};
    diInfo.sampler = linearSampler;
    diInfo.imageView = tex.view;
    diInfo.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

    VkWriteDescriptorSet wds{};
    wds.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    wds.dstSet = tex.descSet;
    wds.dstBinding = 0;
    wds.descriptorCount = 1;
    wds.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    wds.pImageInfo = &diInfo;
    vkUpdateDescriptorSets(device, 1, &wds, 0, nullptr);

    auto [insIt, _] = vkCache.emplace(key, tex);
    return &insIt->second;
}

bool GpuPresenter::Impl::shmLayerNeedsUpload(const CompositeLayer& layer) const {
    if (!layer.shmPixels || layer.shmWidth == 0 || layer.shmHeight == 0) return false;
    uint64_t key = layer.bufferId ? layer.bufferId : (0x8000000000000000ULL | reinterpret_cast<uint64_t>(layer.shmPixels));
    auto it = vkCache.find(key);
    if (it == vkCache.end()) return true;
    const VkCachedTexture& tex = it->second;
    size_t uploadBytes = static_cast<size_t>(layer.shmWidth) * 4u * static_cast<size_t>(layer.shmHeight);
    if (tex.isAhb || tex.width != layer.shmWidth || tex.height != layer.shmHeight ||
        tex.stagingSize < uploadBytes || tex.currentLayout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        return true;
    }
    if (layer.shmGeneration == 0 || tex.uploadedGeneration != layer.shmGeneration) {
        return true;
    }
    return false;
}

VkCachedTexture* GpuPresenter::Impl::getOrUpdateVkShmTexture(const CompositeLayer& layer, VkCommandBuffer cmd) {
    if (!layer.shmPixels || layer.shmWidth == 0 || layer.shmHeight == 0) return nullptr;
    uint64_t key = layer.bufferId ? layer.bufferId : (0x8000000000000000ULL | reinterpret_cast<uint64_t>(layer.shmPixels));
    size_t rowBytes = static_cast<size_t>(layer.shmWidth) * 4u;
    size_t uploadBytes = rowBytes * static_cast<size_t>(layer.shmHeight);

    auto it = vkCache.find(key);
    if (it != vkCache.end()) {
        if (!it->second.isAhb &&
            it->second.width == layer.shmWidth &&
            it->second.height == layer.shmHeight &&
            it->second.stagingSize >= uploadBytes &&
            layer.shmGeneration != 0 &&
            it->second.uploadedGeneration == layer.shmGeneration &&
            it->second.currentLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            it->second.lastUsedFrame = frameCounter;
            return &it->second;
        }
        if (it->second.isAhb || it->second.width != layer.shmWidth || it->second.height != layer.shmHeight ||
            it->second.stagingSize < uploadBytes) {
            vkQueueWaitIdle(graphicsQueue);
            destroyVkCachedTexture(it->second);
            vkCache.erase(it);
        }
    }

    it = vkCache.find(key);
    if (it == vkCache.end()) {
        evictVkCacheIfNeeded();
        VkCachedTexture tex{};
        tex.key = key;
        tex.isAhb = false;
        tex.width = layer.shmWidth;
        tex.height = layer.shmHeight;
        tex.format = VK_FORMAT_R8G8B8A8_UNORM;
        tex.stagingSize = uploadBytes;

        VkImageCreateInfo imgCi{};
        imgCi.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        imgCi.imageType = VK_IMAGE_TYPE_2D;
        imgCi.format = tex.format;
        imgCi.extent = {tex.width, tex.height, 1};
        imgCi.mipLevels = 1;
        imgCi.arrayLayers = 1;
        imgCi.samples = VK_SAMPLE_COUNT_1_BIT;
        imgCi.tiling = VK_IMAGE_TILING_OPTIMAL;
        imgCi.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        imgCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        imgCi.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vkCreateImage(device, &imgCi, nullptr, &tex.image) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }
        VkMemoryRequirements imgReq{};
        vkGetImageMemoryRequirements(device, tex.image, &imgReq);
        uint32_t imgMemType = findMemoryType(memProps, imgReq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (imgMemType == UINT32_MAX) {
            imgMemType = findMemoryType(memProps, imgReq.memoryTypeBits, 0);
        }
        VkMemoryAllocateInfo imgAlloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, imgReq.size, imgMemType};
        if (vkAllocateMemory(device, &imgAlloc, nullptr, &tex.memory) != VK_SUCCESS ||
            vkBindImageMemory(device, tex.image, tex.memory, 0) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }

        VkImageViewCreateInfo ivCi{};
        ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        ivCi.image = tex.image;
        ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ivCi.format = tex.format;
        ivCi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        if (vkCreateImageView(device, &ivCi, nullptr, &tex.view) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }

        VkBufferCreateInfo bufCi{};
        bufCi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bufCi.size = uploadBytes;
        bufCi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        bufCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vkCreateBuffer(device, &bufCi, nullptr, &tex.stagingBuf) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }
        VkMemoryRequirements bufReq{};
        vkGetBufferMemoryRequirements(device, tex.stagingBuf, &bufReq);
        uint32_t bufMemType = findMemoryType(
            memProps, bufReq.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bufMemType == UINT32_MAX) {
            bufMemType = findMemoryType(memProps, bufReq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
        }
        tex.stagingCoherent = (bufMemType != UINT32_MAX) &&
                              ((memProps.memoryTypes[bufMemType].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0);
        VkMemoryAllocateInfo bufAlloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, bufReq.size, bufMemType};
        if (vkAllocateMemory(device, &bufAlloc, nullptr, &tex.stagingMem) != VK_SUCCESS ||
            vkBindBufferMemory(device, tex.stagingBuf, tex.stagingMem, 0) != VK_SUCCESS ||
            vkMapMemory(device, tex.stagingMem, 0, uploadBytes, 0, &tex.stagingMapped) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }

        VkDescriptorSetAllocateInfo dsAi{};
        dsAi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsAi.descriptorPool = descPool;
        dsAi.descriptorSetCount = 1;
        dsAi.pSetLayouts = &descSetLayout;
        if (vkAllocateDescriptorSets(device, &dsAi, &tex.descSet) != VK_SUCCESS) {
            destroyVkCachedTexture(tex);
            return nullptr;
        }

        VkDescriptorImageInfo diInfo{linearSampler, tex.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet wds{};
        wds.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        wds.dstSet = tex.descSet;
        wds.dstBinding = 0;
        wds.descriptorCount = 1;
        wds.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        wds.pImageInfo = &diInfo;
        vkUpdateDescriptorSets(device, 1, &wds, 0, nullptr);

        auto [insIt, _] = vkCache.emplace(key, tex);
        it = insIt;
    }

    VkCachedTexture& tex = it->second;
    tex.lastUsedFrame = frameCounter;

    // Copy wl_shm rows into GPU staging buffer (preserving stride safely)
    const uint8_t* src = static_cast<const uint8_t*>(layer.shmPixels);
    uint8_t* dst = static_cast<uint8_t*>(tex.stagingMapped);
    uint32_t stride = layer.shmStride >= rowBytes ? layer.shmStride : static_cast<uint32_t>(rowBytes);
    if (stride == rowBytes) {
        std::memcpy(dst, src, uploadBytes);
    } else {
        for (uint32_t y = 0; y < layer.shmHeight; ++y) {
            std::memcpy(dst + y * rowBytes, src + y * stride, rowBytes);
        }
    }
    if (!tex.stagingCoherent && tex.stagingMem != VK_NULL_HANDLE) {
        VkMappedMemoryRange rng{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, tex.stagingMem, 0, VK_WHOLE_SIZE};
        vkFlushMappedMemoryRanges(device, 1, &rng);
    }

    VkImageMemoryBarrier toTransfer{};
    toTransfer.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    toTransfer.srcAccessMask = (tex.currentLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                               ? VK_ACCESS_SHADER_READ_BIT
                               : 0;
    toTransfer.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    toTransfer.oldLayout = tex.currentLayout;
    toTransfer.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    toTransfer.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toTransfer.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toTransfer.image = tex.image;
    toTransfer.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &toTransfer);

    VkBufferImageCopy region{};
    region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.imageExtent = {tex.width, tex.height, 1};
    vkCmdCopyBufferToImage(cmd, tex.stagingBuf, tex.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

    VkImageMemoryBarrier toSample{};
    toSample.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    toSample.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    toSample.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    toSample.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    toSample.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    toSample.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toSample.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toSample.image = tex.image;
    toSample.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd,
                         VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &toSample);
    tex.currentLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    tex.uploadedGeneration = layer.shmGeneration;

    return &tex;
}

bool GpuPresenter::Impl::compositeVulkan(DisplayTarget& t, const std::vector<CompositeLayer>& layers) {
    if (!t.window) return false;
    if (t.swapchain == VK_NULL_HANDLE || t.needsRecreate) {
        std::lock_guard<std::mutex> qlk(queueMutex);
        if (!createVkDisplayResources(t)) return false;
    }

    uint32_t fi = t.currentFrame;
    if (vkWaitForFences(device, 1, &t.inFlightFence[fi], VK_TRUE, UINT64_MAX) != VK_SUCCESS) {
        return false;
    }

    uint32_t imgIdx = 0;
    VkResult acq = pfnAcquireNextImageKHR(device, t.swapchain, UINT64_MAX, t.imageAvailableSem[fi], VK_NULL_HANDLE, &imgIdx);
    if (acq == VK_ERROR_OUT_OF_DATE_KHR) {
        t.needsRecreate = true;
        std::lock_guard<std::mutex> qlk(queueMutex);
        return createVkDisplayResources(t);
    }
    if (acq != VK_SUCCESS && acq != VK_SUBOPTIMAL_KHR) {
        return false;
    }

    if (imgIdx < t.imagesInFlight.size() && t.imagesInFlight[imgIdx] != VK_NULL_HANDLE) {
        vkWaitForFences(device, 1, &t.imagesInFlight[imgIdx], VK_TRUE, UINT64_MAX);
    }

    auto resetAcquiredSem = [&]() {
        vkDeviceWaitIdle(device);
        if (t.imageAvailableSem[fi] != VK_NULL_HANDLE) {
            vkDestroySemaphore(device, t.imageAvailableSem[fi], nullptr);
            VkSemaphoreCreateInfo sCi{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, nullptr, 0};
            vkCreateSemaphore(device, &sCi, nullptr, &t.imageAvailableSem[fi]);
        }
        t.needsRecreate = true;
    };

    VkCommandBuffer cmd = t.cmdBufs[fi];
    if (vkResetCommandBuffer(cmd, 0) != VK_SUCCESS) {
        std::lock_guard<std::mutex> qlk(queueMutex);
        resetAcquiredSem();
        return false;
    }

    VkCommandBufferBeginInfo beg{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};
    if (vkBeginCommandBuffer(cmd, &beg) != VK_SUCCESS) {
        std::lock_guard<std::mutex> qlk(queueMutex);
        resetAcquiredSem();
        return false;
    }

    std::lock_guard<std::mutex> qlk(queueMutex);
    ++frameCounter;

    // Ensure no earlier in-flight frame is still reading shared SHM staging buffers or images
    bool anyShmUpload = false;
    for (const auto& layer : layers) {
        if (!layer.ahb && layer.shmPixels && shmLayerNeedsUpload(layer)) {
            anyShmUpload = true;
            break;
        }
    }
    if (anyShmUpload) {
        vkWaitForFences(device, kMaxFramesInFlight, t.inFlightFence, VK_TRUE, UINT64_MAX);
    }

    // Prepare layer textures & upload SHM textures before starting the render pass
    struct DrawItem {
        VkCachedTexture* tex;
        QuadPushConstants pc;
    };
    std::vector<DrawItem> drawItems;
    drawItems.reserve(layers.size());

    float targetW = static_cast<float>(t.swapchainExtent.width);
    float targetH = static_cast<float>(t.swapchainExtent.height);
    float logicalW = static_cast<float>(t.logicalWidth > 0 ? t.logicalWidth : t.width);
    float logicalH = static_cast<float>(t.logicalHeight > 0 ? t.logicalHeight : t.height);
    float baseScaleX = targetW / std::max(1.0f, logicalW);
    float baseScaleY = targetH / std::max(1.0f, logicalH);

    for (const auto& layer : layers) {
        VkCachedTexture* tex = nullptr;
        bool bgraSwap = false;
        if (layer.ahb) {
            tex = getOrUpdateVkAhbTexture(layer);
            if (tex && tex->currentLayout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                VkImageMemoryBarrier barrier{};
                barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                barrier.srcAccessMask = 0;
                barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
                barrier.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                barrier.image = tex->image;
                barrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
                vkCmdPipelineBarrier(cmd,
                                     VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                                     VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                                     0, 0, nullptr, 0, nullptr, 1, &barrier);
                tex->currentLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            }
        } else if (layer.shmPixels) {
            tex = getOrUpdateVkShmTexture(layer, cmd);
            bgraSwap = true; // wl_shm ARGB8888/XRGB8888 is BGRA byte order on little-endian ARM64
        }
        if (!tex) continue;

        float sx0 = (layer.x * baseScaleX) * t.scale + t.panX;
        float sy0 = (layer.y * baseScaleY) * t.scale + t.panY;
        float sx1 = ((layer.x + layer.w) * baseScaleX) * t.scale + t.panX;
        float sy1 = ((layer.y + layer.h) * baseScaleY) * t.scale + t.panY;

        QuadPushConstants pc{};
        pc.dstRect[0] = (sx0 / targetW) * 2.0f - 1.0f;
        pc.dstRect[1] = (sy0 / targetH) * 2.0f - 1.0f;
        pc.dstRect[2] = (sx1 / targetW) * 2.0f - 1.0f;
        pc.dstRect[3] = (sy1 / targetH) * 2.0f - 1.0f;
        pc.srcRect[0] = 0.0f;
        pc.srcRect[1] = 0.0f;
        pc.srcRect[2] = 1.0f;
        pc.srcRect[3] = 1.0f;
        pc.tint[0] = layer.alpha;
        pc.tint[1] = layer.opaque ? 1.0f : 0.0f;
        pc.tint[2] = bgraSwap ? 1.0f : 0.0f;
        pc.tint[3] = 0.0f;
        drawItems.push_back({tex, pc});
    }

    VkClearValue clearVal{};
    clearVal.color = {{0.07f, 0.08f, 0.11f, 1.0f}};

    VkRenderPassBeginInfo rpBeg{};
    rpBeg.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
    rpBeg.renderPass = renderPass;
    rpBeg.framebuffer = t.framebuffers[imgIdx];
    rpBeg.renderArea = {{0, 0}, t.swapchainExtent};
    rpBeg.clearValueCount = 1;
    rpBeg.pClearValues = &clearVal;

    vkCmdBeginRenderPass(cmd, &rpBeg, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);

    VkViewport viewport{0.0f, 0.0f, targetW, targetH, 0.0f, 1.0f};
    VkRect2D scissor{{0, 0}, t.swapchainExtent};
    vkCmdSetViewport(cmd, 0, 1, &viewport);
    vkCmdSetScissor(cmd, 0, 1, &scissor);

    for (const auto& item : drawItems) {
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, 1, &item.tex->descSet, 0, nullptr);
        vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
                           0, sizeof(QuadPushConstants), &item.pc);
        vkCmdDraw(cmd, 4, 1, 0, 0);
    }

    vkCmdEndRenderPass(cmd);
    if (vkEndCommandBuffer(cmd) != VK_SUCCESS) {
        resetAcquiredSem();
        return false;
    }

    if (vkResetFences(device, 1, &t.inFlightFence[fi]) != VK_SUCCESS) {
        resetAcquiredSem();
        return false;
    }

    VkSemaphore renderFinished = (imgIdx < t.renderFinishedSem.size()) ? t.renderFinishedSem[imgIdx] : VK_NULL_HANDLE;
    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo sub{};
    sub.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    sub.waitSemaphoreCount = 1;
    sub.pWaitSemaphores = &t.imageAvailableSem[fi];
    sub.pWaitDstStageMask = &waitStage;
    sub.commandBufferCount = 1;
    sub.pCommandBuffers = &cmd;
    sub.signalSemaphoreCount = renderFinished != VK_NULL_HANDLE ? 1u : 0u;
    sub.pSignalSemaphores = renderFinished != VK_NULL_HANDLE ? &renderFinished : nullptr;

    VkResult subRes = vkQueueSubmit(graphicsQueue, 1, &sub, t.inFlightFence[fi]);
    if (subRes != VK_SUCCESS) {
        LOGE("compositeVulkan: vkQueueSubmit failed (%d); restoring signaled fence", subRes);
        vkDestroyFence(device, t.inFlightFence[fi], nullptr);
        t.inFlightFence[fi] = VK_NULL_HANDLE;
        VkFenceCreateInfo fCi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, VK_FENCE_CREATE_SIGNALED_BIT};
        vkCreateFence(device, &fCi, nullptr, &t.inFlightFence[fi]);
        resetAcquiredSem();
        return false;
    }

    if (imgIdx < t.imagesInFlight.size()) {
        t.imagesInFlight[imgIdx] = t.inFlightFence[fi];
    }

    VkPresentInfoKHR pres{};
    pres.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
    pres.waitSemaphoreCount = renderFinished != VK_NULL_HANDLE ? 1u : 0u;
    pres.pWaitSemaphores = renderFinished != VK_NULL_HANDLE ? &renderFinished : nullptr;
    pres.swapchainCount = 1;
    pres.pSwapchains = &t.swapchain;
    pres.pImageIndices = &imgIdx;

    VkResult presRes = pfnQueuePresentKHR(graphicsQueue, &pres);
    if (presRes == VK_ERROR_OUT_OF_DATE_KHR) {
        t.needsRecreate = true;
    } else if (presRes == VK_SUBOPTIMAL_KHR &&
               (t.swapchainExtent.width != static_cast<uint32_t>(t.width) ||
                t.swapchainExtent.height != static_cast<uint32_t>(t.height))) {
        t.needsRecreate = true;
    }

    t.currentFrame = (t.currentFrame + 1) % kMaxFramesInFlight;
    return presRes == VK_SUCCESS || presRes == VK_SUBOPTIMAL_KHR;
}

void GpuPresenter::Impl::shutdownVulkan() {
    if (device != VK_NULL_HANDLE) {
        std::lock_guard<std::mutex> qlk(queueMutex);
        vkDeviceWaitIdle(device);
        for (auto& [_, tex] : vkCache) {
            destroyVkCachedTexture(tex);
        }
        vkCache.clear();
        if (uploadFence != VK_NULL_HANDLE) vkDestroyFence(device, uploadFence, nullptr);
        if (uploadCmdPool != VK_NULL_HANDLE) vkDestroyCommandPool(device, uploadCmdPool, nullptr);
        if (descPool != VK_NULL_HANDLE) vkDestroyDescriptorPool(device, descPool, nullptr);
        if (pipeline != VK_NULL_HANDLE) vkDestroyPipeline(device, pipeline, nullptr);
        if (renderPass != VK_NULL_HANDLE) vkDestroyRenderPass(device, renderPass, nullptr);
        if (pipelineLayout != VK_NULL_HANDLE) vkDestroyPipelineLayout(device, pipelineLayout, nullptr);
        if (descSetLayout != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device, descSetLayout, nullptr);
        if (linearSampler != VK_NULL_HANDLE) vkDestroySampler(device, linearSampler, nullptr);
        vkDestroyDevice(device, nullptr);
    }
    uploadFence = VK_NULL_HANDLE;
    uploadCmdPool = VK_NULL_HANDLE;
    uploadCmdBuf = VK_NULL_HANDLE;
    descPool = VK_NULL_HANDLE;
    pipeline = VK_NULL_HANDLE;
    renderPass = VK_NULL_HANDLE;
    pipelineLayout = VK_NULL_HANDLE;
    descSetLayout = VK_NULL_HANDLE;
    linearSampler = VK_NULL_HANDLE;
    device = VK_NULL_HANDLE;
    physDevice = VK_NULL_HANDLE;
    graphicsQueue = VK_NULL_HANDLE;
    enabledDeviceExts.clear();
    imagelessFramebufferEnabled = false;
    dynamicRenderingEnabled = false;
    timelineSemaphoreEnabled = false;
    synchronization2Enabled = false;
    scalarBlockLayoutEnabled = false;
    shaderDrawParametersEnabled = false;
    storage8BitEnabled = false;
    storage16BitEnabled = false;
    uniformBufferStandardLayoutEnabled = false;
    separateDepthStencilLayoutsEnabled = false;
    samplerYcbcrConversionEnabled = false;
    if (instance != VK_NULL_HANDLE) {
        vkDestroyInstance(instance, nullptr);
        instance = VK_NULL_HANDLE;
    }
}

bool GpuPresenter::Impl::initGles32() {
    eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (eglDisplay == EGL_NO_DISPLAY) {
        errorMsg += "; EGL: eglGetDisplay failed";
        return false;
    }
    EGLint maj = 0, min = 0;
    if (!eglInitialize(eglDisplay, &maj, &min)) {
        errorMsg += "; EGL: eglInitialize failed";
        eglDisplay = EGL_NO_DISPLAY;
        return false;
    }

    const char* eglExts = eglQueryString(eglDisplay, EGL_EXTENSIONS);
    if (!eglExts ||
        !std::strstr(eglExts, "EGL_ANDROID_get_native_client_buffer") ||
        !std::strstr(eglExts, "EGL_KHR_image_base")) {
        errorMsg += "; EGL: missing EGL_ANDROID_get_native_client_buffer or EGL_KHR_image_base";
        shutdownGles32();
        return false;
    }

    pfnEglGetNativeClientBufferANDROID = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    pfnEglCreateImageKHR = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
        eglGetProcAddress("eglCreateImageKHR"));
    pfnEglDestroyImageKHR = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
        eglGetProcAddress("eglDestroyImageKHR"));
    pfnGlEGLImageTargetTexture2DOES = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));

    if (!pfnEglGetNativeClientBufferANDROID || !pfnEglCreateImageKHR ||
        !pfnEglDestroyImageKHR || !pfnGlEGLImageTargetTexture2DOES) {
        errorMsg += "; EGL: failed to resolve AHB/EGLImage proc addresses";
        shutdownGles32();
        return false;
    }

    const EGLint cfgAttribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    EGLint numCfg = 0;
    if (!eglChooseConfig(eglDisplay, cfgAttribs, &eglConfig, 1, &numCfg) || numCfg < 1) {
        errorMsg += "; EGL: no GLES3 config found";
        shutdownGles32();
        return false;
    }

    const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    eglContext = eglCreateContext(eglDisplay, eglConfig, EGL_NO_CONTEXT, ctxAttribs);
    if (eglContext == EGL_NO_CONTEXT) {
        errorMsg += "; EGL: eglCreateContext(GLES3) failed";
        shutdownGles32();
        return false;
    }

    const EGLint pbAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    eglDummySurface = eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs);
    if (eglDummySurface == EGL_NO_SURFACE ||
        !eglMakeCurrent(eglDisplay, eglDummySurface, eglDummySurface, eglContext)) {
        errorMsg += "; EGL: failed to make context current";
        shutdownGles32();
        return false;
    }

    const char* glVendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
    const char* glRenderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const char* glVersion = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    std::string rendStr = glRenderer ? glRenderer : "";
    std::string verStr = glVersion ? glVersion : "";

    if (isSoftwareDeviceName(rendStr)) {
        errorMsg += "; EGL: rejected software GL renderer (" + rendStr + ")";
        shutdownGles32();
        return false;
    }
    if (verStr.find("OpenGL ES 3.") == std::string::npos) {
        errorMsg += "; EGL: OpenGL ES 3.x required, got " + verStr;
        shutdownGles32();
        return false;
    }

    auto compileShader = [](GLenum type, const char* src) -> GLuint {
        GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &src, nullptr);
        glCompileShader(s);
        GLint ok = 0;
        glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            glDeleteShader(s);
            return 0;
        }
        return s;
    };
    GLuint vs = compileShader(GL_VERTEX_SHADER, kGlesVertSrc);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, kGlesFragSrc);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        errorMsg += "; GLES32: shader compile failed";
        shutdownGles32();
        return false;
    }
    glProgram = glCreateProgram();
    glAttachShader(glProgram, vs);
    glAttachShader(glProgram, fs);
    glLinkProgram(glProgram);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint linked = 0;
    glGetProgramiv(glProgram, GL_LINK_STATUS, &linked);
    if (!linked) {
        errorMsg += "; GLES32: program link failed";
        shutdownGles32();
        return false;
    }

    glGenVertexArrays(1, &glVao);
    glLocDstRect = glGetUniformLocation(glProgram, "uDstRect");
    glLocSrcRect = glGetUniformLocation(glProgram, "uSrcRect");
    glLocTint = glGetUniformLocation(glProgram, "uTint");
    glLocTex = glGetUniformLocation(glProgram, "uTex");
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    vendor = glVendor ? glVendor : "Unknown";
    deviceName = rendStr;
    driverInfo = verStr;
    backend = GpuBackendType::GLES32;
    errorMsg.clear();
    LOGI("Initialized hardware GLES3.2 presenter: vendor=%s device=%s %s",
         vendor.c_str(), deviceName.c_str(), driverInfo.c_str());
    return true;
}

bool GpuPresenter::Impl::createGlDisplayResources(DisplayTarget& t) {
    if (!t.window || eglDisplay == EGL_NO_DISPLAY) return false;
    std::lock_guard<std::mutex> lk(eglMutex);
    if (t.eglSurface != EGL_NO_SURFACE) {
        eglDestroySurface(eglDisplay, t.eglSurface);
        t.eglSurface = EGL_NO_SURFACE;
    }
    t.eglSurface = eglCreateWindowSurface(eglDisplay, eglConfig, t.window, nullptr);
    return t.eglSurface != EGL_NO_SURFACE;
}

void GpuPresenter::Impl::destroyGlDisplayResources(DisplayTarget& t) {
    std::lock_guard<std::mutex> lk(eglMutex);
    if (t.eglSurface != EGL_NO_SURFACE && eglDisplay != EGL_NO_DISPLAY) {
        eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(eglDisplay, t.eglSurface);
        t.eglSurface = EGL_NO_SURFACE;
    }
}

void GpuPresenter::Impl::destroyGlCachedTexture(GlCachedTexture& tex) {
    if (tex.texId) {
        glDeleteTextures(1, &tex.texId);
        tex.texId = 0;
    }
    if (tex.eglImage != EGL_NO_IMAGE_KHR && eglDisplay != EGL_NO_DISPLAY) {
        pfnEglDestroyImageKHR(eglDisplay, tex.eglImage);
        tex.eglImage = EGL_NO_IMAGE_KHR;
    }
    if (tex.ahb) {
        AHardwareBuffer_release(tex.ahb);
        tex.ahb = nullptr;
    }
}

void GpuPresenter::Impl::evictGlCacheIfNeeded() {
    while (glCache.size() > kMaxCachedTextures) {
        auto oldest = glCache.begin();
        for (auto it = glCache.begin(); it != glCache.end(); ++it) {
            if (it->second.lastUsedFrame < oldest->second.lastUsedFrame) {
                oldest = it;
            }
        }
        destroyGlCachedTexture(oldest->second);
        glCache.erase(oldest);
    }
}

GlCachedTexture* GpuPresenter::Impl::getOrUpdateGlAhbTexture(const CompositeLayer& layer) {
    if (!layer.ahb) return nullptr;
    uint64_t key = layer.bufferId ? layer.bufferId : reinterpret_cast<uint64_t>(layer.ahb);
    auto it = glCache.find(key);
    if (it != glCache.end() && it->second.isAhb && it->second.ahb == layer.ahb) {
        it->second.lastUsedFrame = frameCounter;
        return &it->second;
    }
    if (it != glCache.end()) {
        destroyGlCachedTexture(it->second);
        glCache.erase(it);
    }
    evictGlCacheIfNeeded();

    EGLClientBuffer clientBuf = pfnEglGetNativeClientBufferANDROID(layer.ahb);
    if (!clientBuf) return nullptr;
    const EGLint imgAttribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR eglImg = pfnEglCreateImageKHR(eglDisplay, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuf, imgAttribs);
    if (eglImg == EGL_NO_IMAGE_KHR) return nullptr;

    GLuint texId = 0;
    glGenTextures(1, &texId);
    glBindTexture(GL_TEXTURE_2D, texId);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    pfnGlEGLImageTargetTexture2DOES(GL_TEXTURE_2D, eglImg);

    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(layer.ahb, &desc);

    GlCachedTexture tex{};
    tex.key = key;
    tex.lastUsedFrame = frameCounter;
    tex.isAhb = true;
    tex.ahb = layer.ahb;
    AHardwareBuffer_acquire(tex.ahb);
    tex.eglImage = eglImg;
    tex.texId = texId;
    tex.width = desc.width;
    tex.height = desc.height;
    auto [insIt, _] = glCache.emplace(key, tex);
    return &insIt->second;
}

GlCachedTexture* GpuPresenter::Impl::getOrUpdateGlShmTexture(const CompositeLayer& layer) {
    if (!layer.shmPixels || layer.shmWidth == 0 || layer.shmHeight == 0) return nullptr;
    uint64_t key = layer.bufferId ? layer.bufferId : (0x8000000000000000ULL | reinterpret_cast<uint64_t>(layer.shmPixels));
    auto it = glCache.find(key);
    bool createNew = (it == glCache.end() || it->second.isAhb ||
                      it->second.width != layer.shmWidth || it->second.height != layer.shmHeight);
    if (it != glCache.end() && createNew) {
        destroyGlCachedTexture(it->second);
        glCache.erase(it);
    }
    if (createNew) {
        evictGlCacheIfNeeded();
        GlCachedTexture tex{};
        tex.key = key;
        tex.isAhb = false;
        tex.width = layer.shmWidth;
        tex.height = layer.shmHeight;
        glGenTextures(1, &tex.texId);
        glBindTexture(GL_TEXTURE_2D, tex.texId);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, static_cast<GLsizei>(tex.width), static_cast<GLsizei>(tex.height),
                     0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        auto [insIt, _] = glCache.emplace(key, tex);
        it = insIt;
    }

    GlCachedTexture& tex = it->second;
    tex.lastUsedFrame = frameCounter;
    glBindTexture(GL_TEXTURE_2D, tex.texId);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, static_cast<GLint>(layer.shmStride / 4));
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, static_cast<GLsizei>(tex.width), static_cast<GLsizei>(tex.height),
                    GL_RGBA, GL_UNSIGNED_BYTE, layer.shmPixels);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    return &tex;
}

bool GpuPresenter::Impl::compositeGles32(DisplayTarget& t, const std::vector<CompositeLayer>& layers) {
    std::lock_guard<std::mutex> lk(eglMutex);
    if (t.eglSurface == EGL_NO_SURFACE) {
        if (!t.window) return false;
        t.eglSurface = eglCreateWindowSurface(eglDisplay, eglConfig, t.window, nullptr);
        if (t.eglSurface == EGL_NO_SURFACE) return false;
    }
    if (!eglMakeCurrent(eglDisplay, t.eglSurface, t.eglSurface, eglContext)) {
        return false;
    }
    ++frameCounter;

    glViewport(0, 0, t.width, t.height);
    glClearColor(0.07f, 0.08f, 0.11f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    glUseProgram(glProgram);
    glBindVertexArray(glVao);
    glActiveTexture(GL_TEXTURE0);
    glUniform1i(glLocTex, 0);

    float targetW = static_cast<float>(std::max(1, t.width));
    float targetH = static_cast<float>(std::max(1, t.height));
    float logicalW = static_cast<float>(t.logicalWidth > 0 ? t.logicalWidth : t.width);
    float logicalH = static_cast<float>(t.logicalHeight > 0 ? t.logicalHeight : t.height);
    float baseScaleX = targetW / std::max(1.0f, logicalW);
    float baseScaleY = targetH / std::max(1.0f, logicalH);

    for (const auto& layer : layers) {
        GlCachedTexture* tex = nullptr;
        bool bgraSwap = false;
        if (layer.ahb) {
            tex = getOrUpdateGlAhbTexture(layer);
        } else if (layer.shmPixels) {
            tex = getOrUpdateGlShmTexture(layer);
            bgraSwap = true;
        }
        if (!tex) continue;

        float sx0 = (layer.x * baseScaleX) * t.scale + t.panX;
        float sy0 = (layer.y * baseScaleY) * t.scale + t.panY;
        float sx1 = ((layer.x + layer.w) * baseScaleX) * t.scale + t.panX;
        float sy1 = ((layer.y + layer.h) * baseScaleY) * t.scale + t.panY;

        float x0 = (sx0 / targetW) * 2.0f - 1.0f;
        float y0 = 1.0f - (sy0 / targetH) * 2.0f;
        float x1 = (sx1 / targetW) * 2.0f - 1.0f;
        float y1 = 1.0f - (sy1 / targetH) * 2.0f;

        glBindTexture(GL_TEXTURE_2D, tex->texId);
        glUniform4f(glLocDstRect, x0, y0, x1, y1);
        glUniform4f(glLocSrcRect, 0.0f, 0.0f, 1.0f, 1.0f);
        glUniform4f(glLocTint, layer.alpha, layer.opaque ? 1.0f : 0.0f, bgraSwap ? 1.0f : 0.0f, 0.0f);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    EGLBoolean ok = eglSwapBuffers(eglDisplay, t.eglSurface);
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    return ok == EGL_TRUE;
}

void GpuPresenter::Impl::shutdownGles32() {
    std::lock_guard<std::mutex> lk(eglMutex);
    if (eglDisplay != EGL_NO_DISPLAY) {
        if (eglContext != EGL_NO_CONTEXT && eglDummySurface != EGL_NO_SURFACE) {
            eglMakeCurrent(eglDisplay, eglDummySurface, eglDummySurface, eglContext);
            for (auto& [_, tex] : glCache) destroyGlCachedTexture(tex);
            glCache.clear();
            if (glVao) glDeleteVertexArrays(1, &glVao);
            if (glProgram) glDeleteProgram(glProgram);
            glVao = 0;
            glProgram = 0;
        }
        eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (eglDummySurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, eglDummySurface);
        if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
        eglTerminate(eglDisplay);
    }
    eglDummySurface = EGL_NO_SURFACE;
    eglContext = EGL_NO_CONTEXT;
    eglDisplay = EGL_NO_DISPLAY;
}

GpuPresenter::GpuPresenter() : impl_(std::make_unique<Impl>()) {}
GpuPresenter::~GpuPresenter() { shutdown(); }

bool GpuPresenter::initialize() {
    if (impl_->initialized) return impl_->backend != GpuBackendType::NONE;
    impl_->initialized = true;
    if (impl_->initVulkan()) {
        return true;
    }
    LOGW("Vulkan presenter init failed (%s), trying hardware GLES 3.2...", impl_->errorMsg.c_str());
    if (impl_->initGles32()) {
        return true;
    }
    impl_->backend = GpuBackendType::NONE;
    LOGE("No hardware GPU presenter available: %s", impl_->errorMsg.c_str());
    return false;
}

void GpuPresenter::shutdown() {
    {
        std::lock_guard<std::mutex> lk(impl_->targetsMutex);
        for (auto& [_, target] : impl_->targets) {
            if (impl_->backend == GpuBackendType::VULKAN) {
                impl_->destroyVkDisplayResources(*target);
            } else if (impl_->backend == GpuBackendType::GLES32) {
                impl_->destroyGlDisplayResources(*target);
            }
            if (target->window) {
                ANativeWindow_release(target->window);
                target->window = nullptr;
            }
        }
        impl_->targets.clear();
    }
    impl_->shutdownVulkan();
    impl_->shutdownGles32();
    impl_->backend = GpuBackendType::NONE;
    impl_->initialized = false;
}

bool GpuPresenter::attachSurface(int displayId, ANativeWindow* window, int width, int height, int dpi, float refreshHz,
                                 int logicalWidth, int logicalHeight) {
    if (!impl_->initialized && !initialize()) {
        return false;
    }
    if (impl_->backend == GpuBackendType::NONE || !window || width <= 0 || height <= 0) {
        return false;
    }

    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it != impl_->targets.end()) {
        if (impl_->backend == GpuBackendType::VULKAN) {
            impl_->destroyVkDisplayResources(*it->second);
        } else if (impl_->backend == GpuBackendType::GLES32) {
            impl_->destroyGlDisplayResources(*it->second);
        }
        if (it->second->window) {
            ANativeWindow_release(it->second->window);
        }
        impl_->targets.erase(it);
    }

    auto t = std::make_unique<DisplayTarget>();
    t->displayId = displayId;
    t->window = window;
    ANativeWindow_acquire(t->window);
    t->width = width;
    t->height = height;
    t->logicalWidth = (logicalWidth > 0) ? logicalWidth : width;
    t->logicalHeight = (logicalHeight > 0) ? logicalHeight : height;
    t->dpi = dpi > 0 ? dpi : 160;
    t->refreshHz = refreshHz > 0.0f ? refreshHz : 60.0f;

    bool ok = false;
    if (impl_->backend == GpuBackendType::VULKAN) {
        ok = impl_->createVkDisplayResources(*t);
    } else if (impl_->backend == GpuBackendType::GLES32) {
        ok = impl_->createGlDisplayResources(*t);
    }

    if (!ok) {
        if (impl_->backend == GpuBackendType::VULKAN) impl_->destroyVkDisplayResources(*t);
        else impl_->destroyGlDisplayResources(*t);
        ANativeWindow_release(t->window);
        t->window = nullptr;
        return false;
    }

    impl_->targets.emplace(displayId, std::move(t));
    LOGI("Attached surface displayId=%d (%dx%d -> logical %dx%d @ %.1fHz, %d dpi)",
         displayId, width, height, (logicalWidth > 0 ? logicalWidth : width),
         (logicalHeight > 0 ? logicalHeight : height), refreshHz, dpi);
    return true;
}

bool GpuPresenter::resizeSurface(int displayId, int width, int height, int dpi, float refreshHz,
                                 int logicalWidth, int logicalHeight) {
    if (impl_->backend == GpuBackendType::NONE || width <= 0 || height <= 0) return false;
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return false;
    auto& t = *it->second;
    t.width = width;
    t.height = height;
    t.logicalWidth = (logicalWidth > 0) ? logicalWidth : width;
    t.logicalHeight = (logicalHeight > 0) ? logicalHeight : height;
    t.scale = 1.0f;
    t.panX = 0.0f;
    t.panY = 0.0f;
    if (dpi > 0) t.dpi = dpi;
    if (refreshHz > 0.0f) t.refreshHz = refreshHz;
    if (impl_->backend == GpuBackendType::VULKAN) {
        std::lock_guard<std::mutex> qlk(impl_->queueMutex);
        vkDeviceWaitIdle(impl_->device);
        return impl_->createVkDisplayResources(t);
    }
    return true;
}

void GpuPresenter::setLogicalResolution(int displayId, int logicalWidth, int logicalHeight) {
    if (logicalWidth <= 0 || logicalHeight <= 0) return;
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return;
    it->second->logicalWidth = logicalWidth;
    it->second->logicalHeight = logicalHeight;
}

void GpuPresenter::detachSurface(int displayId) {
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return;
    if (impl_->backend == GpuBackendType::VULKAN) {
        impl_->destroyVkDisplayResources(*it->second);
    } else if (impl_->backend == GpuBackendType::GLES32) {
        impl_->destroyGlDisplayResources(*it->second);
    }
    if (it->second->window) {
        ANativeWindow_release(it->second->window);
        it->second->window = nullptr;
    }
    impl_->targets.erase(it);
    LOGI("Detached surface displayId=%d", displayId);
}

void GpuPresenter::setViewportTransform(int displayId, float scale, float panX, float panY) {
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return;
    it->second->scale = std::clamp(scale, 0.25f, 8.0f);
    it->second->panX = panX;
    it->second->panY = panY;
}

bool GpuPresenter::compositeFrame(int displayId, const std::vector<CompositeLayer>& layers) {
    if (impl_->backend == GpuBackendType::NONE) return false;
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return false;
    if (impl_->backend == GpuBackendType::VULKAN) {
        return impl_->compositeVulkan(*it->second, layers);
    }
    if (impl_->backend == GpuBackendType::GLES32) {
        return impl_->compositeGles32(*it->second, layers);
    }
    return false;
}

void GpuPresenter::releaseCachedBuffer(uint64_t bufferId) {
    if (!bufferId) return;
    if (impl_->backend == GpuBackendType::VULKAN && impl_->device != VK_NULL_HANDLE) {
        std::lock_guard<std::mutex> qlk(impl_->queueMutex);
        auto it = impl_->vkCache.find(bufferId);
        if (it != impl_->vkCache.end()) {
            vkQueueWaitIdle(impl_->graphicsQueue);
            impl_->destroyVkCachedTexture(it->second);
            impl_->vkCache.erase(it);
        }
    } else if (impl_->backend == GpuBackendType::GLES32 && impl_->eglDisplay != EGL_NO_DISPLAY) {
        std::lock_guard<std::mutex> lk(impl_->eglMutex);
        auto it = impl_->glCache.find(bufferId);
        if (it != impl_->glCache.end()) {
            if (impl_->eglDummySurface != EGL_NO_SURFACE &&
                eglMakeCurrent(impl_->eglDisplay, impl_->eglDummySurface, impl_->eglDummySurface, impl_->eglContext)) {
                impl_->destroyGlCachedTexture(it->second);
                eglMakeCurrent(impl_->eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
            impl_->glCache.erase(it);
        }
    }
}

bool GpuPresenter::hasDisplay(int displayId) const {
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    return impl_->targets.find(displayId) != impl_->targets.end();
}

bool GpuPresenter::getDisplayInfo(int displayId, int& width, int& height, int& dpi, float& refreshHz) const {
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    auto it = impl_->targets.find(displayId);
    if (it == impl_->targets.end()) return false;
    width = it->second->width;
    height = it->second->height;
    dpi = it->second->dpi;
    refreshHz = it->second->refreshHz;
    return true;
}

std::vector<int> GpuPresenter::getAttachedDisplayIds() const {
    std::lock_guard<std::mutex> lk(impl_->targetsMutex);
    std::vector<int> ids;
    ids.reserve(impl_->targets.size());
    for (const auto& [id, _] : impl_->targets) ids.push_back(id);
    std::sort(ids.begin(), ids.end());
    return ids;
}

bool GpuPresenter::isHardwareActive() const {
    return impl_->backend != GpuBackendType::NONE;
}

bool GpuPresenter::isVulkanActive() const {
    return impl_->backend == GpuBackendType::VULKAN;
}

GpuBackendType GpuPresenter::backendType() const {
    return impl_->backend;
}

std::string GpuPresenter::getGpuInfoJson() const {
    const char* bStr = "none";
    if (impl_->backend == GpuBackendType::VULKAN) bStr = "vulkan";
    else if (impl_->backend == GpuBackendType::GLES32) bStr = "gles32";

    std::ostringstream oss;
    oss << "{"
        << "\"backend\":\"" << bStr << "\","
        << "\"vendor\":\"" << jsonEscape(impl_->vendor) << "\","
        << "\"device\":\"" << jsonEscape(impl_->deviceName) << "\","
        << "\"driver\":\"" << jsonEscape(impl_->driverInfo) << "\","
        << "\"active\":" << (impl_->backend != GpuBackendType::NONE ? "true" : "false") << ","
        << "\"error\":\"" << jsonEscape(impl_->errorMsg) << "\""
        << "}";
    return oss.str();
}

VkInstance GpuPresenter::vkInstance() const { return impl_->instance; }
VkPhysicalDevice GpuPresenter::vkPhysicalDevice() const { return impl_->physDevice; }
VkDevice GpuPresenter::vkDevice() const { return impl_->device; }
VkQueue GpuPresenter::vkGraphicsQueue() const { return impl_->graphicsQueue; }
uint32_t GpuPresenter::vkGraphicsQueueFamily() const { return impl_->graphicsQueueFamily; }
std::mutex& GpuPresenter::vkQueueMutex() { return impl_->queueMutex; }
const std::vector<std::string>& GpuPresenter::enabledDeviceExtensions() const { return impl_->enabledDeviceExts; }
bool GpuPresenter::hasImagelessFramebuffer() const { return impl_->imagelessFramebufferEnabled; }
bool GpuPresenter::hasDynamicRendering() const { return impl_->dynamicRenderingEnabled; }
bool GpuPresenter::hasTimelineSemaphore() const { return impl_->timelineSemaphoreEnabled; }
bool GpuPresenter::hasScalarBlockLayout() const { return impl_->scalarBlockLayoutEnabled; }
bool GpuPresenter::hasShaderDrawParameters() const { return impl_->shaderDrawParametersEnabled; }
bool GpuPresenter::has8BitStorage() const { return impl_->storage8BitEnabled; }
bool GpuPresenter::has16BitStorage() const { return impl_->storage16BitEnabled; }
bool GpuPresenter::hasUniformBufferStandardLayout() const { return impl_->uniformBufferStandardLayoutEnabled; }
bool GpuPresenter::hasSeparateDepthStencilLayouts() const { return impl_->separateDepthStencilLayoutsEnabled; }
bool GpuPresenter::hasSamplerYcbcrConversion() const { return impl_->samplerYcbcrConversionEnabled; }
PFN_vkGetAndroidHardwareBufferPropertiesANDROID GpuPresenter::vkGetAhbPropsFn() const { return impl_->pfnGetAhbProps; }
PFN_vkGetMemoryAndroidHardwareBufferANDROID GpuPresenter::vkGetMemAhbFn() const { return impl_->pfnGetMemAhb; }

} // namespace pocketlx
