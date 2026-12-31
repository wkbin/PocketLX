#pragma once

#include "gpu_presenter.h"

#include <android/hardware_buffer.h>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>

namespace pocketlx {

class WaylandCompositor {
public:
    using ClipboardCallback = std::function<void(const std::string& text)>;
    using ClipboardImageCallback = std::function<void(const uint8_t* data, size_t len, uint32_t mimeId)>;

    WaylandCompositor(std::string socketPath, GpuPresenter& presenter);
    ~WaylandCompositor();

    WaylandCompositor(const WaylandCompositor&) = delete;
    WaylandCompositor& operator=(const WaylandCompositor&) = delete;

    bool start();
    void stop();

    // Display lifecycle notifications from Android SurfaceView / Presentation
    void onDisplayAttached(int displayId, int width, int height, int dpi, float refreshHz);
    void onDisplayResized(int displayId, int width, int height, int dpi, float refreshHz);
    void onDisplayDetached(int displayId);

    // Bridge for PocketLxGpuServer (AHardwareBuffer swapchain <-> Wayland wl_buffer)
    bool isValidSurfaceToken(uint64_t surfaceToken) const;
    void registerAhbBuffer(uint64_t bufferToken, AHardwareBuffer* ahb, uint32_t width, uint32_t height);
    void unregisterAhbBuffer(uint64_t bufferToken);
    void notifySurfaceFramePresented(uint64_t surfaceToken, uint64_t bufferToken);

    // Input, IME & Clipboard hooks (M3/M4)
    void injectPointer(int displayId, float x, float y, float dx, float dy,
                       int buttons, float vscroll, float hscroll, bool isRelative);
    void injectKey(int linuxKeycode, bool pressed, int modifiers);
    void injectImeKeyAction(int linuxKeycode, bool pressed, int modifiers);
    void injectTextPreedit(const std::string& text, int cursorBegin, int cursorEnd);
    void injectTextCommit(const std::string& text);
    void setHostClipboard(const std::string& text);
    void setHostClipboardImage(const uint8_t* data, size_t len, uint32_t mimeId);
    void setClipboardCallback(ClipboardCallback cb);
    void setClipboardImageCallback(ClipboardImageCallback cb);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace pocketlx
