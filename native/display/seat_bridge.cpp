#include "seat_bridge.h"
#include "wayland_wire.h"

#include <linux/input-event-codes.h>

#include <algorithm>
#include <cmath>

namespace pocketlx {

namespace {
constexpr uint32_t kMaxXkbEvdevKeycode = 247u; // XKB minimum=8, maximum=255 => 255-8=247
constexpr double kMaxScrollAccum = 10000.0;
} // namespace

void SeatBridge::setDisplayDimensions(int width, int height) {
    width_ = std::max(1, width);
    height_ = std::max(1, height);
    const float maxX = static_cast<float>(std::max(0, width_ - 1));
    const float maxY = static_cast<float>(std::max(0, height_ - 1));
    cursorX_ = std::clamp(cursorX_, 0.0f, maxX);
    cursorY_ = std::clamp(cursorY_, 0.0f, maxY);
}

uint32_t SeatBridge::normalizeKeycode(int rawKeycode) {
    if (rawKeycode <= 0 || rawKeycode > static_cast<int>(kMaxXkbEvdevKeycode)) {
        return 0;
    }
    return static_cast<uint32_t>(rawKeycode);
}

uint32_t SeatBridge::depressedModifiers() const {
    uint32_t mods = 0;
    if (leftShiftDown_ || rightShiftDown_) mods |= kXkbModShift;
    if (leftCtrlDown_ || rightCtrlDown_) mods |= kXkbModCtrl;
    if (leftAltDown_ || rightAltDown_) mods |= kXkbModAlt;
    if (leftSuperDown_ || rightSuperDown_) mods |= kXkbModSuper;
    return mods;
}

SeatKeyUpdate SeatBridge::processKey(int rawKeycode, bool pressed, int explicitModifiers) {
    SeatKeyUpdate out{};
    const uint32_t keycode = normalizeKeycode(rawKeycode);
    if (keycode == 0) {
        return out;
    }

    out.linuxKeycode = keycode;
    out.valid = true;
    out.pressed = pressed;

    uint32_t releaseMaskOut = 0;
    switch (keycode) {
        case KEY_LEFTSHIFT:
            leftShiftDown_ = pressed;
            if (!pressed && !rightShiftDown_) releaseMaskOut |= kXkbModShift;
            break;
        case KEY_RIGHTSHIFT:
            rightShiftDown_ = pressed;
            if (!pressed && !leftShiftDown_) releaseMaskOut |= kXkbModShift;
            break;
        case KEY_LEFTCTRL:
            leftCtrlDown_ = pressed;
            if (!pressed && !rightCtrlDown_) releaseMaskOut |= kXkbModCtrl;
            break;
        case KEY_RIGHTCTRL:
            rightCtrlDown_ = pressed;
            if (!pressed && !leftCtrlDown_) releaseMaskOut |= kXkbModCtrl;
            break;
        case KEY_LEFTALT:
            leftAltDown_ = pressed;
            if (!pressed && !rightAltDown_) releaseMaskOut |= kXkbModAlt;
            break;
        case KEY_RIGHTALT:
            rightAltDown_ = pressed;
            if (!pressed && !leftAltDown_) releaseMaskOut |= kXkbModAlt;
            break;
        case KEY_LEFTMETA:
            leftSuperDown_ = pressed;
            if (!pressed && !rightSuperDown_) releaseMaskOut |= kXkbModSuper;
            break;
        case KEY_RIGHTMETA:
            rightSuperDown_ = pressed;
            if (!pressed && !leftSuperDown_) releaseMaskOut |= kXkbModSuper;
            break;
        case KEY_CAPSLOCK:
            if (pressed) lockedMods_ ^= kXkbModLock;
            break;
        case KEY_NUMLOCK:
            if (pressed) lockedMods_ ^= kXkbModNum;
            break;
        default:
            break;
    }

    const uint32_t rawExplicit = static_cast<uint32_t>(explicitModifiers);
    const uint32_t explicitDepressed = (rawExplicit & kXkbDepressedModMask) & ~releaseMaskOut;
    const uint32_t explicitLocked = rawExplicit & kXkbModLock;

    out.modsDepressed = depressedModifiers() | explicitDepressed;
    out.modsLatched = 0;
    out.modsLocked = lockedMods_ | explicitLocked;
    out.group = 0;
    out.effectiveModifiers = out.modsDepressed | out.modsLocked;
    return out;
}

SeatPointerUpdate SeatBridge::processPointer(float x, float y, float dx, float dy,
                                             int buttons, float vscroll, float hscroll,
                                             bool isRelative) {
    const float maxX = static_cast<float>(std::max(0, width_ - 1));
    const float maxY = static_cast<float>(std::max(0, height_ - 1));

    if (isRelative) {
        const float safeDx = std::isfinite(dx) ? dx : 0.0f;
        const float safeDy = std::isfinite(dy) ? dy : 0.0f;
        cursorX_ = std::clamp(cursorX_ + safeDx, 0.0f, maxX);
        cursorY_ = std::clamp(cursorY_ + safeDy, 0.0f, maxY);
    } else {
        const float safeX = std::isfinite(x) ? x : cursorX_;
        const float safeY = std::isfinite(y) ? y : cursorY_;
        cursorX_ = std::clamp(safeX, 0.0f, maxX);
        cursorY_ = std::clamp(safeY, 0.0f, maxY);
    }

    const uint32_t newButtons = static_cast<uint32_t>(buttons);
    const uint32_t changed = newButtons ^ lastButtons_;
    lastButtons_ = newButtons;

    if (std::isfinite(vscroll) && vscroll != 0.0f) {
        if ((vscroll > 0.0f && vscroll120Accum_ < 0.0) || (vscroll < 0.0f && vscroll120Accum_ > 0.0)) {
            vscrollAccum_ = 0.0;
            vscroll120Accum_ = 0.0;
            vscrollDiscreteAccum_ = 0;
        }
        vscrollAccum_ = std::clamp(vscrollAccum_ + static_cast<double>(vscroll),
                                   -kMaxScrollAccum, kMaxScrollAccum);
        vscroll120Accum_ = std::clamp(vscroll120Accum_ + static_cast<double>(vscroll) * 8.0,
                                      -kMaxScrollAccum * 8.0, kMaxScrollAccum * 8.0);
    }
    if (std::isfinite(hscroll) && hscroll != 0.0f) {
        if ((hscroll > 0.0f && hscroll120Accum_ < 0.0) || (hscroll < 0.0f && hscroll120Accum_ > 0.0)) {
            hscrollAccum_ = 0.0;
            hscroll120Accum_ = 0.0;
            hscrollDiscreteAccum_ = 0;
        }
        hscrollAccum_ = std::clamp(hscrollAccum_ + static_cast<double>(hscroll),
                                   -kMaxScrollAccum, kMaxScrollAccum);
        hscroll120Accum_ = std::clamp(hscroll120Accum_ + static_cast<double>(hscroll) * 8.0,
                                      -kMaxScrollAccum * 8.0, kMaxScrollAccum * 8.0);
    }

    const int32_t vSteps = static_cast<int32_t>(std::trunc(vscroll120Accum_ / 120.0));
    if (vSteps != 0) {
        vscroll120Accum_ -= static_cast<double>(vSteps) * 120.0;
        vscrollAccum_ = 0.0;
        vscrollDiscreteAccum_ = 0;
    }
    const int32_t hSteps = static_cast<int32_t>(std::trunc(hscroll120Accum_ / 120.0));
    if (hSteps != 0) {
        hscroll120Accum_ -= static_cast<double>(hSteps) * 120.0;
        hscrollAccum_ = 0.0;
        hscrollDiscreteAccum_ = 0;
    }

    SeatPointerUpdate out{};
    out.cursorX = cursorX_;
    out.cursorY = cursorY_;
    out.buttons = newButtons;
    out.changedButtons = changed;
    out.vscrollFixed = wl::fixedFromDouble(static_cast<double>(vSteps) * 15.0);
    out.hscrollFixed = wl::fixedFromDouble(static_cast<double>(hSteps) * 15.0);
    out.vscrollValue120 = vSteps * 120;
    out.hscrollValue120 = hSteps * 120;
    out.vscrollDiscrete = vSteps;
    out.hscrollDiscrete = hSteps;
    out.hasVscroll = (vSteps != 0);
    out.hasHscroll = (hSteps != 0);
    return out;
}

void SeatBridge::resetModifiers() {
    leftShiftDown_ = false;
    rightShiftDown_ = false;
    leftCtrlDown_ = false;
    rightCtrlDown_ = false;
    leftAltDown_ = false;
    rightAltDown_ = false;
    leftSuperDown_ = false;
    rightSuperDown_ = false;
    lockedMods_ = 0;
}

void SeatBridge::resetScrollAccumulators() {
    vscrollAccum_ = 0.0;
    hscrollAccum_ = 0.0;
    vscroll120Accum_ = 0.0;
    hscroll120Accum_ = 0.0;
    vscrollDiscreteAccum_ = 0;
    hscrollDiscreteAccum_ = 0;
}

} // namespace pocketlx
