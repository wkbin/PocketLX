#include "wayland_compositor.h"
#include "ime_clipboard_bridge.h"
#include "pocketlx_gpu_proto.h"
#include "seat_bridge.h"
#include "wayland_wire.h"

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <linux/memfd.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_Wayland", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PocketLX_Wayland", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_Wayland", __VA_ARGS__)

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

namespace pocketlx {

namespace {

uint32_t nowMs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint32_t>(ts.tv_sec * 1000ULL + ts.tv_nsec / 1000000ULL);
}

int createMemfd(const char* name) {
    return static_cast<int>(syscall(SYS_memfd_create, name, MFD_CLOEXEC));
}

const char* kMinimalUsKeymap = R"XKB(xkb_keymap {
xkb_keycodes "evdev+aliases(qwerty)" {
    minimum = 8;
    maximum = 255;
    <ESC> = 9; <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;
    <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19; <AE11> = 20;
    <AE12> = 21; <BKSP> = 22; <TAB> = 23;
    <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28; <AD06> = 29;
    <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33; <AD11> = 34; <AD12> = 35;
    <RTRN> = 36; <LCTL> = 37;
    <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42; <AC06> = 43;
    <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47; <AC11> = 48; <TLDE> = 49;
    <LFSH> = 50; <BKSL> = 51;
    <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55; <AB05> = 56; <AB06> = 57;
    <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61; <RTSH> = 62;
    <LALT> = 64; <SPCE> = 65; <CAPS> = 66;
    <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71; <FK06> = 72;
    <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76; <FK11> = 95; <FK12> = 96;
    <KPMU> = 63; <NMLK> = 77; <SCLK> = 78;
    <KP7> = 79; <KP8> = 80; <KP9> = 81; <KPSU> = 82;
    <KP4> = 83; <KP5> = 84; <KP6> = 85; <KPAD> = 86;
    <KP1> = 87; <KP2> = 88; <KP3> = 89; <KP0> = 90; <KPDL> = 91;
    <KPEN> = 104; <RCTL> = 105; <KPDV> = 106; <PRSC> = 107; <RALT> = 108;
    <HOME> = 110; <UP> = 111; <PGUP> = 112;
    <LEFT> = 113; <RGHT> = 114; <END> = 115; <DOWN> = 116; <PGDN> = 117;
    <INS> = 118; <DELE> = 119; <KPEQ> = 125; <PAUS> = 127; <KPCO> = 129;
    <LWIN> = 133; <RWIN> = 134; <COMP> = 135;
    indicator 1 = "Caps Lock";
    indicator 2 = "Num Lock";
    indicator 3 = "Scroll Lock";
};
xkb_types "complete" {
    virtual_modifiers NumLock;
    type "ONE_LEVEL" { modifiers=none; level_name[Level1]="Any"; };
    type "TWO_LEVEL" { modifiers=Shift; map[Shift]=Level2; level_name[Level1]="Base"; level_name[Level2]="Shift"; };
    type "ALPHABETIC" { modifiers=Shift+Lock; map[Shift]=Level2; map[Lock]=Level2; level_name[Level1]="Base"; level_name[Level2]="Caps"; };
    type "KEYPAD" { modifiers=Shift+Mod2; map[None]=Level1; map[Shift]=Level2; map[Mod2]=Level2; map[Shift+Mod2]=Level1; level_name[Level1]="Base"; level_name[Level2]="Number"; };
};
xkb_compatibility "complete" {
    virtual_modifiers NumLock;
    interpret.useModMapMods=AnyLevel;
    interpret Shift_L+AnyOf(all) { action=SetMods(modifiers=Shift); };
    interpret Shift_R+AnyOf(all) { action=SetMods(modifiers=Shift); };
    interpret Control_L+AnyOf(all) { action=SetMods(modifiers=Control); };
    interpret Control_R+AnyOf(all) { action=SetMods(modifiers=Control); };
    interpret Alt_L+AnyOf(all) { action=SetMods(modifiers=Mod1); };
    interpret Alt_R+AnyOf(all) { action=SetMods(modifiers=Mod1); };
    interpret Super_L+AnyOf(all) { action=SetMods(modifiers=Mod4); };
    interpret Super_R+AnyOf(all) { action=SetMods(modifiers=Mod4); };
    interpret Caps_Lock+AnyOf(all) { action=LockMods(modifiers=Lock); };
    interpret Num_Lock+AnyOf(all) { virtualModifier=NumLock; action=LockMods(modifiers=Mod2); };
    indicator "Caps Lock" {
        !allowExplicit;
        whichModState= Locked;
        modifiers= Lock;
    };
    indicator "Num Lock" {
        !allowExplicit;
        whichModState= Locked;
        modifiers= Mod2;
    };
    indicator "Scroll Lock" {
        whichModState= Effective;
        modifiers= None;
    };
};
xkb_symbols "pc+us" {
    name[group1]="English (US)";
    key <ESC> { [ Escape ] };
    key <AE01> { [ 1, exclam ] }; key <AE02> { [ 2, at ] }; key <AE03> { [ 3, numbersign ] };
    key <AE04> { [ 4, dollar ] }; key <AE05> { [ 5, percent ] }; key <AE06> { [ 6, asciicircum ] };
    key <AE07> { [ 7, ampersand ] }; key <AE08> { [ 8, asterisk ] }; key <AE09> { [ 9, parenleft ] };
    key <AE10> { [ 0, parenright ] }; key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };
    key <BKSP> { [ BackSpace ] }; key <TAB> { [ Tab, ISO_Left_Tab ] };
    key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] }; key <AD04> { [ r, R ] };
    key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] }; key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] };
    key <AD09> { [ o, O ] }; key <AD10> { [ p, P ] }; key <AD11> { [ bracketleft, braceleft ] };
    key <AD12> { [ bracketright, braceright ] }; key <RTRN> { [ Return ] };
    key <LCTL> { [ Control_L ] };
    key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] }; key <AC04> { [ f, F ] };
    key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] }; key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] };
    key <AC09> { [ l, L ] }; key <AC10> { [ semicolon, colon ] }; key <AC11> { [ apostrophe, quotedbl ] };
    key <TLDE> { [ grave, asciitilde ] }; key <LFSH> { [ Shift_L ] }; key <BKSL> { [ backslash, bar ] };
    key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] }; key <AB04> { [ v, V ] };
    key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] }; key <AB07> { [ m, M ] };
    key <AB08> { [ comma, less ] }; key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };
    key <RTSH> { [ Shift_R ] }; key <LALT> { [ Alt_L ] }; key <SPCE> { [ space ] }; key <CAPS> { [ Caps_Lock ] };
    key <FK01> { [ F1 ] }; key <FK02> { [ F2 ] }; key <FK03> { [ F3 ] }; key <FK04> { [ F4 ] };
    key <FK05> { [ F5 ] }; key <FK06> { [ F6 ] }; key <FK07> { [ F7 ] }; key <FK08> { [ F8 ] };
    key <FK09> { [ F9 ] }; key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };
    key <RCTL> { [ Control_R ] }; key <RALT> { [ Alt_R ] };
    key <HOME> { [ Home ] }; key <UP> { [ Up ] }; key <PGUP> { [ Prior ] };
    key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] }; key <END> { [ End ] };
    key <DOWN> { [ Down ] }; key <PGDN> { [ Next ] }; key <INS> { [ Insert ] }; key <DELE> { [ Delete ] };
    key <NMLK> { [ Num_Lock ] }; key <SCLK> { [ Scroll_Lock ] };
    key <PRSC> { [ Print ] }; key <PAUS> { [ Pause ] }; key <COMP> { [ Menu ] };
    key <KPMU> { [ KP_Multiply ] }; key <KPDV> { [ KP_Divide ] };
    key <KPSU> { [ KP_Subtract ] }; key <KPAD> { [ KP_Add ] };
    key <KPEN> { [ KP_Enter ] }; key <KPEQ> { [ KP_Equal ] }; key <KPCO> { [ KP_Separator ] };
    key <KP0> { type[Group1]="KEYPAD", [ KP_Insert, KP_0 ] };
    key <KP1> { type[Group1]="KEYPAD", [ KP_End, KP_1 ] };
    key <KP2> { type[Group1]="KEYPAD", [ KP_Down, KP_2 ] };
    key <KP3> { type[Group1]="KEYPAD", [ KP_Next, KP_3 ] };
    key <KP4> { type[Group1]="KEYPAD", [ KP_Left, KP_4 ] };
    key <KP5> { type[Group1]="KEYPAD", [ KP_Begin, KP_5 ] };
    key <KP6> { type[Group1]="KEYPAD", [ KP_Right, KP_6 ] };
    key <KP7> { type[Group1]="KEYPAD", [ KP_Home, KP_7 ] };
    key <KP8> { type[Group1]="KEYPAD", [ KP_Up, KP_8 ] };
    key <KP9> { type[Group1]="KEYPAD", [ KP_Prior, KP_9 ] };
    key <KPDL> { type[Group1]="KEYPAD", [ KP_Delete, KP_Decimal ] };
    key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };
    modifier_map Shift { <LFSH>, <RTSH> };
    modifier_map Lock { <CAPS> };
    modifier_map Control { <LCTL>, <RCTL> };
    modifier_map Mod1 { <LALT>, <RALT> };
    modifier_map Mod2 { <NMLK> };
    modifier_map Mod4 { <LWIN>, <RWIN> };
};
};
)XKB";

enum class ObjType {
    DISPLAY,
    REGISTRY,
    CALLBACK,
    COMPOSITOR,
    SUBCOMPOSITOR,
    SUBSURFACE,
    SURFACE,
    REGION,
    SHM,
    SHM_POOL,
    BUFFER,
    OUTPUT,
    XDG_WM_BASE,
    XDG_POSITIONER,
    XDG_SURFACE,
    XDG_TOPLEVEL,
    XDG_POPUP,
    SEAT,
    POINTER,
    KEYBOARD,
    TOUCH,
    DATA_DEVICE_MANAGER,
    DATA_DEVICE,
    DATA_SOURCE,
    DATA_OFFER,
    TEXT_INPUT_MANAGER,
    TEXT_INPUT,
    POCKETLX_GPU
};

struct WlGlobalDesc {
    uint32_t name;
    std::string iface;
    uint32_t version;
};

