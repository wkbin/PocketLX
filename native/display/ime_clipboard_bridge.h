#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <string>

namespace pocketlx {

inline constexpr uint32_t kPlxImeMagic  = 0x504C5849u; // "PLXI"
inline constexpr uint32_t kPlxClipMagic = 0x504C5843u; // "PLXC"

enum class PlxImeType : uint16_t {
    PREEDIT    = 1,
    COMMIT     = 2,
    KEY_ACTION = 3,
};

enum class PlxClipOrigin : uint32_t {
    HOST_TO_GUEST = 1,
    GUEST_TO_HOST = 2,
};

enum class PlxClipMime : uint32_t {
    TEXT_UTF8  = 0,
    IMAGE_PNG  = 1,
    IMAGE_JPEG = 2,
    IMAGE_WEBP = 3,
    IMAGE_GIF  = 4,
    IMAGE_BMP  = 5,
};

#pragma pack(push, 1)
struct PlxImeHdr {
    uint32_t magic;        // 0x504C5849 "PLXI"
    uint16_t type;         // 1=PREEDIT, 2=COMMIT, 3=KEY_ACTION
    uint16_t flags;        // XKB modifier bitmask (0 for PREEDIT/COMMIT)
    int32_t cursor_begin;  // PREEDIT cursor start, or KEY_ACTION Linux evdev keycode
    int32_t cursor_end;    // PREEDIT cursor end, or KEY_ACTION state (1=press, 0=release, 2=tap)
    uint32_t len;          // UTF-8 payload byte count following header
};

struct PlxClipHdr {
    uint32_t magic;    // 0x504C5843 "PLXC"
    uint32_t origin;   // 1=HOST_TO_GUEST, 2=GUEST_TO_HOST
    uint32_t len;      // UTF-8 payload byte count following header
    uint32_t reserved; // 0
};
#pragma pack(pop)

static_assert(sizeof(PlxImeHdr) == 20, "PlxImeHdr must be 20 bytes");
static_assert(sizeof(PlxClipHdr) == 16, "PlxClipHdr must be 16 bytes");

class ImeClipboardBridge {
public:
    using ClipboardCallback = std::function<void(const std::string& text)>;
    using ClipboardImageCallback = std::function<void(const uint8_t* data, size_t len, uint32_t mimeId)>;

    explicit ImeClipboardBridge(std::string runtimeDir);
    ~ImeClipboardBridge();

    ImeClipboardBridge(const ImeClipboardBridge&) = delete;
    ImeClipboardBridge& operator=(const ImeClipboardBridge&) = delete;

    static std::string runtimeDirFromWaylandSocket(const std::string& waylandSocketPath);

    bool start();
    void stop();

    const std::string& imeSocketPath() const;
    const std::string& clipSocketPath() const;

    void sendPreedit(const std::string& text, int32_t cursorBegin, int32_t cursorEnd);
    void sendCommit(const std::string& text);
    void sendKeyAction(int32_t keycode, bool pressed, uint16_t modifiers);
    void sendHostClipboard(const std::string& text);
    void sendHostClipboardImage(const uint8_t* data, size_t len, uint32_t mimeId);

    void setClipboardCallback(ClipboardCallback cb);
    void setClipboardImageCallback(ClipboardImageCallback cb);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace pocketlx
