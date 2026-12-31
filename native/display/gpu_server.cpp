#include "gpu_server.h"
#include "pocketlx_gpu_proto.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <errno.h>
#include <linux/futex.h>
#include <linux/memfd.h>
#include <poll.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_GPU", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PocketLX_GPU", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_GPU", __VA_ARGS__)

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

namespace pocketlx {

namespace {

int createMemfd(const char* name) {
    return static_cast<int>(syscall(SYS_memfd_create, name, MFD_CLOEXEC));
}

int futexWait(volatile uint32_t* addr, uint32_t expected, int timeoutMs) {
    struct timespec ts{};
    ts.tv_sec = timeoutMs / 1000;
    ts.tv_nsec = (timeoutMs % 1000) * 1000000L;
    return static_cast<int>(syscall(SYS_futex, addr, FUTEX_WAIT, expected, &ts, nullptr, 0));
}

void futexWake(volatile uint32_t* addr, int count) {
    syscall(SYS_futex, addr, FUTEX_WAKE, count, nullptr, nullptr, 0);
}

class PayloadReader {
public:
    PayloadReader(const uint8_t* data, size_t size) : data_(data), size_(size) {}

    template <typename T>
    bool readPod(T& out) {
        if (pos_ + sizeof(T) > size_) return false;
        std::memcpy(&out, data_ + pos_, sizeof(T));
        pos_ += sizeof(T);
        return true;
    }

    bool readBytes(void* dst, size_t len) {
        if (len > size_ - pos_) return false;
        if (len > 0) std::memcpy(dst, data_ + pos_, len);
        pos_ += len;
        return true;
    }

    const uint8_t* ptr(size_t len) {
        if (len > size_ - pos_) return nullptr;
        const uint8_t* p = data_ + pos_;
        pos_ += len;
        return p;
    }

    size_t remaining() const { return size_ - pos_; }

private:
    const uint8_t* data_;
    size_t size_;
    size_t pos_ = 0;
};

class PayloadWriter {
public:
    explicit PayloadWriter(uint8_t* dst, size_t cap) : dst_(dst), cap_(cap) {}

    template <typename T>
    bool writePod(const T& val) {
        if (pos_ + sizeof(T) > cap_) return false;
        std::memcpy(dst_ + pos_, &val, sizeof(T));
        pos_ += sizeof(T);
        return true;
    }

    bool writeBytes(const void* src, size_t len) {
        if (len > cap_ - pos_) return false;
        if (len > 0) std::memcpy(dst_ + pos_, src, len);
        pos_ += len;
        return true;
    }

    uint32_t bytesWritten() const { return static_cast<uint32_t>(pos_); }

private:
    uint8_t* dst_;
    size_t cap_;
    size_t pos_ = 0;
};

struct GpuDirtyRange {
    uint64_t start = 0;
    uint64_t end = 0;
    uint64_t submitSeq = 0;
    bool exactBufferWrite = true;
};

struct HostMemAlloc {
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
    int memfd = -1;
    void* shadowPtr = nullptr;
    size_t shadowSize = 0;
    void* hostMapped = nullptr;
    bool hostCoherent = false;
    std::unordered_map<uint64_t, std::pair<uint64_t, uint64_t>> optimalImageBindings;
    std::vector<GpuDirtyRange> gpuDirtyRanges;
    std::vector<uint8_t> lastFlushed;
};

struct BufferBindingInfo {
    uint64_t memHandle = 0;
    uint64_t offset = 0;
    uint64_t size = 0;
};

struct HostSwapchainImage {
    AHardwareBuffer* ahb = nullptr;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    uint64_t bufferToken = 0;
    uint64_t imageHandle = 0;
};

struct HostSwapchain {
    uint64_t handle = 0;
    uint64_t surfaceToken = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    VkFormat format = VK_FORMAT_R8G8B8A8_UNORM;
    uint32_t nextImageIdx = 0;
    std::vector<HostSwapchainImage> images;
    VkCommandPool presentCmdPool = VK_NULL_HANDLE;
    VkFence presentFence = VK_NULL_HANDLE;
};

struct ClientSession {
    int sockFd = -1;
    void* ringBase = MAP_FAILED;
    PocketLxRingCtrl* ctrl = nullptr;
    std::thread worker;
    std::atomic<bool> finished{false};

    uint64_t nextHandle = 1;
    std::unordered_map<uint64_t, HostMemAlloc> memories;
    std::unordered_map<uint64_t, VkBuffer> buffers;
    std::unordered_map<uint64_t, uint64_t> bufferSizes;
    std::unordered_map<uint64_t, BufferBindingInfo> bufferBindings;
    std::unordered_map<uint64_t, bool> storageBufferHandles;
    std::unordered_map<uint64_t, VkBufferView> bufferViews;
    std::unordered_map<uint64_t, VkImage> images;
    std::unordered_map<uint64_t, bool> optimalImages;
    std::unordered_map<uint64_t, uint64_t> imageMemBindings;
    std::unordered_map<uint64_t, VkImageView> imageViews;
    std::unordered_map<uint64_t, VkSampler> samplers;
    std::unordered_map<uint64_t, VkShaderModule> shaderModules;
    std::unordered_map<uint64_t, VkDescriptorSetLayout> descSetLayouts;
    std::unordered_map<uint64_t, VkPipelineLayout> pipelineLayouts;
    std::unordered_map<uint64_t, VkDescriptorPool> descPools;
    std::unordered_map<uint64_t, VkDescriptorSet> descSets;
    std::unordered_map<uint64_t, VkRenderPass> renderPasses;
    std::unordered_map<uint64_t, VkFramebuffer> framebuffers;
    std::unordered_map<uint64_t, VkPipeline> pipelines;
    std::unordered_map<uint64_t, VkPipelineCache> pipelineCaches;
    std::unordered_map<uint64_t, VkCommandPool> commandPools;
    std::unordered_map<uint64_t, std::pair<VkCommandPool, VkCommandBuffer>> commandBuffers;
    std::unordered_map<uint64_t, VkFence> fences;
    std::unordered_map<uint64_t, uint64_t> fenceSubmitSeq;
    struct EmulatedTimelinePending {
        uint64_t value = 0;
        std::shared_ptr<VkFence> fence;
    };
    struct EmulatedTimelineSemaphore {
        uint64_t counter = 0;
        std::vector<EmulatedTimelinePending> pending;
    };
    std::unordered_map<uint64_t, VkSemaphore> semaphores;
    std::unordered_map<uint64_t, EmulatedTimelineSemaphore> emulatedTimelines;
    std::unordered_map<uint64_t, uint64_t> timelineMaxSubmitted;
    std::unordered_map<uint64_t, std::vector<std::pair<uint64_t, uint64_t>>> timelineSubmitSeq;
    uint64_t submitSeqCounter = 0;
    uint64_t activeSubmitSeq = 0;
    uint64_t maxCompletedSubmitSeq = 0;
    std::unordered_map<uint64_t, VkEvent> events;
    std::unordered_map<uint64_t, VkQueryPool> queryPools;
    std::unordered_map<uint64_t, HostSwapchain> swapchains;

    VkCommandPool internalCmdPool = VK_NULL_HANDLE;

    bool nullResourcesAttempted = false;
    bool nullResourcesReady = false;
    VkBuffer nullBuffer = VK_NULL_HANDLE;
    VkDeviceMemory nullBufferMem = VK_NULL_HANDLE;
    VkBufferView nullBufferView = VK_NULL_HANDLE;
    VkImage nullImage = VK_NULL_HANDLE;
    VkDeviceMemory nullImageMem = VK_NULL_HANDLE;
    VkImageView nullImageView = VK_NULL_HANDLE;
};

void ringCopyOut(const uint8_t* ringBuf, uint32_t ringSize, uint32_t tail, void* dst, uint32_t len) {
    uint32_t off = tail % ringSize;
    uint32_t first = std::min(len, ringSize - off);
    std::memcpy(dst, ringBuf + off, first);
    if (len > first) {
        std::memcpy(static_cast<uint8_t*>(dst) + first, ringBuf, len - first);
    }
}

uint32_t findMemTypeIdx(const VkPhysicalDeviceMemoryProperties& props, uint32_t bits, VkMemoryPropertyFlags flags) {
    for (uint32_t i = 0; i < props.memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && ((props.memoryTypes[i].propertyFlags & flags) == flags)) {
            return i;
        }
    }
    return UINT32_MAX;
}

} // namespace

struct DeviceProcs {
    VkDevice boundDev = VK_NULL_HANDLE;
    PFN_vkCmdSetCullModeEXT cmdSetCullMode = nullptr;
    PFN_vkCmdSetFrontFaceEXT cmdSetFrontFace = nullptr;
    PFN_vkCmdSetPrimitiveTopologyEXT cmdSetPrimitiveTopology = nullptr;
    PFN_vkCmdSetViewportWithCountEXT cmdSetViewportWithCount = nullptr;
    PFN_vkCmdSetScissorWithCountEXT cmdSetScissorWithCount = nullptr;
    PFN_vkCmdSetDepthTestEnableEXT cmdSetDepthTestEnable = nullptr;
    PFN_vkCmdSetDepthWriteEnableEXT cmdSetDepthWriteEnable = nullptr;
    PFN_vkCmdSetDepthCompareOpEXT cmdSetDepthCompareOp = nullptr;
    PFN_vkCmdSetDepthBoundsTestEnableEXT cmdSetDepthBoundsTestEnable = nullptr;
    PFN_vkCmdSetStencilTestEnableEXT cmdSetStencilTestEnable = nullptr;
    PFN_vkCmdSetStencilOpEXT cmdSetStencilOp = nullptr;
    PFN_vkResetQueryPoolEXT resetQueryPool = nullptr;
    PFN_vkGetSemaphoreCounterValueKHR getSemaphoreCounterValue = nullptr;
    PFN_vkWaitSemaphoresKHR waitSemaphores = nullptr;
    PFN_vkSignalSemaphoreKHR signalSemaphore = nullptr;
    PFN_vkCmdBeginRendering cmdBeginRendering = nullptr;
    PFN_vkCmdEndRendering cmdEndRendering = nullptr;
};

struct PocketLxGpuServer::Impl {
    std::string socketPath;
    GpuPresenter& presenter;
    WaylandCompositor& compositor;

    int listenFd = -1;
    std::atomic<bool> running{false};
    std::thread acceptThread;

    std::mutex sessionsMutex;
    std::vector<std::unique_ptr<ClientSession>> sessions;
    std::atomic<uint64_t> nextAhbToken{1};

    std::mutex procsMutex;
    DeviceProcs dp;

    Impl(std::string path, GpuPresenter& pres, WaylandCompositor& comp)
        : socketPath(std::move(path)), presenter(pres), compositor(comp) {}

    DeviceProcs getDeviceProcs(VkDevice dev) {
        std::lock_guard<std::mutex> lk(procsMutex);
        if (dp.boundDev != dev && dev != VK_NULL_HANDLE) {
            dp = {};
            dp.boundDev = dev;
            auto getProc = [dev](const char* extName, const char* coreName) -> PFN_vkVoidFunction {
                PFN_vkVoidFunction fn = vkGetDeviceProcAddr(dev, extName);
                if (!fn && coreName) fn = vkGetDeviceProcAddr(dev, coreName);
                return fn;
            };
            dp.cmdSetCullMode = reinterpret_cast<PFN_vkCmdSetCullModeEXT>(
                getProc("vkCmdSetCullModeEXT", "vkCmdSetCullMode"));
            dp.cmdSetFrontFace = reinterpret_cast<PFN_vkCmdSetFrontFaceEXT>(
                getProc("vkCmdSetFrontFaceEXT", "vkCmdSetFrontFace"));
            dp.cmdSetPrimitiveTopology = reinterpret_cast<PFN_vkCmdSetPrimitiveTopologyEXT>(
                getProc("vkCmdSetPrimitiveTopologyEXT", "vkCmdSetPrimitiveTopology"));
            dp.cmdSetViewportWithCount = reinterpret_cast<PFN_vkCmdSetViewportWithCountEXT>(
                getProc("vkCmdSetViewportWithCountEXT", "vkCmdSetViewportWithCount"));
            dp.cmdSetScissorWithCount = reinterpret_cast<PFN_vkCmdSetScissorWithCountEXT>(
                getProc("vkCmdSetScissorWithCountEXT", "vkCmdSetScissorWithCount"));
            dp.cmdSetDepthTestEnable = reinterpret_cast<PFN_vkCmdSetDepthTestEnableEXT>(
                getProc("vkCmdSetDepthTestEnableEXT", "vkCmdSetDepthTestEnable"));
            dp.cmdSetDepthWriteEnable = reinterpret_cast<PFN_vkCmdSetDepthWriteEnableEXT>(
                getProc("vkCmdSetDepthWriteEnableEXT", "vkCmdSetDepthWriteEnable"));
            dp.cmdSetDepthCompareOp = reinterpret_cast<PFN_vkCmdSetDepthCompareOpEXT>(
                getProc("vkCmdSetDepthCompareOpEXT", "vkCmdSetDepthCompareOp"));
            dp.cmdSetDepthBoundsTestEnable = reinterpret_cast<PFN_vkCmdSetDepthBoundsTestEnableEXT>(
                getProc("vkCmdSetDepthBoundsTestEnableEXT", "vkCmdSetDepthBoundsTestEnable"));
            dp.cmdSetStencilTestEnable = reinterpret_cast<PFN_vkCmdSetStencilTestEnableEXT>(
                getProc("vkCmdSetStencilTestEnableEXT", "vkCmdSetStencilTestEnable"));
            dp.cmdSetStencilOp = reinterpret_cast<PFN_vkCmdSetStencilOpEXT>(
                getProc("vkCmdSetStencilOpEXT", "vkCmdSetStencilOp"));
            dp.resetQueryPool = reinterpret_cast<PFN_vkResetQueryPoolEXT>(
                getProc("vkResetQueryPoolEXT", "vkResetQueryPool"));
            dp.getSemaphoreCounterValue = reinterpret_cast<PFN_vkGetSemaphoreCounterValueKHR>(
                getProc("vkGetSemaphoreCounterValueKHR", "vkGetSemaphoreCounterValue"));
            dp.waitSemaphores = reinterpret_cast<PFN_vkWaitSemaphoresKHR>(
                getProc("vkWaitSemaphoresKHR", "vkWaitSemaphores"));
            dp.signalSemaphore = reinterpret_cast<PFN_vkSignalSemaphoreKHR>(
                getProc("vkSignalSemaphoreKHR", "vkSignalSemaphore"));
            dp.cmdBeginRendering = reinterpret_cast<PFN_vkCmdBeginRendering>(
                getProc("vkCmdBeginRenderingKHR", "vkCmdBeginRendering"));
            dp.cmdEndRendering = reinterpret_cast<PFN_vkCmdEndRendering>(
                getProc("vkCmdEndRenderingKHR", "vkCmdEndRendering"));
        }
        return dp;
    }

    bool hasEnabledDeviceExt(const char* extName) const {
        for (const auto& e : presenter.enabledDeviceExtensions()) {
            if (e == extName) return true;
        }
        return false;
    }

    bool isSupportedGuestDeviceExt(const char* name) const {
        if (!name) return false;
        static constexpr const char* kAllowlist[] = {
            "VK_KHR_swapchain",
            "VK_KHR_maintenance1",
            "VK_KHR_maintenance2",
            "VK_KHR_maintenance3",
            "VK_KHR_driver_properties",
            "VK_KHR_external_memory",
            "VK_KHR_external_memory_fd",
            "VK_KHR_create_renderpass2",
            "VK_KHR_depth_stencil_resolve",
            "VK_KHR_imageless_framebuffer",
            "VK_KHR_dynamic_rendering",
            "VK_KHR_bind_memory2",
            "VK_KHR_get_memory_requirements2",
            "VK_KHR_dedicated_allocation",
            "VK_KHR_descriptor_update_template",
            "VK_KHR_image_format_list",
        };
        for (const char* allowed : kAllowlist) {
            if (std::strcmp(name, allowed) == 0) return true;
        }
        if (std::strcmp(name, VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME) == 0) {
            return presenter.hasScalarBlockLayout();
        }
        if (std::strcmp(name, VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME) == 0) {
            return presenter.hasShaderDrawParameters();
        }
        if (std::strcmp(name, VK_KHR_8BIT_STORAGE_EXTENSION_NAME) == 0) {
            return presenter.has8BitStorage();
        }
        if (std::strcmp(name, VK_KHR_16BIT_STORAGE_EXTENSION_NAME) == 0) {
            return presenter.has16BitStorage();
        }
        if (std::strcmp(name, VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME) == 0) {
            return presenter.hasUniformBufferStandardLayout();
        }
        if (std::strcmp(name, VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME) == 0) {
            return presenter.hasSeparateDepthStencilLayouts();
        }
        if (std::strcmp(name, VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME) == 0) {
            return presenter.hasSamplerYcbcrConversion();
        }
        if (std::strcmp(name, VK_EXT_SHADER_STENCIL_EXPORT_EXTENSION_NAME) == 0 ||
            std::strcmp(name, VK_KHR_SPIRV_1_4_EXTENSION_NAME) == 0 ||
            std::strcmp(name, VK_KHR_SHADER_FLOAT_CONTROLS_EXTENSION_NAME) == 0 ||
            std::strcmp(name, VK_KHR_STORAGE_BUFFER_STORAGE_CLASS_EXTENSION_NAME) == 0 ||
            std::strcmp(name, VK_KHR_RELAXED_BLOCK_LAYOUT_EXTENSION_NAME) == 0) {
            return hasEnabledDeviceExt(name);
        }
        if (std::strcmp(name, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME) == 0) {
            return hasEnabledDeviceExt(VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME);
        }
        if (std::strcmp(name, VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME) == 0) {
            // Do not advertise VK_EXT_extended_dynamic_state: guest ICD's
            // plx_vkCmdBindVertexBuffers2EXT drops pSizes/pStrides, breaking
            // VK_DYNAMIC_STATE_VERTEX_INPUT_BINDING_STRIDE and collapsing all
            // Zink draw calls to stride 0 (black screen).
            return false;
        }
        if (std::strcmp(name, VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME) == 0) {
            return hasEnabledDeviceExt(VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME);
        }
        if (std::strcmp(name, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) == 0) {
            return hasEnabledDeviceExt(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME);
        }
        return false;
    }

    void destroyNullResources(ClientSession& s, VkDevice dev) {
        if (dev != VK_NULL_HANDLE) {
            if (s.nullImageView != VK_NULL_HANDLE) vkDestroyImageView(dev, s.nullImageView, nullptr);
            if (s.nullImage != VK_NULL_HANDLE) vkDestroyImage(dev, s.nullImage, nullptr);
            if (s.nullImageMem != VK_NULL_HANDLE) vkFreeMemory(dev, s.nullImageMem, nullptr);
            if (s.nullBufferView != VK_NULL_HANDLE) vkDestroyBufferView(dev, s.nullBufferView, nullptr);
            if (s.nullBuffer != VK_NULL_HANDLE) vkDestroyBuffer(dev, s.nullBuffer, nullptr);
            if (s.nullBufferMem != VK_NULL_HANDLE) vkFreeMemory(dev, s.nullBufferMem, nullptr);
        }
        s.nullImageView = VK_NULL_HANDLE;
        s.nullImage = VK_NULL_HANDLE;
        s.nullImageMem = VK_NULL_HANDLE;
        s.nullBufferView = VK_NULL_HANDLE;
        s.nullBuffer = VK_NULL_HANDLE;
        s.nullBufferMem = VK_NULL_HANDLE;
        s.nullResourcesReady = false;
        s.nullResourcesAttempted = false;
    }

    bool ensureNullResources(ClientSession& s) {
        if (s.nullResourcesReady) return true;
        if (s.nullResourcesAttempted) return false;
        s.nullResourcesAttempted = true;

        VkPhysicalDevice pd = presenter.vkPhysicalDevice();
        VkDevice dev = presenter.vkDevice();
        if (pd == VK_NULL_HANDLE || dev == VK_NULL_HANDLE) return false;

        VkPhysicalDeviceMemoryProperties mp{};
        vkGetPhysicalDeviceMemoryProperties(pd, &mp);

        constexpr VkDeviceSize kNullBufSize = 4096;
        VkBufferCreateInfo bufCi{};
        bufCi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bufCi.size = kNullBufSize;
        bufCi.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                      VK_BUFFER_USAGE_VERTEX_BUFFER_BIT |
                      VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT |
                      VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                      VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT |
                      VK_BUFFER_USAGE_STORAGE_TEXEL_BUFFER_BIT;
        bufCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vkCreateBuffer(dev, &bufCi, nullptr, &s.nullBuffer) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        VkMemoryRequirements bufReqs{};
        vkGetBufferMemoryRequirements(dev, s.nullBuffer, &bufReqs);
        bool bufCoherent = true;
        uint32_t bufMti = findMemTypeIdx(
            mp, bufReqs.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bufMti == UINT32_MAX) {
            bufCoherent = false;
            bufMti = findMemTypeIdx(mp, bufReqs.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
        }
        if (bufMti == UINT32_MAX) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        VkMemoryAllocateInfo bufAi{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, bufReqs.size, bufMti};
        if (vkAllocateMemory(dev, &bufAi, nullptr, &s.nullBufferMem) != VK_SUCCESS ||
            vkBindBufferMemory(dev, s.nullBuffer, s.nullBufferMem, 0) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        void* mapped = nullptr;
        if (vkMapMemory(dev, s.nullBufferMem, 0, kNullBufSize, 0, &mapped) == VK_SUCCESS && mapped) {
            std::memset(mapped, 0, static_cast<size_t>(kNullBufSize));
            if (!bufCoherent) {
                VkMappedMemoryRange rng{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, s.nullBufferMem, 0, VK_WHOLE_SIZE};
                vkFlushMappedMemoryRanges(dev, 1, &rng);
            }
            vkUnmapMemory(dev, s.nullBufferMem);
        }

        VkBufferViewCreateInfo bvCi{
            VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO, nullptr, 0,
            s.nullBuffer, VK_FORMAT_R8G8B8A8_UNORM, 0, kNullBufSize
        };
        if (vkCreateBufferView(dev, &bvCi, nullptr, &s.nullBufferView) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        VkImageCreateInfo imgCi{};
        imgCi.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        imgCi.imageType = VK_IMAGE_TYPE_2D;
        imgCi.format = VK_FORMAT_R8G8B8A8_UNORM;
        imgCi.extent = {1, 1, 1};
        imgCi.mipLevels = 1;
        imgCi.arrayLayers = 1;
        imgCi.samples = VK_SAMPLE_COUNT_1_BIT;
        imgCi.tiling = VK_IMAGE_TILING_OPTIMAL;
        imgCi.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        imgCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        imgCi.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vkCreateImage(dev, &imgCi, nullptr, &s.nullImage) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        VkMemoryRequirements imgReqs{};
        vkGetImageMemoryRequirements(dev, s.nullImage, &imgReqs);
        uint32_t imgMti = findMemTypeIdx(mp, imgReqs.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (imgMti == UINT32_MAX) {
            imgMti = findMemTypeIdx(mp, imgReqs.memoryTypeBits, 0);
        }
        if (imgMti == UINT32_MAX) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }
        VkMemoryAllocateInfo imgAi{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, imgReqs.size, imgMti};
        if (vkAllocateMemory(dev, &imgAi, nullptr, &s.nullImageMem) != VK_SUCCESS ||
            vkBindImageMemory(dev, s.nullImage, s.nullImageMem, 0) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        VkImageViewCreateInfo ivCi{};
        ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        ivCi.image = s.nullImage;
        ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ivCi.format = VK_FORMAT_R8G8B8A8_UNORM;
        ivCi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        if (vkCreateImageView(dev, &ivCi, nullptr, &s.nullImageView) != VK_SUCCESS) {
            destroyNullResources(s, dev);
            s.nullResourcesAttempted = true;
            return false;
        }

        // Transition nullImage once to VK_IMAGE_LAYOUT_GENERAL and zero-clear it
        VkCommandPool tmpPool = VK_NULL_HANDLE;
        VkCommandBuffer tmpCmd = VK_NULL_HANDLE;
        VkFence tmpFence = VK_NULL_HANDLE;
        VkCommandPoolCreateInfo cpCi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr,
                                     VK_COMMAND_POOL_CREATE_TRANSIENT_BIT,
                                     presenter.vkGraphicsQueueFamily()};
        VkFenceCreateInfo fCi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, 0};
        if (vkCreateCommandPool(dev, &cpCi, nullptr, &tmpPool) == VK_SUCCESS &&
            vkCreateFence(dev, &fCi, nullptr, &tmpFence) == VK_SUCCESS) {
            VkCommandBufferAllocateInfo cbAi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr,
                                             tmpPool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
            if (vkAllocateCommandBuffers(dev, &cbAi, &tmpCmd) == VK_SUCCESS) {
                VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr,
                                            VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};
                vkBeginCommandBuffer(tmpCmd, &bi);

                VkImageSubresourceRange rng{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
                VkImageMemoryBarrier toClear{};
                toClear.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                toClear.srcAccessMask = 0;
                toClear.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                toClear.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                toClear.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
                toClear.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                toClear.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                toClear.image = s.nullImage;
                toClear.subresourceRange = rng;
                vkCmdPipelineBarrier(tmpCmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                                     VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                     0, nullptr, 0, nullptr, 1, &toClear);

                VkClearColorValue zeroColor{};
                vkCmdClearColorImage(tmpCmd, s.nullImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                     &zeroColor, 1, &rng);

                VkImageMemoryBarrier toGeneral{};
                toGeneral.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                toGeneral.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                toGeneral.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
                toGeneral.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
                toGeneral.newLayout = VK_IMAGE_LAYOUT_GENERAL;
                toGeneral.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                toGeneral.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                toGeneral.image = s.nullImage;
                toGeneral.subresourceRange = rng;
                vkCmdPipelineBarrier(tmpCmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                     VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                                     0, nullptr, 0, nullptr, 1, &toGeneral);

                vkEndCommandBuffer(tmpCmd);
                VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO, nullptr, 0, nullptr, nullptr, 1, &tmpCmd, 0, nullptr};
                {
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    if (vkQueueSubmit(presenter.vkGraphicsQueue(), 1, &si, tmpFence) == VK_SUCCESS) {
                        vkWaitForFences(dev, 1, &tmpFence, VK_TRUE, UINT64_MAX);
                    }
                }
            }
        }
        if (tmpFence != VK_NULL_HANDLE) vkDestroyFence(dev, tmpFence, nullptr);
        if (tmpPool != VK_NULL_HANDLE) vkDestroyCommandPool(dev, tmpPool, nullptr);

        s.nullResourcesReady = true;
        return true;
    }

    bool sendHandshake(int clientFd, int memfd) {
        PocketLxGpuHandshake hs{};
        hs.magic = POCKETLX_GPU_HANDSHAKE_MAGIC;
        hs.version = POCKETLX_GPU_PROTO_VERSION;
        hs.ring_bytes = POCKETLX_GPU_RING_BYTES;
        hs.max_payload = POCKETLX_GPU_MAX_PAYLOAD;

        struct iovec iov{};
        iov.iov_base = &hs;
        iov.iov_len = sizeof(hs);

        char cmsgBuf[CMSG_SPACE(sizeof(int))]{};
        struct msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsgBuf;
        msg.msg_controllen = sizeof(cmsgBuf);

        struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        std::memcpy(CMSG_DATA(cmsg), &memfd, sizeof(int));

        ssize_t n = ::sendmsg(clientFd, &msg, MSG_NOSIGNAL);
        return n == sizeof(hs);
    }

    bool recvAncillaryFds(int clientFd, int count, std::vector<int>& outFds) {
        if (count == 0) return true;
        if (count < 0 || count > 16) return false;
        char dummy[64];
        struct iovec iov{dummy, sizeof(dummy)};
        std::vector<char> cmsgBuf(CMSG_SPACE(sizeof(int) * static_cast<size_t>(count)), 0);
        struct msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsgBuf.data();
        msg.msg_controllen = static_cast<socklen_t>(cmsgBuf.size());

        ssize_t n = ::recvmsg(clientFd, &msg, 0);
        if (n <= 0) return false;

        for (struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
            if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                size_t dataLen = cmsg->cmsg_len - CMSG_LEN(0);
                size_t nFds = dataLen / sizeof(int);
                const int* fds = reinterpret_cast<const int*>(CMSG_DATA(cmsg));
                for (size_t i = 0; i < nFds; ++i) {
                    outFds.push_back(fds[i]);
                }
            }
        }
        return static_cast<int>(outFds.size()) >= count;
    }