struct ShmPoolState {
    int fd = -1;
    void* base = nullptr;
    size_t size = 0;
    ~ShmPoolState() {
        if (base && base != MAP_FAILED) munmap(base, size);
        if (fd >= 0) close(fd);
    }
};

struct BufferState {
    uint64_t bufferId = 0;
    uint32_t clientId = 0;
    uint32_t objId = 0;
    bool isAhb = false;
    uint64_t ahbToken = 0;
    AHardwareBuffer* ahb = nullptr;
    std::shared_ptr<ShmPoolState> pool;
    uint32_t offset = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t stride = 0;
    uint32_t format = 0; // 0=ARGB8888, 1=XRGB8888
    ~BufferState() {
        if (ahb) AHardwareBuffer_release(ahb);
    }
};

struct SurfaceState {
    uint32_t clientId = 0;
    uint32_t objId = 0;
    uint64_t surfaceToken = 0;

    // Pending double-buffered state
    uint32_t pendingBufferId = 0;
    bool pendingBufferSet = false;
    int32_t pendingDx = 0;
    int32_t pendingDy = 0;
    int32_t pendingScale = 1;
    std::vector<uint32_t> pendingFrameCallbacks;

    // Committed state
    std::shared_ptr<BufferState> currentBuffer;
    int32_t x = 0;
    int32_t y = 0;
    int32_t width = 0;
    int32_t height = 0;
    int32_t scale = 1;
    bool mapped = false;
    bool isCursor = false;
    int32_t hotspotX = 0;
    int32_t hotspotY = 0;

    // Hierarchy / XDG
    uint32_t xdgSurfaceObjId = 0;
    uint32_t xdgToplevelObjId = 0;
    uint32_t xdgPopupObjId = 0;
    uint32_t parentSurfaceObjId = 0;
    bool isSubsurface = false;
    int32_t subX = 0;
    int32_t subY = 0;
    std::string title;
    std::string appId;
    uint64_t commitSeq = 0;
};

struct ClientObj {
    uint32_t id = 0;
    ObjType type = ObjType::DISPLAY;
    uint32_t version = 1;
    uint32_t refObjId = 0;
    std::shared_ptr<ShmPoolState> shmPool;
    std::shared_ptr<BufferState> buffer;
    std::shared_ptr<SurfaceState> surface;
    bool textInputEnabled = false;
    std::vector<std::string> dataMimeTypes;
};

struct ClientState {
    uint32_t clientId = 0;
    std::unique_ptr<wl::WireConnection> conn;
    std::unordered_map<uint32_t, ClientObj> objects;
    std::vector<uint32_t> registries;
    std::vector<uint32_t> outputs;
    std::vector<uint32_t> pointers;
    std::vector<uint32_t> keyboards;
    std::vector<uint32_t> touches;
    std::vector<uint32_t> dataDevices;
    std::vector<uint32_t> textInputs;
    std::vector<std::shared_ptr<SurfaceState>> surfaceOrder; // bottom-to-top
    uint32_t activePointerSurface = 0;
    uint32_t activeKeyboardSurface = 0;
    uint32_t activeTextInputSurface = 0;
};

struct AhbEntry {
    AHardwareBuffer* ahb = nullptr;
    uint32_t width = 0;
    uint32_t height = 0;
};

} // namespace

struct WaylandCompositor::Impl {
    std::string socketPath;
    GpuPresenter& presenter;

    int listenFd = -1;
    int epollFd = -1;
    int wakeFd = -1;
    int keymapFd = -1;
    size_t keymapSize = 0;

    std::atomic<bool> running{false};
    std::thread loopThread;

    std::mutex stateMutex; // Protects event queue, registries, displays, clipboard callback
    std::deque<std::function<void()>> pendingTasks;
    ClipboardCallback clipboardCb;
    ClipboardImageCallback clipboardImageCb;

    // Shared AHB & Surface registries (safe from both Wayland thread and GpuServer thread)
    mutable std::mutex registryMutex;
    std::unordered_map<uint64_t, std::pair<uint32_t, uint32_t>> surfaceRegistry; // token -> (clientId, surfaceObjId)
    std::unordered_map<uint64_t, AhbEntry> ahbRegistry;

    // Display tracking (updated via onDisplayAttached/Resized/Detached)
    int activeWidth = 1920;
    int activeHeight = 1080;
    int activeDpi = 160;
    float activeRefreshHz = 60.0f;
    int primaryCompositeDisplayId = 0;
    std::unordered_map<int, std::tuple<int, int, int, float>> displays;

    // Compositor thread-only state
    uint32_t nextClientId = 1;
    uint32_t nextSerial = 1;
    uint64_t nextSurfaceToken = 1;
    uint64_t nextBufferId = 1;
    std::unordered_map<uint32_t, std::unique_ptr<ClientState>> clients;
    std::unordered_map<int, uint32_t> fdToClientId;
    uint32_t cursorSurfaceClientId = 0;
    uint32_t cursorSurfaceObjId = 0;
    float cursorX = 400.0f;
    float cursorY = 300.0f;
    struct PendingBufferRelease {
        uint32_t clientId = 0;
        uint32_t objId = 0;
        std::shared_ptr<BufferState> keepAlive;
    };

    uint32_t lastButtons = 0;
    bool compositeDirty = false;
    std::vector<PendingBufferRelease> pendingBufferReleases;
    std::string hostClipboardText;
    SeatBridge seatBridge;
    std::unique_ptr<ImeClipboardBridge> imeClipBridge;

    Impl(std::string path, GpuPresenter& pres) : socketPath(std::move(path)), presenter(pres) {
        seatBridge.setDisplayDimensions(activeWidth, activeHeight);
    }

    void wakeLoop() {
        if (wakeFd >= 0) {
            uint64_t one = 1;
            ssize_t r = ::write(wakeFd, &one, sizeof(one));
            (void)r;
        }
    }

    void postTask(std::function<void()> fn) {
        {
            std::lock_guard<std::mutex> lk(stateMutex);
            pendingTasks.push_back(std::move(fn));
        }
        wakeLoop();
    }

    uint32_t allocSerial() { return nextSerial++; }

    void sendEvent(ClientState& cl, wl::MsgWriter& w) {
        cl.conn->enqueue(w);
        if (epollFd >= 0 && cl.conn->hasPendingOut()) {
            struct epoll_event ev{};
            ev.events = EPOLLIN | EPOLLOUT | EPOLLRDHUP;
            ev.data.fd = cl.conn->fd();
            epoll_ctl(epollFd, EPOLL_CTL_MOD, cl.conn->fd(), &ev);
        }
    }

    void sendDeleteId(ClientState& cl, uint32_t objId) {
        wl::MsgWriter w(1, 1); // wl_display.delete_id
        w.writeU32(objId);
        sendEvent(cl, w);
    }

    void sendOutputState(ClientState& cl, uint32_t outputObjId) {
        int wPx = activeWidth;
        int hPx = activeHeight;
        int dpi = activeDpi;
        float hz = activeRefreshHz;

        int physW = std::max(100, (wPx * 254) / (std::max(72, dpi) * 10));
        int physH = std::max(100, (hPx * 254) / (std::max(72, dpi) * 10));

        {
            wl::MsgWriter w(outputObjId, 0); // geometry
            w.writeI32(0);
            w.writeI32(0);
            w.writeI32(physW);
            w.writeI32(physH);
            w.writeI32(0); // subpixel unknown
            w.writeString("PocketLX");
            w.writeString("PocketLX GPU Display");
            w.writeI32(0); // transform normal
            sendEvent(cl, w);
        }
        {
            wl::MsgWriter w(outputObjId, 1); // mode
            w.writeU32(0x3u); // CURRENT | PREFERRED
            w.writeI32(wPx);
            w.writeI32(hPx);
            w.writeI32(static_cast<int32_t>(hz * 1000.0f));
            sendEvent(cl, w);
        }
        auto it = cl.objects.find(outputObjId);
        uint32_t ver = (it != cl.objects.end()) ? it->second.version : 1;
        if (ver >= 2) {
            wl::MsgWriter ws(outputObjId, 3); // scale
            ws.writeI32(1);
            sendEvent(cl, ws);
        }
        if (ver >= 4) {
            wl::MsgWriter wn(outputObjId, 4); // name
            wn.writeString("POCKETLX-0");
            sendEvent(cl, wn);
            wl::MsgWriter wd(outputObjId, 5); // description
            wd.writeString("PocketLX Hardware GPU Output");
            sendEvent(cl, wd);
        }
        if (ver >= 2) {
            wl::MsgWriter wDone(outputObjId, 2); // done
            sendEvent(cl, wDone);
        }
    }

    void broadcastOutputAndConfigure() {
        for (auto& [_, cl] : clients) {
            for (uint32_t outId : cl->outputs) {
                sendOutputState(*cl, outId);
            }
            for (const auto& surf : cl->surfaceOrder) {
                if (surf->xdgToplevelObjId && surf->xdgSurfaceObjId) {
                    sendToplevelConfigure(*cl, surf->xdgSurfaceObjId, surf->xdgToplevelObjId, activeWidth, activeHeight);
                }
            }
        }
    }

    void sendToplevelConfigure(ClientState& cl, uint32_t xdgSurfId, uint32_t xdgTopId, int w, int h) {
        uint32_t states[2] = {1u, 4u}; // MAXIMIZED, ACTIVATED
        wl::MsgWriter wt(xdgTopId, 0); // xdg_toplevel.configure
        wt.writeI32(w);
        wt.writeI32(h);
        wt.writeArray(states, sizeof(states));
        sendEvent(cl, wt);

        wl::MsgWriter ws(xdgSurfId, 0); // xdg_surface.configure
        ws.writeU32(allocSerial());
        sendEvent(cl, ws);
    }

