#pragma once

#include <cstdint>

namespace pocketlx {

// XKB modifier masks matching kMinimalUsKeymap in wayland_compositor.cpp:
// Shift (bit 0), Lock (bit 1), Control (bit 2), Mod1/Alt (bit 3),
// Mod2/NumLock (bit 4), Mod4/Super (bit 6).
inline constexpr uint32_t kXkbModShift = 1u << 0;
inline constexpr uint32_t kXkbModLock  = 1u << 1;
inline constexpr uint32_t kXkbModCtrl  = 1u << 2;
inline constexpr uint32_t kXkbModAlt   = 1u << 3;
inline constexpr uint32_t kXkbModNum   = 1u << 4;
inline constexpr uint32_t kXkbModSuper = 1u << 6;
inline constexpr uint32_t kXkbDepressedModMask =
    kXkbModShift | kXkbModCtrl | kXkbModAlt | kXkbModNum | kXkbModSuper;

struct SeatKeyUpdate {
    uint32_t linuxKeycode = 0;
    bool valid = false;
    bool pressed = false;
    uint32_t modsDepressed = 0;
    uint32_t modsLatched = 0;
    uint32_t modsLocked = 0;
    uint32_t group = 0;
    uint32_t effectiveModifiers = 0;
};

struct SeatPointerUpdate {
    float cursorX = 0.0f;
    float cursorY = 0.0f;
    uint32_t buttons = 0;
    uint32_t changedButtons = 0;
    int32_t vscrollFixed = 0;
    int32_t hscrollFixed = 0;
    int32_t vscrollValue120 = 0;
    int32_t hscrollValue120 = 0;
    int32_t vscrollDiscrete = 0;
    int32_t hscrollDiscrete = 0;
    bool hasVscroll = false;
    bool hasHscroll = false;
};

class SeatBridge {
public:
    SeatBridge() = default;

    void setDisplayDimensions(int width, int height);
    int displayWidth() const { return width_; }
    int displayHeight() const { return height_; }

    float cursorX() const { return cursorX_; }
    float cursorY() const { return cursorY_; }
    uint32_t lastButtons() const { return lastButtons_; }

    static uint32_t normalizeKeycode(int rawKeycode);

    SeatKeyUpdate processKey(int rawKeycode, bool pressed, int explicitModifiers);
    SeatPointerUpdate processPointer(float x, float y, float dx, float dy,
                                     int buttons, float vscroll, float hscroll,
                                     bool isRelative);

    void resetModifiers();
    void resetScrollAccumulators();

    uint32_t depressedModifiers() const;
    uint32_t lockedModifiers() const { return lockedMods_; }
    uint32_t effectiveModifiers() const { return depressedModifiers() | lockedMods_; }

private:
    int width_ = 1920;
    int height_ = 1080;
    float cursorX_ = 400.0f;
    float cursorY_ = 300.0f;
    uint32_t lastButtons_ = 0;

    double vscrollAccum_ = 0.0;
    double hscrollAccum_ = 0.0;
    double vscroll120Accum_ = 0.0;
    double hscroll120Accum_ = 0.0;
    int32_t vscrollDiscreteAccum_ = 0;
    int32_t hscrollDiscreteAccum_ = 0;

    bool leftShiftDown_ = false;
    bool rightShiftDown_ = false;
    bool leftCtrlDown_ = false;
    bool rightCtrlDown_ = false;
    bool leftAltDown_ = false;
    bool rightAltDown_ = false;
    bool leftSuperDown_ = false;
    bool rightSuperDown_ = false;
    uint32_t lockedMods_ = 0;
};

} // namespace pocketlx