    struct GuestMemoryLayout {
        VkPhysicalDeviceMemoryProperties hostMp{};
        VkPhysicalDeviceMemoryProperties guestMp{};
        bool hasSyntheticDeviceLocal = false;
        uint32_t syntheticHostIdx = 0;
        VkDeviceSize nonCoherentAtomSize = 64;
    };

    GuestMemoryLayout getGuestMemoryLayout(VkPhysicalDevice pd) {
        GuestMemoryLayout lay{};
        vkGetPhysicalDeviceMemoryProperties(pd, &lay.hostMp);
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(pd, &props);
        lay.nonCoherentAtomSize = std::max<VkDeviceSize>(1, props.limits.nonCoherentAtomSize);

        bool hasPureDeviceLocal = false;
        for (uint32_t i = 0; i < lay.hostMp.memoryTypeCount; ++i) {
            if (lay.hostMp.memoryTypes[i].propertyFlags == VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) {
                hasPureDeviceLocal = true;
                break;
            }
        }

        if (!hasPureDeviceLocal && lay.hostMp.memoryTypeCount < VK_MAX_MEMORY_TYPES) {
            for (uint32_t i = 0; i < lay.hostMp.memoryTypeCount; ++i) {
                VkMemoryPropertyFlags pf = lay.hostMp.memoryTypes[i].propertyFlags;
                if ((pf & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0 &&
                    (pf & (VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT | VK_MEMORY_PROPERTY_PROTECTED_BIT)) == 0) {
                    lay.hasSyntheticDeviceLocal = true;
                    lay.syntheticHostIdx = i;
                    break;
                }
            }
        }

        if (lay.hasSyntheticDeviceLocal) {
            lay.guestMp.memoryHeapCount = lay.hostMp.memoryHeapCount;
            std::memcpy(lay.guestMp.memoryHeaps, lay.hostMp.memoryHeaps, sizeof(lay.hostMp.memoryHeaps));
            lay.guestMp.memoryTypeCount = lay.hostMp.memoryTypeCount + 1;
            lay.guestMp.memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
            lay.guestMp.memoryTypes[0].heapIndex = lay.hostMp.memoryTypes[lay.syntheticHostIdx].heapIndex;
            for (uint32_t i = 0; i < lay.hostMp.memoryTypeCount; ++i) {
                lay.guestMp.memoryTypes[i + 1] = lay.hostMp.memoryTypes[i];
            }
        } else {
            lay.guestMp = lay.hostMp;
        }
        return lay;
    }

    static uint32_t remapMemTypeBitsToGuest(const GuestMemoryLayout& lay, uint32_t hostBits) {
        if (!lay.hasSyntheticDeviceLocal) return hostBits;
        return (hostBits << 1) | ((hostBits & (1u << lay.syntheticHostIdx)) ? 1u : 0u);
    }

    static bool remapMemTypeIndexToHost(
        const GuestMemoryLayout& lay,
        uint32_t guestIdx,
        uint32_t& outHostIdx,
        bool& outGuestHostVisible,
        bool& outHostCoherent
    ) {
        if (lay.hasSyntheticDeviceLocal) {
            if (guestIdx == 0) {
                outHostIdx = lay.syntheticHostIdx;
                outGuestHostVisible = false;
                outHostCoherent = false;
                return true;
            }
            if (guestIdx - 1 >= lay.hostMp.memoryTypeCount) return false;
            outHostIdx = guestIdx - 1;
        } else {
            if (guestIdx >= lay.hostMp.memoryTypeCount) return false;
            outHostIdx = guestIdx;
        }
        VkMemoryPropertyFlags pf = lay.hostMp.memoryTypes[outHostIdx].propertyFlags;
        outGuestHostVisible = (pf & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
        outHostCoherent = (pf & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
        return true;
    }

    static bool buildAlignedMappedRange(
        VkDeviceMemory mem,
        VkDeviceSize memSize,
        VkDeviceSize atomSize,
        VkDeviceSize reqOffset,
        VkDeviceSize reqSize,
        VkMappedMemoryRange& outRange
    ) {
        if (reqOffset >= memSize) return false;
        VkDeviceSize atom = std::max<VkDeviceSize>(1, atomSize);
        VkDeviceSize alignedOff = (reqOffset / atom) * atom;
        if (alignedOff >= memSize) return false;
        VkDeviceSize alignedSize = VK_WHOLE_SIZE;
        if (reqSize != VK_WHOLE_SIZE) {
            VkDeviceSize rawEnd = (reqSize > memSize - reqOffset) ? memSize : (reqOffset + reqSize);
            VkDeviceSize rem = rawEnd % atom;
            VkDeviceSize alignedEnd = rem ? (rawEnd + (atom - rem)) : rawEnd;
            if (alignedEnd >= memSize) {
                alignedSize = VK_WHOLE_SIZE;
            } else {
                if (alignedEnd <= alignedOff) return false;
                alignedSize = alignedEnd - alignedOff;
            }
        }
        outRange = {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, mem, alignedOff, alignedSize};
        return true;
    }

    void markMemRangeGpuDirty(ClientSession& s, uint64_t memH, uint64_t start, uint64_t end,
                              bool exactBufferWrite = true) {
        auto it = s.memories.find(memH);
        if (it == s.memories.end()) return;
        auto& mem = it->second;
        if (!mem.shadowPtr || !mem.hostMapped) return;
        uint64_t maxBytes = std::min<uint64_t>(mem.shadowSize, mem.size);
        if (start >= maxBytes) return;
        if (end > maxBytes) end = maxBytes;
        if (start >= end) return;
        const uint64_t seq = s.activeSubmitSeq;
        mem.gpuDirtyRanges.push_back(GpuDirtyRange{start, end, seq, exactBufferWrite});
        if (mem.gpuDirtyRanges.size() > 128) {
            std::vector<GpuDirtyRange> merged;
            merged.reserve(mem.gpuDirtyRanges.size());
            for (const auto& r : mem.gpuDirtyRanges) {
                bool found = false;
                for (auto& m : merged) {
                    if (m.submitSeq == r.submitSeq && m.exactBufferWrite == r.exactBufferWrite) {
                        m.start = std::min(m.start, r.start);
                        m.end = std::max(m.end, r.end);
                        found = true;
                        break;
                    }
                }
                if (!found) merged.push_back(r);
            }
            mem.gpuDirtyRanges.swap(merged);
        }
    }

    void markBufferGpuDirty(ClientSession& s, uint64_t bufH, uint64_t relOffset, uint64_t relSize) {
        auto it = s.bufferBindings.find(bufH);
        if (it == s.bufferBindings.end()) return;
        const auto& b = it->second;
        if (relOffset > b.size) return;
        uint64_t start = b.offset + relOffset;
        uint64_t end = (relSize == VK_WHOLE_SIZE || relSize > b.size - relOffset)
                           ? (b.offset + b.size)
                           : (start + relSize);
        markMemRangeGpuDirty(s, b.memHandle, start, end, true);
    }

    void markLinearImageGpuDirty(ClientSession& s, uint64_t imgH) {
        if (s.optimalImages.find(imgH) != s.optimalImages.end()) return;
        auto it = s.imageMemBindings.find(imgH);
        if (it == s.imageMemBindings.end()) return;
        markMemRangeGpuDirty(s, it->second, 0, UINT64_MAX, false);
    }

    void syncMemoryRangeHostToShadow(HostMemAlloc& m, uint64_t ds, uint64_t de,
                                     bool exactBufferWrite) {
        if (!m.shadowPtr || !m.hostMapped) return;
        uint64_t maxBytes = std::min<uint64_t>(m.shadowSize, m.size);
        if (ds >= maxBytes) return;
        uint64_t segEnd = std::min<uint64_t>(de, maxBytes);
        if (segEnd <= ds) return;

        auto copySlice = [&](uint64_t s0, uint64_t s1) {
            if (s1 <= s0) return;
            uint8_t* shadowBase = static_cast<uint8_t*>(m.shadowPtr);
            const uint8_t* hostBase = static_cast<const uint8_t*>(m.hostMapped);
            if (exactBufferWrite) {
                std::memcpy(shadowBase + s0, hostBase + s0, static_cast<size_t>(s1 - s0));
                if (m.lastFlushed.size() >= s1) {
                    std::memcpy(m.lastFlushed.data() + s0, hostBase + s0, static_cast<size_t>(s1 - s0));
                }
            } else if (m.lastFlushed.size() >= s1) {
                constexpr size_t kPageSize = 4096;
                uint64_t off = s0;
                while (off < s1) {
                    size_t chunk = static_cast<size_t>(std::min<uint64_t>(kPageSize, s1 - off));
                    if (std::memcmp(shadowBase + off, m.lastFlushed.data() + off, chunk) == 0) {
                        std::memcpy(shadowBase + off, hostBase + off, chunk);
                        std::memcpy(m.lastFlushed.data() + off, hostBase + off, chunk);
                    }
                    off += chunk;
                }
            } else {
                std::memcpy(shadowBase + s0, hostBase + s0, static_cast<size_t>(s1 - s0));
            }
        };

        if (m.optimalImageBindings.empty()) {
            copySlice(ds, segEnd);
            return;
        }
        std::vector<std::pair<uint64_t, uint64_t>> excluded;
        excluded.reserve(m.optimalImageBindings.size());
        for (const auto& [_, rng] : m.optimalImageBindings) {
            uint64_t os = std::max<uint64_t>(ds, rng.first);
            uint64_t oe = std::min<uint64_t>(segEnd, rng.second);
            if (oe > os) excluded.emplace_back(os, oe);
        }
        if (excluded.empty()) {
            copySlice(ds, segEnd);
            return;
        }
        std::sort(excluded.begin(), excluded.end());
        uint64_t cur = ds;
        for (const auto& [es, ee] : excluded) {
            if (es > cur) copySlice(cur, es);
            if (ee > cur) cur = ee;
        }
        if (cur < segEnd) copySlice(cur, segEnd);
    }

    bool hasNativeTimelineSemaphore(VkDevice dev) {
        const DeviceProcs procs = getDeviceProcs(dev);
        return presenter.hasTimelineSemaphore() &&
               procs.getSemaphoreCounterValue != nullptr &&
               procs.waitSemaphores != nullptr &&
               procs.signalSemaphore != nullptr;
    }

    static void retireEmulatedFence(VkDevice dev, std::shared_ptr<VkFence>& f) {
        if (f && f.use_count() == 1 && *f != VK_NULL_HANDLE && dev != VK_NULL_HANDLE) {
            vkDestroyFence(dev, *f, nullptr);
            *f = VK_NULL_HANDLE;
        }
        f.reset();
    }

    uint64_t pollEmulatedTimeline(ClientSession& s, VkDevice dev, uint64_t sh) {
        auto it = s.emulatedTimelines.find(sh);
        if (it == s.emulatedTimelines.end()) return 0;
        auto& tl = it->second;
        size_t writeIdx = 0;
        for (size_t i = 0; i < tl.pending.size(); ++i) {
            auto& entry = tl.pending[i];
            bool signaled = !entry.fence || *entry.fence == VK_NULL_HANDLE ||
                            (dev != VK_NULL_HANDLE && vkGetFenceStatus(dev, *entry.fence) == VK_SUCCESS);
            if (signaled) {
                if (entry.value > tl.counter) tl.counter = entry.value;
                retireEmulatedFence(dev, entry.fence);
            } else {
                if (writeIdx != i) tl.pending[writeIdx] = std::move(entry);
                ++writeIdx;
            }
        }
        tl.pending.resize(writeIdx);
        return tl.counter;
    }

    void pollAllEmulatedTimelines(ClientSession& s, VkDevice dev) {
        for (auto& kv : s.emulatedTimelines) {
            pollEmulatedTimeline(s, dev, kv.first);
        }
    }

    uint64_t resolveCompletedSeqForTimeline(ClientSession& s, uint64_t semH, uint64_t completedVal) {
        auto it = s.timelineSubmitSeq.find(semH);
        if (it != s.timelineSubmitSeq.end()) {
            auto& vec = it->second;
            size_t writeIdx = 0;
            for (size_t i = 0; i < vec.size(); ++i) {
                if (vec[i].first <= completedVal) {
                    if (vec[i].second > s.maxCompletedSubmitSeq) {
                        s.maxCompletedSubmitSeq = vec[i].second;
                    }
                } else {
                    vec[writeIdx++] = vec[i];
                }
            }
            vec.resize(writeIdx);
        }
        return s.maxCompletedSubmitSeq;
    }

    uint64_t resolveCompletedSeqForFence(ClientSession& s, uint64_t fenceH) {
        auto it = s.fenceSubmitSeq.find(fenceH);
        if (it != s.fenceSubmitSeq.end()) {
            if (it->second > s.maxCompletedSubmitSeq) {
                s.maxCompletedSubmitSeq = it->second;
            }
            s.fenceSubmitSeq.erase(it);
        }
        return s.maxCompletedSubmitSeq;
    }

    void syncHostToShadow(ClientSession& s, uint64_t completedSeq = UINT64_MAX) {
        VkDevice dev = presenter.vkDevice();
        if (dev == VK_NULL_HANDLE) return;
        for (auto& [_, mem] : s.memories) {
            if (mem.gpuDirtyRanges.empty()) continue;
            if (!mem.shadowPtr || !mem.hostMapped) {
                mem.gpuDirtyRanges.clear();
                continue;
            }
            bool anyReady = false;
            for (const auto& r : mem.gpuDirtyRanges) {
                if (r.submitSeq <= completedSeq) {
                    anyReady = true;
                    break;
                }
            }
            if (!anyReady) continue;
            if (!mem.hostCoherent) {
                VkMappedMemoryRange rng{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, mem.mem, 0, VK_WHOLE_SIZE};
                vkInvalidateMappedMemoryRanges(dev, 1, &rng);
            }
            size_t keepIdx = 0;
            for (size_t i = 0; i < mem.gpuDirtyRanges.size(); ++i) {
                const auto& r = mem.gpuDirtyRanges[i];
                if (r.submitSeq <= completedSeq) {
                    syncMemoryRangeHostToShadow(mem, r.start, r.end, r.exactBufferWrite);
                } else {
                    mem.gpuDirtyRanges[keepIdx++] = r;
                }
            }
            mem.gpuDirtyRanges.resize(keepIdx);
        }
    }

    void cleanupClientResources(ClientSession& s) {
        VkDevice dev = presenter.vkDevice();
        if (dev != VK_NULL_HANDLE) {
            std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
            vkDeviceWaitIdle(dev);

            for (auto& [_, sc] : s.swapchains) {
                for (auto& img : sc.images) {
                    if (img.bufferToken) compositor.unregisterAhbBuffer(img.bufferToken);
                    s.images.erase(img.imageHandle);
                    if (img.image != VK_NULL_HANDLE) vkDestroyImage(dev, img.image, nullptr);
                    if (img.mem != VK_NULL_HANDLE) vkFreeMemory(dev, img.mem, nullptr);
                    if (img.ahb) AHardwareBuffer_release(img.ahb);
                }
                if (sc.presentFence != VK_NULL_HANDLE) vkDestroyFence(dev, sc.presentFence, nullptr);
                if (sc.presentCmdPool != VK_NULL_HANDLE) vkDestroyCommandPool(dev, sc.presentCmdPool, nullptr);
            }
            for (auto& [_, p] : s.pipelines) vkDestroyPipeline(dev, p, nullptr);
            for (auto& [_, pc] : s.pipelineCaches) vkDestroyPipelineCache(dev, pc, nullptr);
            for (auto& [_, fb] : s.framebuffers) vkDestroyFramebuffer(dev, fb, nullptr);
            for (auto& [_, rp] : s.renderPasses) vkDestroyRenderPass(dev, rp, nullptr);
            for (auto& [_, dp] : s.descPools) vkDestroyDescriptorPool(dev, dp, nullptr);
            for (auto& [_, pl] : s.pipelineLayouts) vkDestroyPipelineLayout(dev, pl, nullptr);
            for (auto& [_, dsl] : s.descSetLayouts) vkDestroyDescriptorSetLayout(dev, dsl, nullptr);
            for (auto& [_, sm] : s.shaderModules) vkDestroyShaderModule(dev, sm, nullptr);
            for (auto& [_, smp] : s.samplers) vkDestroySampler(dev, smp, nullptr);
            for (auto& [_, iv] : s.imageViews) vkDestroyImageView(dev, iv, nullptr);
            for (auto& [_, img] : s.images) vkDestroyImage(dev, img, nullptr);
            for (auto& [_, bv] : s.bufferViews) vkDestroyBufferView(dev, bv, nullptr);
            for (auto& [_, buf] : s.buffers) vkDestroyBuffer(dev, buf, nullptr);
            for (auto& [_, qp] : s.queryPools) vkDestroyQueryPool(dev, qp, nullptr);
            for (auto& [_, ev] : s.events) vkDestroyEvent(dev, ev, nullptr);
            for (auto& [_, sem] : s.semaphores) vkDestroySemaphore(dev, sem, nullptr);
            for (auto& [_, tl] : s.emulatedTimelines) {
                for (auto& entry : tl.pending) {
                    retireEmulatedFence(dev, entry.fence);
                }
            }
            for (auto& [_, f] : s.fences) vkDestroyFence(dev, f, nullptr);
            for (auto& [_, cp] : s.commandPools) vkDestroyCommandPool(dev, cp, nullptr);
            if (s.internalCmdPool != VK_NULL_HANDLE) vkDestroyCommandPool(dev, s.internalCmdPool, nullptr);
            destroyNullResources(s, dev);
            for (auto& [_, m] : s.memories) {
                if (m.hostMapped && m.mem != VK_NULL_HANDLE) vkUnmapMemory(dev, m.mem);
                if (m.mem != VK_NULL_HANDLE) vkFreeMemory(dev, m.mem, nullptr);
                if (m.shadowPtr && m.shadowPtr != MAP_FAILED) munmap(m.shadowPtr, m.shadowSize);
                if (m.memfd >= 0) ::close(m.memfd);
            }
        } else {
            for (auto& [_, m] : s.memories) {
                if (m.shadowPtr && m.shadowPtr != MAP_FAILED) munmap(m.shadowPtr, m.shadowSize);
                if (m.memfd >= 0) ::close(m.memfd);
            }
        }
        s.swapchains.clear();
        s.pipelines.clear();
        s.pipelineCaches.clear();
        s.framebuffers.clear();
        s.renderPasses.clear();
        s.descPools.clear();
        s.descSets.clear();
        s.pipelineLayouts.clear();
        s.descSetLayouts.clear();
        s.shaderModules.clear();
        s.samplers.clear();
        s.imageViews.clear();
        s.images.clear();
        s.optimalImages.clear();
        s.imageMemBindings.clear();
        s.bufferViews.clear();
        s.buffers.clear();
        s.bufferSizes.clear();
        s.bufferBindings.clear();
        s.storageBufferHandles.clear();
        s.queryPools.clear();
        s.events.clear();
        s.semaphores.clear();
        s.emulatedTimelines.clear();
        s.timelineMaxSubmitted.clear();
        s.timelineSubmitSeq.clear();
        s.fences.clear();
        s.fenceSubmitSeq.clear();
        s.submitSeqCounter = 0;
        s.activeSubmitSeq = 0;
        s.maxCompletedSubmitSeq = 0;
        s.commandBuffers.clear();
        s.commandPools.clear();
        s.memories.clear();
        s.internalCmdPool = VK_NULL_HANDLE;
    }

    bool replayCmdStream(ClientSession& s, VkCommandBuffer cmd, const uint8_t* stream, size_t streamLen,
                         std::vector<VkCommandBuffer>& transientCmds,
                         bool isSecondary = false,
                         const VkCommandBufferInheritanceInfo* fallbackInh = nullptr,
                         int depth = 0) {
        if (depth > 4) return false;
        VkDevice dev = presenter.vkDevice();
        const DeviceProcs procs = getDeviceProcs(dev);
        VkRenderPass activeRp = fallbackInh ? fallbackInh->renderPass : VK_NULL_HANDLE;
        uint32_t activeSubpass = fallbackInh ? fallbackInh->subpass : 0;
        VkFramebuffer activeFb = fallbackInh ? fallbackInh->framebuffer : VK_NULL_HANDLE;
        bool hasBoundGraphicsPipeline = false;
        bool inDynamicRendering = false;
        bool hasBoundIndexBuffer = false;

        PayloadReader r(stream, streamLen);
        while (r.remaining() >= sizeof(GpuCmdStreamPacket)) {
            GpuCmdStreamPacket pkt{};
            if (!r.readPod(pkt)) return false;
            const uint8_t* pData = r.ptr(pkt.payload_bytes);
            if (!pData) return false;
            PayloadReader pr(pData, pkt.payload_bytes);

            switch (static_cast<GpuCmdStreamOpcode>(pkt.sub_opcode)) {
                case CMD_BEGIN_COMMAND_BUFFER: {
                    uint32_t flags = 0;
                    pr.readPod(flags);
                    VkCommandBufferInheritanceInfo inh{
                        VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO, nullptr,
                        VK_NULL_HANDLE, 0, VK_NULL_HANDLE, VK_FALSE, 0, 0
                    };
                    if (pr.remaining() >= sizeof(uint32_t) + sizeof(uint64_t) + sizeof(uint32_t) + sizeof(uint64_t)) {
                        uint32_t hasInh = 0, subp = 0;
                        uint64_t rpH = 0, fbH = 0;
                        pr.readPod(hasInh);
                        pr.readPod(rpH);
                        pr.readPod(subp);
                        pr.readPod(fbH);
                        if (hasInh) {
                            auto rpit = s.renderPasses.find(rpH);
                            auto fbit = s.framebuffers.find(fbH);
                            inh.renderPass = (rpit != s.renderPasses.end()) ? rpit->second : VK_NULL_HANDLE;
                            inh.subpass = subp;
                            inh.framebuffer = (fbit != s.framebuffers.end()) ? fbit->second : VK_NULL_HANDLE;
                        } else if (fallbackInh) {
                            inh = *fallbackInh;
                        }
                    } else if (fallbackInh) {
                        inh = *fallbackInh;
                    }
                    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr,
                                                flags | VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
                                                isSecondary ? &inh : nullptr};
                    vkBeginCommandBuffer(cmd, &bi);
                    break;
                }
                case CMD_END_COMMAND_BUFFER: {
                    vkEndCommandBuffer(cmd);
                    break;
                }
                case CMD_BIND_PIPELINE: {
                    uint32_t bindPt = 0;
                    uint64_t pipeH = 0;
                    if (pr.readPod(bindPt) && pr.readPod(pipeH)) {
                        auto it = s.pipelines.find(pipeH);
                        if (static_cast<VkPipelineBindPoint>(bindPt) == VK_PIPELINE_BIND_POINT_GRAPHICS) {
                            hasBoundGraphicsPipeline = (it != s.pipelines.end());
                        }
                        if (it != s.pipelines.end()) {
                            vkCmdBindPipeline(cmd, static_cast<VkPipelineBindPoint>(bindPt), it->second);
                        }
                    }
                    break;
                }
                case CMD_SET_VIEWPORT: {
                    uint32_t first = 0, count = 0;
                    if (pr.readPod(first) && pr.readPod(count) && count <= 16) {
                        std::vector<VkViewport> vps(count);
                        if (pr.readBytes(vps.data(), count * sizeof(VkViewport))) {
                            vkCmdSetViewport(cmd, first, count, vps.data());
                        }
                    }
                    break;
                }
                case CMD_SET_SCISSOR: {
                    uint32_t first = 0, count = 0;
                    if (pr.readPod(first) && pr.readPod(count) && count <= 16) {
                        std::vector<VkRect2D> scs(count);
                        if (pr.readBytes(scs.data(), count * sizeof(VkRect2D))) {
                            vkCmdSetScissor(cmd, first, count, scs.data());
                        }
                    }
                    break;
                }
                case CMD_SET_LINE_WIDTH: {
                    float w = 1.0f;
                    if (pr.readPod(w)) vkCmdSetLineWidth(cmd, w);
                    break;
                }
                case CMD_SET_DEPTH_BIAS: {
                    float c = 0, cl = 0, sl = 0;
                    if (pr.readPod(c) && pr.readPod(cl) && pr.readPod(sl)) {
                        vkCmdSetDepthBias(cmd, c, cl, sl);
                    }
                    break;
                }
                case CMD_SET_BLEND_CONSTANTS: {
                    float bc[4]{};
                    if (pr.readBytes(bc, sizeof(bc))) vkCmdSetBlendConstants(cmd, bc);
                    break;
                }
                case CMD_SET_DEPTH_BOUNDS: {
                    float mn = 0, mx = 1;
                    if (pr.readPod(mn) && pr.readPod(mx)) vkCmdSetDepthBounds(cmd, mn, mx);
                    break;
                }
                case CMD_SET_STENCIL_COMPARE_MASK: {
                    uint32_t face = 0, mask = 0;
                    if (pr.readPod(face) && pr.readPod(mask)) vkCmdSetStencilCompareMask(cmd, face, mask);
                    break;
                }
                case CMD_SET_STENCIL_WRITE_MASK: {
                    uint32_t face = 0, mask = 0;
                    if (pr.readPod(face) && pr.readPod(mask)) vkCmdSetStencilWriteMask(cmd, face, mask);
                    break;
                }
                case CMD_SET_STENCIL_REFERENCE: {
                    uint32_t face = 0, ref = 0;
                    if (pr.readPod(face) && pr.readPod(ref)) vkCmdSetStencilReference(cmd, face, ref);
                    break;
                }
                case CMD_BIND_DESCRIPTOR_SETS: {
                    uint32_t bindPt = 0, firstSet = 0, setCount = 0, dynCount = 0;
                    uint64_t layoutH = 0;
                    if (pr.readPod(bindPt) && pr.readPod(layoutH) && pr.readPod(firstSet) &&
                        pr.readPod(setCount) && pr.readPod(dynCount) && setCount <= 32 && dynCount <= 64) {
                        std::vector<VkDescriptorSet> sets;
                        sets.reserve(setCount);
                        for (uint32_t i = 0; i < setCount; ++i) {
                            uint64_t sh = 0;
                            if (!pr.readPod(sh)) break;
                            auto it = s.descSets.find(sh);
                            if (it != s.descSets.end()) sets.push_back(it->second);
                        }
                        std::vector<uint32_t> dynOffs(dynCount);
                        if (dynCount > 0) pr.readBytes(dynOffs.data(), dynCount * sizeof(uint32_t));
                        auto lIt = s.pipelineLayouts.find(layoutH);
                        if (lIt != s.pipelineLayouts.end() && sets.size() == setCount) {
                            vkCmdBindDescriptorSets(cmd, static_cast<VkPipelineBindPoint>(bindPt), lIt->second,
                                                    firstSet, setCount, sets.data(), dynCount, dynOffs.data());
                        }
                    }
                    break;
                }
                case CMD_BIND_INDEX_BUFFER: {
                    uint64_t bufH = 0, off = 0;
                    uint32_t idxType = 0;
                    if (pr.readPod(bufH) && pr.readPod(off) && pr.readPod(idxType)) {
                        auto it = s.buffers.find(bufH);
                        hasBoundIndexBuffer = (it != s.buffers.end());
                        if (it != s.buffers.end()) {
                            vkCmdBindIndexBuffer(cmd, it->second, off, static_cast<VkIndexType>(idxType));
                        }
                    }
                    break;
                }
                case CMD_BIND_VERTEX_BUFFERS: {
                    uint32_t first = 0, count = 0;
                    if (pr.readPod(first) && pr.readPod(count) && count <= 32) {
                        std::vector<VkBuffer> bufs(count);
                        std::vector<VkDeviceSize> offs(count);
                        const bool nativeRob2 = hasEnabledDeviceExt(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME);
                        bool ok = true;
                        for (uint32_t i = 0; i < count; ++i) {
                            uint64_t bh = 0;
                            if (!pr.readPod(bh) || !pr.readPod(offs[i])) { ok = false; break; }
                            if (bh == 0) {
                                if (nativeRob2) {
                                    bufs[i] = VK_NULL_HANDLE;
                                } else if (ensureNullResources(s)) {
                                    bufs[i] = s.nullBuffer;
                                    offs[i] = 0;
                                } else {
                                    ok = false;
                                    break;
                                }
                            } else {
                                auto it = s.buffers.find(bh);
                                if (it == s.buffers.end()) { ok = false; break; }
                                bufs[i] = it->second;
                            }
                        }
                        if (ok && count > 0) vkCmdBindVertexBuffers(cmd, first, count, bufs.data(), offs.data());
                    }
                    break;
                }
                case CMD_DRAW: {
                    uint32_t vc = 0, ic = 0, fv = 0, fi = 0;
                    if (pr.readPod(vc) && pr.readPod(ic) && pr.readPod(fv) && pr.readPod(fi)) {
                        if (hasBoundGraphicsPipeline && (isSecondary || activeRp != VK_NULL_HANDLE || inDynamicRendering)) {
                            vkCmdDraw(cmd, vc, ic, fv, fi);
                        } else {
                            LOGW("Skipping CMD_DRAW without bound pipeline or active render pass");
                        }
                    }
                    break;
                }
                case CMD_DRAW_INDEXED: {
                    uint32_t ic = 0, inst = 0, fi = 0, fiInst = 0;
                    int32_t vo = 0;
                    if (pr.readPod(ic) && pr.readPod(inst) && pr.readPod(fi) && pr.readPod(vo) && pr.readPod(fiInst)) {
                        if (hasBoundGraphicsPipeline && hasBoundIndexBuffer &&
                            (isSecondary || activeRp != VK_NULL_HANDLE || inDynamicRendering)) {
                            vkCmdDrawIndexed(cmd, ic, inst, fi, vo, fiInst);
                        } else {
                            LOGW("Skipping CMD_DRAW_INDEXED without bound pipeline/indexBuffer or active render pass");
                        }
                    }
                    break;
                }
                case CMD_DISPATCH: {
                    uint32_t x = 1, y = 1, z = 1;
                    if (pr.readPod(x) && pr.readPod(y) && pr.readPod(z)) {
                        vkCmdDispatch(cmd, x, y, z);
                        for (const auto& [sbh, _] : s.storageBufferHandles) {
                            markBufferGpuDirty(s, sbh, 0, VK_WHOLE_SIZE);
                        }
                    }
                    break;
                }
                case CMD_COPY_BUFFER: {
                    uint64_t srcH = 0, dstH = 0;
                    uint32_t count = 0;
                    if (pr.readPod(srcH) && pr.readPod(dstH) && pr.readPod(count) && count <= 64) {
                        std::vector<VkBufferCopy> regs(count);
                        if (pr.readBytes(regs.data(), count * sizeof(VkBufferCopy))) {
                            auto sit = s.buffers.find(srcH);
                            auto dit = s.buffers.find(dstH);
                            if (sit != s.buffers.end() && dit != s.buffers.end()) {
                                vkCmdCopyBuffer(cmd, sit->second, dit->second, count, regs.data());
                                for (const auto& reg : regs) {
                                    markBufferGpuDirty(s, dstH, reg.dstOffset, reg.size);
                                }
                            }
                        }
                    }
                    break;
                }
                case CMD_COPY_BUFFER_TO_IMAGE: {
                    uint64_t bufH = 0, imgH = 0;
                    uint32_t layout = 0, count = 0;
                    if (pr.readPod(bufH) && pr.readPod(imgH) && pr.readPod(layout) && pr.readPod(count) && count <= 64) {
                        std::vector<VkBufferImageCopy> regs(count);
                        if (pr.readBytes(regs.data(), count * sizeof(VkBufferImageCopy))) {
                            auto bit = s.buffers.find(bufH);
                            auto iit = s.images.find(imgH);
                            if (bit != s.buffers.end() && iit != s.images.end()) {
                                vkCmdCopyBufferToImage(cmd, bit->second, iit->second,
                                                       static_cast<VkImageLayout>(layout), count, regs.data());
                                markLinearImageGpuDirty(s, imgH);
                            }
                        }
                    }
                    break;
                }
                case CMD_COPY_IMAGE_TO_BUFFER: {
                    uint64_t imgH = 0, bufH = 0;
                    uint32_t layout = 0, count = 0;
                    if (pr.readPod(imgH) && pr.readPod(bufH) && pr.readPod(layout) && pr.readPod(count) && count <= 64) {
                        std::vector<VkBufferImageCopy> regs(count);
                        if (pr.readBytes(regs.data(), count * sizeof(VkBufferImageCopy))) {
                            auto iit = s.images.find(imgH);
                            auto bit = s.buffers.find(bufH);
                            if (iit != s.images.end() && bit != s.buffers.end()) {
                                vkCmdCopyImageToBuffer(cmd, iit->second, static_cast<VkImageLayout>(layout),
                                                       bit->second, count, regs.data());
                                markBufferGpuDirty(s, bufH, 0, VK_WHOLE_SIZE);
                            }
                        }
                    }
                    break;
                }
                case CMD_COPY_IMAGE: {
                    uint64_t srcH = 0, dstH = 0;
                    uint32_t srcL = 0, dstL = 0, count = 0;
                    if (pr.readPod(srcH) && pr.readPod(srcL) && pr.readPod(dstH) && pr.readPod(dstL) && pr.readPod(count) && count <= 64) {
                        std::vector<VkImageCopy> regs(count);
                        if (pr.readBytes(regs.data(), count * sizeof(VkImageCopy))) {
                            auto sit = s.images.find(srcH);
                            auto dit = s.images.find(dstH);
                            if (sit != s.images.end() && dit != s.images.end()) {
                                vkCmdCopyImage(cmd, sit->second, static_cast<VkImageLayout>(srcL),
                                               dit->second, static_cast<VkImageLayout>(dstL), count, regs.data());
                                markLinearImageGpuDirty(s, dstH);
                            }
                        }
                    }
                    break;
                }
                case CMD_BLIT_IMAGE: {
                    uint64_t srcH = 0, dstH = 0;
                    uint32_t srcL = 0, dstL = 0, count = 0, filter = 0;
                    if (pr.readPod(srcH) && pr.readPod(srcL) && pr.readPod(dstH) && pr.readPod(dstL) &&
                        pr.readPod(count) && pr.readPod(filter) && count <= 64) {
                        std::vector<VkImageBlit> regs(count);
                        if (pr.readBytes(regs.data(), count * sizeof(VkImageBlit))) {
                            auto sit = s.images.find(srcH);
                            auto dit = s.images.find(dstH);
                            if (sit != s.images.end() && dit != s.images.end()) {
                                vkCmdBlitImage(cmd, sit->second, static_cast<VkImageLayout>(srcL),
                                               dit->second, static_cast<VkImageLayout>(dstL),
                                               count, regs.data(), static_cast<VkFilter>(filter));
                                markLinearImageGpuDirty(s, dstH);
                            }
                        }
                    }
                    break;
                }
                case CMD_CLEAR_COLOR_IMAGE: {
                    uint64_t imgH = 0;
                    uint32_t layout = 0, count = 0;
                    VkClearColorValue color{};
                    if (pr.readPod(imgH) && pr.readPod(layout) && pr.readPod(color) && pr.readPod(count) && count <= 32) {
                        std::vector<VkImageSubresourceRange> rngs(count);
                        if (pr.readBytes(rngs.data(), count * sizeof(VkImageSubresourceRange))) {
                            auto iit = s.images.find(imgH);
                            if (iit != s.images.end()) {
                                vkCmdClearColorImage(cmd, iit->second, static_cast<VkImageLayout>(layout), &color, count, rngs.data());
                                markLinearImageGpuDirty(s, imgH);
                            }
                        }
                    }
                    break;
                }
                case CMD_PIPELINE_BARRIER: {
                    uint32_t srcStage = 0, dstStage = 0, depFlags = 0;
                    uint32_t memCnt = 0, bufCnt = 0, imgCnt = 0;
                    if (pr.readPod(srcStage) && pr.readPod(dstStage) && pr.readPod(depFlags) &&
                        pr.readPod(memCnt) && pr.readPod(bufCnt) && pr.readPod(imgCnt) &&
                        memCnt <= 32 && bufCnt <= 64 && imgCnt <= 64) {
                        std::vector<VkMemoryBarrier> mbs(memCnt);
                        for (uint32_t i = 0; i < memCnt; ++i) {
                            mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                            pr.readPod(mbs[i].srcAccessMask);
                            pr.readPod(mbs[i].dstAccessMask);
                        }
                        std::vector<VkBufferMemoryBarrier> bbs(bufCnt);
                        for (uint32_t i = 0; i < bufCnt; ++i) {
                            uint64_t bh = 0;
                            bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                            pr.readPod(bbs[i].srcAccessMask);
                            pr.readPod(bbs[i].dstAccessMask);
                            pr.readPod(bbs[i].srcQueueFamilyIndex);
                            pr.readPod(bbs[i].dstQueueFamilyIndex);
                            pr.readPod(bh);
                            pr.readPod(bbs[i].offset);
                            pr.readPod(bbs[i].size);
                            auto it = s.buffers.find(bh);
                            bbs[i].buffer = (it != s.buffers.end()) ? it->second : VK_NULL_HANDLE;
                        }
                        std::vector<VkImageMemoryBarrier> ibs(imgCnt);
                        for (uint32_t i = 0; i < imgCnt; ++i) {
                            uint64_t ih = 0;
                            ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                            pr.readPod(ibs[i].srcAccessMask);
                            pr.readPod(ibs[i].dstAccessMask);
                            pr.readPod(ibs[i].oldLayout);
                            pr.readPod(ibs[i].newLayout);
                            pr.readPod(ibs[i].srcQueueFamilyIndex);
                            pr.readPod(ibs[i].dstQueueFamilyIndex);
                            pr.readPod(ih);
                            pr.readPod(ibs[i].subresourceRange);
                            auto it = s.images.find(ih);
                            ibs[i].image = (it != s.images.end()) ? it->second : VK_NULL_HANDLE;
                        }
                        vkCmdPipelineBarrier(cmd, srcStage, dstStage, depFlags,
                                             memCnt, mbs.data(), bufCnt, bbs.data(), imgCnt, ibs.data());
                    }
                    break;
                }
                case CMD_PUSH_CONSTANTS: {
                    uint64_t layoutH = 0;
                    uint32_t stages = 0, offset = 0, size = 0;
                    if (pr.readPod(layoutH) && pr.readPod(stages) && pr.readPod(offset) && pr.readPod(size) && size <= 512) {
                        const uint8_t* vals = pr.ptr(size);
                        auto it = s.pipelineLayouts.find(layoutH);
                        if (vals && it != s.pipelineLayouts.end()) {
                            vkCmdPushConstants(cmd, it->second, stages, offset, size, vals);
                        }
                    }
                    break;
                }
                case CMD_BEGIN_RENDER_PASS: {
                    uint64_t rpH = 0, fbH = 0;
                    VkRect2D area{};
                    uint32_t clearCnt = 0, contents = 0;
                    if (pr.readPod(rpH) && pr.readPod(fbH) && pr.readPod(area) &&
                        pr.readPod(clearCnt) && pr.readPod(contents) && clearCnt <= 16) {
                        std::vector<VkClearValue> clears(clearCnt);
                        if (clearCnt > 0) pr.readBytes(clears.data(), clearCnt * sizeof(VkClearValue));
                        uint32_t attBeginCnt = 0;
                        std::vector<VkImageView> attViews;
                        if (pr.remaining() >= sizeof(uint32_t) && pr.readPod(attBeginCnt) && attBeginCnt > 0 && attBeginCnt <= 32) {
                            attViews.resize(attBeginCnt, VK_NULL_HANDLE);
                            for (uint32_t i = 0; i < attBeginCnt; ++i) {
                                uint64_t ivh = 0;
                                if (pr.readPod(ivh)) {
                                    auto ivIt = s.imageViews.find(ivh);
                                    if (ivIt != s.imageViews.end()) attViews[i] = ivIt->second;
                                }
                            }
                        }
                        auto rpit = s.renderPasses.find(rpH);
                        auto fbit = s.framebuffers.find(fbH);
                        if (rpit != s.renderPasses.end() && fbit != s.framebuffers.end()) {
                            activeRp = rpit->second;
                            activeSubpass = 0;
                            activeFb = fbit->second;
                            VkRenderPassAttachmentBeginInfo attBi{
                                VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO, nullptr,
                                static_cast<uint32_t>(attViews.size()),
                                attViews.empty() ? nullptr : attViews.data()
                            };
                            VkRenderPassBeginInfo bi{
                                VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                                attViews.empty() ? nullptr : &attBi,
                                rpit->second, fbit->second, area, clearCnt, clears.data()
                            };
                            vkCmdBeginRenderPass(cmd, &bi, static_cast<VkSubpassContents>(contents));
                        }
                    }
                    break;
                }
                case CMD_NEXT_SUBPASS: {
                    uint32_t contents = 0;
                    if (pr.readPod(contents)) {
                        ++activeSubpass;
                        vkCmdNextSubpass(cmd, static_cast<VkSubpassContents>(contents));
                    }
                    break;
                }
                case CMD_END_RENDER_PASS: {
                    vkCmdEndRenderPass(cmd);
                    activeRp = VK_NULL_HANDLE;
                    activeSubpass = 0;
                    activeFb = VK_NULL_HANDLE;
                    break;
                }
                case CMD_FILL_BUFFER: {
                    uint64_t bufH = 0, offset = 0, size = 0;
                    uint32_t data = 0;
                    if (pr.readPod(bufH) && pr.readPod(offset) && pr.readPod(size) && pr.readPod(data)) {
                        auto it = s.buffers.find(bufH);
                        if (it != s.buffers.end()) {
                            vkCmdFillBuffer(cmd, it->second, offset, size, data);
                            markBufferGpuDirty(s, bufH, offset, size);
                        }
                    }
                    break;
                }
                case CMD_UPDATE_BUFFER: {
                    uint64_t bufH = 0, offset = 0, size = 0;
                    if (pr.readPod(bufH) && pr.readPod(offset) && pr.readPod(size) && size <= 65536) {
                        const uint8_t* ptr = pr.ptr(static_cast<size_t>(size));
                        auto it = s.buffers.find(bufH);
                        if (ptr && it != s.buffers.end()) {
                            vkCmdUpdateBuffer(cmd, it->second, offset, size, ptr);
                            markBufferGpuDirty(s, bufH, offset, size);
                        }
                    }
                    break;
                }
                case CMD_RESET_QUERY_POOL: {
                    uint64_t qpH = 0;
                    uint32_t first = 0, cnt = 0;
                    if (pr.readPod(qpH) && pr.readPod(first) && pr.readPod(cnt)) {
                        auto it = s.queryPools.find(qpH);
                        if (it != s.queryPools.end()) vkCmdResetQueryPool(cmd, it->second, first, cnt);
                    }
                    break;
                }
                case CMD_BEGIN_QUERY: {
                    uint64_t qpH = 0;
                    uint32_t q = 0, flags = 0;
                    if (pr.readPod(qpH) && pr.readPod(q) && pr.readPod(flags)) {
                        auto it = s.queryPools.find(qpH);
                        if (it != s.queryPools.end()) vkCmdBeginQuery(cmd, it->second, q, flags);
                    }
                    break;
                }
                case CMD_END_QUERY: {
                    uint64_t qpH = 0;
                    uint32_t q = 0;
                    if (pr.readPod(qpH) && pr.readPod(q)) {
                        auto it = s.queryPools.find(qpH);
                        if (it != s.queryPools.end()) vkCmdEndQuery(cmd, it->second, q);
                    }
                    break;
                }
                case CMD_WRITE_TIMESTAMP: {
                    uint32_t stage = 0, q = 0;
                    uint64_t qpH = 0;
                    if (pr.readPod(stage) && pr.readPod(qpH) && pr.readPod(q)) {
                        auto it = s.queryPools.find(qpH);
                        if (it != s.queryPools.end()) {
                            vkCmdWriteTimestamp(cmd, static_cast<VkPipelineStageFlagBits>(stage), it->second, q);
                        }
                    }
                    break;
                }
                case CMD_COPY_QUERY_POOL_RESULTS: {
                    uint64_t qpH = 0, dstBufH = 0, dstOff = 0, stride = 0;
                    uint32_t first = 0, cnt = 0, flags = 0;
                    if (pr.readPod(qpH) && pr.readPod(first) && pr.readPod(cnt) &&
                        pr.readPod(dstBufH) && pr.readPod(dstOff) && pr.readPod(stride) && pr.readPod(flags)) {
                        auto qit = s.queryPools.find(qpH);
                        auto bit = s.buffers.find(dstBufH);
                        if (qit != s.queryPools.end() && bit != s.buffers.end()) {
                            vkCmdCopyQueryPoolResults(cmd, qit->second, first, cnt,
                                                      bit->second, dstOff, stride, flags);
                            markBufferGpuDirty(s, dstBufH, dstOff, VK_WHOLE_SIZE);
                        }
                    }
                    break;
                }
                case CMD_DRAW_INDIRECT: {
                    uint64_t bufH = 0, offset = 0;
                    uint32_t drawCnt = 0, stride = 0;
                    if (pr.readPod(bufH) && pr.readPod(offset) && pr.readPod(drawCnt) && pr.readPod(stride)) {
                        auto bit = s.buffers.find(bufH);
                        if (bit != s.buffers.end()) {
                            if (hasBoundGraphicsPipeline && (isSecondary || activeRp != VK_NULL_HANDLE || inDynamicRendering)) {
                                vkCmdDrawIndirect(cmd, bit->second, offset, drawCnt, stride);
                            } else {
                                LOGW("Skipping CMD_DRAW without bound pipeline or active render pass");
                            }
                        }
                    }
                    break;
                }
                case CMD_DRAW_INDEXED_INDIRECT: {
                    uint64_t bufH = 0, offset = 0;
                    uint32_t drawCnt = 0, stride = 0;
                    if (pr.readPod(bufH) && pr.readPod(offset) && pr.readPod(drawCnt) && pr.readPod(stride)) {
                        auto bit = s.buffers.find(bufH);
                        if (bit != s.buffers.end()) {
                            if (hasBoundGraphicsPipeline && hasBoundIndexBuffer &&
                                (isSecondary || activeRp != VK_NULL_HANDLE || inDynamicRendering)) {
                                vkCmdDrawIndexedIndirect(cmd, bit->second, offset, drawCnt, stride);
                            } else {
                                LOGW("Skipping CMD_DRAW_INDEXED without bound pipeline/indexBuffer or active render pass");
                            }
                        }
                    }
                    break;
                }
                case CMD_DISPATCH_INDIRECT: {
                    uint64_t bufH = 0, offset = 0;
                    if (pr.readPod(bufH) && pr.readPod(offset)) {
                        auto bit = s.buffers.find(bufH);
                        if (bit != s.buffers.end()) {
                            vkCmdDispatchIndirect(cmd, bit->second, offset);
                            for (const auto& [sbh, _] : s.storageBufferHandles) {
                                markBufferGpuDirty(s, sbh, 0, VK_WHOLE_SIZE);
                            }
                        }
                    }
                    break;
                }
                case CMD_CLEAR_DEPTH_STENCIL_IMAGE: {
                    uint64_t imgH = 0;
                    uint32_t layout = 0, rngCnt = 0;
                    VkClearDepthStencilValue dsVal{};
                    if (pr.readPod(imgH) && pr.readPod(layout) && pr.readPod(dsVal) &&
                        pr.readPod(rngCnt) && rngCnt <= 32) {
                        std::vector<VkImageSubresourceRange> rngs(rngCnt);
                        if (rngCnt > 0 && pr.readBytes(rngs.data(), rngCnt * sizeof(VkImageSubresourceRange))) {
                            auto iit = s.images.find(imgH);
                            if (iit != s.images.end()) {
                                vkCmdClearDepthStencilImage(cmd, iit->second,
                                                            static_cast<VkImageLayout>(layout),
                                                            &dsVal, rngCnt, rngs.data());
                            }
                        }
                    }
                    break;
                }
                case CMD_CLEAR_ATTACHMENTS: {
                    uint32_t attCnt = 0, rectCnt = 0;
                    if (pr.readPod(attCnt) && pr.readPod(rectCnt) && attCnt <= 32 && rectCnt <= 64) {
                        std::vector<VkClearAttachment> atts(attCnt);
                        std::vector<VkClearRect> rects(rectCnt);
                        bool ok = true;
                        if (attCnt > 0) ok = ok && pr.readBytes(atts.data(), attCnt * sizeof(VkClearAttachment));
                        if (rectCnt > 0) ok = ok && pr.readBytes(rects.data(), rectCnt * sizeof(VkClearRect));
                        if (ok && attCnt > 0 && rectCnt > 0) {
                            vkCmdClearAttachments(cmd, attCnt, atts.data(), rectCnt, rects.data());
                        }
                    }
                    break;
                }
                case CMD_RESOLVE_IMAGE: {
                    uint64_t srcH = 0, dstH = 0;
                    uint32_t srcL = 0, dstL = 0, cnt = 0;
                    if (pr.readPod(srcH) && pr.readPod(srcL) && pr.readPod(dstH) &&
                        pr.readPod(dstL) && pr.readPod(cnt) && cnt <= 64) {
                        std::vector<VkImageResolve> regs(cnt);
                        if (cnt > 0 && pr.readBytes(regs.data(), cnt * sizeof(VkImageResolve))) {
                            auto sit = s.images.find(srcH);
                            auto dit = s.images.find(dstH);
                            if (sit != s.images.end() && dit != s.images.end()) {
                                vkCmdResolveImage(cmd, sit->second, static_cast<VkImageLayout>(srcL),
                                                  dit->second, static_cast<VkImageLayout>(dstL),
                                                  cnt, regs.data());
                                markLinearImageGpuDirty(s, dstH);
                            }
                        }
                    }
                    break;
                }
                case CMD_SET_EVENT: {
                    uint64_t evH = 0;
                    uint32_t stageMask = 0;
                    if (pr.readPod(evH) && pr.readPod(stageMask)) {
                        auto eit = s.events.find(evH);
                        if (eit != s.events.end()) {
                            vkCmdSetEvent(cmd, eit->second, stageMask);
                        }
                    }
                    break;
                }
                case CMD_RESET_EVENT: {
                    uint64_t evH = 0;
                    uint32_t stageMask = 0;
                    if (pr.readPod(evH) && pr.readPod(stageMask)) {
                        auto eit = s.events.find(evH);
                        if (eit != s.events.end()) {
                            vkCmdResetEvent(cmd, eit->second, stageMask);
                        }
                    }
                    break;
                }
                case CMD_WAIT_EVENTS: {
                    uint32_t evCnt = 0;
                    if (pr.readPod(evCnt) && evCnt <= 32) {
                        std::vector<VkEvent> evs;
                        evs.reserve(evCnt);
                        bool ok = true;
                        for (uint32_t i = 0; i < evCnt; ++i) {
                            uint64_t eh = 0;
                            if (!pr.readPod(eh)) { ok = false; break; }
                            auto eit = s.events.find(eh);
                            if (eit != s.events.end()) evs.push_back(eit->second);
                        }
                        uint32_t srcStage = 0, dstStage = 0, memCnt = 0, bufCnt = 0, imgCnt = 0;
                        if (ok && pr.readPod(srcStage) && pr.readPod(dstStage) &&
                            pr.readPod(memCnt) && pr.readPod(bufCnt) && pr.readPod(imgCnt) &&
                            memCnt <= 32 && bufCnt <= 64 && imgCnt <= 64) {
                            std::vector<VkMemoryBarrier> mbs(memCnt);
                            for (uint32_t i = 0; i < memCnt; ++i) {
                                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                                pr.readPod(mbs[i].srcAccessMask);
                                pr.readPod(mbs[i].dstAccessMask);
                            }
                            std::vector<VkBufferMemoryBarrier> bbs(bufCnt);
                            for (uint32_t i = 0; i < bufCnt; ++i) {
                                uint64_t bh = 0;
                                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                                pr.readPod(bbs[i].srcAccessMask);
                                pr.readPod(bbs[i].dstAccessMask);
                                pr.readPod(bbs[i].srcQueueFamilyIndex);
                                pr.readPod(bbs[i].dstQueueFamilyIndex);
                                pr.readPod(bh);
                                pr.readPod(bbs[i].offset);
                                pr.readPod(bbs[i].size);
                                auto it = s.buffers.find(bh);
                                bbs[i].buffer = (it != s.buffers.end()) ? it->second : VK_NULL_HANDLE;
                            }
                            std::vector<VkImageMemoryBarrier> ibs(imgCnt);
                            for (uint32_t i = 0; i < imgCnt; ++i) {
                                uint64_t ih = 0;
                                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                                pr.readPod(ibs[i].srcAccessMask);
                                pr.readPod(ibs[i].dstAccessMask);
                                pr.readPod(ibs[i].oldLayout);
                                pr.readPod(ibs[i].newLayout);
                                pr.readPod(ibs[i].srcQueueFamilyIndex);
                                pr.readPod(ibs[i].dstQueueFamilyIndex);
                                pr.readPod(ih);
                                pr.readPod(ibs[i].subresourceRange);
                                auto it = s.images.find(ih);
                                ibs[i].image = (it != s.images.end()) ? it->second : VK_NULL_HANDLE;
                            }
                            if (!evs.empty()) {
                                vkCmdWaitEvents(cmd, static_cast<uint32_t>(evs.size()), evs.data(),
                                                srcStage, dstStage,
                                                memCnt, mbs.data(), bufCnt, bbs.data(), imgCnt, ibs.data());
                            } else {
                                vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0,
                                                     memCnt, mbs.data(), bufCnt, bbs.data(), imgCnt, ibs.data());
                            }
                        }
                    }
                    break;
                }
                case CMD_EXECUTE_COMMANDS: {
                    uint32_t cnt = 0;
                    if (pr.readPod(cnt) && cnt > 0 && cnt <= 128) {
                        std::vector<VkCommandBuffer> secCbs;
                        secCbs.reserve(cnt);
                        VkCommandBufferInheritanceInfo defInh{
                            VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO, nullptr,
                            activeRp, activeSubpass, activeFb, VK_FALSE, 0, 0
                        };
                        for (uint32_t i = 0; i < cnt; ++i) {
                            uint64_t subH = 0;
                            uint32_t subBytes = 0;
                            if (!pr.readPod(subH) || !pr.readPod(subBytes)) break;
                            const uint8_t* subPtr = pr.ptr(subBytes);
                            if (!subPtr) break;
                            VkCommandBuffer secCb = VK_NULL_HANDLE;
                            if (s.internalCmdPool != VK_NULL_HANDLE) {
                                VkCommandBufferAllocateInfo ai{
                                    VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr,
                                    s.internalCmdPool, VK_COMMAND_BUFFER_LEVEL_SECONDARY, 1
                                };
                                if (vkAllocateCommandBuffers(dev, &ai, &secCb) == VK_SUCCESS && secCb != VK_NULL_HANDLE) {
                                    transientCmds.push_back(secCb);
                                    replayCmdStream(s, secCb, subPtr, subBytes, transientCmds, true, &defInh, depth + 1);
                                    secCbs.push_back(secCb);
                                }
                            }
                        }
                        if (!secCbs.empty()) {
                            vkCmdExecuteCommands(cmd, static_cast<uint32_t>(secCbs.size()), secCbs.data());
                        }
                    }
                    break;
                }
                case CMD_SET_CULL_MODE: {
                    uint32_t cullMode = 0;
                    if (pr.readPod(cullMode) && procs.cmdSetCullMode) {
                        procs.cmdSetCullMode(cmd, cullMode);
                    }
                    break;
                }
                case CMD_SET_FRONT_FACE: {
                    uint32_t frontFace = 0;
                    if (pr.readPod(frontFace) && procs.cmdSetFrontFace) {
                        procs.cmdSetFrontFace(cmd, static_cast<VkFrontFace>(frontFace));
                    }
                    break;
                }
                case CMD_SET_PRIMITIVE_TOPOLOGY: {
                    uint32_t topo = 0;
                    if (pr.readPod(topo) && procs.cmdSetPrimitiveTopology) {
                        procs.cmdSetPrimitiveTopology(cmd, static_cast<VkPrimitiveTopology>(topo));
                    }
                    break;
                }
                case CMD_SET_VIEWPORT_WITH_COUNT: {
                    uint32_t count = 0;
                    if (pr.readPod(count) && count <= 16) {
                        std::vector<VkViewport> vps(count);
                        if (count == 0 || pr.readBytes(vps.data(), count * sizeof(VkViewport))) {
                            if (procs.cmdSetViewportWithCount) {
                                procs.cmdSetViewportWithCount(cmd, count, vps.data());
                            } else if (count > 0) {
                                vkCmdSetViewport(cmd, 0, count, vps.data());
                            }
                        }
                    }
                    break;
                }
                case CMD_SET_SCISSOR_WITH_COUNT: {
                    uint32_t count = 0;
                    if (pr.readPod(count) && count <= 16) {
                        std::vector<VkRect2D> scs(count);
                        if (count == 0 || pr.readBytes(scs.data(), count * sizeof(VkRect2D))) {
                            if (procs.cmdSetScissorWithCount) {
                                procs.cmdSetScissorWithCount(cmd, count, scs.data());
                            } else if (count > 0) {
                                vkCmdSetScissor(cmd, 0, count, scs.data());
                            }
                        }
                    }
                    break;
                }
                case CMD_SET_DEPTH_TEST_ENABLE: {
                    VkBool32 enable = VK_FALSE;
                    if (pr.readPod(enable) && procs.cmdSetDepthTestEnable) {
                        procs.cmdSetDepthTestEnable(cmd, enable);
                    }
                    break;
                }
                case CMD_SET_DEPTH_WRITE_ENABLE: {
                    VkBool32 enable = VK_FALSE;
                    if (pr.readPod(enable) && procs.cmdSetDepthWriteEnable) {
                        procs.cmdSetDepthWriteEnable(cmd, enable);
                    }
                    break;
                }
                case CMD_SET_DEPTH_COMPARE_OP: {
                    uint32_t op = 0;
                    if (pr.readPod(op) && procs.cmdSetDepthCompareOp) {
                        procs.cmdSetDepthCompareOp(cmd, static_cast<VkCompareOp>(op));
                    }
                    break;
                }
                case CMD_SET_DEPTH_BOUNDS_TEST_ENABLE: {
                    VkBool32 enable = VK_FALSE;
                    if (pr.readPod(enable) && procs.cmdSetDepthBoundsTestEnable) {
                        procs.cmdSetDepthBoundsTestEnable(cmd, enable);
                    }
                    break;
                }
                case CMD_SET_STENCIL_TEST_ENABLE: {
                    VkBool32 enable = VK_FALSE;
                    if (pr.readPod(enable) && procs.cmdSetStencilTestEnable) {
                        procs.cmdSetStencilTestEnable(cmd, enable);
                    }
                    break;
                }
                case CMD_SET_STENCIL_OP: {
                    uint32_t faceMask = 0, failOp = 0, passOp = 0, depthFailOp = 0, compareOp = 0;
                    if (pr.readPod(faceMask) && pr.readPod(failOp) && pr.readPod(passOp) &&
                        pr.readPod(depthFailOp) && pr.readPod(compareOp) && procs.cmdSetStencilOp) {
                        procs.cmdSetStencilOp(cmd, faceMask,
                                              static_cast<VkStencilOp>(failOp),
                                              static_cast<VkStencilOp>(passOp),
                                              static_cast<VkStencilOp>(depthFailOp),
                                              static_cast<VkCompareOp>(compareOp));
                    }
                    break;
                }
                case CMD_BEGIN_RENDERING: {
                    uint32_t flags = 0, layerCount = 1, viewMask = 0, colorCnt = 0;
                    VkRect2D renderArea{};
                    if (pr.readPod(flags) && pr.readPod(renderArea) && pr.readPod(layerCount) &&
                        pr.readPod(viewMask) && pr.readPod(colorCnt) && colorCnt <= 16) {
                        auto readAtt = [&](VkRenderingAttachmentInfo& out) -> bool {
                            uint64_t ivH = 0, rivH = 0;
                            uint32_t layout = 0, resolveMode = 0, resolveLayout = 0, loadOp = 0, storeOp = 0;
                            VkClearValue cv{};
                            if (!pr.readPod(ivH) || !pr.readPod(layout) || !pr.readPod(resolveMode) ||
                                !pr.readPod(rivH) || !pr.readPod(resolveLayout) || !pr.readPod(loadOp) ||
                                !pr.readPod(storeOp) || !pr.readPod(cv)) {
                                return false;
                            }
                            out = {};
                            out.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO;
                            auto it = s.imageViews.find(ivH);
                            out.imageView = (it != s.imageViews.end()) ? it->second : VK_NULL_HANDLE;
                            out.imageLayout = static_cast<VkImageLayout>(layout);
                            out.resolveMode = static_cast<VkResolveModeFlagBits>(resolveMode);
                            auto rit = s.imageViews.find(rivH);
                            out.resolveImageView = (rit != s.imageViews.end()) ? rit->second : VK_NULL_HANDLE;
                            out.resolveImageLayout = static_cast<VkImageLayout>(resolveLayout);
                            out.loadOp = static_cast<VkAttachmentLoadOp>(loadOp);
                            out.storeOp = static_cast<VkAttachmentStoreOp>(storeOp);
                            out.clearValue = cv;
                            return true;
                        };
                        std::vector<VkRenderingAttachmentInfo> colorAtts(colorCnt);
                        bool ok = true;
                        for (uint32_t i = 0; i < colorCnt; ++i) {
                            if (!readAtt(colorAtts[i])) { ok = false; break; }
                        }
                        uint32_t hasDepth = 0, hasStencil = 0;
                        VkRenderingAttachmentInfo depthAtt{}, stencilAtt{};
                        if (ok && pr.readPod(hasDepth) && hasDepth) ok = readAtt(depthAtt);
                        if (ok && pr.readPod(hasStencil) && hasStencil) ok = readAtt(stencilAtt);
                        if (ok && procs.cmdBeginRendering) {
                            VkRenderingInfo ri{};
                            ri.sType = VK_STRUCTURE_TYPE_RENDERING_INFO;
                            ri.flags = flags;
                            ri.renderArea = renderArea;
                            ri.layerCount = layerCount;
                            ri.viewMask = viewMask;
                            ri.colorAttachmentCount = colorCnt;
                            ri.pColorAttachments = colorAtts.empty() ? nullptr : colorAtts.data();
                            ri.pDepthAttachment = hasDepth ? &depthAtt : nullptr;
                            ri.pStencilAttachment = hasStencil ? &stencilAtt : nullptr;
                            procs.cmdBeginRendering(cmd, &ri);
                            inDynamicRendering = true;
                        }
                    }
                    break;
                }
                case CMD_END_RENDERING: {
                    if (procs.cmdEndRendering) {
                        procs.cmdEndRendering(cmd);
                    }
                    inDynamicRendering = false;
                    break;
                }
                default:
                    break;
            }
        }
        return true;
    }

    int32_t handleCommand(ClientSession& s, const GpuCmdHeader& hdr,
                          const std::vector<uint8_t>& reqBuf,
                          std::vector<int>& reqFds,
                          uint8_t* respBuf, size_t respCap,
                          uint32_t& outRespBytes) {
        outRespBytes = 0;
        PayloadReader r(reqBuf.data(), reqBuf.size());
        PayloadWriter w(respBuf, respCap);

        VkInstance inst = presenter.vkInstance();
        VkPhysicalDevice pd = presenter.vkPhysicalDevice();
        VkDevice dev = presenter.vkDevice();

        if (!presenter.isVulkanActive() || inst == VK_NULL_HANDLE || pd == VK_NULL_HANDLE || dev == VK_NULL_HANDLE) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }

        switch (static_cast<GpuOpcode>(hdr.opcode)) {
            case OP_NOP:
                return VK_SUCCESS;

            case OP_CREATE_INSTANCE: {
                uint64_t h = s.nextHandle++;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_INSTANCE:
                return VK_SUCCESS;

            case OP_ENUM_PHYSICAL_DEVICES: {
                uint32_t cnt = 1;
                uint64_t pdH = 1;
                w.writePod(cnt);
                w.writePod(pdH);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_PROPS: {
                VkPhysicalDeviceProperties props{};
                vkGetPhysicalDeviceProperties(pd, &props);
                w.writePod(props);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_FEATURES: {
                VkPhysicalDeviceFeatures feats{};
                vkGetPhysicalDeviceFeatures(pd, &feats);
                // Mesa 24.0 Zink synthesizes a provoking-vertex geometry shader with
                // duplicate Input BuiltIn PrimitiveId variables when geometryShader is
                // enabled without VK_EXT_provoking_vertex, causing Mali's SPIR-V
                // compiler to abort inside vkCreateGraphicsPipelines.
                feats.geometryShader = VK_FALSE;
                feats.shaderTessellationAndGeometryPointSize = VK_FALSE;
                w.writePod(feats);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_MEM_PROPS: {
                GuestMemoryLayout lay = getGuestMemoryLayout(pd);
                w.writePod(lay.guestMp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_QUEUE_FAMILIES: {
                uint32_t cnt = 0;
                vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, nullptr);
                std::vector<VkQueueFamilyProperties> qps(cnt);
                if (cnt > 0) vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, qps.data());
                w.writePod(cnt);
                if (cnt > 0) w.writeBytes(qps.data(), cnt * sizeof(VkQueueFamilyProperties));
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_FORMAT_PROPS: {
                uint32_t fmt = 0;
                if (!r.readPod(fmt)) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkFormatProperties fp{};
                vkGetPhysicalDeviceFormatProperties(pd, static_cast<VkFormat>(fmt), &fp);
                w.writePod(fp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_GET_PHYSDEV_IMAGE_FORMAT_PROPS: {
                uint32_t fmt = 0, type = 0, tiling = 0, usage = 0, flags = 0;
                if (!r.readPod(fmt) || !r.readPod(type) || !r.readPod(tiling) || !r.readPod(usage) || !r.readPod(flags)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkImageFormatProperties ifp{};
                VkResult res = vkGetPhysicalDeviceImageFormatProperties(
                    pd, static_cast<VkFormat>(fmt), static_cast<VkImageType>(type),
                    static_cast<VkImageTiling>(tiling), usage, flags, &ifp);
                w.writePod(ifp);
                outRespBytes = w.bytesWritten();
                return res;
            }
            case OP_ENUM_DEVICE_EXTS: {
                uint32_t cnt = 0;
                vkEnumerateDeviceExtensionProperties(pd, nullptr, &cnt, nullptr);
                std::vector<VkExtensionProperties> rawExts(cnt);
                if (cnt > 0) vkEnumerateDeviceExtensionProperties(pd, nullptr, &cnt, rawExts.data());
                std::vector<VkExtensionProperties> exts;
                exts.reserve(32);
                bool hasRob2 = false;
                auto alreadyAdded = [&exts](const char* nm) -> bool {
                    for (const auto& e : exts) {
                        if (std::strcmp(e.extensionName, nm) == 0) return true;
                    }
                    return false;
                };
                for (const auto& ext : rawExts) {
                    if (!isSupportedGuestDeviceExt(ext.extensionName)) {
                        continue;
                    }
                    if (alreadyAdded(ext.extensionName)) {
                        continue;
                    }
                    if (std::strcmp(ext.extensionName, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) == 0) {
                        hasRob2 = true;
                    }
                    exts.push_back(ext);
                }
                if (!hasRob2) {
                    VkExtensionProperties rob2Ext{};
                    std::strncpy(rob2Ext.extensionName, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME,
                                 sizeof(rob2Ext.extensionName) - 1);
                    rob2Ext.specVersion = 1;
                    exts.push_back(rob2Ext);
                }
                if (!alreadyAdded(VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME)) {
                    VkExtensionProperties tlExt{};
                    std::strncpy(tlExt.extensionName, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME,
                                 sizeof(tlExt.extensionName) - 1);
                    tlExt.specVersion = 2;
                    exts.push_back(tlExt);
                    static std::atomic<bool> loggedTlEmul{false};
                    if (!hasNativeTimelineSemaphore(dev) &&
                        !loggedTlEmul.exchange(true, std::memory_order_relaxed)) {
                        LOGI("Host Vulkan lacks native VK_KHR_timeline_semaphore; enabling host-side fence emulation for guest Zink");
                    }
                }
                if (!alreadyAdded(VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME) &&
                    presenter.hasImagelessFramebuffer()) {
                    VkExtensionProperties ilfExt{};
                    std::strncpy(ilfExt.extensionName, VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME,
                                 sizeof(ilfExt.extensionName) - 1);
                    ilfExt.specVersion = 1;
                    exts.push_back(ilfExt);
                }
                if (!alreadyAdded(VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) &&
                    presenter.hasDynamicRendering()) {
                    VkExtensionProperties drExt{};
                    std::strncpy(drExt.extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
                                 sizeof(drExt.extensionName) - 1);
                    drExt.specVersion = 1;
                    exts.push_back(drExt);
                }
                const uint32_t maxOut = (respCap > sizeof(uint32_t))
                    ? static_cast<uint32_t>((respCap - sizeof(uint32_t)) / sizeof(VkExtensionProperties))
                    : 0u;
                uint32_t outCnt = std::min(static_cast<uint32_t>(exts.size()), maxOut);
                w.writePod(outCnt);
                if (outCnt > 0) w.writeBytes(exts.data(), outCnt * sizeof(VkExtensionProperties));
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_CREATE_DEVICE: {
                if (!hasEnabledDeviceExt(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME)) {
                    ensureNullResources(s);
                }
                uint64_t devH = s.nextHandle++;
                w.writePod(devH);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_DEVICE: {
                cleanupClientResources(s);
                return VK_SUCCESS;
            }
            case OP_GET_DEVICE_QUEUE: {
                uint64_t qH = s.nextHandle++;
                w.writePod(qH);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DEVICE_WAIT_IDLE: {
                VkResult res;
                {
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    res = vkDeviceWaitIdle(dev);
                }
                pollAllEmulatedTimelines(s, dev);
                s.maxCompletedSubmitSeq = s.submitSeqCounter;
                syncHostToShadow(s, UINT64_MAX);
                return res;
            }
            case OP_QUEUE_WAIT_IDLE: {
                VkResult res;
                {
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    res = vkQueueWaitIdle(presenter.vkGraphicsQueue());
                }
                pollAllEmulatedTimelines(s, dev);
                s.maxCompletedSubmitSeq = s.submitSeqCounter;
                syncHostToShadow(s, UINT64_MAX);
                return res;
            }
            case OP_ALLOC_MEMORY: {
                GpuAllocMemoryReq req{};
                if (!r.readPod(req)) return VK_ERROR_VALIDATION_FAILED_EXT;

                GuestMemoryLayout lay = getGuestMemoryLayout(pd);
                uint32_t hostIdx = 0;
                bool hostVisible = false;
                bool hostCoherent = false;
                if (!remapMemTypeIndexToHost(lay, req.memory_type_index, hostIdx, hostVisible, hostCoherent)) {
                    for (int fd : reqFds) if (fd >= 0) ::close(fd);
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }

                VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr,
                                        req.allocation_size, hostIdx};
                VkDeviceMemory mem = VK_NULL_HANDLE;
                VkResult res = vkAllocateMemory(dev, &ai, nullptr, &mem);
                if (res != VK_SUCCESS) {
                    for (int fd : reqFds) if (fd >= 0) ::close(fd);
                    return res;
                }

                HostMemAlloc alloc{};
                alloc.mem = mem;
                alloc.size = req.allocation_size;
                alloc.hostCoherent = hostCoherent;

                if (hostVisible && req.has_memfd && !reqFds.empty() && reqFds[0] >= 0) {
                    alloc.memfd = reqFds[0];
                    reqFds[0] = -1;
                    alloc.shadowSize = static_cast<size_t>(req.memfd_size ? req.memfd_size : req.allocation_size);
                    alloc.shadowPtr = ::mmap(nullptr, alloc.shadowSize, PROT_READ | PROT_WRITE, MAP_SHARED, alloc.memfd, 0);
                    if (alloc.shadowPtr == MAP_FAILED) {
                        alloc.shadowPtr = nullptr;
                    }
                    vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &alloc.hostMapped);
                    if (alloc.shadowPtr && alloc.hostMapped) {
                        size_t trackBytes = std::min<size_t>(alloc.shadowSize, static_cast<size_t>(alloc.size));
                        alloc.lastFlushed.resize(trackBytes, 0);
                        std::memset(alloc.hostMapped, 0, trackBytes);
                        if (!alloc.hostCoherent) {
                            VkMappedMemoryRange initRng{};
                            if (buildAlignedMappedRange(alloc.mem, alloc.size, lay.nonCoherentAtomSize,
                                                        0, trackBytes, initRng)) {
                                vkFlushMappedMemoryRanges(dev, 1, &initRng);
                            }
                        }
                    }
                } else {
                    for (int fd : reqFds) if (fd >= 0) ::close(fd);
                }

                uint64_t h = s.nextHandle++;
                s.memories[h] = alloc;
                GpuAllocMemoryResp resp{h, hostVisible ? 1u : 0u, 0u};
                w.writePod(resp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_FREE_MEMORY: {
                uint64_t memH = 0;
                if (!r.readPod(memH)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.memories.find(memH);
                if (it != s.memories.end()) {
                    if (it->second.hostMapped) vkUnmapMemory(dev, it->second.mem);
                    vkFreeMemory(dev, it->second.mem, nullptr);
                    if (it->second.shadowPtr) munmap(it->second.shadowPtr, it->second.shadowSize);
                    if (it->second.memfd >= 0) ::close(it->second.memfd);
                    s.memories.erase(it);
                }
                return VK_SUCCESS;
            }
            case OP_FLUSH_MEM_RANGES: {
                uint32_t count = 0;
                if (!r.readPod(count)) return VK_ERROR_VALIDATION_FAILED_EXT;
                GuestMemoryLayout lay = getGuestMemoryLayout(pd);
                std::vector<VkMappedMemoryRange> vkRanges;
                std::vector<std::pair<uint64_t, uint64_t>> excluded;
                for (uint32_t i = 0; i < count; ++i) {
                    GpuMemRange rng{};
                    if (!r.readPod(rng)) break;
                    auto it = s.memories.find(rng.memory_handle);
                    if (it == s.memories.end()) continue;
                    auto& m = it->second;
                    if (m.shadowPtr && m.hostMapped && rng.offset < m.shadowSize && rng.offset < m.size) {
                        size_t maxAvail = std::min(m.shadowSize, static_cast<size_t>(m.size)) - static_cast<size_t>(rng.offset);
                        size_t copySz = (rng.size == VK_WHOLE_SIZE) ? maxAvail : std::min(static_cast<size_t>(rng.size), maxAvail);
                        uint64_t copyStart = rng.offset;
                        uint64_t copyEnd = copyStart + copySz;
                        std::vector<std::pair<uint64_t, uint64_t>> dirtyIntervals;
                        auto flushSubRange = [&](uint64_t segStart, uint64_t segEnd) {
                            if (segEnd <= segStart) return;
                            const uint8_t* srcBase = static_cast<const uint8_t*>(m.shadowPtr);
                            uint8_t* dstBase = static_cast<uint8_t*>(m.hostMapped);
                            if (m.lastFlushed.size() >= segEnd) {
                                constexpr size_t kPageSize = 4096;
                                uint64_t off = segStart;
                                while (off < segEnd) {
                                    size_t chunk = static_cast<size_t>(std::min<uint64_t>(kPageSize, segEnd - off));
                                    if (std::memcmp(srcBase + off, m.lastFlushed.data() + off, chunk) != 0) {
                                        std::memcpy(dstBase + off, srcBase + off, chunk);
                                        std::memcpy(m.lastFlushed.data() + off, srcBase + off, chunk);
                                        if (!dirtyIntervals.empty() && dirtyIntervals.back().second == off) {
                                            dirtyIntervals.back().second = off + chunk;
                                        } else {
                                            dirtyIntervals.emplace_back(off, off + chunk);
                                        }
                                    }
                                    off += chunk;
                                }
                            } else {
                                size_t len = static_cast<size_t>(segEnd - segStart);
                                std::memcpy(dstBase + segStart, srcBase + segStart, len);
                                dirtyIntervals.emplace_back(segStart, segEnd);
                            }
                        };
                        if (m.optimalImageBindings.empty()) {
                            flushSubRange(copyStart, copyEnd);
                        } else {
                            excluded.clear();
                            for (const auto& [_, optRng] : m.optimalImageBindings) {
                                uint64_t os = std::max<uint64_t>(copyStart, optRng.first);
                                uint64_t oe = std::min<uint64_t>(copyEnd, optRng.second);
                                if (oe > os) excluded.emplace_back(os, oe);
                            }
                            if (excluded.empty()) {
                                flushSubRange(copyStart, copyEnd);
                            } else {
                                std::sort(excluded.begin(), excluded.end());
                                uint64_t cur = copyStart;
                                for (const auto& [es, ee] : excluded) {
                                    if (es > cur) {
                                        flushSubRange(cur, es);
                                    }
                                    if (ee > cur) cur = ee;
                                }
                                if (cur < copyEnd) {
                                    flushSubRange(cur, copyEnd);
                                }
                            }
                        }
                        if (!m.hostCoherent) {
                            for (const auto& [ds, de] : dirtyIntervals) {
                                VkMappedMemoryRange alignedRng{};
                                if (buildAlignedMappedRange(m.mem, m.size, lay.nonCoherentAtomSize,
                                                            ds, de - ds, alignedRng)) {
                                    vkRanges.push_back(alignedRng);
                                }
                            }
                        }
                    }
                }
                if (!vkRanges.empty()) {
                    return vkFlushMappedMemoryRanges(dev, static_cast<uint32_t>(vkRanges.size()), vkRanges.data());
                }
                return VK_SUCCESS;
            }
            case OP_INVALIDATE_MEM_RANGES: {
                uint32_t count = 0;
                if (!r.readPod(count)) return VK_ERROR_VALIDATION_FAILED_EXT;
                GuestMemoryLayout lay = getGuestMemoryLayout(pd);
                std::vector<GpuMemRange> ranges(count);
                for (uint32_t i = 0; i < count; ++i) {
                    if (!r.readPod(ranges[i])) return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkMappedMemoryRange> vkRanges;
                for (const auto& rng : ranges) {
                    auto it = s.memories.find(rng.memory_handle);
                    if (it != s.memories.end() &&
                        !it->second.gpuDirtyRanges.empty() && !it->second.hostCoherent) {
                        VkMappedMemoryRange alignedRng{};
                        if (buildAlignedMappedRange(it->second.mem, it->second.size, lay.nonCoherentAtomSize,
                                                    rng.offset, rng.size, alignedRng)) {
                            vkRanges.push_back(alignedRng);
                        }
                    }
                }
                if (!vkRanges.empty()) {
                    vkInvalidateMappedMemoryRanges(dev, static_cast<uint32_t>(vkRanges.size()), vkRanges.data());
                }
                for (const auto& rng : ranges) {
                    auto it = s.memories.find(rng.memory_handle);
                    if (it == s.memories.end()) continue;
                    auto& m = it->second;
                    if (m.gpuDirtyRanges.empty()) continue;
                    if (m.shadowPtr && m.hostMapped && rng.offset < m.shadowSize && rng.offset < m.size) {
                        uint64_t maxBytes = std::min<uint64_t>(m.shadowSize, m.size);
                        uint64_t rngEnd = (rng.size == VK_WHOLE_SIZE || rng.size > maxBytes - rng.offset)
                                              ? maxBytes
                                              : (rng.offset + rng.size);
                        for (const auto& dr : m.gpuDirtyRanges) {
                            if (dr.submitSeq > s.maxCompletedSubmitSeq) continue;
                            uint64_t cs = std::max<uint64_t>(rng.offset, dr.start);
                            uint64_t ce = std::min<uint64_t>(rngEnd, std::min<uint64_t>(dr.end, maxBytes));
                            if (ce > cs) {
                                syncMemoryRangeHostToShadow(m, cs, ce, dr.exactBufferWrite);
                            }
                        }
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_BUFFER: {
                VkBufferCreateInfo ci{};
                uint32_t flags = 0, usage = 0, sharing = 0;
                uint64_t size = 0;
                if (!r.readPod(flags) || !r.readPod(size) || !r.readPod(usage) || !r.readPod(sharing)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                ci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                ci.flags = flags;
                ci.size = size;
                ci.usage = usage;
                ci.sharingMode = static_cast<VkSharingMode>(sharing);
                VkBuffer buf = VK_NULL_HANDLE;
                VkResult res = vkCreateBuffer(dev, &ci, nullptr, &buf);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.buffers[h] = buf;
                s.bufferSizes[h] = ci.size;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_BUFFER: {
                uint64_t bh = 0;
                if (r.readPod(bh)) {
                    auto it = s.buffers.find(bh);
                    if (it != s.buffers.end()) {
                        vkDestroyBuffer(dev, it->second, nullptr);
                        s.buffers.erase(it);
                        s.bufferSizes.erase(bh);
                        s.bufferBindings.erase(bh);
                        s.storageBufferHandles.erase(bh);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_GET_BUFFER_MEM_REQS: {
                uint64_t bh = 0;
                if (!r.readPod(bh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.buffers.find(bh);
                if (it == s.buffers.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkMemoryRequirements mr{};
                vkGetBufferMemoryRequirements(dev, it->second, &mr);
                mr.memoryTypeBits = remapMemTypeBitsToGuest(getGuestMemoryLayout(pd), mr.memoryTypeBits);
                w.writePod(mr);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_BIND_BUFFER_MEMORY: {
                uint64_t bh = 0, mh = 0, off = 0;
                if (!r.readPod(bh) || !r.readPod(mh) || !r.readPod(off)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto bit = s.buffers.find(bh);
                auto mit = s.memories.find(mh);
                if (bit == s.buffers.end() || mit == s.memories.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkResult res = vkBindBufferMemory(dev, bit->second, mit->second.mem, off);
                if (res == VK_SUCCESS) {
                    uint64_t bsz = s.bufferSizes.count(bh) ? s.bufferSizes[bh] : mit->second.size;
                    s.bufferBindings[bh] = {mh, off, bsz};
                }
                return res;
            }
            case OP_CREATE_BUFFER_VIEW: {
                uint64_t bh = 0, off = 0, rng = 0;
                uint32_t flags = 0, fmt = 0;
                if (!r.readPod(bh) || !r.readPod(flags) || !r.readPod(fmt) ||
                    !r.readPod(off) || !r.readPod(rng)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto bit = s.buffers.find(bh);
                if (bit == s.buffers.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkBufferViewCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO, nullptr,
                                          flags, bit->second, static_cast<VkFormat>(fmt), off, rng};
                VkBufferView bv = VK_NULL_HANDLE;
                VkResult res = vkCreateBufferView(dev, &ci, nullptr, &bv);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.bufferViews[h] = bv;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_BUFFER_VIEW: {
                uint64_t bvh = 0;
                if (r.readPod(bvh)) {
                    auto it = s.bufferViews.find(bvh);
                    if (it != s.bufferViews.end()) {
                        vkDestroyBufferView(dev, it->second, nullptr);
                        s.bufferViews.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_IMAGE: {
                VkImageCreateInfo ci{};
                ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
                if (!r.readPod(ci.flags) || !r.readPod(ci.imageType) || !r.readPod(ci.format) ||
                    !r.readPod(ci.extent) || !r.readPod(ci.mipLevels) || !r.readPod(ci.arrayLayers) ||
                    !r.readPod(ci.samples) || !r.readPod(ci.tiling) || !r.readPod(ci.usage) ||
                    !r.readPod(ci.sharingMode) || !r.readPod(ci.initialLayout)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkImage img = VK_NULL_HANDLE;
                VkResult res = vkCreateImage(dev, &ci, nullptr, &img);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.images[h] = img;
                if (ci.tiling == VK_IMAGE_TILING_OPTIMAL) {
                    s.optimalImages[h] = true;
                }
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_IMAGE: {
                uint64_t ih = 0;
                if (r.readPod(ih)) {
                    bool isSwapchainImg = false;
                    for (const auto& [_, sc] : s.swapchains) {
                        for (const auto& scImg : sc.images) {
                            if (scImg.imageHandle == ih) {
                                isSwapchainImg = true;
                                break;
                            }
                        }
                        if (isSwapchainImg) break;
                    }
                    if (!isSwapchainImg) {
                        auto it = s.images.find(ih);
                        if (it != s.images.end()) {
                            auto bindIt = s.imageMemBindings.find(ih);
                            if (bindIt != s.imageMemBindings.end()) {
                                auto mit = s.memories.find(bindIt->second);
                                if (mit != s.memories.end()) {
                                    mit->second.optimalImageBindings.erase(ih);
                                }
                                s.imageMemBindings.erase(bindIt);
                            }
                            vkDestroyImage(dev, it->second, nullptr);
                            s.images.erase(it);
                            s.optimalImages.erase(ih);
                        }
                    }
                }
                return VK_SUCCESS;
            }
            case OP_GET_IMAGE_MEM_REQS: {
                uint64_t ih = 0;
                if (!r.readPod(ih)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.images.find(ih);
                if (it == s.images.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkMemoryRequirements mr{};
                vkGetImageMemoryRequirements(dev, it->second, &mr);
                mr.memoryTypeBits = remapMemTypeBitsToGuest(getGuestMemoryLayout(pd), mr.memoryTypeBits);
                w.writePod(mr);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_BIND_IMAGE_MEMORY: {
                uint64_t ih = 0, mh = 0, off = 0;
                if (!r.readPod(ih) || !r.readPod(mh) || !r.readPod(off)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto iit = s.images.find(ih);
                auto mit = s.memories.find(mh);
                if (iit == s.images.end() || mit == s.memories.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                if (s.optimalImages.find(ih) != s.optimalImages.end()) {
                    VkMemoryRequirements mr{};
                    vkGetImageMemoryRequirements(dev, iit->second, &mr);
                    uint64_t end = (mr.size > UINT64_MAX - off) ? UINT64_MAX : (off + mr.size);
                    mit->second.optimalImageBindings[ih] = {off, end};
                }
                VkResult res = vkBindImageMemory(dev, iit->second, mit->second.mem, off);
                if (res == VK_SUCCESS) {
                    s.imageMemBindings[ih] = mh;
                }
                return res;
            }
            case OP_GET_IMAGE_SUBRESOURCE_LAYOUT: {
                uint64_t ih = 0;
                VkImageSubresource sub{};
                if (!r.readPod(ih) || !r.readPod(sub)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.images.find(ih);
                if (it == s.images.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkSubresourceLayout lay{};
                vkGetImageSubresourceLayout(dev, it->second, &sub, &lay);
                w.writePod(lay);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_CREATE_IMAGE_VIEW: {
                uint64_t ih = 0;
                VkImageViewCreateInfo ci{};
                ci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
                if (!r.readPod(ih) || !r.readPod(ci.flags) || !r.readPod(ci.viewType) || !r.readPod(ci.format) ||
                    !r.readPod(ci.components) || !r.readPod(ci.subresourceRange)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto it = s.images.find(ih);
                if (it == s.images.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                ci.image = it->second;
                VkImageView iv = VK_NULL_HANDLE;
                VkResult res = vkCreateImageView(dev, &ci, nullptr, &iv);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.imageViews[h] = iv;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_IMAGE_VIEW: {
                uint64_t ivh = 0;
                if (r.readPod(ivh)) {
                    auto it = s.imageViews.find(ivh);
                    if (it != s.imageViews.end()) {
                        vkDestroyImageView(dev, it->second, nullptr);
                        s.imageViews.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_SAMPLER: {
                VkSamplerCreateInfo ci{};
                ci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
                if (!r.readPod(ci.flags) || !r.readPod(ci.magFilter) || !r.readPod(ci.minFilter) ||
                    !r.readPod(ci.mipmapMode) || !r.readPod(ci.addressModeU) || !r.readPod(ci.addressModeV) ||
                    !r.readPod(ci.addressModeW) || !r.readPod(ci.mipLodBias) || !r.readPod(ci.anisotropyEnable) ||
                    !r.readPod(ci.maxAnisotropy) || !r.readPod(ci.compareEnable) || !r.readPod(ci.compareOp) ||
                    !r.readPod(ci.minLod) || !r.readPod(ci.maxLod) || !r.readPod(ci.borderColor) ||
                    !r.readPod(ci.unnormalizedCoordinates)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkSampler smp = VK_NULL_HANDLE;
                VkResult res = vkCreateSampler(dev, &ci, nullptr, &smp);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.samplers[h] = smp;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_SAMPLER: {
                uint64_t sh = 0;
                if (r.readPod(sh)) {
                    auto it = s.samplers.find(sh);
                    if (it != s.samplers.end()) {
                        vkDestroySampler(dev, it->second, nullptr);
                        s.samplers.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_SHADER_MODULE: {
                uint32_t codeSize = 0;
                if (!r.readPod(codeSize) || codeSize == 0 || (codeSize & 3u) != 0) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                const uint8_t* code = r.ptr(codeSize);
                if (!code) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkShaderModuleCreateInfo ci{};
                ci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
                ci.codeSize = codeSize;
                ci.pCode = reinterpret_cast<const uint32_t*>(code);
                VkShaderModule sm = VK_NULL_HANDLE;
                VkResult res = vkCreateShaderModule(dev, &ci, nullptr, &sm);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.shaderModules[h] = sm;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_SHADER_MODULE: {
                uint64_t smh = 0;
                if (r.readPod(smh)) {
                    auto it = s.shaderModules.find(smh);
                    if (it != s.shaderModules.end()) {
                        vkDestroyShaderModule(dev, it->second, nullptr);
                        s.shaderModules.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_DESCRIPTOR_SET_LAYOUT: {
                uint32_t flags = 0, bindCount = 0;
                if (!r.readPod(flags) || !r.readPod(bindCount) || bindCount > 128) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkDescriptorSetLayoutBinding> binds(bindCount);
                for (uint32_t i = 0; i < bindCount; ++i) {
                    if (!r.readPod(binds[i].binding) || !r.readPod(binds[i].descriptorType) ||
                        !r.readPod(binds[i].descriptorCount) || !r.readPod(binds[i].stageFlags)) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    binds[i].pImmutableSamplers = nullptr;
                }
                VkDescriptorSetLayoutCreateInfo ci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr,
                                                   flags, bindCount, binds.data()};
                VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
                VkResult res = vkCreateDescriptorSetLayout(dev, &ci, nullptr, &dsl);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.descSetLayouts[h] = dsl;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_DESCRIPTOR_SET_LAYOUT: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.descSetLayouts.find(h);
                    if (it != s.descSetLayouts.end()) {
                        vkDestroyDescriptorSetLayout(dev, it->second, nullptr);
                        s.descSetLayouts.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_PIPELINE_LAYOUT: {
                uint32_t flags = 0, setCnt = 0, pcCnt = 0;
                if (!r.readPod(flags) || !r.readPod(setCnt) || !r.readPod(pcCnt) || setCnt > 32 || pcCnt > 32) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkDescriptorSetLayout> sets;
                sets.reserve(setCnt);
                for (uint32_t i = 0; i < setCnt; ++i) {
                    uint64_t sh = 0;
                    if (!r.readPod(sh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                    auto it = s.descSetLayouts.find(sh);
                    if (it == s.descSetLayouts.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                    sets.push_back(it->second);
                }
                std::vector<VkPushConstantRange> pcs(pcCnt);
                if (pcCnt > 0 && !r.readBytes(pcs.data(), pcCnt * sizeof(VkPushConstantRange))) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkPipelineLayoutCreateInfo ci{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, nullptr,
                                              flags, setCnt, sets.data(), pcCnt, pcs.data()};
                VkPipelineLayout pl = VK_NULL_HANDLE;
                VkResult res = vkCreatePipelineLayout(dev, &ci, nullptr, &pl);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.pipelineLayouts[h] = pl;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_PIPELINE_LAYOUT: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.pipelineLayouts.find(h);
                    if (it != s.pipelineLayouts.end()) {
                        vkDestroyPipelineLayout(dev, it->second, nullptr);
                        s.pipelineLayouts.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_DESCRIPTOR_POOL: {
                uint32_t flags = 0, maxSets = 0, psCnt = 0;
                if (!r.readPod(flags) || !r.readPod(maxSets) || !r.readPod(psCnt) || psCnt > 128) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkDescriptorPoolSize> sizes(psCnt);
                if (psCnt > 0 && !r.readBytes(sizes.data(), psCnt * sizeof(VkDescriptorPoolSize))) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkDescriptorPoolCreateInfo ci{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, nullptr,
                                                flags, maxSets, psCnt, sizes.data()};
                VkDescriptorPool dp = VK_NULL_HANDLE;
                VkResult res = vkCreateDescriptorPool(dev, &ci, nullptr, &dp);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.descPools[h] = dp;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_DESCRIPTOR_POOL: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.descPools.find(h);
                    if (it != s.descPools.end()) {
                        vkDestroyDescriptorPool(dev, it->second, nullptr);
                        s.descPools.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_RESET_DESCRIPTOR_POOL: {
                uint64_t h = 0;
                uint32_t flags = 0;
                if (!r.readPod(h) || !r.readPod(flags)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.descPools.find(h);
                if (it == s.descPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                return vkResetDescriptorPool(dev, it->second, flags);
            }
            case OP_ALLOC_DESCRIPTOR_SETS: {
                uint64_t poolH = 0;
                uint32_t cnt = 0;
                if (!r.readPod(poolH) || !r.readPod(cnt) || cnt == 0 || cnt > 4096 ||
                    static_cast<size_t>(cnt) * sizeof(uint64_t) > respCap) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto pit = s.descPools.find(poolH);
                if (pit == s.descPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkDescriptorSetLayout> layouts(cnt);
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t lh = 0;
                    if (!r.readPod(lh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                    auto lit = s.descSetLayouts.find(lh);
                    if (lit == s.descSetLayouts.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                    layouts[i] = lit->second;
                }
                VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, nullptr,
                                               pit->second, cnt, layouts.data()};
                std::vector<VkDescriptorSet> sets(cnt);
                VkResult res = vkAllocateDescriptorSets(dev, &ai, sets.data());
                if (res != VK_SUCCESS) return res;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t h = s.nextHandle++;
                    s.descSets[h] = sets[i];
                    w.writePod(h);
                }
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_FREE_DESCRIPTOR_SETS: {
                uint64_t poolH = 0;
                uint32_t cnt = 0;
                if (!r.readPod(poolH) || !r.readPod(cnt) || cnt > 4096) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto pit = s.descPools.find(poolH);
                if (pit == s.descPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkDescriptorSet> sets;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t sh = 0;
                    if (r.readPod(sh)) {
                        auto it = s.descSets.find(sh);
                        if (it != s.descSets.end()) {
                            sets.push_back(it->second);
                            s.descSets.erase(it);
                        }
                    }
                }
                if (!sets.empty()) {
                    return vkFreeDescriptorSets(dev, pit->second, static_cast<uint32_t>(sets.size()), sets.data());
                }
                return VK_SUCCESS;
            }
            case OP_UPDATE_DESCRIPTOR_SETS: {
                uint32_t writeCnt = 0;
                if (!r.readPod(writeCnt) || writeCnt > 4096) return VK_ERROR_VALIDATION_FAILED_EXT;
                const bool nativeRob2 = hasEnabledDeviceExt(VK_EXT_ROBUSTNESS_2_EXTENSION_NAME);
                std::vector<VkWriteDescriptorSet> writes(writeCnt);
                std::vector<std::vector<VkDescriptorImageInfo>> imgInfos(writeCnt);
                std::vector<std::vector<VkDescriptorBufferInfo>> bufInfos(writeCnt);
                std::vector<std::vector<VkBufferView>> bvInfos(writeCnt);
                for (uint32_t i = 0; i < writeCnt; ++i) {
                    uint64_t dstSetH = 0;
                    uint32_t kind = 0; // 0=image, 1=buffer, 2=texelBuffer
                    auto& wr = writes[i];
                    wr.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                    if (!r.readPod(dstSetH) || !r.readPod(wr.dstBinding) || !r.readPod(wr.dstArrayElement) ||
                        !r.readPod(wr.descriptorCount) || !r.readPod(wr.descriptorType) || !r.readPod(kind) ||
                        wr.descriptorCount > 1024) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    auto sit = s.descSets.find(dstSetH);
                    if (sit == s.descSets.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                    wr.dstSet = sit->second;
                    if (kind == 0) {
                        imgInfos[i].resize(wr.descriptorCount);
                        for (uint32_t j = 0; j < wr.descriptorCount; ++j) {
                            uint64_t smpH = 0, ivH = 0;
                            if (!r.readPod(smpH) || !r.readPod(ivH) || !r.readPod(imgInfos[i][j].imageLayout)) {
                                return VK_ERROR_VALIDATION_FAILED_EXT;
                            }
                            auto smpit = s.samplers.find(smpH);
                            auto ivit = s.imageViews.find(ivH);
                            imgInfos[i][j].sampler = (smpit != s.samplers.end()) ? smpit->second : VK_NULL_HANDLE;
                            if (ivit != s.imageViews.end()) {
                                imgInfos[i][j].imageView = ivit->second;
                            } else if (!nativeRob2 && ivH == 0 &&
                                       wr.descriptorType != VK_DESCRIPTOR_TYPE_SAMPLER &&
                                       ensureNullResources(s)) {
                                imgInfos[i][j].imageView = s.nullImageView;
                                if (imgInfos[i][j].imageLayout == VK_IMAGE_LAYOUT_UNDEFINED) {
                                    imgInfos[i][j].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
                                }
                            } else {
                                imgInfos[i][j].imageView = VK_NULL_HANDLE;
                            }
                        }
                        wr.pImageInfo = imgInfos[i].data();
                    } else if (kind == 1) {
                        bufInfos[i].resize(wr.descriptorCount);
                        for (uint32_t j = 0; j < wr.descriptorCount; ++j) {
                            uint64_t bufH = 0;
                            if (!r.readPod(bufH) || !r.readPod(bufInfos[i][j].offset) || !r.readPod(bufInfos[i][j].range)) {
                                return VK_ERROR_VALIDATION_FAILED_EXT;
                            }
                            auto bit = s.buffers.find(bufH);
                            if (bit != s.buffers.end()) {
                                bufInfos[i][j].buffer = bit->second;
                                if (wr.descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ||
                                    wr.descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC) {
                                    s.storageBufferHandles[bufH] = true;
                                }
                            } else if (!nativeRob2 && bufH == 0 && ensureNullResources(s)) {
                                bufInfos[i][j].buffer = s.nullBuffer;
                                bufInfos[i][j].offset = 0;
                                bufInfos[i][j].range = VK_WHOLE_SIZE;
                            } else {
                                bufInfos[i][j].buffer = VK_NULL_HANDLE;
                            }
                        }
                        wr.pBufferInfo = bufInfos[i].data();
                    } else {
                        bvInfos[i].resize(wr.descriptorCount);
                        for (uint32_t j = 0; j < wr.descriptorCount; ++j) {
                            uint64_t bvh = 0;
                            if (!r.readPod(bvh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                            auto bvit = s.bufferViews.find(bvh);
                            if (bvit != s.bufferViews.end()) {
                                bvInfos[i][j] = bvit->second;
                            } else if (!nativeRob2 && bvh == 0 && ensureNullResources(s)) {
                                bvInfos[i][j] = s.nullBufferView;
                            } else {
                                bvInfos[i][j] = VK_NULL_HANDLE;
                            }
                        }
                        wr.pTexelBufferView = bvInfos[i].data();
                    }
                }
                if (writeCnt > 0) vkUpdateDescriptorSets(dev, writeCnt, writes.data(), 0, nullptr);
                return VK_SUCCESS;
            }
            case OP_CREATE_RENDER_PASS: {
                uint32_t flags = 0, attCnt = 0, subCnt = 0, depCnt = 0;
                if (!r.readPod(flags) || !r.readPod(attCnt) || !r.readPod(subCnt) || !r.readPod(depCnt) ||
                    attCnt > 32 || subCnt > 16 || depCnt > 64) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkAttachmentDescription> atts(attCnt);
                if (attCnt > 0 && !r.readBytes(atts.data(), attCnt * sizeof(VkAttachmentDescription))) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkSubpassDescription> subs(subCnt);
                std::vector<std::vector<VkAttachmentReference>> inRefs(subCnt), colRefs(subCnt), resRefs(subCnt);
                std::vector<VkAttachmentReference> depthRefs(subCnt);
                std::vector<bool> hasDepth(subCnt, false);
                std::vector<std::vector<uint32_t>> presRefs(subCnt);
                for (uint32_t i = 0; i < subCnt; ++i) {
                    uint32_t inC = 0, colC = 0, resC = 0, hasD = 0, presC = 0;
                    if (!r.readPod(subs[i].flags) || !r.readPod(subs[i].pipelineBindPoint) ||
                        !r.readPod(inC) || !r.readPod(colC) || !r.readPod(resC) || !r.readPod(hasD) || !r.readPod(presC) ||
                        inC > 32 || colC > 32 || resC > 32 || presC > 32) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    inRefs[i].resize(inC);
                    colRefs[i].resize(colC);
                    resRefs[i].resize(resC);
                    presRefs[i].resize(presC);
                    if (inC > 0 && !r.readBytes(inRefs[i].data(), inC * sizeof(VkAttachmentReference))) return VK_ERROR_VALIDATION_FAILED_EXT;
                    if (colC > 0 && !r.readBytes(colRefs[i].data(), colC * sizeof(VkAttachmentReference))) return VK_ERROR_VALIDATION_FAILED_EXT;
                    if (resC > 0 && !r.readBytes(resRefs[i].data(), resC * sizeof(VkAttachmentReference))) return VK_ERROR_VALIDATION_FAILED_EXT;
                    if (hasD) {
                        hasDepth[i] = true;
                        if (!r.readPod(depthRefs[i])) return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    if (presC > 0 && !r.readBytes(presRefs[i].data(), presC * sizeof(uint32_t))) return VK_ERROR_VALIDATION_FAILED_EXT;
                    subs[i].inputAttachmentCount = inC;
                    subs[i].pInputAttachments = inRefs[i].data();
                    subs[i].colorAttachmentCount = colC;
                    subs[i].pColorAttachments = colRefs[i].data();
                    subs[i].pResolveAttachments = resC ? resRefs[i].data() : nullptr;
                    subs[i].pDepthStencilAttachment = hasDepth[i] ? &depthRefs[i] : nullptr;
                    subs[i].preserveAttachmentCount = presC;
                    subs[i].pPreserveAttachments = presRefs[i].data();
                }
                std::vector<VkSubpassDependency> deps(depCnt);
                if (depCnt > 0 && !r.readBytes(deps.data(), depCnt * sizeof(VkSubpassDependency))) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkRenderPassCreateInfo ci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, nullptr, flags,
                                          attCnt, atts.data(), subCnt, subs.data(), depCnt, deps.data()};
                VkRenderPass rp = VK_NULL_HANDLE;
                VkResult res = vkCreateRenderPass(dev, &ci, nullptr, &rp);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.renderPasses[h] = rp;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_RENDER_PASS: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.renderPasses.find(h);
                    if (it != s.renderPasses.end()) {
                        vkDestroyRenderPass(dev, it->second, nullptr);
                        s.renderPasses.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_FRAMEBUFFER: {
                uint32_t flags = 0, attCnt = 0, width = 0, height = 0, layers = 1;
                uint64_t rpH = 0;
                if (!r.readPod(flags) || !r.readPod(rpH) || !r.readPod(attCnt) ||
                    !r.readPod(width) || !r.readPod(height) || !r.readPod(layers) || attCnt > 32) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto rpit = s.renderPasses.find(rpH);
                if (rpit == s.renderPasses.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkImageView> views;
                std::vector<VkFramebufferAttachmentImageInfo> attInfos;
                std::vector<std::vector<VkFormat>> viewFmtLists;
                VkFramebufferAttachmentsCreateInfo attCi{};
                void* pNext = nullptr;
                if (flags & VK_FRAMEBUFFER_CREATE_IMAGELESS_BIT) {
                    uint32_t imgInfoCnt = 0;
                    if (!r.readPod(imgInfoCnt) || imgInfoCnt > 32) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    attInfos.resize(imgInfoCnt);
                    viewFmtLists.resize(imgInfoCnt);
                    for (uint32_t i = 0; i < imgInfoCnt; ++i) {
                        uint32_t infoFlags = 0, usage = 0, iw = 0, ih = 0, lc = 1, fmtCnt = 0;
                        if (!r.readPod(infoFlags) || !r.readPod(usage) || !r.readPod(iw) ||
                            !r.readPod(ih) || !r.readPod(lc) || !r.readPod(fmtCnt) || fmtCnt > 64) {
                            return VK_ERROR_VALIDATION_FAILED_EXT;
                        }
                        viewFmtLists[i].resize(fmtCnt);
                        if (fmtCnt > 0 && !r.readBytes(viewFmtLists[i].data(), fmtCnt * sizeof(VkFormat))) {
                            return VK_ERROR_VALIDATION_FAILED_EXT;
                        }
                        attInfos[i] = {
                            VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENT_IMAGE_INFO, nullptr,
                            infoFlags, usage, iw, ih, lc, fmtCnt,
                            viewFmtLists[i].empty() ? nullptr : viewFmtLists[i].data()
                        };
                    }
                    attCi = {
                        VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO, nullptr,
                        imgInfoCnt, attInfos.empty() ? nullptr : attInfos.data()
                    };
                    pNext = &attCi;
                } else {
                    views.resize(attCnt);
                    for (uint32_t i = 0; i < attCnt; ++i) {
                        uint64_t ivh = 0;
                        if (!r.readPod(ivh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                        auto it = s.imageViews.find(ivh);
                        if (it == s.imageViews.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                        views[i] = it->second;
                    }
                }
                VkFramebufferCreateInfo ci{
                    VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, pNext,
                    flags, rpit->second, attCnt,
                    views.empty() ? nullptr : views.data(),
                    width, height, layers
                };
                VkFramebuffer fb = VK_NULL_HANDLE;
                VkResult res = vkCreateFramebuffer(dev, &ci, nullptr, &fb);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.framebuffers[h] = fb;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_FRAMEBUFFER: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.framebuffers.find(h);
                    if (it != s.framebuffers.end()) {
                        vkDestroyFramebuffer(dev, it->second, nullptr);
                        s.framebuffers.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_COMPUTE_PIPELINES: {
                uint64_t cacheH = 0;
                uint32_t count = 0;
                if (!r.readPod(cacheH) || !r.readPod(count) || count == 0 || count > 64) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkPipelineCache pc = VK_NULL_HANDLE;
                if (cacheH) {
                    auto cit = s.pipelineCaches.find(cacheH);
                    if (cit != s.pipelineCaches.end()) pc = cit->second;
                }
                std::vector<VkComputePipelineCreateInfo> cis(count);
                std::vector<std::string> names(count);
                for (uint32_t i = 0; i < count; ++i) {
                    uint32_t flags = 0, stageFlags = 0, stage = 0, nameLen = 0;
                    uint64_t modH = 0, layoutH = 0;
                    if (!r.readPod(flags) || !r.readPod(stageFlags) || !r.readPod(stage) ||
                        !r.readPod(modH) || !r.readPod(layoutH) || !r.readPod(nameLen) || nameLen > 256) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    names[i].resize(nameLen);
                    if (nameLen > 0 && !r.readBytes(names[i].data(), nameLen)) return VK_ERROR_VALIDATION_FAILED_EXT;
                    auto mit = s.shaderModules.find(modH);
                    auto lit = s.pipelineLayouts.find(layoutH);
                    if (mit == s.shaderModules.end() || lit == s.pipelineLayouts.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                    cis[i].sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
                    cis[i].flags = flags;
                    cis[i].stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                    cis[i].stage.flags = stageFlags;
                    cis[i].stage.stage = static_cast<VkShaderStageFlagBits>(stage);
                    cis[i].stage.module = mit->second;
                    cis[i].stage.pName = names[i].empty() ? "main" : names[i].c_str();
                    cis[i].layout = lit->second;
                }
                std::vector<VkPipeline> pipes(count, VK_NULL_HANDLE);
                VkResult res = vkCreateComputePipelines(dev, pc, count, cis.data(), nullptr, pipes.data());
                if (res != VK_SUCCESS) return res;
                for (uint32_t i = 0; i < count; ++i) {
                    uint64_t h = s.nextHandle++;
                    s.pipelines[h] = pipes[i];
                    w.writePod(h);
                }
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_CREATE_GRAPHICS_PIPELINES: {
                uint64_t cacheH = 0;
                uint32_t count = 0;
                if (!r.readPod(cacheH) || !r.readPod(count) || count == 0 || count > 64) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkPipelineCache pc = VK_NULL_HANDLE;
                if (cacheH) {
                    auto cit = s.pipelineCaches.find(cacheH);
                    if (cit != s.pipelineCaches.end()) pc = cit->second;
                }
                std::vector<VkPipeline> created;
                created.reserve(count);
                auto cleanupCreated = [&]() {
                    for (auto prev : created) vkDestroyPipeline(dev, prev, nullptr);
                    created.clear();
                };
                for (uint32_t p = 0; p < count; ++p) {
                    uint32_t flags = 0, stageCnt = 0, vbCnt = 0, vaCnt = 0, vpCnt = 0, scCnt = 0, vpDataCnt = 0, scDataCnt = 0, cbCnt = 0, dynCnt = 0;
                    uint64_t layoutH = 0, rpH = 0;
                    uint32_t subpass = 0;
                    if (!r.readPod(flags) || !r.readPod(stageCnt) || stageCnt == 0 || stageCnt > 8) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    std::vector<VkPipelineShaderStageCreateInfo> stages(stageCnt);
                    std::vector<std::string> names(stageCnt);
                    for (uint32_t i = 0; i < stageCnt; ++i) {
                        uint32_t sf = 0, st = 0, nlen = 0;
                        uint64_t mh = 0;
                        if (!r.readPod(sf) || !r.readPod(st) || !r.readPod(mh) || !r.readPod(nlen) || nlen > 256) {
                            cleanupCreated();
                            return VK_ERROR_VALIDATION_FAILED_EXT;
                        }
                        names[i].resize(nlen);
                        if (nlen > 0 && !r.readBytes(names[i].data(), nlen)) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                        auto mit = s.shaderModules.find(mh);
                        if (mit == s.shaderModules.end()) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                        stages[i] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, sf,
                                     static_cast<VkShaderStageFlagBits>(st), mit->second,
                                     names[i].empty() ? "main" : names[i].c_str(), nullptr};
                    }
                    if (!r.readPod(vbCnt) || !r.readPod(vaCnt) || vbCnt > 32 || vaCnt > 64) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    std::vector<VkVertexInputBindingDescription> vbs(vbCnt);
                    std::vector<VkVertexInputAttributeDescription> vas(vaCnt);
                    if (vbCnt > 0 && !r.readBytes(vbs.data(), vbCnt * sizeof(VkVertexInputBindingDescription))) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    if (vaCnt > 0 && !r.readBytes(vas.data(), vaCnt * sizeof(VkVertexInputAttributeDescription))) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO, nullptr,
                                                            0, vbCnt, vbs.data(), vaCnt, vas.data()};

                    VkPipelineInputAssemblyStateCreateInfo ia{};
                    ia.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
                    if (!r.readPod(ia.flags) || !r.readPod(ia.topology) || !r.readPod(ia.primitiveRestartEnable)) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }

                    if (!r.readPod(vpCnt) || !r.readPod(scCnt) || !r.readPod(vpDataCnt) || !r.readPod(scDataCnt) ||
                        vpCnt > 16 || scCnt > 16 || vpDataCnt > 16 || scDataCnt > 16) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    std::vector<VkViewport> vps(vpDataCnt);
                    std::vector<VkRect2D> scs(scDataCnt);
                    if (vpDataCnt > 0 && !r.readBytes(vps.data(), vpDataCnt * sizeof(VkViewport))) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    if (scDataCnt > 0 && !r.readBytes(scs.data(), scDataCnt * sizeof(VkRect2D))) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    VkPipelineViewportStateCreateInfo vp{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, nullptr, 0,
                                                         vpCnt, vpDataCnt ? vps.data() : nullptr,
                                                         scCnt, scDataCnt ? scs.data() : nullptr};

                    VkPipelineRasterizationStateCreateInfo rs{};
                    rs.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
                    if (!r.readPod(rs.flags) || !r.readPod(rs.depthClampEnable) || !r.readPod(rs.rasterizerDiscardEnable) ||
                        !r.readPod(rs.polygonMode) || !r.readPod(rs.cullMode) || !r.readPod(rs.frontFace) ||
                        !r.readPod(rs.depthBiasEnable) || !r.readPod(rs.depthBiasConstantFactor) ||
                        !r.readPod(rs.depthBiasClamp) || !r.readPod(rs.depthBiasSlopeFactor) || !r.readPod(rs.lineWidth)) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }

                    VkPipelineMultisampleStateCreateInfo ms{};
                    ms.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
                    if (!r.readPod(ms.rasterizationSamples) || !r.readPod(ms.sampleShadingEnable) || !r.readPod(ms.minSampleShading)) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    if (ms.rasterizationSamples == 0) {
                        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
                    }

                    VkPipelineDepthStencilStateCreateInfo ds{};
                    ds.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
                    if (!r.readPod(ds.depthTestEnable) || !r.readPod(ds.depthWriteEnable) || !r.readPod(ds.depthCompareOp) ||
                        !r.readPod(ds.depthBoundsTestEnable) || !r.readPod(ds.stencilTestEnable) ||
                        !r.readPod(ds.front) || !r.readPod(ds.back) || !r.readPod(ds.minDepthBounds) || !r.readPod(ds.maxDepthBounds)) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }

                    VkBool32 logicOpEnable = VK_FALSE;
                    VkLogicOp logicOp = VK_LOGIC_OP_COPY;
                    float blendConstants[4]{};
                    if (!r.readPod(logicOpEnable) || !r.readPod(logicOp) || !r.readPod(cbCnt) ||
                        !r.readBytes(blendConstants, sizeof(blendConstants)) || cbCnt > 16) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    std::vector<VkPipelineColorBlendAttachmentState> cbs(cbCnt);
                    if (cbCnt > 0 && !r.readBytes(cbs.data(), cbCnt * sizeof(VkPipelineColorBlendAttachmentState))) {
                        cleanupCreated();
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    VkPipelineColorBlendStateCreateInfo cb{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, nullptr,
                                                           0, logicOpEnable, logicOp, cbCnt, cbs.data(),
                                                           {blendConstants[0], blendConstants[1], blendConstants[2], blendConstants[3]}};

                    if (!r.readPod(dynCnt) || dynCnt > 32) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    std::vector<VkDynamicState> dyns(dynCnt);
                    if (dynCnt > 0 && !r.readBytes(dyns.data(), dynCnt * sizeof(VkDynamicState))) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    VkPipelineDynamicStateCreateInfo dyn{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, nullptr, 0, dynCnt, dyns.data()};

                    if (!r.readPod(layoutH) || !r.readPod(rpH) || !r.readPod(subpass)) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    auto lit = s.pipelineLayouts.find(layoutH);
                    if (lit == s.pipelineLayouts.end()) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                    VkRenderPass rpObj = VK_NULL_HANDLE;
                    if (rpH != 0) {
                        auto rpit = s.renderPasses.find(rpH);
                        if (rpit == s.renderPasses.end()) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                        rpObj = rpit->second;
                    }
                    uint32_t hasDynRen = 0;
                    std::vector<VkFormat> dynColorFmts;
                    VkPipelineRenderingCreateInfo dynRenCi{};
                    if (r.remaining() >= sizeof(uint32_t)) {
                        if (!r.readPod(hasDynRen)) { cleanupCreated(); return VK_ERROR_VALIDATION_FAILED_EXT; }
                        if (hasDynRen) {
                            uint32_t viewMask = 0, colorAttCnt = 0, depthFmt = 0, stencilFmt = 0;
                            if (!r.readPod(viewMask) || !r.readPod(colorAttCnt) ||
                                !r.readPod(depthFmt) || !r.readPod(stencilFmt) || colorAttCnt > 16) {
                                cleanupCreated();
                                return VK_ERROR_VALIDATION_FAILED_EXT;
                            }
                            dynColorFmts.resize(colorAttCnt);
                            if (colorAttCnt > 0 && !r.readBytes(dynColorFmts.data(), colorAttCnt * sizeof(VkFormat))) {
                                cleanupCreated();
                                return VK_ERROR_VALIDATION_FAILED_EXT;
                            }
                            dynRenCi = {
                                VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO, nullptr,
                                viewMask, colorAttCnt,
                                dynColorFmts.empty() ? nullptr : dynColorFmts.data(),
                                static_cast<VkFormat>(depthFmt),
                                static_cast<VkFormat>(stencilFmt)
                            };
                        }
                    }

                    VkGraphicsPipelineCreateInfo gpCi{};
                    gpCi.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
                    gpCi.pNext = hasDynRen ? &dynRenCi : nullptr;
                    gpCi.flags = flags;
                    gpCi.stageCount = stageCnt;
                    gpCi.pStages = stages.data();
                    gpCi.pVertexInputState = &vi;
                    gpCi.pInputAssemblyState = &ia;
                    gpCi.pViewportState = &vp;
                    gpCi.pRasterizationState = &rs;
                    gpCi.pMultisampleState = &ms;
                    gpCi.pDepthStencilState = &ds;
                    gpCi.pColorBlendState = &cb;
                    gpCi.pDynamicState = dynCnt ? &dyn : nullptr;
                    gpCi.layout = lit->second;
                    gpCi.renderPass = rpObj;
                    gpCi.subpass = subpass;

                    VkPipeline pipe = VK_NULL_HANDLE;
                    VkResult res = vkCreateGraphicsPipelines(dev, pc, 1, &gpCi, nullptr, &pipe);
                    if (res != VK_SUCCESS) {
                        LOGW("vkCreateGraphicsPipelines failed res=%d stageCnt=%u rpH=%llu hasDynRen=%u cbCnt=%u dynCnt=%u vbCnt=%u vaCnt=%u topology=%u",
                             static_cast<int>(res), stageCnt, static_cast<unsigned long long>(rpH),
                             hasDynRen, cbCnt, dynCnt, vbCnt, vaCnt, static_cast<unsigned int>(ia.topology));
                        cleanupCreated();
                        return res;
                    }
                    created.push_back(pipe);
                }
                for (auto pipe : created) {
                    uint64_t h = s.nextHandle++;
                    s.pipelines[h] = pipe;
                    w.writePod(h);
                }
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_PIPELINE: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.pipelines.find(h);
                    if (it != s.pipelines.end()) {
                        vkDestroyPipeline(dev, it->second, nullptr);
                        s.pipelines.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_CREATE_COMMAND_POOL: {
                uint32_t flags = 0, qfi = 0;
                if (!r.readPod(flags) || !r.readPod(qfi)) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkCommandPoolCreateInfo ci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr,
                                           flags | VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
                                           presenter.vkGraphicsQueueFamily()};
                VkCommandPool cp = VK_NULL_HANDLE;
                VkResult res = vkCreateCommandPool(dev, &ci, nullptr, &cp);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.commandPools[h] = cp;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_COMMAND_POOL: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.commandPools.find(h);
                    if (it != s.commandPools.end()) {
                        vkDestroyCommandPool(dev, it->second, nullptr);
                        s.commandPools.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_RESET_COMMAND_POOL: {
                uint64_t h = 0;
                uint32_t flags = 0;
                if (!r.readPod(h) || !r.readPod(flags)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.commandPools.find(h);
                if (it == s.commandPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                return vkResetCommandPool(dev, it->second, flags);
            }
            case OP_ALLOC_COMMAND_BUFFERS: {
                uint64_t poolH = 0;
                uint32_t level = 0, cnt = 0;
                if (!r.readPod(poolH) || !r.readPod(level) || !r.readPod(cnt) || cnt == 0 || cnt > 1024) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto pit = s.commandPools.find(poolH);
                if (pit == s.commandPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkCommandBuffer> cbs(cnt);
                VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr,
                                               pit->second, static_cast<VkCommandBufferLevel>(level), cnt};
                VkResult res = vkAllocateCommandBuffers(dev, &ai, cbs.data());
                if (res != VK_SUCCESS) return res;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t h = s.nextHandle++;
                    s.commandBuffers[h] = {pit->second, cbs[i]};
                    w.writePod(h);
                }
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_FREE_COMMAND_BUFFERS: {
                uint64_t poolH = 0;
                uint32_t cnt = 0;
                if (!r.readPod(poolH) || !r.readPod(cnt) || cnt > 128) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto pit = s.commandPools.find(poolH);
                if (pit == s.commandPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkCommandBuffer> cbs;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t cbh = 0;
                    if (r.readPod(cbh)) {
                        auto it = s.commandBuffers.find(cbh);
                        if (it != s.commandBuffers.end()) {
                            cbs.push_back(it->second.second);
                            s.commandBuffers.erase(it);
                        }
                    }
                }
                if (!cbs.empty()) vkFreeCommandBuffers(dev, pit->second, static_cast<uint32_t>(cbs.size()), cbs.data());
                return VK_SUCCESS;
            }
            case OP_SUBMIT_CMD_BUFS: {
                // Guest ICD flushes only guest-mapped memories via OP_FLUSH_MEM_RANGES
                // before submit/present/unmap. Unconditionally copying unmapped shadow
                // memfds over host VkDeviceMemory overwrites GPU-uploaded textures with
                // zeros on unified-memory GPUs where DEVICE_LOCAL is also HOST_VISIBLE.

                uint64_t queueH = 0, fenceH = 0;
                uint32_t submitCount = 0;
                if (!r.readPod(queueH) || !r.readPod(fenceH) || !r.readPod(submitCount) || submitCount > 32) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }

                VkFence fence = VK_NULL_HANDLE;
                if (fenceH) {
                    auto fit = s.fences.find(fenceH);
                    if (fit != s.fences.end()) fence = fit->second;
                }

                if (s.internalCmdPool == VK_NULL_HANDLE) {
                    VkCommandPoolCreateInfo cpCi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr,
                                                 VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
                                                 presenter.vkGraphicsQueueFamily()};
                    vkCreateCommandPool(dev, &cpCi, nullptr, &s.internalCmdPool);
                }

                std::vector<VkSubmitInfo> submits(submitCount);
                std::vector<VkTimelineSemaphoreSubmitInfo> tlInfos(submitCount);
                std::vector<std::vector<VkSemaphore>> waitSems(submitCount), sigSems(submitCount);
                std::vector<std::vector<uint64_t>> sigSemHandles(submitCount);
                std::vector<std::vector<VkPipelineStageFlags>> waitStages(submitCount);
                std::vector<std::vector<uint64_t>> waitVals(submitCount), sigVals(submitCount);
                std::vector<std::vector<VkCommandBuffer>> cmdBufLists(submitCount);
                std::vector<VkCommandBuffer> transientCmds;
                std::vector<std::pair<uint64_t, uint64_t>> emulatedSignals;
                const bool nativeTl = hasNativeTimelineSemaphore(dev);
                const uint64_t batchSeq = ++s.submitSeqCounter;
                s.activeSubmitSeq = batchSeq;

                for (uint32_t i = 0; i < submitCount; ++i) {
                    uint32_t wCnt = 0, cCnt = 0, sCnt = 0;
                    if (!r.readPod(wCnt) || !r.readPod(cCnt) || !r.readPod(sCnt) || wCnt > 32 || cCnt > 32 || sCnt > 32) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                    waitSems[i].reserve(wCnt);
                    waitStages[i].reserve(wCnt);
                    for (uint32_t j = 0; j < wCnt; ++j) {
                        uint64_t sh = 0;
                        VkPipelineStageFlags stage = 0;
                        if (!r.readPod(sh) || !r.readPod(stage)) return VK_ERROR_VALIDATION_FAILED_EXT;
                        if (s.emulatedTimelines.count(sh) > 0) {
                            // Single host graphics queue executes in FIFO submission order.
                            continue;
                        }
                        auto it = s.semaphores.find(sh);
                        if (it != s.semaphores.end()) {
                            waitSems[i].push_back(it->second);
                            waitStages[i].push_back(stage);
                        }
                    }
                    for (uint32_t j = 0; j < cCnt; ++j) {
                        uint64_t cbh = 0;
                        uint32_t streamBytes = 0;
                        if (!r.readPod(cbh) || !r.readPod(streamBytes)) return VK_ERROR_VALIDATION_FAILED_EXT;
                        const uint8_t* streamPtr = r.ptr(streamBytes);
                        if (!streamPtr) return VK_ERROR_VALIDATION_FAILED_EXT;

                        VkCommandBuffer hostCb = VK_NULL_HANDLE;
                        auto cbit = s.commandBuffers.find(cbh);
                        if (cbit != s.commandBuffers.end()) {
                            hostCb = cbit->second.second;
                        } else {
                            VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr,
                                                           s.internalCmdPool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
                            vkAllocateCommandBuffers(dev, &ai, &hostCb);
                            transientCmds.push_back(hostCb);
                        }
                        vkResetCommandBuffer(hostCb, 0);
                        replayCmdStream(s, hostCb, streamPtr, streamBytes, transientCmds);
                        cmdBufLists[i].push_back(hostCb);
                    }
                    sigSems[i].reserve(sCnt);
                    sigSemHandles[i].resize(sCnt, 0ULL);
                    for (uint32_t j = 0; j < sCnt; ++j) {
                        uint64_t sh = 0;
                        if (!r.readPod(sh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                        sigSemHandles[i][j] = sh;
                        if (s.emulatedTimelines.count(sh) > 0) {
                            continue;
                        }
                        auto it = s.semaphores.find(sh);
                        if (it != s.semaphores.end()) {
                            sigSems[i].push_back(it->second);
                        }
                    }

                    uint32_t waitValCnt = 0, sigValCnt = 0;
                    if (r.remaining() >= sizeof(uint32_t)) {
                        if (!r.readPod(waitValCnt) || waitValCnt > 32) return VK_ERROR_VALIDATION_FAILED_EXT;
                        waitVals[i].resize(waitValCnt);
                        if (waitValCnt > 0 && !r.readBytes(waitVals[i].data(), waitValCnt * sizeof(uint64_t))) {
                            return VK_ERROR_VALIDATION_FAILED_EXT;
                        }
                        if (!r.readPod(sigValCnt) || sigValCnt > 32) return VK_ERROR_VALIDATION_FAILED_EXT;
                        sigVals[i].resize(sigValCnt);
                        if (sigValCnt > 0 && !r.readBytes(sigVals[i].data(), sigValCnt * sizeof(uint64_t))) {
                            return VK_ERROR_VALIDATION_FAILED_EXT;
                        }
                        for (uint32_t j = 0; j < sigValCnt && j < sigSemHandles[i].size(); ++j) {
                            uint64_t sh = sigSemHandles[i][j];
                            if (sh != 0) {
                                uint64_t& cur = s.timelineMaxSubmitted[sh];
                                if (sigVals[i][j] > cur) cur = sigVals[i][j];
                                s.timelineSubmitSeq[sh].emplace_back(sigVals[i][j], batchSeq);
                            }
                        }
                    }

                    for (uint32_t j = 0; j < sigSemHandles[i].size(); ++j) {
                        uint64_t sh = sigSemHandles[i][j];
                        if (s.emulatedTimelines.count(sh) > 0) {
                            uint64_t sigVal = (j < sigValCnt) ? sigVals[i][j] : 0ULL;
                            emulatedSignals.emplace_back(sh, sigVal);
                        }
                    }

                    const void* pNext = nullptr;
                    if (nativeTl && (waitValCnt > 0 || sigValCnt > 0)) {
                        tlInfos[i] = {
                            VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO, nullptr,
                            waitValCnt, waitVals[i].empty() ? nullptr : waitVals[i].data(),
                            sigValCnt, sigVals[i].empty() ? nullptr : sigVals[i].data()
                        };
                        pNext = &tlInfos[i];
                    }

                    submits[i] = {VK_STRUCTURE_TYPE_SUBMIT_INFO, pNext,
                                  static_cast<uint32_t>(waitSems[i].size()),
                                  waitSems[i].empty() ? nullptr : waitSems[i].data(),
                                  waitStages[i].empty() ? nullptr : waitStages[i].data(),
                                  static_cast<uint32_t>(cmdBufLists[i].size()),
                                  cmdBufLists[i].empty() ? nullptr : cmdBufLists[i].data(),
                                  static_cast<uint32_t>(sigSems[i].size()),
                                  sigSems[i].empty() ? nullptr : sigSems[i].data()};
                }

                s.activeSubmitSeq = 0;
                VkResult res;
                {
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    if (emulatedSignals.empty()) {
                        res = vkQueueSubmit(presenter.vkGraphicsQueue(), submitCount, submits.data(), fence);
                        if (res == VK_SUCCESS && fenceH != 0) {
                            s.fenceSubmitSeq[fenceH] = batchSeq;
                        }
                    } else {
                        VkFence emulFence = VK_NULL_HANDLE;
                        VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, 0};
                        if (vkCreateFence(dev, &fci, nullptr, &emulFence) != VK_SUCCESS) {
                            emulFence = VK_NULL_HANDLE;
                        }
                        if (fence == VK_NULL_HANDLE) {
                            res = vkQueueSubmit(presenter.vkGraphicsQueue(), submitCount, submits.data(), emulFence);
                            if (res != VK_SUCCESS && emulFence != VK_NULL_HANDLE) {
                                vkDestroyFence(dev, emulFence, nullptr);
                                emulFence = VK_NULL_HANDLE;
                            }
                        } else {
                            res = vkQueueSubmit(presenter.vkGraphicsQueue(), submitCount, submits.data(), fence);
                            if (res == VK_SUCCESS) {
                                s.fenceSubmitSeq[fenceH] = batchSeq;
                                if (emulFence != VK_NULL_HANDLE) {
                                    VkResult fRes = vkQueueSubmit(presenter.vkGraphicsQueue(), 0, nullptr, emulFence);
                                    if (fRes != VK_SUCCESS) {
                                        vkQueueWaitIdle(presenter.vkGraphicsQueue());
                                        vkDestroyFence(dev, emulFence, nullptr);
                                        emulFence = VK_NULL_HANDLE;
                                    }
                                } else {
                                    vkQueueWaitIdle(presenter.vkGraphicsQueue());
                                }
                            } else if (emulFence != VK_NULL_HANDLE) {
                                vkDestroyFence(dev, emulFence, nullptr);
                                emulFence = VK_NULL_HANDLE;
                            }
                        }
                        if (res == VK_SUCCESS) {
                            if (emulFence != VK_NULL_HANDLE) {
                                auto sharedFence = std::make_shared<VkFence>(emulFence);
                                for (const auto& [sh, val] : emulatedSignals) {
                                    auto eit = s.emulatedTimelines.find(sh);
                                    if (eit != s.emulatedTimelines.end()) {
                                        if (eit->second.pending.size() >= 8) {
                                            pollEmulatedTimeline(s, dev, sh);
                                        }
                                        eit->second.pending.push_back({val, sharedFence});
                                    }
                                }
                            } else {
                                for (const auto& [sh, val] : emulatedSignals) {
                                    auto eit = s.emulatedTimelines.find(sh);
                                    if (eit != s.emulatedTimelines.end() && val > eit->second.counter) {
                                        eit->second.counter = val;
                                    }
                                }
                            }
                        }
                    }
                    if (!transientCmds.empty()) {
                        vkQueueWaitIdle(presenter.vkGraphicsQueue());
                        vkFreeCommandBuffers(dev, s.internalCmdPool, static_cast<uint32_t>(transientCmds.size()), transientCmds.data());
                    }
                }
                return res;
            }
            case OP_CREATE_FENCE: {
                uint32_t flags = 0;
                r.readPod(flags);
                VkFenceCreateInfo ci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, flags};
                VkFence f = VK_NULL_HANDLE;
                VkResult res = vkCreateFence(dev, &ci, nullptr, &f);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.fences[h] = f;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_FENCE: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.fences.find(h);
                    if (it != s.fences.end()) {
                        vkDestroyFence(dev, it->second, nullptr);
                        s.fences.erase(it);
                    }
                    s.fenceSubmitSeq.erase(h);
                }
                return VK_SUCCESS;
            }
            case OP_RESET_FENCES: {
                uint32_t cnt = 0;
                if (!r.readPod(cnt) || cnt > 64) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkFence> fs;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t fh = 0;
                    if (r.readPod(fh)) {
                        auto it = s.fences.find(fh);
                        if (it != s.fences.end()) fs.push_back(it->second);
                    }
                }
                if (fs.empty()) return VK_SUCCESS;
                return vkResetFences(dev, static_cast<uint32_t>(fs.size()), fs.data());
            }
            case OP_GET_FENCE_STATUS: {
                uint64_t fh = 0;
                if (!r.readPod(fh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.fences.find(fh);
                if (it == s.fences.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                VkResult res = vkGetFenceStatus(dev, it->second);
                if (res == VK_SUCCESS) {
                    syncHostToShadow(s, resolveCompletedSeqForFence(s, fh));
                }
                return res;
            }
            case OP_WAIT_FOR_FENCES: {
                uint32_t cnt = 0, waitAll = 1;
                uint64_t timeout = UINT64_MAX;
                if (!r.readPod(cnt) || !r.readPod(waitAll) || !r.readPod(timeout) || cnt > 64) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<VkFence> fs;
                std::vector<uint64_t> fHandles;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t fh = 0;
                    if (r.readPod(fh)) {
                        auto it = s.fences.find(fh);
                        if (it != s.fences.end()) {
                            fs.push_back(it->second);
                            fHandles.push_back(fh);
                        }
                    }
                }
                if (fs.empty()) return VK_SUCCESS;
                VkResult res = vkWaitForFences(dev, static_cast<uint32_t>(fs.size()), fs.data(), waitAll, timeout);
                if (res == VK_SUCCESS) {
                    for (size_t i = 0; i < fs.size(); ++i) {
                        if (waitAll || vkGetFenceStatus(dev, fs[i]) == VK_SUCCESS) {
                            resolveCompletedSeqForFence(s, fHandles[i]);
                        }
                    }
                    syncHostToShadow(s, s.maxCompletedSubmitSeq);
                }
                return res;
            }
            case OP_CREATE_SEMAPHORE: {
                uint32_t flags = 0;
                uint32_t semType = VK_SEMAPHORE_TYPE_BINARY;
                uint64_t initialVal = 0;
                r.readPod(flags);
                if (r.remaining() >= sizeof(uint32_t) + sizeof(uint64_t)) {
                    r.readPod(semType);
                    r.readPod(initialVal);
                }
                VkSemaphoreTypeCreateInfo tci{
                    VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO, nullptr,
                    static_cast<VkSemaphoreType>(semType), initialVal
                };
                const void* pNext = nullptr;
                if (semType == VK_SEMAPHORE_TYPE_TIMELINE) {
                    if (!hasNativeTimelineSemaphore(dev)) {
                        uint64_t h = s.nextHandle++;
                        s.emulatedTimelines[h] = ClientSession::EmulatedTimelineSemaphore{initialVal, {}};
                        w.writePod(h);
                        outRespBytes = w.bytesWritten();
                        return VK_SUCCESS;
                    }
                    pNext = &tci;
                }
                VkSemaphoreCreateInfo ci{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, pNext, flags};
                VkSemaphore sem = VK_NULL_HANDLE;
                VkResult res = vkCreateSemaphore(dev, &ci, nullptr, &sem);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.semaphores[h] = sem;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_SEMAPHORE: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto eit = s.emulatedTimelines.find(h);
                    if (eit != s.emulatedTimelines.end()) {
                        for (auto& entry : eit->second.pending) {
                            if (entry.fence && entry.fence.use_count() == 1 && *entry.fence != VK_NULL_HANDLE) {
                                if (vkGetFenceStatus(dev, *entry.fence) == VK_NOT_READY) {
                                    vkWaitForFences(dev, 1, entry.fence.get(), VK_TRUE, UINT64_MAX);
                                }
                            }
                            retireEmulatedFence(dev, entry.fence);
                        }
                        s.emulatedTimelines.erase(eit);
                        s.timelineMaxSubmitted.erase(h);
                        s.timelineSubmitSeq.erase(h);
                        return VK_SUCCESS;
                    }
                    auto it = s.semaphores.find(h);
                    if (it != s.semaphores.end()) {
                        vkDestroySemaphore(dev, it->second, nullptr);
                        s.semaphores.erase(it);
                    }
                    s.timelineMaxSubmitted.erase(h);
                    s.timelineSubmitSeq.erase(h);
                }
                return VK_SUCCESS;
            }
            case OP_GET_SEMAPHORE_COUNTER_VALUE: {
                uint64_t sh = 0;
                if (!r.readPod(sh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                if (s.emulatedTimelines.count(sh) > 0) {
                    uint64_t val = pollEmulatedTimeline(s, dev, sh);
                    uint64_t doneSeq = resolveCompletedSeqForTimeline(s, sh, val);
                    if (doneSeq > 0) {
                        syncHostToShadow(s, doneSeq);
                    }
                    w.writePod(val);
                    outRespBytes = w.bytesWritten();
                    return VK_SUCCESS;
                }
                auto it = s.semaphores.find(sh);
                if (it == s.semaphores.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                const DeviceProcs procs = getDeviceProcs(dev);
                if (!procs.getSemaphoreCounterValue) return VK_ERROR_EXTENSION_NOT_PRESENT;
                uint64_t val = 0;
                VkResult res = procs.getSemaphoreCounterValue(dev, it->second, &val);
                if (res == VK_SUCCESS) {
                    uint64_t doneSeq = resolveCompletedSeqForTimeline(s, sh, val);
                    if (doneSeq > 0) {
                        syncHostToShadow(s, doneSeq);
                    }
                    w.writePod(val);
                    outRespBytes = w.bytesWritten();
                }
                return res;
            }
            case OP_WAIT_SEMAPHORES: {
                uint32_t flags = 0, cnt = 0;
                uint64_t timeout = UINT64_MAX;
                if (!r.readPod(flags) || !r.readPod(cnt) || !r.readPod(timeout) || cnt > 64) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                std::vector<uint64_t> semHandles(cnt);
                std::vector<uint64_t> vals(cnt);
                bool hasEmulated = false;
                for (uint32_t i = 0; i < cnt; ++i) {
                    uint64_t sh = 0;
                    if (!r.readPod(sh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                    semHandles[i] = sh;
                    if (s.emulatedTimelines.count(sh) > 0) {
                        hasEmulated = true;
                    } else if (s.semaphores.count(sh) == 0) {
                        return VK_ERROR_VALIDATION_FAILED_EXT;
                    }
                }
                if (cnt > 0 && !r.readBytes(vals.data(), cnt * sizeof(uint64_t))) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                if (cnt == 0) return VK_SUCCESS;
                const DeviceProcs procs = getDeviceProcs(dev);
                const bool waitAny = (flags & VK_SEMAPHORE_WAIT_ANY_BIT) != 0;

                if (hasEmulated) {
                    auto checkSatisfied = [&]() -> bool {
                        bool anyOk = false;
                        bool allOk = true;
                        for (uint32_t i = 0; i < cnt; ++i) {
                            uint64_t sh = semHandles[i];
                            uint64_t curVal = 0;
                            if (s.emulatedTimelines.count(sh) > 0) {
                                curVal = pollEmulatedTimeline(s, dev, sh);
                            } else if (procs.getSemaphoreCounterValue) {
                                auto it = s.semaphores.find(sh);
                                if (it != s.semaphores.end()) {
                                    procs.getSemaphoreCounterValue(dev, it->second, &curVal);
                                }
                            }
                            if (curVal >= vals[i]) {
                                anyOk = true;
                            } else {
                                allOk = false;
                            }
                        }
                        return waitAny ? anyOk : allOk;
                    };

                    auto finishSatisfied = [&]() -> VkResult {
                        for (uint32_t i = 0; i < cnt; ++i) {
                            uint64_t sh = semHandles[i];
                            auto eit = s.emulatedTimelines.find(sh);
                            if (eit != s.emulatedTimelines.end() && eit->second.counter >= vals[i]) {
                                resolveCompletedSeqForTimeline(s, sh, eit->second.counter);
                            }
                        }
                        syncHostToShadow(s, s.maxCompletedSubmitSeq);
                        return VK_SUCCESS;
                    };

                    if (checkSatisfied()) {
                        return finishSatisfied();
                    }
                    if (timeout == 0) {
                        return VK_TIMEOUT;
                    }

                    std::vector<VkFence> fencesToWait;
                    bool missingCoverage = false;
                    for (uint32_t i = 0; i < cnt; ++i) {
                        auto eit = s.emulatedTimelines.find(semHandles[i]);
                        if (eit == s.emulatedTimelines.end()) continue;
                        if (eit->second.counter >= vals[i]) continue;
                        VkFence chosen = VK_NULL_HANDLE;
                        for (const auto& entry : eit->second.pending) {
                            if (entry.value >= vals[i] && entry.fence && *entry.fence != VK_NULL_HANDLE) {
                                chosen = *entry.fence;
                                break;
                            }
                        }
                        if (chosen == VK_NULL_HANDLE) {
                            missingCoverage = true;
                        } else if (std::find(fencesToWait.begin(), fencesToWait.end(), chosen) == fencesToWait.end()) {
                            fencesToWait.push_back(chosen);
                        }
                    }

                    if (fencesToWait.empty()) {
                        return VK_TIMEOUT;
                    }

                    VkResult wRes = vkWaitForFences(
                        dev,
                        static_cast<uint32_t>(fencesToWait.size()),
                        fencesToWait.data(),
                        waitAny ? VK_FALSE : VK_TRUE,
                        timeout
                    );
                    if (checkSatisfied()) {
                        return finishSatisfied();
                    }
                    if (missingCoverage && wRes == VK_SUCCESS) {
                        return VK_TIMEOUT;
                    }
                    return (wRes == VK_TIMEOUT) ? VK_TIMEOUT : wRes;
                }

                std::vector<VkSemaphore> sems(cnt);
                for (uint32_t i = 0; i < cnt; ++i) {
                    sems[i] = s.semaphores[semHandles[i]];
                }
                if (!procs.waitSemaphores) return VK_ERROR_EXTENSION_NOT_PRESENT;
                VkSemaphoreWaitInfo wi{VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO, nullptr, flags, cnt, sems.data(), vals.data()};
                VkResult res = procs.waitSemaphores(dev, &wi, timeout);
                if (res == VK_SUCCESS) {
                    for (uint32_t i = 0; i < cnt; ++i) {
                        uint64_t curVal = vals[i];
                        if (waitAny && procs.getSemaphoreCounterValue) {
                            if (procs.getSemaphoreCounterValue(dev, sems[i], &curVal) != VK_SUCCESS) {
                                continue;
                            }
                        }
                        resolveCompletedSeqForTimeline(s, semHandles[i], curVal);
                    }
                    syncHostToShadow(s, s.maxCompletedSubmitSeq);
                }
                return res;
            }
            case OP_SIGNAL_SEMAPHORE: {
                uint64_t sh = 0, val = 0;
                if (!r.readPod(sh) || !r.readPod(val)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto eit = s.emulatedTimelines.find(sh);
                if (eit != s.emulatedTimelines.end()) {
                    if (val > eit->second.counter) eit->second.counter = val;
                    pollEmulatedTimeline(s, dev, sh);
                    return VK_SUCCESS;
                }
                auto it = s.semaphores.find(sh);
                if (it == s.semaphores.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                const DeviceProcs procs = getDeviceProcs(dev);
                if (!procs.signalSemaphore) return VK_ERROR_EXTENSION_NOT_PRESENT;
                VkSemaphoreSignalInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO, nullptr, it->second, val};
                return procs.signalSemaphore(dev, &si);
            }
            case OP_CREATE_EVENT: {
                uint32_t flags = 0;
                r.readPod(flags);
                VkEventCreateInfo ci{VK_STRUCTURE_TYPE_EVENT_CREATE_INFO, nullptr, flags};
                VkEvent ev = VK_NULL_HANDLE;
                VkResult res = vkCreateEvent(dev, &ci, nullptr, &ev);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.events[h] = ev;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_EVENT: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.events.find(h);
                    if (it != s.events.end()) {
                        vkDestroyEvent(dev, it->second, nullptr);
                        s.events.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_GET_EVENT_STATUS: {
                uint64_t h = 0;
                if (!r.readPod(h)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.events.find(h);
                if (it == s.events.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                return vkGetEventStatus(dev, it->second);
            }
            case OP_SET_EVENT: {
                uint64_t h = 0;
                if (!r.readPod(h)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.events.find(h);
                if (it == s.events.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                return vkSetEvent(dev, it->second);
            }
            case OP_RESET_EVENT: {
                uint64_t h = 0;
                if (!r.readPod(h)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.events.find(h);
                if (it == s.events.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                return vkResetEvent(dev, it->second);
            }
            case OP_CREATE_QUERY_POOL: {
                VkQueryPoolCreateInfo ci{};
                ci.sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO;
                if (!r.readPod(ci.flags) || !r.readPod(ci.queryType) ||
                    !r.readPod(ci.queryCount) || !r.readPod(ci.pipelineStatistics)) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                VkQueryPool qp = VK_NULL_HANDLE;
                VkResult res = vkCreateQueryPool(dev, &ci, nullptr, &qp);
                if (res != VK_SUCCESS) return res;
                uint64_t h = s.nextHandle++;
                s.queryPools[h] = qp;
                w.writePod(h);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_QUERY_POOL: {
                uint64_t h = 0;
                if (r.readPod(h)) {
                    auto it = s.queryPools.find(h);
                    if (it != s.queryPools.end()) {
                        vkDestroyQueryPool(dev, it->second, nullptr);
                        s.queryPools.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_GET_QUERY_POOL_RESULTS: {
                uint64_t qpH = 0, dataSize = 0, stride = 0;
                uint32_t first = 0, cnt = 0, flags = 0;
                if (!r.readPod(qpH) || !r.readPod(first) || !r.readPod(cnt) ||
                    !r.readPod(dataSize) || !r.readPod(stride) || !r.readPod(flags) ||
                    dataSize > respCap - 16) {
                    return VK_ERROR_VALIDATION_FAILED_EXT;
                }
                auto it = s.queryPools.find(qpH);
                if (it == s.queryPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<uint8_t> tmp(static_cast<size_t>(dataSize), 0);
                VkResult res = vkGetQueryPoolResults(dev, it->second, first, cnt, static_cast<size_t>(dataSize),
                                                     tmp.data(), stride, flags);
                w.writePod(static_cast<uint32_t>(dataSize));
                w.writeBytes(tmp.data(), static_cast<size_t>(dataSize));
                outRespBytes = w.bytesWritten();
                return res;
            }
            case OP_RESET_QUERY_POOL: {
                uint64_t qpH = 0;
                uint32_t first = 0, cnt = 0;
                if (!r.readPod(qpH) || !r.readPod(first) || !r.readPod(cnt)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.queryPools.find(qpH);
                if (it == s.queryPools.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                const DeviceProcs procs = getDeviceProcs(dev);
                if (!procs.resetQueryPool) return VK_ERROR_EXTENSION_NOT_PRESENT;
                procs.resetQueryPool(dev, it->second, first, cnt);
                return VK_SUCCESS;
            }
            case OP_CREATE_SWAPCHAIN: {
                GpuCreateSwapchainReq req{};
                if (!r.readPod(req)) return VK_ERROR_VALIDATION_FAILED_EXT;
                if (req.surface_token != 0 && !compositor.isValidSurfaceToken(req.surface_token)) {
                    LOGW("CreateSwapchain called with unknown surface_token=%llu",
                         static_cast<unsigned long long>(req.surface_token));
                }
                uint32_t imgCount = std::clamp(req.min_image_count, 2u, 4u);
                uint32_t width = std::max(req.width, 1u);
                uint32_t height = std::max(req.height, 1u);

                VkFormat requestedFmt = VK_FORMAT_R8G8B8A8_UNORM;
                switch (static_cast<VkFormat>(req.image_format)) {
                    case VK_FORMAT_R8G8B8A8_UNORM:
                    case VK_FORMAT_R8G8B8A8_SRGB:
                    case VK_FORMAT_B8G8R8A8_UNORM:
                    case VK_FORMAT_B8G8R8A8_SRGB:
                        requestedFmt = static_cast<VkFormat>(req.image_format);
                        break;
                    default:
                        requestedFmt = VK_FORMAT_R8G8B8A8_UNORM;
                        break;
                }

                auto pfnAhbProps = presenter.vkGetAhbPropsFn();
                if (!pfnAhbProps) return VK_ERROR_EXTENSION_NOT_PRESENT;

                VkPhysicalDeviceMemoryProperties mp{};
                vkGetPhysicalDeviceMemoryProperties(pd, &mp);

                HostSwapchain sc{};
                sc.handle = s.nextHandle++;
                sc.surfaceToken = req.surface_token;
                sc.width = width;
                sc.height = height;
                sc.format = requestedFmt;

                auto cleanupPartial = [&]() {
                    for (auto& prev : sc.images) {
                        if (prev.bufferToken) compositor.unregisterAhbBuffer(prev.bufferToken);
                        if (prev.imageHandle) s.images.erase(prev.imageHandle);
                        if (prev.image != VK_NULL_HANDLE) vkDestroyImage(dev, prev.image, nullptr);
                        if (prev.mem != VK_NULL_HANDLE) vkFreeMemory(dev, prev.mem, nullptr);
                        if (prev.ahb) AHardwareBuffer_release(prev.ahb);
                    }
                    sc.images.clear();
                    if (sc.presentFence != VK_NULL_HANDLE) {
                        vkDestroyFence(dev, sc.presentFence, nullptr);
                        sc.presentFence = VK_NULL_HANDLE;
                    }
                    if (sc.presentCmdPool != VK_NULL_HANDLE) {
                        vkDestroyCommandPool(dev, sc.presentCmdPool, nullptr);
                        sc.presentCmdPool = VK_NULL_HANDLE;
                    }
                };

                VkCommandPoolCreateInfo cpCi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr,
                                             VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
                                             presenter.vkGraphicsQueueFamily()};
                if (vkCreateCommandPool(dev, &cpCi, nullptr, &sc.presentCmdPool) != VK_SUCCESS) {
                    cleanupPartial();
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                VkFenceCreateInfo fCi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, 0};
                if (vkCreateFence(dev, &fCi, nullptr, &sc.presentFence) != VK_SUCCESS) {
                    cleanupPartial();
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }

                VkFormat actualFmt = requestedFmt;
                for (uint32_t i = 0; i < imgCount; ++i) {
                    if (req.surface_token == 0) {
                        VkImageCreateInfo imgCi{};
                        imgCi.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
                        imgCi.imageType = VK_IMAGE_TYPE_2D;
                        imgCi.format = requestedFmt;
                        imgCi.extent = {width, height, 1};
                        imgCi.mipLevels = 1;
                        imgCi.arrayLayers = 1;
                        imgCi.samples = VK_SAMPLE_COUNT_1_BIT;
                        imgCi.tiling = VK_IMAGE_TILING_OPTIMAL;
                        imgCi.usage = (req.image_usage
                                           ? req.image_usage
                                           : (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                              VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                                              VK_IMAGE_USAGE_SAMPLED_BIT)) |
                                      VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
                        imgCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

                        VkImage vkImg = VK_NULL_HANDLE;
                        VkResult ir = vkCreateImage(dev, &imgCi, nullptr, &vkImg);
                        if (ir != VK_SUCCESS) {
                            cleanupPartial();
                            return ir;
                        }
                        VkMemoryRequirements mr{};
                        vkGetImageMemoryRequirements(dev, vkImg, &mr);
                        uint32_t mti = findMemTypeIdx(mp, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                        if (mti == UINT32_MAX) {
                            mti = findMemTypeIdx(mp, mr.memoryTypeBits, 0);
                        }
                        if (mti == UINT32_MAX) {
                            vkDestroyImage(dev, vkImg, nullptr);
                            cleanupPartial();
                            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
                        }
                        VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, mr.size, mti};
                        VkDeviceMemory vkMem = VK_NULL_HANDLE;
                        VkResult mrRes = vkAllocateMemory(dev, &mai, nullptr, &vkMem);
                        if (mrRes != VK_SUCCESS || vkBindImageMemory(dev, vkImg, vkMem, 0) != VK_SUCCESS) {
                            vkDestroyImage(dev, vkImg, nullptr);
                            if (vkMem != VK_NULL_HANDLE) vkFreeMemory(dev, vkMem, nullptr);
                            cleanupPartial();
                            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
                        }
                        if (i == 0) {
                            actualFmt = requestedFmt;
                            sc.format = actualFmt;
                        }
                        uint64_t imgH = s.nextHandle++;
                        s.images[imgH] = vkImg;
                        sc.images.push_back({nullptr, vkImg, vkMem, 0ULL, imgH});
                        continue;
                    }

                    AHardwareBuffer_Desc desc{};
                    desc.width = width;
                    desc.height = height;
                    desc.layers = 1;
                    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
                    desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
                    AHardwareBuffer* ahb = nullptr;
                    if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) {
                        cleanupPartial();
                        return VK_ERROR_OUT_OF_DEVICE_MEMORY;
                    }

                    VkAndroidHardwareBufferFormatPropertiesANDROID ahbFmtProps{};
                    ahbFmtProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;
                    VkAndroidHardwareBufferPropertiesANDROID ahbProps{};
                    ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
                    ahbProps.pNext = &ahbFmtProps;
                    if (pfnAhbProps(dev, ahb, &ahbProps) != VK_SUCCESS) {
                        AHardwareBuffer_release(ahb);
                        cleanupPartial();
                        return VK_ERROR_INITIALIZATION_FAILED;
                    }

                    VkFormat fallbackFmt = (ahbFmtProps.format != VK_FORMAT_UNDEFINED)
                                               ? ahbFmtProps.format
                                               : VK_FORMAT_R8G8B8A8_UNORM;

                    VkExternalMemoryImageCreateInfo extCi{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, nullptr,
                                                          VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
                    VkImageCreateInfo imgCi{};
                    imgCi.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
                    imgCi.pNext = &extCi;
                    imgCi.flags = VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
                    imgCi.imageType = VK_IMAGE_TYPE_2D;
                    imgCi.format = (i == 0) ? requestedFmt : actualFmt;
                    imgCi.extent = {width, height, 1};
                    imgCi.mipLevels = 1;
                    imgCi.arrayLayers = 1;
                    imgCi.samples = VK_SAMPLE_COUNT_1_BIT;
                    imgCi.tiling = VK_IMAGE_TILING_OPTIMAL;
                    imgCi.usage = req.image_usage ? req.image_usage
                                                  : (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
                    imgCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

                    VkImage vkImg = VK_NULL_HANDLE;
                    VkResult ir = vkCreateImage(dev, &imgCi, nullptr, &vkImg);
                    if (ir != VK_SUCCESS && i == 0 && imgCi.format != fallbackFmt) {
                        imgCi.format = fallbackFmt;
                        ir = vkCreateImage(dev, &imgCi, nullptr, &vkImg);
                    }
                    if (ir != VK_SUCCESS) {
                        imgCi.flags = 0;
                        if (i == 0) imgCi.format = fallbackFmt;
                        ir = vkCreateImage(dev, &imgCi, nullptr, &vkImg);
                    }
                    if (ir != VK_SUCCESS) {
                        AHardwareBuffer_release(ahb);
                        cleanupPartial();
                        return ir;
                    }
                    if (i == 0) {
                        actualFmt = imgCi.format;
                        sc.format = actualFmt;
                    }

                    uint32_t mti = findMemTypeIdx(mp, ahbProps.memoryTypeBits, 0);
                    if (mti == UINT32_MAX) {
                        vkDestroyImage(dev, vkImg, nullptr);
                        AHardwareBuffer_release(ahb);
                        cleanupPartial();
                        return VK_ERROR_OUT_OF_DEVICE_MEMORY;
                    }
                    VkMemoryDedicatedAllocateInfo ded{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, nullptr, vkImg, VK_NULL_HANDLE};
                    VkImportAndroidHardwareBufferInfoANDROID imp{VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, &ded, ahb};
                    VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &imp, ahbProps.allocationSize, mti};
                    VkDeviceMemory vkMem = VK_NULL_HANDLE;
                    VkResult mr = vkAllocateMemory(dev, &mai, nullptr, &vkMem);
                    if (mr != VK_SUCCESS || vkBindImageMemory(dev, vkImg, vkMem, 0) != VK_SUCCESS) {
                        vkDestroyImage(dev, vkImg, nullptr);
                        if (vkMem != VK_NULL_HANDLE) vkFreeMemory(dev, vkMem, nullptr);
                        AHardwareBuffer_release(ahb);
                        cleanupPartial();
                        return VK_ERROR_OUT_OF_DEVICE_MEMORY;
                    }

                    uint64_t bufTok = nextAhbToken.fetch_add(1, std::memory_order_relaxed);
                    uint64_t imgH = s.nextHandle++;
                    s.images[imgH] = vkImg;
                    compositor.registerAhbBuffer(bufTok, ahb, width, height);

                    sc.images.push_back({ahb, vkImg, vkMem, bufTok, imgH});
                }

                s.swapchains[sc.handle] = std::move(sc);
                const auto& saved = s.swapchains[sc.handle];
                GpuCreateSwapchainResp resp{saved.handle, imgCount, static_cast<uint32_t>(saved.format), width, height};
                w.writePod(resp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_DESTROY_SWAPCHAIN: {
                uint64_t scH = 0;
                if (r.readPod(scH)) {
                    auto it = s.swapchains.find(scH);
                    if (it != s.swapchains.end()) {
                        std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                        vkDeviceWaitIdle(dev);
                        for (auto& img : it->second.images) {
                            if (img.bufferToken) compositor.unregisterAhbBuffer(img.bufferToken);
                            s.images.erase(img.imageHandle);
                            if (img.image != VK_NULL_HANDLE) vkDestroyImage(dev, img.image, nullptr);
                            if (img.mem != VK_NULL_HANDLE) vkFreeMemory(dev, img.mem, nullptr);
                            if (img.ahb) AHardwareBuffer_release(img.ahb);
                        }
                        if (it->second.presentFence != VK_NULL_HANDLE) vkDestroyFence(dev, it->second.presentFence, nullptr);
                        if (it->second.presentCmdPool != VK_NULL_HANDLE) vkDestroyCommandPool(dev, it->second.presentCmdPool, nullptr);
                        s.swapchains.erase(it);
                    }
                }
                return VK_SUCCESS;
            }
            case OP_GET_SWAPCHAIN_IMAGES: {
                uint64_t scH = 0;
                if (!r.readPod(scH)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.swapchains.find(scH);
                if (it == s.swapchains.end()) return VK_ERROR_VALIDATION_FAILED_EXT;
                uint32_t cnt = static_cast<uint32_t>(it->second.images.size());
                w.writePod(cnt);
                for (const auto& img : it->second.images) {
                    GpuSwapchainImageInfo info{img.imageHandle, img.bufferToken};
                    w.writePod(info);
                }
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_ACQUIRE_NEXT_IMAGE: {
                GpuAcquireNextImageReq req{};
                if (!r.readPod(req)) return VK_ERROR_VALIDATION_FAILED_EXT;
                auto it = s.swapchains.find(req.swapchain_handle);
                if (it == s.swapchains.end() || it->second.images.empty()) return VK_ERROR_SURFACE_LOST_KHR;

                uint32_t idx = it->second.nextImageIdx % static_cast<uint32_t>(it->second.images.size());
                it->second.nextImageIdx++;

                // Signal semaphore/fence via empty queue submit if provided
                std::vector<VkSemaphore> sigSems;
                if (req.semaphore_handle) {
                    auto sit = s.semaphores.find(req.semaphore_handle);
                    if (sit != s.semaphores.end()) sigSems.push_back(sit->second);
                }
                VkFence fence = VK_NULL_HANDLE;
                if (req.fence_handle) {
                    auto fit = s.fences.find(req.fence_handle);
                    if (fit != s.fences.end()) fence = fit->second;
                }
                if (!sigSems.empty() || fence != VK_NULL_HANDLE) {
                    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO, nullptr, 0, nullptr, nullptr, 0, nullptr,
                                    static_cast<uint32_t>(sigSems.size()), sigSems.data()};
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    vkQueueSubmit(presenter.vkGraphicsQueue(), 1, &si, fence);
                }

                GpuAcquireNextImageResp resp{idx, 0u};
                w.writePod(resp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            case OP_QUEUE_PRESENT: {
                GpuQueuePresentReq req{};
                if (!r.readPod(req) || req.wait_semaphore_count > 16) return VK_ERROR_VALIDATION_FAILED_EXT;
                std::vector<VkSemaphore> waitSems;
                std::vector<VkPipelineStageFlags> waitStages;
                for (uint32_t i = 0; i < req.wait_semaphore_count; ++i) {
                    uint64_t sh = 0;
                    if (!r.readPod(sh)) return VK_ERROR_VALIDATION_FAILED_EXT;
                    auto sit = s.semaphores.find(sh);
                    if (sit != s.semaphores.end()) {
                        waitSems.push_back(sit->second);
                        waitStages.push_back(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
                    }
                }
                auto it = s.swapchains.find(req.swapchain_handle);
                if (it == s.swapchains.end() || req.image_index >= it->second.images.size()) {
                    return VK_ERROR_OUT_OF_DATE_KHR;
                }
                auto& sc = it->second;
                const auto& img = sc.images[req.image_index];

                // Synchronize GPU rendering on waitSemaphores before notifying WaylandCompositor
                {
                    std::lock_guard<std::mutex> qlk(presenter.vkQueueMutex());
                    vkResetFences(dev, 1, &sc.presentFence);
                    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO, nullptr,
                                    static_cast<uint32_t>(waitSems.size()), waitSems.data(), waitStages.data(),
                                    0, nullptr, 0, nullptr};
                    vkQueueSubmit(presenter.vkGraphicsQueue(), 1, &si, sc.presentFence);
                    vkWaitForFences(dev, 1, &sc.presentFence, VK_TRUE, UINT64_MAX);
                }
                pollAllEmulatedTimelines(s, dev);
                s.maxCompletedSubmitSeq = s.submitSeqCounter;
                syncHostToShadow(s, UINT64_MAX);

                compositor.notifySurfaceFramePresented(sc.surfaceToken, img.bufferToken);
                GpuQueuePresentResp resp{img.bufferToken, sc.width, sc.height};
                w.writePod(resp);
                outRespBytes = w.bytesWritten();
                return VK_SUCCESS;
            }
            default:
                return VK_ERROR_FEATURE_NOT_PRESENT;
        }
    }

    void runClientSession(ClientSession* s) {
        auto* ctrl = s->ctrl;
        auto* base = static_cast<uint8_t*>(s->ringBase);
        uint8_t* reqRing = base + POCKETLX_GPU_REQ_OFFSET;
        uint8_t* respBuf = base + POCKETLX_GPU_RESP_OFFSET;

        std::vector<uint8_t> payloadBuf;
        while (running.load(std::memory_order_acquire)) {
            if (__atomic_load_n(&ctrl->client_closed, __ATOMIC_ACQUIRE) != 0) {
                break;
            }

            uint32_t head = __atomic_load_n(&ctrl->req_head, __ATOMIC_ACQUIRE);
            uint32_t tail = __atomic_load_n(&ctrl->req_tail, __ATOMIC_RELAXED);
            if (head == tail) {
                struct pollfd pfd{s->sockFd, POLLERR | POLLHUP | POLLRDHUP, 0};
                if (::poll(&pfd, 1, 0) > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLRDHUP))) {
                    break;
                }
                uint32_t db = __atomic_load_n(&ctrl->req_doorbell, __ATOMIC_RELAXED);
                head = __atomic_load_n(&ctrl->req_head, __ATOMIC_ACQUIRE);
                if (head == tail) {
                    futexWait(&ctrl->req_doorbell, db, 15);
                }
                continue;
            }

            GpuCmdHeader hdr{};
            ringCopyOut(reqRing, POCKETLX_GPU_REQ_SIZE, tail, &hdr, sizeof(hdr));
            tail += sizeof(hdr);

            if (hdr.payload_bytes > POCKETLX_GPU_MAX_PAYLOAD) {
                LOGE("GPU client payload too large: %u", hdr.payload_bytes);
                break;
            }
            payloadBuf.resize(hdr.payload_bytes);
            if (hdr.payload_bytes > 0) {
                ringCopyOut(reqRing, POCKETLX_GPU_REQ_SIZE, tail, payloadBuf.data(), hdr.payload_bytes);
                tail += hdr.payload_bytes;
            }
            __atomic_store_n(&ctrl->req_tail, tail, __ATOMIC_RELEASE);

            if (hdr.fd_count < 0 || hdr.fd_count > 16) {
                LOGE("Invalid GPU client fd_count: %d", hdr.fd_count);
                break;
            }

            std::vector<int> reqFds;
            if (hdr.fd_count > 0) {
                if (!recvAncillaryFds(s->sockFd, hdr.fd_count, reqFds)) {
                    for (int f : reqFds) if (f >= 0) ::close(f);
                    break;
                }
            }

            uint32_t respBytes = 0;
            int32_t status = handleCommand(*s, hdr, payloadBuf, reqFds, respBuf, POCKETLX_GPU_RESP_SIZE, respBytes);
            for (int f : reqFds) {
                if (f >= 0) ::close(f);
            }
            if (status != VK_SUCCESS && status != VK_NOT_READY && status != VK_TIMEOUT && status != VK_INCOMPLETE) {
                LOGW("GPU RPC opcode=%u seq=%u failed status=%d", hdr.opcode, hdr.seq, status);
            }

            ctrl->resp_status = status;
            ctrl->resp_bytes = respBytes;
            ctrl->resp_fd_count = 0;
            __atomic_store_n(&ctrl->resp_seq, hdr.seq, __ATOMIC_RELEASE);
            __atomic_add_fetch(&ctrl->resp_doorbell, 1u, __ATOMIC_RELEASE);
            futexWake(&ctrl->resp_doorbell, 1);
        }

        int closedFd = s->sockFd;
        if (s->sockFd >= 0) {
            ::close(s->sockFd);
            s->sockFd = -1;
        }
        cleanupClientResources(*s);
        if (s->ringBase != MAP_FAILED) {
            ::munmap(s->ringBase, POCKETLX_GPU_RING_BYTES);
            s->ringBase = MAP_FAILED;
            s->ctrl = nullptr;
        }
        s->finished.store(true, std::memory_order_release);
        LOGI("GPU client disconnected fd=%d", closedFd);
    }

    void reapFinishedSessions() {
        std::lock_guard<std::mutex> lk(sessionsMutex);
        for (auto it = sessions.begin(); it != sessions.end();) {
            if ((*it)->finished.load(std::memory_order_acquire)) {
                if ((*it)->worker.joinable()) (*it)->worker.join();
                it = sessions.erase(it);
            } else {
                ++it;
            }
        }
    }

    void acceptLoop() {
        constexpr size_t kMaxLiveSessions = 128;
        while (running.load(std::memory_order_acquire)) {
            struct pollfd pfd{listenFd, POLLIN, 0};
            int pr = ::poll(&pfd, 1, 100);
            reapFinishedSessions();
            if (pr <= 0) continue;

            int cfd = ::accept4(listenFd, nullptr, nullptr, SOCK_CLOEXEC);
            if (cfd < 0) continue;

            reapFinishedSessions();
            {
                std::lock_guard<std::mutex> lk(sessionsMutex);
                if (sessions.size() >= kMaxLiveSessions) {
                    LOGW("GPU server reached max live sessions (%zu); rejecting fd=%d", kMaxLiveSessions, cfd);
                    ::close(cfd);
                    continue;
                }
            }

            int ringFd = createMemfd("pocketlx_gpu_ring");
            if (ringFd < 0 || ::ftruncate(ringFd, POCKETLX_GPU_RING_BYTES) != 0) {
                if (ringFd >= 0) ::close(ringFd);
                ::close(cfd);
                continue;
            }
            void* base = ::mmap(nullptr, POCKETLX_GPU_RING_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, ringFd, 0);
            if (base == MAP_FAILED) {
                ::close(ringFd);
                ::close(cfd);
                continue;
            }

            std::memset(base, 0, POCKETLX_GPU_CTRL_SIZE);
            auto* ctrl = reinterpret_cast<PocketLxRingCtrl*>(base);
            ctrl->magic = POCKETLX_GPU_RING_MAGIC;
            ctrl->version = POCKETLX_GPU_PROTO_VERSION;
            ctrl->req_ring_offset = POCKETLX_GPU_REQ_OFFSET;
            ctrl->req_ring_size = POCKETLX_GPU_REQ_SIZE;
            ctrl->resp_offset = POCKETLX_GPU_RESP_OFFSET;
            ctrl->resp_size = POCKETLX_GPU_RESP_SIZE;

            if (!sendHandshake(cfd, ringFd)) {
                ::munmap(base, POCKETLX_GPU_RING_BYTES);
                ::close(ringFd);
                ::close(cfd);
                continue;
            }
            ::close(ringFd);

            auto sess = std::make_unique<ClientSession>();
            sess->sockFd = cfd;
            sess->ringBase = base;
            sess->ctrl = ctrl;
            ClientSession* rawPtr = sess.get();
            sess->worker = std::thread([this, rawPtr]() { runClientSession(rawPtr); });

            std::lock_guard<std::mutex> lk(sessionsMutex);
            sessions.push_back(std::move(sess));
            LOGI("Accepted GPU client fd=%d", cfd);
        }
    }
};

PocketLxGpuServer::PocketLxGpuServer(std::string socketPath, GpuPresenter& presenter, WaylandCompositor& compositor)
    : impl_(std::make_unique<Impl>(std::move(socketPath), presenter, compositor)) {}

PocketLxGpuServer::~PocketLxGpuServer() {
    stop();
}

bool PocketLxGpuServer::start() {
    if (impl_->running.load()) return true;

    ::unlink(impl_->socketPath.c_str());
    impl_->listenFd = ::socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (impl_->listenFd < 0) {
        LOGE("PocketLxGpuServer socket(SOCK_SEQPACKET) failed: %s", strerror(errno));
        return false;
    }

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (impl_->socketPath.size() >= sizeof(addr.sun_path)) {
        LOGE("GPU socket path too long: %s", impl_->socketPath.c_str());
        ::close(impl_->listenFd);
        impl_->listenFd = -1;
        return false;
    }
    std::strncpy(addr.sun_path, impl_->socketPath.c_str(), sizeof(addr.sun_path) - 1);
    if (::bind(impl_->listenFd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        LOGE("PocketLxGpuServer bind(%s) failed: %s", impl_->socketPath.c_str(), strerror(errno));
        ::close(impl_->listenFd);
        impl_->listenFd = -1;
        return false;
    }
    ::chmod(impl_->socketPath.c_str(), 0666);
    if (::listen(impl_->listenFd, 16) != 0) {
        LOGE("PocketLxGpuServer listen() failed: %s", strerror(errno));
        ::close(impl_->listenFd);
        impl_->listenFd = -1;
        return false;
    }

    impl_->running.store(true, std::memory_order_release);
    impl_->acceptThread = std::thread([this]() { impl_->acceptLoop(); });
    LOGI("PocketLxGpuServer listening on %s", impl_->socketPath.c_str());
    return true;
}

void PocketLxGpuServer::stop() {
    if (impl_->running.exchange(false, std::memory_order_acq_rel)) {
        if (impl_->listenFd >= 0) {
            ::shutdown(impl_->listenFd, SHUT_RDWR);
            ::close(impl_->listenFd);
            impl_->listenFd = -1;
        }
        if (impl_->acceptThread.joinable()) {
            impl_->acceptThread.join();
        }
    }
    std::vector<std::unique_ptr<ClientSession>> toJoin;
    {
        std::lock_guard<std::mutex> lk(impl_->sessionsMutex);
        toJoin = std::move(impl_->sessions);
    }
    for (auto& s : toJoin) {
        if (s->ctrl) {
            __atomic_store_n(&s->ctrl->client_closed, 1u, __ATOMIC_RELEASE);
            futexWake(&s->ctrl->req_doorbell, 1);
        }
        if (s->worker.joinable()) s->worker.join();
    }
    ::unlink(impl_->socketPath.c_str());
}

} // namespace pocketlx