    void compositeAllDisplays() {
        std::vector<CompositeLayer> layers;
        for (auto& [cid, cl] : clients) {
            for (const auto& surf : cl->surfaceOrder) {
                if (!surf->mapped || !surf->currentBuffer || surf->isCursor) continue;
                auto& buf = surf->currentBuffer;
                CompositeLayer layer{};
                layer.bufferId = buf->bufferId;
                if (buf->isAhb && buf->ahb) {
                    layer.ahb = buf->ahb;
                } else if (buf->pool && buf->pool->base && buf->pool->base != MAP_FAILED) {
                    size_t needed = static_cast<size_t>(buf->offset) + static_cast<size_t>(buf->stride) * buf->height;
                    if (needed <= buf->pool->size) {
                        layer.shmPixels = static_cast<const uint8_t*>(buf->pool->base) + buf->offset;
                        layer.shmWidth = buf->width;
                        layer.shmHeight = buf->height;
                        layer.shmStride = buf->stride;
                        layer.shmFormat = buf->format;
                    }
                } else {
                    continue;
                }

                float lx = static_cast<float>(surf->x);
                float ly = static_cast<float>(surf->y);
                if (surf->isSubsurface && surf->parentSurfaceObjId) {
                    auto pIt = cl->objects.find(surf->parentSurfaceObjId);
                    if (pIt != cl->objects.end() && pIt->second.surface) {
                        lx = static_cast<float>(pIt->second.surface->x + surf->subX);
                        ly = static_cast<float>(pIt->second.surface->y + surf->subY);
                    }
                }
                layer.x = lx;
                layer.y = ly;
                layer.w = static_cast<float>(buf->width);
                layer.h = static_cast<float>(buf->height);
                layer.alpha = 1.0f;
                layer.opaque = (buf->format == 1); // XRGB8888
                layer.shmGeneration = surf->commitSeq;
                layers.push_back(layer);
            }
        }

        // Composite cursor plane on top if attached
        if (cursorSurfaceClientId && cursorSurfaceObjId) {
            auto cIt = clients.find(cursorSurfaceClientId);
            if (cIt != clients.end()) {
                auto oIt = cIt->second->objects.find(cursorSurfaceObjId);
                if (oIt != cIt->second->objects.end() && oIt->second.surface && oIt->second.surface->currentBuffer) {
                    auto& surf = oIt->second.surface;
                    auto& buf = surf->currentBuffer;
                    CompositeLayer cur{};
                    cur.bufferId = buf->bufferId;
                    if (buf->isAhb && buf->ahb) {
                        cur.ahb = buf->ahb;
                    } else if (buf->pool && buf->pool->base && buf->pool->base != MAP_FAILED) {
                        size_t needed = static_cast<size_t>(buf->offset) + static_cast<size_t>(buf->stride) * buf->height;
                        if (needed <= buf->pool->size) {
                            cur.shmPixels = static_cast<const uint8_t*>(buf->pool->base) + buf->offset;
                            cur.shmWidth = buf->width;
                            cur.shmHeight = buf->height;
                            cur.shmStride = buf->stride;
                            cur.shmFormat = buf->format;
                        }
                    }
                    if (cur.ahb || cur.shmPixels) {
                        cur.x = cursorX - static_cast<float>(surf->hotspotX);
                        cur.y = cursorY - static_cast<float>(surf->hotspotY);
                        cur.w = static_cast<float>(buf->width);
                        cur.h = static_cast<float>(buf->height);
                        cur.alpha = 1.0f;
                        cur.opaque = false;
                        cur.shmGeneration = surf->commitSeq;
                        layers.push_back(cur);
                    }
                }
            }
        }

        auto targetIds = presenter.getAttachedDisplayIds();
        for (int dispId : targetIds) {
            presenter.compositeFrame(dispId, layers);
        }

        // Fire frame callbacks & release superseded buffers after frame submission
        if (!pendingBufferReleases.empty()) {
            for (const auto& rel : pendingBufferReleases) {
                auto cIt = clients.find(rel.clientId);
                if (cIt != clients.end() && rel.objId && cIt->second->objects.count(rel.objId)) {
                    wl::MsgWriter wr(rel.objId, 0); // wl_buffer.release
                    sendEvent(*cIt->second, wr);
                }
            }
            pendingBufferReleases.clear();
        }
        uint32_t ts = nowMs();
        for (auto& [_, cl] : clients) {
            for (const auto& surf : cl->surfaceOrder) {
                if (!surf->pendingFrameCallbacks.empty()) {
                    for (uint32_t cbId : surf->pendingFrameCallbacks) {
                        if (cl->objects.count(cbId)) {
                            wl::MsgWriter wc(cbId, 0); // wl_callback.done
                            wc.writeU32(ts);
                            sendEvent(*cl, wc);
                            sendDeleteId(*cl, cbId);
                            cl->objects.erase(cbId);
                        }
                    }
                    surf->pendingFrameCallbacks.clear();
                }
            }
        }
        compositeDirty = false;
    }

    void removeClient(uint32_t clientId) {
        auto it = clients.find(clientId);
        if (it == clients.end()) return;
        ClientState& cl = *it->second;
        int fd = cl.conn->fd();
        if (fd >= 0) {
            if (epollFd >= 0) epoll_ctl(epollFd, EPOLL_CTL_DEL, fd, nullptr);
            fdToClientId.erase(fd);
        }
        {
            std::lock_guard<std::mutex> rlk(registryMutex);
            for (auto& [_, surf] : cl.objects) {
                if (surf.type == ObjType::SURFACE && surf.surface) {
                    surfaceRegistry.erase(surf.surface->surfaceToken);
                }
            }
        }
        if (cursorSurfaceClientId == clientId) {
            cursorSurfaceClientId = 0;
            cursorSurfaceObjId = 0;
        }
        pendingBufferReleases.erase(
            std::remove_if(pendingBufferReleases.begin(), pendingBufferReleases.end(),
                           [clientId](const PendingBufferRelease& r) { return r.clientId == clientId; }),
            pendingBufferReleases.end());
        clients.erase(it);
        compositeDirty = true;
    }

    std::shared_ptr<SurfaceState> findFocusSurface(ClientState& cl) {
        for (auto it = cl.surfaceOrder.rbegin(); it != cl.surfaceOrder.rend(); ++it) {
            if ((*it)->mapped && !(*it)->isCursor && !(*it)->isSubsurface) {
                return *it;
            }
        }
        for (auto it = cl.surfaceOrder.rbegin(); it != cl.surfaceOrder.rend(); ++it) {
            if ((*it)->mapped && !(*it)->isCursor) {
                return *it;
            }
        }
        return nullptr;
    }

    void ensurePointerFocus(ClientState& cl, const std::shared_ptr<SurfaceState>& surf) {
        if (!surf || cl.pointers.empty()) return;
        if (cl.activePointerSurface == surf->objId) return;
        uint32_t ser = allocSerial();
        for (uint32_t pid : cl.pointers) {
            if (cl.activePointerSurface && cl.objects.count(cl.activePointerSurface)) {
                wl::MsgWriter wl(pid, 1); // leave
                wl.writeU32(ser);
                wl.writeU32(cl.activePointerSurface);
                sendEvent(cl, wl);
            }
            wl::MsgWriter we(pid, 0); // enter
            we.writeU32(ser);
            we.writeU32(surf->objId);
            we.writeFixed(cursorX - surf->x);
            we.writeFixed(cursorY - surf->y);
            sendEvent(cl, we);

            wl::MsgWriter wf(pid, 5); // frame
            sendEvent(cl, wf);
        }
        cl.activePointerSurface = surf->objId;
    }

    void ensureKeyboardFocus(ClientState& cl, const std::shared_ptr<SurfaceState>& surf) {
        if (!surf || cl.keyboards.empty()) return;
        if (cl.activeKeyboardSurface == surf->objId) return;
        uint32_t ser = allocSerial();
        for (uint32_t kid : cl.keyboards) {
            if (cl.activeKeyboardSurface && cl.objects.count(cl.activeKeyboardSurface)) {
                wl::MsgWriter wl(kid, 2); // leave
                wl.writeU32(ser);
                wl.writeU32(cl.activeKeyboardSurface);
                sendEvent(cl, wl);
            }
            wl::MsgWriter we(kid, 1); // enter
            we.writeU32(ser);
            we.writeU32(surf->objId);
            we.writeArray(nullptr, 0);
            sendEvent(cl, we);
        }
        cl.activeKeyboardSurface = surf->objId;
    }

    void ensureTextInputFocus(ClientState& cl, const std::shared_ptr<SurfaceState>& surf) {
        if (!surf || cl.textInputs.empty()) return;
        if (cl.activeTextInputSurface == surf->objId) return;
        for (uint32_t tid : cl.textInputs) {
            if (cl.activeTextInputSurface && cl.objects.count(cl.activeTextInputSurface)) {
                wl::MsgWriter wl(tid, 1); // zwp_text_input_v3.leave(surface)
                wl.writeU32(cl.activeTextInputSurface);
                sendEvent(cl, wl);
            }
            wl::MsgWriter we(tid, 0); // zwp_text_input_v3.enter(surface)
            we.writeU32(surf->objId);
            sendEvent(cl, we);
        }
        cl.activeTextInputSurface = surf->objId;
    }

    void clearSurfaceFocus(ClientState& cl, uint32_t surfObjId) {
        if (cl.activePointerSurface == surfObjId) {
            uint32_t ser = allocSerial();
            for (uint32_t pid : cl.pointers) {
                wl::MsgWriter wl(pid, 1); // wl_pointer.leave
                wl.writeU32(ser);
                wl.writeU32(surfObjId);
                sendEvent(cl, wl);
                wl::MsgWriter wf(pid, 5); // wl_pointer.frame
                sendEvent(cl, wf);
            }
            cl.activePointerSurface = 0;
        }
        if (cl.activeKeyboardSurface == surfObjId) {
            uint32_t ser = allocSerial();
            for (uint32_t kid : cl.keyboards) {
                wl::MsgWriter wl(kid, 2); // wl_keyboard.leave
                wl.writeU32(ser);
                wl.writeU32(surfObjId);
                sendEvent(cl, wl);
            }
            cl.activeKeyboardSurface = 0;
        }
        if (cl.activeTextInputSurface == surfObjId) {
            for (uint32_t tid : cl.textInputs) {
                wl::MsgWriter wl(tid, 1); // zwp_text_input_v3.leave
                wl.writeU32(surfObjId);
                sendEvent(cl, wl);
            }
            cl.activeTextInputSurface = 0;
        }
    }

