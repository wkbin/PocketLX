#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <limits>
#include <string>

#include <linux/input-event-codes.h>

#include "ime_clipboard_bridge.h"
#include "seat_bridge.h"
#include "wayland_wire.h"

#define CHECK(cond)                                                                     \
    do {                                                                                \
        if (!(cond)) {                                                                  \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__,     \
                         #cond);                                                        \
            std::abort();                                                               \
        }                                                                               \
    } while (0)

// Compile-time binary layout contracts for PLXI / PLXC IPC headers
static_assert(sizeof(pocketlx::PlxImeHdr) == 20, "PlxImeHdr must be 20 bytes");
static_assert(offsetof(pocketlx::PlxImeHdr, magic) == 0);
static_assert(offsetof(pocketlx::PlxImeHdr, type) == 4);
static_assert(offsetof(pocketlx::PlxImeHdr, flags) == 6);
static_assert(offsetof(pocketlx::PlxImeHdr, cursor_begin) == 8);
static_assert(offsetof(pocketlx::PlxImeHdr, cursor_end) == 12);
static_assert(offsetof(pocketlx::PlxImeHdr, len) == 16);

static_assert(sizeof(pocketlx::PlxClipHdr) == 16, "PlxClipHdr must be 16 bytes");
static_assert(offsetof(pocketlx::PlxClipHdr, magic) == 0);
static_assert(offsetof(pocketlx::PlxClipHdr, origin) == 4);
static_assert(offsetof(pocketlx::PlxClipHdr, len) == 8);
static_assert(offsetof(pocketlx::PlxClipHdr, reserved) == 12);

