#pragma once

#include <android/hardware_buffer.h>
#include <android/native_window.h>

#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace pocketlx {

enum class GpuBackendType {
    NONE = 0,
    VULKAN = 1,
    GLES32 = 2
};

struct CompositeLayer {
    AHardwareBuffer* ahb = nullptr; // Non-null for zero-copy AHB GPU compositing
    const void* shmPixels = nullptr; // Non-null for wl_shm GPU staging upload
    uint32_t shmWidth = 0;
    uint32_t shmHeight = 0;
    uint32_t shmStride = 0;
    uint32_t shmFormat = 0; // 0 = ARGB8888, 1 = XRGB8888
    float x = 0.0f;
    float y = 0.0f;
    float w = 0.0f;
    float h = 0.0f;
    float alpha = 1.0f;
    bool opaque = false;
    uint64_t bufferId = 0;
    uint64_t shmGeneration = 0;
};

class GpuPresenter {
public:
    GpuPresenter();
    ~GpuPresenter();

    GpuPresenter(const GpuPresenter&) = delete;
    GpuPresenter& operator=(const GpuPresenter&) = delete;

    bool initialize();
    void shutdown();

    bool attachSurface(int displayId, ANativeWindow* window, int width, int height, int dpi, float refreshHz,
                       int logicalWidth = 0, int logicalHeight = 0);
    bool resizeSurface(int displayId, int width, int height, int dpi, float refreshHz,
                       int logicalWidth = 0, int logicalHeight = 0);
    void setLogicalResolution(int displayId, int logicalWidth, int logicalHeight);
    void detachSurface(int displayId);
    void setViewportTransform(int displayId, float scale, float panX, float panY);

    bool compositeFrame(int displayId, const std::vector<CompositeLayer>& layers);
    void releaseCachedBuffer(uint64_t bufferId);

    bool hasDisplay(int displayId) const;
    bool getDisplayInfo(int displayId, int& width, int& height, int& dpi, float& refreshHz) const;
    std::vector<int> getAttachedDisplayIds() const;

    bool isHardwareActive() const;
    bool isVulkanActive() const;
    GpuBackendType backendType() const;
    std::string getGpuInfoJson() const;

    // Shared Vulkan handles for PocketLxGpuServer
    VkInstance vkInstance() const;
    VkPhysicalDevice vkPhysicalDevice() const;
    VkDevice vkDevice() const;
    VkQueue vkGraphicsQueue() const;
    uint32_t vkGraphicsQueueFamily() const;
    std::mutex& vkQueueMutex();
    const std::vector<std::string>& enabledDeviceExtensions() const;
    bool hasImagelessFramebuffer() const;
    bool hasDynamicRendering() const;
    bool hasTimelineSemaphore() const;
    bool hasScalarBlockLayout() const;
    bool hasShaderDrawParameters() const;
    bool has8BitStorage() const;
    bool has16BitStorage() const;
    bool hasUniformBufferStandardLayout() const;
    bool hasSeparateDepthStencilLayouts() const;
    bool hasSamplerYcbcrConversion() const;

    PFN_vkGetAndroidHardwareBufferPropertiesANDROID vkGetAhbPropsFn() const;
    PFN_vkGetMemoryAndroidHardwareBufferANDROID vkGetMemAhbFn() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace pocketlx