    void handleMessage(ClientState& cl, uint32_t objId, uint16_t opcode, const std::vector<uint8_t>& payload) {
        auto it = cl.objects.find(objId);
        if (it == cl.objects.end()) return;
        ClientObj obj = it->second;
        wl::MsgReader r(payload.data(), payload.size(), cl.conn->incomingFds());

        switch (obj.type) {
            case ObjType::DISPLAY: {
                if (opcode == 0) { // sync
                    uint32_t cbId = 0;
                    if (!r.readU32(cbId)) return;
                    wl::MsgWriter w(cbId, 0);
                    w.writeU32(allocSerial());
                    sendEvent(cl, w);
                    sendDeleteId(cl, cbId);
                } else if (opcode == 1) { // get_registry
                    uint32_t regId = 0;
                    if (!r.readU32(regId)) return;
                    ClientObj reg{};
                    reg.id = regId;
                    reg.type = ObjType::REGISTRY;
                    reg.version = 1;
                    cl.objects[regId] = reg;
                    cl.registries.push_back(regId);

                    static const WlGlobalDesc kGlobals[] = {
                        {1, "wl_compositor", 5},
                        {2, "wl_subcompositor", 1},
                        {3, "wl_shm", 1},
                        {4, "xdg_wm_base", 5},
                        {5, "wl_output", 4},
                        {6, "wl_seat", 8},
                        {7, "wl_data_device_manager", 3},
                        {8, "zwp_text_input_manager_v3", 1},
                        {9, ZWP_POCKETLX_GPU_V1_INTERFACE_NAME, ZWP_POCKETLX_GPU_V1_VERSION},
                    };
                    for (const auto& g : kGlobals) {
                        wl::MsgWriter wg(regId, 0); // wl_registry.global
                        wg.writeU32(g.name);
                        wg.writeString(g.iface);
                        wg.writeU32(g.version);
                        sendEvent(cl, wg);
                    }
                }
                break;
            }
            case ObjType::REGISTRY: {
                if (opcode == 0) { // bind(name, iface, version, new_id)
                    uint32_t name = 0, ver = 0, newId = 0;
                    std::string iface;
                    if (!r.readU32(name) || !r.readString(iface) || !r.readU32(ver) || !r.readU32(newId)) return;
                    ClientObj bound{};
                    bound.id = newId;
                    bound.version = ver;
                    if (iface == "wl_compositor") {
                        bound.type = ObjType::COMPOSITOR;
                        bound.version = std::min(ver, 5u);
                    } else if (iface == "wl_subcompositor") {
                        bound.type = ObjType::SUBCOMPOSITOR;
                        bound.version = 1;
                    } else if (iface == "wl_shm") {
                        bound.type = ObjType::SHM;
                        bound.version = 1;
                        cl.objects[newId] = bound;
                        wl::MsgWriter f0(newId, 0); f0.writeU32(0u); sendEvent(cl, f0); // ARGB8888
                        wl::MsgWriter f1(newId, 0); f1.writeU32(1u); sendEvent(cl, f1); // XRGB8888
                        return;
                    } else if (iface == "xdg_wm_base") {
                        bound.type = ObjType::XDG_WM_BASE;
                        bound.version = std::min(ver, 5u);
                    } else if (iface == "wl_output") {
                        bound.type = ObjType::OUTPUT;
                        bound.version = std::min(ver, 4u);
                        cl.objects[newId] = bound;
                        cl.outputs.push_back(newId);
                        sendOutputState(cl, newId);
                        return;
                    } else if (iface == "wl_seat") {
                        bound.type = ObjType::SEAT;
                        bound.version = std::min(ver, 8u);
                        cl.objects[newId] = bound;
                        wl::MsgWriter wc(newId, 0); wc.writeU32(1u | 2u | 4u); sendEvent(cl, wc); // POINTER|KEYBOARD|TOUCH
                        if (bound.version >= 2) {
                            wl::MsgWriter wn(newId, 1); wn.writeString("seat0"); sendEvent(cl, wn);
                        }
                        return;
                    } else if (iface == "wl_data_device_manager") {
                        bound.type = ObjType::DATA_DEVICE_MANAGER;
                        bound.version = std::min(ver, 3u);
                    } else if (iface == "zwp_text_input_manager_v3") {
                        bound.type = ObjType::TEXT_INPUT_MANAGER;
                        bound.version = 1;
                    } else if (iface == ZWP_POCKETLX_GPU_V1_INTERFACE_NAME) {
                        bound.type = ObjType::POCKETLX_GPU;
                        bound.version = ZWP_POCKETLX_GPU_V1_VERSION;
                    } else {
                        return;
                    }
                    cl.objects[newId] = std::move(bound);
                }
                break;
            }
            case ObjType::COMPOSITOR: {
                if (opcode == 0) { // create_surface
                    uint32_t newId = 0;
                    if (!r.readU32(newId)) return;
                    auto surf = std::make_shared<SurfaceState>();
                    surf->clientId = cl.clientId;
                    surf->objId = newId;
                    surf->surfaceToken = nextSurfaceToken++;
                    {
                        std::lock_guard<std::mutex> rlk(registryMutex);
                        surfaceRegistry[surf->surfaceToken] = {cl.clientId, newId};
                    }
                    ClientObj co{};
                    co.id = newId;
                    co.type = ObjType::SURFACE;
                    co.version = obj.version;
                    co.surface = surf;
                    cl.objects[newId] = std::move(co);
                    cl.surfaceOrder.push_back(surf);
                } else if (opcode == 1) { // create_region
                    uint32_t newId = 0;
                    if (!r.readU32(newId)) return;
                    ClientObj co{};
                    co.id = newId;
                    co.type = ObjType::REGION;
                    cl.objects[newId] = co;
                }
                break;
            }
            case ObjType::SUBCOMPOSITOR: {
                if (opcode == 0) {
                    cl.objects.erase(objId);
                } else if (opcode == 1) { // get_subsurface(id, surface, parent)
                    uint32_t newId = 0, surfId = 0, parentId = 0;
                    if (!r.readU32(newId) || !r.readU32(surfId) || !r.readU32(parentId)) return;
                    ClientObj co{};
                    co.id = newId;
                    co.type = ObjType::SUBSURFACE;
                    co.refObjId = surfId;
                    cl.objects[newId] = co;
                    auto sIt = cl.objects.find(surfId);
                    if (sIt != cl.objects.end() && sIt->second.surface) {
                        sIt->second.surface->isSubsurface = true;
                        sIt->second.surface->parentSurfaceObjId = parentId;
                    }
                }
                break;
            }
            case ObjType::SUBSURFACE: {
                auto sIt = cl.objects.find(obj.refObjId);
                auto surf = (sIt != cl.objects.end()) ? sIt->second.surface : nullptr;
                if (opcode == 0) {
                    cl.objects.erase(objId);
                } else if (opcode == 1 && surf) {
                    int32_t sx = 0, sy = 0;
                    if (r.readI32(sx) && r.readI32(sy)) {
                        surf->subX = sx;
                        surf->subY = sy;
                        compositeDirty = true;
                    }
                }
                break;
            }
            case ObjType::SURFACE: {
                auto surf = obj.surface;
                if (!surf) break;
                if (opcode == 0) { // destroy
                    clearSurfaceFocus(cl, objId);
                    {
                        std::lock_guard<std::mutex> rlk(registryMutex);
                        surfaceRegistry.erase(surf->surfaceToken);
                    }
                    cl.surfaceOrder.erase(
                        std::remove(cl.surfaceOrder.begin(), cl.surfaceOrder.end(), surf),
                        cl.surfaceOrder.end());
                    cl.objects.erase(objId);
                    compositeDirty = true;
                    auto nextFocus = findFocusSurface(cl);
                    if (nextFocus) {
                        ensurePointerFocus(cl, nextFocus);
                        ensureKeyboardFocus(cl, nextFocus);
                        ensureTextInputFocus(cl, nextFocus);
                    }
                } else if (opcode == 1) { // attach(buffer, x, y)
                    uint32_t bufId = 0;
                    int32_t dx = 0, dy = 0;
                    if (!r.readU32(bufId) || !r.readI32(dx) || !r.readI32(dy)) return;
                    surf->pendingBufferId = bufId;
                    surf->pendingBufferSet = true;
                    surf->pendingDx = dx;
                    surf->pendingDy = dy;
                } else if (opcode == 3) { // frame(callback)
                    uint32_t cbId = 0;
                    if (!r.readU32(cbId)) return;
                    ClientObj co{};
                    co.id = cbId;
                    co.type = ObjType::CALLBACK;
                    cl.objects[cbId] = co;
                    surf->pendingFrameCallbacks.push_back(cbId);
                } else if (opcode == 6) { // commit
                    if (surf->pendingBufferSet) {
                        auto oldBuf = surf->currentBuffer;
                        if (surf->pendingBufferId == 0) {
                            surf->currentBuffer.reset();
                            surf->mapped = false;
                            clearSurfaceFocus(cl, objId);
                        } else {
                            auto bIt = cl.objects.find(surf->pendingBufferId);
                            if (bIt != cl.objects.end() && bIt->second.buffer) {
                                surf->currentBuffer = bIt->second.buffer;
                                surf->width = static_cast<int32_t>(surf->currentBuffer->width);
                                surf->height = static_cast<int32_t>(surf->currentBuffer->height);
                                surf->mapped = true;
                            }
                        }
                        if (oldBuf && oldBuf != surf->currentBuffer && oldBuf->objId && cl.objects.count(oldBuf->objId)) {
                            pendingBufferReleases.push_back({cl.clientId, oldBuf->objId, oldBuf});
                        }
                        surf->pendingBufferSet = false;
                    }
                    surf->commitSeq++;
                    compositeDirty = true;
                    // Auto-focus newly mapped top-level surface
                    if (surf->mapped && !surf->isCursor && !surf->isSubsurface) {
                        ensurePointerFocus(cl, surf);
                        ensureKeyboardFocus(cl, surf);
                        ensureTextInputFocus(cl, surf);
                    }
                } else if (opcode == 8) { // set_buffer_scale
                    int32_t sc = 1;
                    if (r.readI32(sc) && sc > 0) surf->pendingScale = sc;
                }
                break;
            }
            case ObjType::REGION: {
                if (opcode == 0) cl.objects.erase(objId);
                break;
            }
            case ObjType::SHM: {
                if (opcode == 0) { // create_pool(id, fd, size)
                    uint32_t poolId = 0;
                    int32_t sz = 0;
                    int fd = -1;
                    if (!r.readU32(poolId) || !r.readFd(fd) || !r.readI32(sz) || sz <= 0) {
                        if (fd >= 0) ::close(fd);
                        return;
                    }
                    void* base = ::mmap(nullptr, static_cast<size_t>(sz), PROT_READ, MAP_SHARED, fd, 0);
                    auto pool = std::make_shared<ShmPoolState>();
                    pool->fd = fd;
                    pool->base = base;
                    pool->size = static_cast<size_t>(sz);
                    ClientObj co{};
                    co.id = poolId;
                    co.type = ObjType::SHM_POOL;
                    co.shmPool = std::move(pool);
                    cl.objects[poolId] = std::move(co);
                }
                break;
            }
            case ObjType::SHM_POOL: {
                auto pool = obj.shmPool;
                if (opcode == 0 && pool) { // create_buffer(id, offset, w, h, stride, format)
                    uint32_t bufId = 0, fmt = 0;
                    int32_t offset = 0, w = 0, h = 0, stride = 0;
                    if (!r.readU32(bufId) || !r.readI32(offset) || !r.readI32(w) ||
                        !r.readI32(h) || !r.readI32(stride) || !r.readU32(fmt)) return;
                    if (offset < 0 || w <= 0 || h <= 0 || stride < w * 4) return;
                    auto buf = std::make_shared<BufferState>();
                    buf->bufferId = nextBufferId++;
                    buf->clientId = cl.clientId;
                    buf->objId = bufId;
                    buf->isAhb = false;
                    buf->pool = pool;
                    buf->offset = static_cast<uint32_t>(offset);
                    buf->width = static_cast<uint32_t>(w);
                    buf->height = static_cast<uint32_t>(h);
                    buf->stride = static_cast<uint32_t>(stride);
                    buf->format = fmt;
                    ClientObj co{};
                    co.id = bufId;
                    co.type = ObjType::BUFFER;
                    co.buffer = std::move(buf);
                    cl.objects[bufId] = std::move(co);
                } else if (opcode == 1) { // destroy
                    cl.objects.erase(objId);
                } else if (opcode == 2 && pool) { // resize(size)
                    int32_t newSz = 0;
                    if (!r.readI32(newSz) || newSz <= 0) return;
                    void* remapped = ::mremap(pool->base, pool->size, static_cast<size_t>(newSz), MREMAP_MAYMOVE);
                    if (remapped != MAP_FAILED) {
                        pool->base = remapped;
                        pool->size = static_cast<size_t>(newSz);
                    } else {
                        if (pool->base && pool->base != MAP_FAILED) munmap(pool->base, pool->size);
                        pool->base = ::mmap(nullptr, static_cast<size_t>(newSz), PROT_READ, MAP_SHARED, pool->fd, 0);
                        pool->size = static_cast<size_t>(newSz);
                    }
                }
                break;
            }
            case ObjType::BUFFER: {
                if (opcode == 0) { // destroy
                    if (obj.buffer) {
                        presenter.releaseCachedBuffer(obj.buffer->bufferId);
                    }
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::OUTPUT: {
                if (opcode == 0) {
                    cl.outputs.erase(std::remove(cl.outputs.begin(), cl.outputs.end(), objId), cl.outputs.end());
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::XDG_WM_BASE: {
                if (opcode == 0) {
                    cl.objects.erase(objId);
                } else if (opcode == 1) { // create_positioner
                    uint32_t posId = 0;
                    if (!r.readU32(posId)) return;
                    ClientObj co{};
                    co.id = posId;
                    co.type = ObjType::XDG_POSITIONER;
                    cl.objects[posId] = co;
                } else if (opcode == 2) { // get_xdg_surface(id, surface)
                    uint32_t xdgSurfId = 0, surfId = 0;
                    if (!r.readU32(xdgSurfId) || !r.readU32(surfId)) return;
                    auto sIt = cl.objects.find(surfId);
                    if (sIt == cl.objects.end() || !sIt->second.surface) return;
                    sIt->second.surface->xdgSurfaceObjId = xdgSurfId;
                    ClientObj co{};
                    co.id = xdgSurfId;
                    co.type = ObjType::XDG_SURFACE;
                    co.refObjId = surfId;
                    co.surface = sIt->second.surface;
                    cl.objects[xdgSurfId] = std::move(co);
                }
                break;
            }
            case ObjType::XDG_POSITIONER: {
                if (opcode == 0) cl.objects.erase(objId);
                break;
            }
            case ObjType::XDG_SURFACE: {
                if (opcode == 0) {
                    if (obj.surface) obj.surface->xdgSurfaceObjId = 0;
                    cl.objects.erase(objId);
                } else if (opcode == 1) { // get_toplevel
                    uint32_t topId = 0;
                    if (!r.readU32(topId)) return;
                    if (obj.surface) obj.surface->xdgToplevelObjId = topId;
                    ClientObj co{};
                    co.id = topId;
                    co.type = ObjType::XDG_TOPLEVEL;
                    co.refObjId = objId;
                    co.surface = obj.surface;
                    cl.objects[topId] = std::move(co);
                    sendToplevelConfigure(cl, objId, topId, activeWidth, activeHeight);
                } else if (opcode == 2) { // get_popup(id, parent, positioner)
                    uint32_t popId = 0, parentId = 0, posId = 0;
                    if (!r.readU32(popId) || !r.readU32(parentId) || !r.readU32(posId)) return;
                    if (obj.surface) obj.surface->xdgPopupObjId = popId;
                    ClientObj co{};
                    co.id = popId;
                    co.type = ObjType::XDG_POPUP;
                    co.refObjId = objId;
                    co.surface = obj.surface;
                    cl.objects[popId] = std::move(co);

                    wl::MsgWriter wp(popId, 0); // xdg_popup.configure
                    wp.writeI32(0); wp.writeI32(0); wp.writeI32(320); wp.writeI32(240);
                    sendEvent(cl, wp);
                    wl::MsgWriter ws(objId, 0); // xdg_surface.configure
                    ws.writeU32(allocSerial());
                    sendEvent(cl, ws);
                }
                break;
            }
            case ObjType::XDG_TOPLEVEL: {
                if (opcode == 0) {
                    if (obj.surface) obj.surface->xdgToplevelObjId = 0;
                    cl.objects.erase(objId);
                } else if (opcode == 2 && obj.surface) {
                    r.readString(obj.surface->title);
                } else if (opcode == 3 && obj.surface) {
                    r.readString(obj.surface->appId);
                }
                break;
            }
            case ObjType::XDG_POPUP: {
                if (opcode == 0) {
                    if (obj.surface) obj.surface->xdgPopupObjId = 0;
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::SEAT: {
                if (opcode == 0) { // get_pointer
                    uint32_t pid = 0;
                    if (!r.readU32(pid)) return;
                    ClientObj co{};
                    co.id = pid;
                    co.type = ObjType::POINTER;
                    co.version = obj.version;
                    cl.objects[pid] = co;
                    cl.pointers.push_back(pid);
                    auto focus = findFocusSurface(cl);
                    if (focus) ensurePointerFocus(cl, focus);
                } else if (opcode == 1) { // get_keyboard
                    uint32_t kid = 0;
                    if (!r.readU32(kid)) return;
                    ClientObj co{};
                    co.id = kid;
                    co.type = ObjType::KEYBOARD;
                    co.version = obj.version;
                    cl.objects[kid] = co;
                    cl.keyboards.push_back(kid);
                    if (keymapFd >= 0) {
                        int dupFd = ::dup(keymapFd);
                        if (dupFd >= 0) {
                            wl::MsgWriter wk(kid, 0); // keymap
                            wk.writeU32(1u); // WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1
                            wk.writeFd(dupFd);
                            wk.writeU32(static_cast<uint32_t>(keymapSize));
                            sendEvent(cl, wk);
                        }
                    }
                    if (obj.version >= 4) {
                        wl::MsgWriter wr(kid, 5); // repeat_info
                        wr.writeI32(25);
                        wr.writeI32(400);
                        sendEvent(cl, wr);
                    }
                    auto focus = findFocusSurface(cl);
                    if (focus) ensureKeyboardFocus(cl, focus);
                } else if (opcode == 2) { // get_touch
                    uint32_t tid = 0;
                    if (!r.readU32(tid)) return;
                    ClientObj co{};
                    co.id = tid;
                    co.type = ObjType::TOUCH;
                    co.version = obj.version;
                    cl.objects[tid] = co;
                    cl.touches.push_back(tid);
                } else if (opcode == 3) {
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::POINTER: {
                if (opcode == 0) { // set_cursor(serial, surface, hotspot_x, hotspot_y)
                    uint32_t ser = 0, surfId = 0;
                    int32_t hx = 0, hy = 0;
                    if (!r.readU32(ser) || !r.readU32(surfId) || !r.readI32(hx) || !r.readI32(hy)) return;
                    if (surfId == 0) {
                        if (cursorSurfaceClientId == cl.clientId) {
                            cursorSurfaceClientId = 0;
                            cursorSurfaceObjId = 0;
                        }
                    } else {
                        auto sIt = cl.objects.find(surfId);
                        if (sIt != cl.objects.end() && sIt->second.surface) {
                            sIt->second.surface->isCursor = true;
                            sIt->second.surface->hotspotX = hx;
                            sIt->second.surface->hotspotY = hy;
                            cursorSurfaceClientId = cl.clientId;
                            cursorSurfaceObjId = surfId;
                        }
                    }
                    compositeDirty = true;
                } else if (opcode == 1) {
                    cl.pointers.erase(std::remove(cl.pointers.begin(), cl.pointers.end(), objId), cl.pointers.end());
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::KEYBOARD: {
                if (opcode == 0) {
                    cl.keyboards.erase(std::remove(cl.keyboards.begin(), cl.keyboards.end(), objId), cl.keyboards.end());
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::TOUCH: {
                if (opcode == 0) {
                    cl.touches.erase(std::remove(cl.touches.begin(), cl.touches.end(), objId), cl.touches.end());
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::DATA_DEVICE_MANAGER: {
                if (opcode == 0) { // create_data_source
                    uint32_t id = 0;
                    if (!r.readU32(id)) return;
                    ClientObj co{};
                    co.id = id;
                    co.type = ObjType::DATA_SOURCE;
                    cl.objects[id] = co;
                } else if (opcode == 1) { // get_data_device(id, seat)
                    uint32_t id = 0, seatId = 0;
                    if (!r.readU32(id) || !r.readU32(seatId)) return;
                    ClientObj co{};
                    co.id = id;
                    co.type = ObjType::DATA_DEVICE;
                    cl.objects[id] = co;
                    cl.dataDevices.push_back(id);
                }
                break;
            }
            case ObjType::DATA_SOURCE: {
                if (opcode == 0) {
                    std::string mime;
                    if (r.readString(mime)) cl.objects[objId].dataMimeTypes.push_back(std::move(mime));
                } else if (opcode == 1) {
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::DATA_DEVICE: {
                if (opcode == 1) { // set_selection(source, serial)
                    uint32_t srcId = 0, ser = 0;
                    if (!r.readU32(srcId) || !r.readU32(ser)) return;
                    auto sIt = cl.objects.find(srcId);
                    if (sIt != cl.objects.end() && !sIt->second.dataMimeTypes.empty()) {
                        int pipeFds[2] = {-1, -1};
                        if (::pipe2(pipeFds, O_CLOEXEC) == 0) {
                            wl::MsgWriter ws(srcId, 1); // wl_data_source.send(mime, fd)
                            ws.writeString(sIt->second.dataMimeTypes.front());
                            ws.writeFd(pipeFds[1]);
                            sendEvent(cl, ws);
                            // Flush immediately so client sends text; read asynchronously or close read end if huge
                            cl.conn->flushOut();
                            // Non-blocking drain up to 64 KB
                            fcntl(pipeFds[0], F_SETFL, O_NONBLOCK);
                            // Wait briefly (up to 5ms) for small clipboard text
                            struct timespec ts{0, 2000000};
                            nanosleep(&ts, nullptr);
                            char buf[4096];
                            std::string clipText;
                            for (int attempt = 0; attempt < 16; ++attempt) {
                                ssize_t rn = ::read(pipeFds[0], buf, sizeof(buf));
                                if (rn > 0) {
                                    clipText.append(buf, static_cast<size_t>(rn));
                                    if (clipText.size() >= 65536) break;
                                } else {
                                    break;
                                }
                            }
                            ::close(pipeFds[0]);
                            if (!clipText.empty()) {
                                hostClipboardText = clipText;
                                if (imeClipBridge) {
                                    imeClipBridge->sendHostClipboard(clipText);
                                }
                                ClipboardCallback cb;
                                {
                                    std::lock_guard<std::mutex> slk(stateMutex);
                                    cb = clipboardCb;
                                }
                                if (cb) cb(clipText);
                            }
                        }
                    }
                } else if (opcode == 2) {
                    cl.dataDevices.erase(std::remove(cl.dataDevices.begin(), cl.dataDevices.end(), objId), cl.dataDevices.end());
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::DATA_OFFER: {
                if (opcode == 1) { // receive(mime, fd)
                    std::string mime;
                    int fd = -1;
                    if (r.readString(mime) && r.readFd(fd)) {
                        if (fd >= 0) {
                            ssize_t wn = ::write(fd, hostClipboardText.data(), hostClipboardText.size());
                            (void)wn;
                            ::close(fd);
                        }
                    }
                } else if (opcode == 2) {
                    cl.objects.erase(objId);
                }
                break;
            }
            case ObjType::TEXT_INPUT_MANAGER: {
                if (opcode == 0) {
                    cl.objects.erase(objId);
                } else if (opcode == 1) { // get_text_input(id, seat)
                    uint32_t tid = 0, seatId = 0;
                    if (!r.readU32(tid) || !r.readU32(seatId)) return;
                    ClientObj co{};
                    co.id = tid;
                    co.type = ObjType::TEXT_INPUT;
                    cl.objects[tid] = co;
                    cl.textInputs.push_back(tid);
                    auto focus = findFocusSurface(cl);
                    if (focus) {
                        wl::MsgWriter we(tid, 0); // zwp_text_input_v3.enter(surface)
                        we.writeU32(focus->objId);
                        sendEvent(cl, we);
                        cl.activeTextInputSurface = focus->objId;
                    }
                }
                break;
            }
            case ObjType::TEXT_INPUT: {
                if (opcode == 0) {
                    cl.textInputs.erase(std::remove(cl.textInputs.begin(), cl.textInputs.end(), objId), cl.textInputs.end());
                    cl.objects.erase(objId);
                    if (cl.textInputs.empty()) {
                        cl.activeTextInputSurface = 0;
                    }
                } else if (opcode == 1) {
                    cl.objects[objId].textInputEnabled = true;
                    auto focus = findFocusSurface(cl);
                    if (focus) ensureTextInputFocus(cl, focus);
                } else if (opcode == 2) {
                    cl.objects[objId].textInputEnabled = false;
                }
                break;
            }
            case ObjType::POCKETLX_GPU: {
                if (opcode == ZWP_POCKETLX_GPU_V1_REQ_REGISTER_SURFACE) {
                    uint32_t surfId = 0, nonceLo = 0, nonceHi = 0;
                    if (!r.readU32(surfId) || !r.readU32(nonceLo) || !r.readU32(nonceHi)) return;
                    auto sIt = cl.objects.find(surfId);
                    if (sIt != cl.objects.end() && sIt->second.surface) {
                        uint64_t tok = sIt->second.surface->surfaceToken;
                        wl::MsgWriter ev(objId, ZWP_POCKETLX_GPU_V1_EVT_SURFACE_REGISTERED);
                        ev.writeU32(nonceLo);
                        ev.writeU32(nonceHi);
                        ev.writeU32(static_cast<uint32_t>(tok & 0xFFFFFFFFULL));
                        ev.writeU32(static_cast<uint32_t>(tok >> 32));
                        sendEvent(cl, ev);
                    }
                } else if (opcode == ZWP_POCKETLX_GPU_V1_REQ_CREATE_BUFFER) {
                    uint32_t newId = 0, tokLo = 0, tokHi = 0, w = 0, h = 0;
                    if (!r.readU32(newId) || !r.readU32(tokLo) || !r.readU32(tokHi) ||
                        !r.readU32(w) || !r.readU32(h)) return;
                    uint64_t token = static_cast<uint64_t>(tokLo) | (static_cast<uint64_t>(tokHi) << 32);
                    AhbEntry entry{};
                    {
                        std::lock_guard<std::mutex> rlk(registryMutex);
                        auto aIt = ahbRegistry.find(token);
                        if (aIt != ahbRegistry.end()) {
                            entry = aIt->second;
                            if (entry.ahb) AHardwareBuffer_acquire(entry.ahb);
                        }
                    }
                    auto buf = std::make_shared<BufferState>();
                    buf->bufferId = nextBufferId++;
                    buf->clientId = cl.clientId;
                    buf->objId = newId;
                    buf->isAhb = true;
                    buf->ahbToken = token;
                    buf->ahb = entry.ahb;
                    buf->width = w ? w : entry.width;
                    buf->height = h ? h : entry.height;
                    buf->format = 0;
                    ClientObj co{};
                    co.id = newId;
                    co.type = ObjType::BUFFER;
                    co.buffer = std::move(buf);
                    cl.objects[newId] = std::move(co);
                }
                break;
            }
            default:
                break;
        }
    }

    void runLoop() {
        struct epoll_event events[32];
        while (running.load(std::memory_order_acquire)) {
            int n = ::epoll_wait(epollFd, events, 32, 16);
            if (n < 0) {
                if (errno == EINTR) continue;
                break;
            }

            for (int i = 0; i < n; ++i) {
                int fd = events[i].data.fd;
                uint32_t evMask = events[i].events;
                if (fd == wakeFd) {
                    uint64_t val = 0;
                    ssize_t rr = ::read(wakeFd, &val, sizeof(val));
                    (void)rr;
                } else if (fd == listenFd) {
                    for (;;) {
                        int cfd = ::accept4(listenFd, nullptr, nullptr, SOCK_NONBLOCK | SOCK_CLOEXEC);
                        if (cfd < 0) break;
                        uint32_t cid = nextClientId++;
                        auto cl = std::make_unique<ClientState>();
                        cl->clientId = cid;
                        cl->conn = std::make_unique<wl::WireConnection>(cfd);
                        ClientObj dispObj{};
                        dispObj.id = 1;
                        dispObj.type = ObjType::DISPLAY;
                        cl->objects[1] = dispObj;

                        struct epoll_event cev{};
                        cev.events = EPOLLIN | EPOLLRDHUP;
                        cev.data.fd = cfd;
                        epoll_ctl(epollFd, EPOLL_CTL_ADD, cfd, &cev);
                        fdToClientId[cfd] = cid;
                        clients[cid] = std::move(cl);
                        LOGI("Wayland client connected id=%u fd=%d", cid, cfd);
                    }
                } else {
                    auto fIt = fdToClientId.find(fd);
                    if (fIt == fdToClientId.end()) continue;
                    uint32_t cid = fIt->second;
                    auto cIt = clients.find(cid);
                    if (cIt == clients.end()) continue;
                    ClientState& cl = *cIt->second;

                    if (evMask & (EPOLLERR | EPOLLHUP | EPOLLRDHUP)) {
                        removeClient(cid);
                        continue;
                    }
                    if (evMask & EPOLLIN) {
                        if (!cl.conn->recvMore()) {
                            removeClient(cid);
                            continue;
                        }
                        uint32_t oid = 0;
                        uint16_t op = 0;
                        std::vector<uint8_t> payload;
                        while (!cl.conn->isClosed() && cl.conn->nextMessage(oid, op, payload)) {
                            handleMessage(cl, oid, op, payload);
                        }
                        if (cl.conn->isClosed()) {
                            removeClient(cid);
                            continue;
                        }
                    }
                    if (evMask & EPOLLOUT) {
                        if (!cl.conn->flushOut()) {
                            removeClient(cid);
                            continue;
                        }
                        if (!cl.conn->hasPendingOut()) {
                            struct epoll_event mev{};
                            mev.events = EPOLLIN | EPOLLRDHUP;
                            mev.data.fd = fd;
                            epoll_ctl(epollFd, EPOLL_CTL_MOD, fd, &mev);
                        }
                    }
                }
            }

            // Drain cross-thread tasks
            std::deque<std::function<void()>> tasks;
            {
                std::lock_guard<std::mutex> lk(stateMutex);
                tasks.swap(pendingTasks);
            }
            while (!tasks.empty()) {
                tasks.front()();
                tasks.pop_front();
            }

            if (compositeDirty) {
                compositeAllDisplays();
            }

            // Flush outgoing events after processing requests & frame callbacks
            std::vector<uint32_t> deadClients;
            for (auto& [cid, cl] : clients) {
                if (cl->conn->hasPendingOut()) {
                    if (!cl->conn->flushOut()) {
                        deadClients.push_back(cid);
                    }
                }
            }
            for (uint32_t cid : deadClients) {
                removeClient(cid);
            }
        }
    }
};

WaylandCompositor::WaylandCompositor(std::string socketPath, GpuPresenter& presenter)
    : impl_(std::make_unique<Impl>(std::move(socketPath), presenter)) {}

WaylandCompositor::~WaylandCompositor() {
    stop();
}

bool WaylandCompositor::start() {
    if (impl_->running.load()) return true;

    impl_->keymapFd = createMemfd("pocketlx-keymap");
    if (impl_->keymapFd >= 0) {
        size_t len = std::strlen(kMinimalUsKeymap) + 1;
        ssize_t wn = ::write(impl_->keymapFd, kMinimalUsKeymap, len);
        (void)wn;
        ::lseek(impl_->keymapFd, 0, SEEK_SET);
        impl_->keymapSize = len;
    }

    impl_->wakeFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    impl_->epollFd = ::epoll_create1(EPOLL_CLOEXEC);
    if (impl_->wakeFd < 0 || impl_->epollFd < 0) {
        LOGE("WaylandCompositor epoll/eventfd creation failed: %s", strerror(errno));
        stop();
        return false;
    }

    ::unlink(impl_->socketPath.c_str());
    impl_->listenFd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (impl_->listenFd < 0) {
        LOGE("WaylandCompositor socket() failed: %s", strerror(errno));
        stop();
        return false;
    }

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (impl_->socketPath.size() >= sizeof(addr.sun_path)) {
        LOGE("Wayland socket path too long: %s", impl_->socketPath.c_str());
        stop();
        return false;
    }
    std::strncpy(addr.sun_path, impl_->socketPath.c_str(), sizeof(addr.sun_path) - 1);
    if (::bind(impl_->listenFd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        LOGE("WaylandCompositor bind(%s) failed: %s", impl_->socketPath.c_str(), strerror(errno));
        stop();
        return false;
    }
    ::chmod(impl_->socketPath.c_str(), 0666);
    if (::listen(impl_->listenFd, 32) != 0) {
        LOGE("WaylandCompositor listen() failed: %s", strerror(errno));
        stop();
        return false;
    }

    struct epoll_event evListen{};
    evListen.events = EPOLLIN;
    evListen.data.fd = impl_->listenFd;
    epoll_ctl(impl_->epollFd, EPOLL_CTL_ADD, impl_->listenFd, &evListen);

    struct epoll_event evWake{};
    evWake.events = EPOLLIN;
    evWake.data.fd = impl_->wakeFd;
    epoll_ctl(impl_->epollFd, EPOLL_CTL_ADD, impl_->wakeFd, &evWake);

    impl_->running.store(true, std::memory_order_release);
    impl_->loopThread = std::thread([this]() { impl_->runLoop(); });

    const std::string runtimeDir = ImeClipboardBridge::runtimeDirFromWaylandSocket(impl_->socketPath);
    impl_->imeClipBridge = std::make_unique<ImeClipboardBridge>(runtimeDir);
    impl_->imeClipBridge->setClipboardCallback([this](const std::string& text) {
        impl_->postTask([this, text]() {
            impl_->hostClipboardText = text;
        });
        ClipboardCallback cb;
        {
            std::lock_guard<std::mutex> lk(impl_->stateMutex);
            cb = impl_->clipboardCb;
        }
        if (cb) {
            cb(text);
        }
    });
    impl_->imeClipBridge->setClipboardImageCallback([this](const uint8_t* data, size_t len, uint32_t mimeId) {
        ClipboardImageCallback icb;
        {
            std::lock_guard<std::mutex> lk(impl_->stateMutex);
            icb = impl_->clipboardImageCb;
        }
        if (icb) {
            icb(data, len, mimeId);
        }
    });
    if (!impl_->imeClipBridge->start()) {
        LOGW("WaylandCompositor: ImeClipboardBridge failed to start in %s", runtimeDir.c_str());
        impl_->imeClipBridge.reset();
    }

    LOGI("WaylandCompositor listening on %s", impl_->socketPath.c_str());
    return true;
}

void WaylandCompositor::stop() {
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->setClipboardCallback(nullptr);
        impl_->imeClipBridge->setClipboardImageCallback(nullptr);
        impl_->imeClipBridge->stop();
        impl_->imeClipBridge.reset();
    }
    if (impl_->running.exchange(false, std::memory_order_acq_rel)) {
        impl_->wakeLoop();
        if (impl_->loopThread.joinable()) {
            impl_->loopThread.join();
        }
    }
    impl_->pendingBufferReleases.clear();
    impl_->clients.clear();
    impl_->fdToClientId.clear();
    {
        std::lock_guard<std::mutex> rlk(impl_->registryMutex);
        for (auto& [_, e] : impl_->ahbRegistry) {
            if (e.ahb) AHardwareBuffer_release(e.ahb);
        }
        impl_->ahbRegistry.clear();
        impl_->surfaceRegistry.clear();
    }
    if (impl_->listenFd >= 0) {
        ::close(impl_->listenFd);
        impl_->listenFd = -1;
    }
    if (impl_->epollFd >= 0) {
        ::close(impl_->epollFd);
        impl_->epollFd = -1;
    }
    if (impl_->wakeFd >= 0) {
        ::close(impl_->wakeFd);
        impl_->wakeFd = -1;
    }
    if (impl_->keymapFd >= 0) {
        ::close(impl_->keymapFd);
        impl_->keymapFd = -1;
    }
    ::unlink(impl_->socketPath.c_str());
}

void WaylandCompositor::onDisplayAttached(int displayId, int width, int height, int dpi, float refreshHz) {
    impl_->postTask([this, displayId, width, height, dpi, refreshHz]() {
        impl_->displays[displayId] = {width, height, dpi, refreshHz};
        // Prefer external display (>0) if attached, otherwise displayId 0
        int chosen = displayId;
        for (const auto& [id, _] : impl_->displays) {
            if (id > 0) chosen = id;
        }
        if (chosen == displayId || impl_->displays.size() == 1) {
            impl_->primaryCompositeDisplayId = chosen;
            auto [aw, ah, adpi, ahz] = impl_->displays[chosen];
            impl_->activeWidth = aw;
            impl_->activeHeight = ah;
            impl_->activeDpi = adpi;
            impl_->activeRefreshHz = ahz;
            impl_->seatBridge.setDisplayDimensions(aw, ah);
            impl_->broadcastOutputAndConfigure();
        }
        impl_->compositeDirty = true;
    });
}

void WaylandCompositor::onDisplayResized(int displayId, int width, int height, int dpi, float refreshHz) {
    impl_->postTask([this, displayId, width, height, dpi, refreshHz]() {
        impl_->displays[displayId] = {width, height, dpi, refreshHz};
        if (displayId == impl_->primaryCompositeDisplayId || impl_->displays.size() == 1) {
            impl_->activeWidth = width;
            impl_->activeHeight = height;
            impl_->activeDpi = dpi;
            impl_->activeRefreshHz = refreshHz;
            impl_->seatBridge.setDisplayDimensions(width, height);
            impl_->broadcastOutputAndConfigure();
        }
        impl_->compositeDirty = true;
    });
}

void WaylandCompositor::onDisplayDetached(int displayId) {
    impl_->postTask([this, displayId]() {
        impl_->displays.erase(displayId);
        if (impl_->displays.empty()) {
            impl_->seatBridge.resetModifiers();
            impl_->seatBridge.resetScrollAccumulators();
        } else if (displayId == impl_->primaryCompositeDisplayId) {
            int chosen = -1;
            for (const auto& [id, _] : impl_->displays) {
                if (id > 0) {
                    chosen = id;
                    break;
                }
            }
            if (chosen < 0 && impl_->displays.find(0) != impl_->displays.end()) {
                chosen = 0;
            }
            if (chosen < 0) {
                chosen = impl_->displays.begin()->first;
            }
            impl_->primaryCompositeDisplayId = chosen;
            auto [aw, ah, adpi, ahz] = impl_->displays[chosen];
            impl_->activeWidth = aw;
            impl_->activeHeight = ah;
            impl_->activeDpi = adpi;
            impl_->activeRefreshHz = ahz;
            impl_->seatBridge.setDisplayDimensions(aw, ah);
            impl_->broadcastOutputAndConfigure();
        }
        impl_->compositeDirty = true;
    });
}

bool WaylandCompositor::isValidSurfaceToken(uint64_t surfaceToken) const {
    std::lock_guard<std::mutex> rlk(impl_->registryMutex);
    return impl_->surfaceRegistry.find(surfaceToken) != impl_->surfaceRegistry.end();
}

void WaylandCompositor::registerAhbBuffer(uint64_t bufferToken, AHardwareBuffer* ahb, uint32_t width, uint32_t height) {
    if (!ahb) return;
    std::lock_guard<std::mutex> rlk(impl_->registryMutex);
    auto it = impl_->ahbRegistry.find(bufferToken);
    if (it != impl_->ahbRegistry.end() && it->second.ahb) {
        AHardwareBuffer_release(it->second.ahb);
    }
    AHardwareBuffer_acquire(ahb);
    impl_->ahbRegistry[bufferToken] = {ahb, width, height};
}

void WaylandCompositor::unregisterAhbBuffer(uint64_t bufferToken) {
    std::lock_guard<std::mutex> rlk(impl_->registryMutex);
    auto it = impl_->ahbRegistry.find(bufferToken);
    if (it != impl_->ahbRegistry.end()) {
        if (it->second.ahb) AHardwareBuffer_release(it->second.ahb);
        impl_->ahbRegistry.erase(it);
    }
}

void WaylandCompositor::notifySurfaceFramePresented(uint64_t surfaceToken, uint64_t /*bufferToken*/) {
    impl_->postTask([this, surfaceToken]() {
        std::pair<uint32_t, uint32_t> target{0, 0};
        {
            std::lock_guard<std::mutex> rlk(impl_->registryMutex);
            auto it = impl_->surfaceRegistry.find(surfaceToken);
            if (it != impl_->surfaceRegistry.end()) target = it->second;
        }
        if (target.first) {
            impl_->compositeDirty = true;
        }
    });
}

void WaylandCompositor::injectPointer(int /*displayId*/, float x, float y, float dx, float dy,
                                      int buttons, float vscroll, float hscroll, bool isRelative) {
    impl_->postTask([this, x, y, dx, dy, buttons, vscroll, hscroll, isRelative]() {
        const SeatPointerUpdate upd = impl_->seatBridge.processPointer(
            x, y, dx, dy, buttons, vscroll, hscroll, isRelative);
        impl_->cursorX = upd.cursorX;
        impl_->cursorY = upd.cursorY;

        uint32_t ts = nowMs();

        for (auto& [_, cl] : impl_->clients) {
            if (cl->pointers.empty()) continue;
            auto focus = impl_->findFocusSurface(*cl);
            if (!focus) continue;
            impl_->ensurePointerFocus(*cl, focus);

            double sx = upd.cursorX - focus->x;
            double sy = upd.cursorY - focus->y;
            for (uint32_t pid : cl->pointers) {
                auto pIt = cl->objects.find(pid);
                uint32_t ptrVer = (pIt != cl->objects.end()) ? pIt->second.version : 1u;

                {
                    wl::MsgWriter wm(pid, 2); // motion
                    wm.writeU32(ts);
                    wm.writeFixed(sx);
                    wm.writeFixed(sy);
                    impl_->sendEvent(*cl, wm);
                }

                struct BtnMap { uint32_t mask; uint32_t linuxCode; };
                static constexpr BtnMap kBtns[] = {
                    {1u << 0, BTN_LEFT},
                    {1u << 1, BTN_RIGHT},
                    {1u << 2, BTN_MIDDLE},
                    {1u << 3, BTN_SIDE},
                    {1u << 4, BTN_EXTRA},
                };
                for (const auto& bm : kBtns) {
                    if (upd.changedButtons & bm.mask) {
                        wl::MsgWriter wb(pid, 3); // button
                        wb.writeU32(impl_->allocSerial());
                        wb.writeU32(ts);
                        wb.writeU32(bm.linuxCode);
                        wb.writeU32((upd.buttons & bm.mask) ? 1u : 0u);
                        impl_->sendEvent(*cl, wb);
                    }
                }

                if (upd.hasVscroll || upd.hasHscroll) {
                    if (ptrVer >= 5u) {
                        wl::MsgWriter ws(pid, 6); // axis_source: 0 = WL_POINTER_AXIS_SOURCE_WHEEL
                        ws.writeU32(0u);
                        impl_->sendEvent(*cl, ws);
                    }
                    if (upd.hasVscroll) {
                        if (ptrVer >= 8u && upd.vscrollValue120 != 0) {
                            wl::MsgWriter w120(pid, 9); // axis_value120
                            w120.writeU32(0u);
                            w120.writeI32(upd.vscrollValue120);
                            impl_->sendEvent(*cl, w120);
                        } else if (ptrVer >= 5u && ptrVer < 8u && upd.vscrollDiscrete != 0) {
                            wl::MsgWriter wd(pid, 8); // axis_discrete
                            wd.writeU32(0u);
                            wd.writeI32(upd.vscrollDiscrete);
                            impl_->sendEvent(*cl, wd);
                        }
                        wl::MsgWriter wa(pid, 4); // axis vertical (0)
                        wa.writeU32(ts);
                        wa.writeU32(0u);
                        wa.writeI32(upd.vscrollFixed);
                        impl_->sendEvent(*cl, wa);
                    }
                    if (upd.hasHscroll) {
                        if (ptrVer >= 8u && upd.hscrollValue120 != 0) {
                            wl::MsgWriter w120(pid, 9); // axis_value120
                            w120.writeU32(1u);
                            w120.writeI32(upd.hscrollValue120);
                            impl_->sendEvent(*cl, w120);
                        } else if (ptrVer >= 5u && ptrVer < 8u && upd.hscrollDiscrete != 0) {
                            wl::MsgWriter wd(pid, 8); // axis_discrete
                            wd.writeU32(1u);
                            wd.writeI32(upd.hscrollDiscrete);
                            impl_->sendEvent(*cl, wd);
                        }
                        wl::MsgWriter wa(pid, 4); // axis horizontal (1)
                        wa.writeU32(ts);
                        wa.writeU32(1u);
                        wa.writeI32(upd.hscrollFixed);
                        impl_->sendEvent(*cl, wa);
                    }
                }

                if (ptrVer >= 5u) {
                    wl::MsgWriter wf(pid, 5); // frame
                    impl_->sendEvent(*cl, wf);
                }
            }
        }
        impl_->lastButtons = upd.buttons;
        impl_->compositeDirty = true;
    });
}

void WaylandCompositor::injectKey(int linuxKeycode, bool pressed, int modifiers) {
    impl_->postTask([this, linuxKeycode, pressed, modifiers]() {
        const SeatKeyUpdate upd = impl_->seatBridge.processKey(linuxKeycode, pressed, modifiers);
        if (!upd.valid) return;

        uint32_t ts = nowMs();
        for (auto& [_, cl] : impl_->clients) {
            if (cl->keyboards.empty()) continue;
            auto focus = impl_->findFocusSurface(*cl);
            if (!focus) continue;
            impl_->ensureKeyboardFocus(*cl, focus);

            uint32_t ser = impl_->allocSerial();
            for (uint32_t kid : cl->keyboards) {
                wl::MsgWriter wk(kid, 3); // key
                wk.writeU32(ser);
                wk.writeU32(ts);
                wk.writeU32(upd.linuxKeycode);
                wk.writeU32(upd.pressed ? 1u : 0u);
                impl_->sendEvent(*cl, wk);

                wl::MsgWriter wm(kid, 4); // modifiers
                wm.writeU32(impl_->allocSerial());
                wm.writeU32(upd.modsDepressed);
                wm.writeU32(upd.modsLatched);
                wm.writeU32(upd.modsLocked);
                wm.writeU32(upd.group);
                impl_->sendEvent(*cl, wm);
            }
        }
    });
}

void WaylandCompositor::injectImeKeyAction(int linuxKeycode, bool pressed, int modifiers) {
    const uint32_t normKey = SeatBridge::normalizeKeycode(linuxKeycode);
    if (normKey == 0) return;
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->sendKeyAction(
            static_cast<int32_t>(normKey),
            pressed,
            static_cast<uint16_t>(static_cast<uint32_t>(modifiers) & 0xFFFFu));
    }
}

void WaylandCompositor::injectTextPreedit(const std::string& text, int cursorBegin, int cursorEnd) {
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->sendPreedit(text, cursorBegin, cursorEnd);
    }
    impl_->postTask([this, text, cursorBegin, cursorEnd]() {
        for (auto& [_, cl] : impl_->clients) {
            for (uint32_t tid : cl->textInputs) {
                wl::MsgWriter wp(tid, 2); // preedit_string
                wp.writeString(text);
                wp.writeI32(cursorBegin);
                wp.writeI32(cursorEnd);
                impl_->sendEvent(*cl, wp);

                wl::MsgWriter wd(tid, 5); // done
                wd.writeU32(impl_->allocSerial());
                impl_->sendEvent(*cl, wd);
            }
        }
    });
}

void WaylandCompositor::injectTextCommit(const std::string& text) {
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->sendCommit(text);
    }
    impl_->postTask([this, text]() {
        for (auto& [_, cl] : impl_->clients) {
            for (uint32_t tid : cl->textInputs) {
                wl::MsgWriter wc(tid, 3); // commit_string
                wc.writeString(text);
                impl_->sendEvent(*cl, wc);

                wl::MsgWriter wd(tid, 5); // done
                wd.writeU32(impl_->allocSerial());
                impl_->sendEvent(*cl, wd);
            }
        }
    });
}

void WaylandCompositor::setHostClipboard(const std::string& text) {
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->sendHostClipboard(text);
    }
    impl_->postTask([this, text]() {
        impl_->hostClipboardText = text;
        for (auto& [_, cl] : impl_->clients) {
            for (uint32_t devId : cl->dataDevices) {
                uint32_t offerId = 0xFF000000u + impl_->allocSerial();
                ClientObj co{};
                co.id = offerId;
                co.type = ObjType::DATA_OFFER;
                cl->objects[offerId] = co;

                wl::MsgWriter wdo(devId, 0); // data_offer(new_id)
                wdo.writeU32(offerId);
                impl_->sendEvent(*cl, wdo);

                wl::MsgWriter wm1(offerId, 0); // offer(mime)
                wm1.writeString("text/plain;charset=utf-8");
                impl_->sendEvent(*cl, wm1);

                wl::MsgWriter wm2(offerId, 0);
                wm2.writeString("UTF8_STRING");
                impl_->sendEvent(*cl, wm2);

                wl::MsgWriter wsel(devId, 5); // selection(offer)
                wsel.writeU32(offerId);
                impl_->sendEvent(*cl, wsel);
            }
        }
    });
}

void WaylandCompositor::setHostClipboardImage(const uint8_t* data, size_t len, uint32_t mimeId) {
    if (impl_->imeClipBridge) {
        impl_->imeClipBridge->sendHostClipboardImage(data, len, mimeId);
    }
}

void WaylandCompositor::setClipboardCallback(ClipboardCallback cb) {
    std::lock_guard<std::mutex> lk(impl_->stateMutex);
    impl_->clipboardCb = std::move(cb);
}

void WaylandCompositor::setClipboardImageCallback(ClipboardImageCallback cb) {
    std::lock_guard<std::mutex> lk(impl_->stateMutex);
    impl_->clipboardImageCb = std::move(cb);
}

} // namespace pocketlx