namespace {

void test_ime_clip_proto_and_guest_header_parity() {
    CHECK(pocketlx::kPlxImeMagic == 0x504C5849u);
    CHECK(pocketlx::kPlxClipMagic == 0x504C5843u);
    CHECK(static_cast<uint16_t>(pocketlx::PlxImeType::PREEDIT) == 1u);
    CHECK(static_cast<uint16_t>(pocketlx::PlxImeType::COMMIT) == 2u);
    CHECK(static_cast<uint16_t>(pocketlx::PlxImeType::KEY_ACTION) == 3u);
    CHECK(static_cast<uint32_t>(pocketlx::PlxClipOrigin::HOST_TO_GUEST) == 1u);
    CHECK(static_cast<uint32_t>(pocketlx::PlxClipOrigin::GUEST_TO_HOST) == 2u);

    const std::string guest_hdr_path =
        std::string(POCKETLX_REPO_ROOT) + "/rootfs/ubuntu-noble/guest-bridges/pocketlx_bridge_proto.h";
    std::ifstream in(guest_hdr_path, std::ios::binary);
    CHECK(in.is_open());
    std::string content((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());

    CHECK(content.find("0x504C5849u") != std::string::npos);
    CHECK(content.find("0x504C5843u") != std::string::npos);
    CHECK(content.find("\"/tmp/.pocketlx_ime\"") != std::string::npos);
    CHECK(content.find("\"/tmp/.pocketlx_clip\"") != std::string::npos);
    CHECK(content.find("_Static_assert(sizeof(PlxImeHdr) == 20") != std::string::npos);
    CHECK(content.find("_Static_assert(sizeof(PlxClipHdr) == 16") != std::string::npos);
    CHECK(content.find("PLX_IME_PREEDIT    1u") != std::string::npos);
    CHECK(content.find("PLX_IME_COMMIT     2u") != std::string::npos);
    CHECK(content.find("PLX_IME_KEY_ACTION 3u") != std::string::npos);
    CHECK(content.find("PLX_CLIP_HOST_TO_GUEST 1u") != std::string::npos);
    CHECK(content.find("PLX_CLIP_GUEST_TO_HOST 2u") != std::string::npos);

    std::cout << "[PASS] test_ime_clip_proto_and_guest_header_parity\n";
}

void test_seat_bridge_modifiers_and_clamping() {
    CHECK(pocketlx::SeatBridge::normalizeKeycode(0) == 0u);
    CHECK(pocketlx::SeatBridge::normalizeKeycode(-5) == 0u);
    CHECK(pocketlx::SeatBridge::normalizeKeycode(1) == 1u);
    CHECK(pocketlx::SeatBridge::normalizeKeycode(247) == 247u);
    CHECK(pocketlx::SeatBridge::normalizeKeycode(248) == 0u);

    pocketlx::SeatBridge seat;

    // Invalid keycode is rejected cleanly
    auto invalid = seat.processKey(300, true, 0);
    CHECK(!invalid.valid);

    // Modifier tracking: Ctrl + Shift + CapsLock toggle
    auto k1 = seat.processKey(KEY_LEFTCTRL, true, 0);
    CHECK(k1.valid && k1.pressed);
    CHECK(k1.modsDepressed == pocketlx::kXkbModCtrl);

    auto k2 = seat.processKey(KEY_LEFTSHIFT, true, 0);
    CHECK(k2.modsDepressed == (pocketlx::kXkbModCtrl | pocketlx::kXkbModShift));

    // Releasing LeftCtrl clears Ctrl even if stale explicitModifiers had Ctrl set
    auto k3 = seat.processKey(KEY_LEFTCTRL, false, static_cast<int>(pocketlx::kXkbModCtrl));
    CHECK(k3.modsDepressed == pocketlx::kXkbModShift);

    auto k4 = seat.processKey(KEY_CAPSLOCK, true, 0);
    CHECK((k4.modsLocked & pocketlx::kXkbModLock) != 0u);
    auto k5 = seat.processKey(KEY_CAPSLOCK, true, 0);
    CHECK((k5.modsLocked & pocketlx::kXkbModLock) == 0u);

    seat.resetModifiers();
    CHECK(seat.effectiveModifiers() == 0u);

    // Pointer clamping & scroll fixed-point conversion
    seat.setDisplayDimensions(1280, 720);
    auto p1 = seat.processPointer(0.0f, 0.0f, 5000.0f, -5000.0f, 1, 15.0f, 0.0f, true);
    CHECK(std::fabs(p1.cursorX - 1279.0f) < 0.01f);
    CHECK(std::fabs(p1.cursorY - 0.0f) < 0.01f);
    CHECK(p1.buttons == 1u);
    CHECK(p1.changedButtons == 1u);
    CHECK(p1.hasVscroll);
    CHECK(p1.vscrollFixed == pocketlx::wl::fixedFromDouble(15.0));
    CHECK(p1.vscrollValue120 == 120);
    CHECK(p1.vscrollDiscrete == 1);
    CHECK(!p1.hasHscroll);

    // NaN inputs must not poison cursor coordinates
    const float nanVal = std::numeric_limits<float>::quiet_NaN();
    auto p2 = seat.processPointer(nanVal, nanVal, nanVal, nanVal, 1, nanVal, nanVal, true);
    CHECK(std::isfinite(p2.cursorX) && std::isfinite(p2.cursorY));
    CHECK(std::fabs(p2.cursorX - 1279.0f) < 0.01f);

    // Absolute mode clamps inside [0, width-1] x [0, height-1]
    auto p3 = seat.processPointer(-20.0f, 9999.0f, 0.0f, 0.0f, 0, 0.0f, 0.0f, false);
    CHECK(std::fabs(p3.cursorX - 0.0f) < 0.01f);
    CHECK(std::fabs(p3.cursorY - 719.0f) < 0.01f);
    CHECK(p3.changedButtons == 1u);

    // Fractional scroll accumulation emits exact 120-unit detents only when crossing 15.0
    seat.resetScrollAccumulators();
    auto s1 = seat.processPointer(0.0f, 0.0f, 0.0f, 0.0f, 0, 6.0f, 0.0f, true);
    CHECK(!s1.hasVscroll && s1.vscrollValue120 == 0 && s1.vscrollDiscrete == 0);
    auto s2 = seat.processPointer(0.0f, 0.0f, 0.0f, 0.0f, 0, 6.0f, 0.0f, true);
    CHECK(!s2.hasVscroll && s2.vscrollValue120 == 0 && s2.vscrollDiscrete == 0);
    auto s3 = seat.processPointer(0.0f, 0.0f, 0.0f, 0.0f, 0, 6.0f, 0.0f, true); // total 18.0 -> 1 detent, remainder 3.0
    CHECK(s3.hasVscroll && s3.vscrollValue120 == 120 && s3.vscrollDiscrete == 1);
    CHECK(s3.vscrollFixed == pocketlx::wl::fixedFromDouble(15.0));

    // Direction reversal clears stale positive remainder (3.0) so -12.0 does not cancel down to -9.0
    auto s4 = seat.processPointer(0.0f, 0.0f, 0.0f, 0.0f, 0, -12.0f, 0.0f, true);
    CHECK(!s4.hasVscroll);
    auto s5 = seat.processPointer(0.0f, 0.0f, 0.0f, 0.0f, 0, -4.0f, 0.0f, true); // total -16.0 -> -1 detent
    CHECK(s5.hasVscroll && s5.vscrollValue120 == -120 && s5.vscrollDiscrete == -1);
    CHECK(s5.vscrollFixed == pocketlx::wl::fixedFromDouble(-15.0));

    std::cout << "[PASS] test_seat_bridge_modifiers_and_clamping\n";
}

} // namespace

int main() {
    test_ime_clip_proto_and_guest_header_parity();
    test_seat_bridge_modifiers_and_clamping();
    return 0;
}
