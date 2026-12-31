#include "ime_clipboard_bridge.h"

#include <android/log.h>
#include <errno.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_ImeClip", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PocketLX_ImeClip", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_ImeClip", __VA_ARGS__)

namespace pocketlx {

namespace {

constexpr size_t kMaxPayloadBytes = 16u * 1024u * 1024u;
constexpr size_t kMaxInBufBytes = kMaxPayloadBytes + sizeof(PlxClipHdr);
constexpr size_t kMaxClientOutBytes = 32u * 1024u * 1024u;
constexpr size_t kMaxPendingBroadcasts = 2048u;

enum class ClientKind {
    IME,
    CLIP
};

struct OutChunk {
    std::vector<uint8_t> data;
    size_t sent = 0;
};

struct BridgeClient {
    int fd = -1;
    ClientKind kind = ClientKind::IME;
    std::vector<uint8_t> inBuf;
    std::deque<OutChunk> outQueue;
    size_t outQueueBytes = 0;
};

struct OutgoingBroadcast {
    ClientKind target;
    std::vector<uint8_t> data;
};

std::string normalizeRuntimeDir(std::string dir) {
    while (dir.size() > 1 && dir.back() == '/') {
        dir.pop_back();
    }
    if (dir.empty()) return ".";
    return dir;
}

int bindUnixStreamSocket(const std::string& path) {
    if (path.empty()) return -1;
    struct sockaddr_un addr{};
    if (path.size() >= sizeof(addr.sun_path)) {
        LOGE("Socket path too long: %s", path.c_str());
        return -1;
    }

    ::unlink(path.c_str());
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        LOGE("socket(%s) failed: %s", path.c_str(), strerror(errno));
        return -1;
    }

    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path, path.c_str(), sizeof(addr.sun_path) - 1);
    if (::bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        LOGE("bind(%s) failed: %s", path.c_str(), strerror(errno));
        ::close(fd);
        return -1;
    }
    ::chmod(path.c_str(), 0666);
    if (::listen(fd, 16) != 0) {
        LOGE("listen(%s) failed: %s", path.c_str(), strerror(errno));
        ::close(fd);
        ::unlink(path.c_str());
        return -1;
    }
    return fd;
}

} // namespace

struct ImeClipboardBridge::Impl {
    std::string runtimeDir;
    std::string imeSocketPath;
    std::string clipSocketPath;

    int epollFd = -1;
    int wakeFd = -1;
    int imeListenFd = -1;
    int clipListenFd = -1;

    std::atomic<bool> running{false};
    std::thread loopThread;

    std::mutex outMutex;
    std::deque<OutgoingBroadcast> pendingBroadcasts;

    std::mutex cbMutex;
    ClipboardCallback clipboardCb;
    ClipboardImageCallback clipboardImageCb;

    std::unordered_map<int, BridgeClient> clients;

    explicit Impl(std::string dir)
        : runtimeDir(normalizeRuntimeDir(std::move(dir))) {
        if (runtimeDir == "/") {
            imeSocketPath = "/.pocketlx_ime";
            clipSocketPath = "/.pocketlx_clip";
        } else {
            imeSocketPath = runtimeDir + "/.pocketlx_ime";
            clipSocketPath = runtimeDir + "/.pocketlx_clip";
        }
    }

    void wakeLoop() {
        if (wakeFd >= 0) {
            uint64_t one = 1;
            ssize_t wn = ::write(wakeFd, &one, sizeof(one));
            (void)wn;
        }
    }

    void enqueueBroadcast(ClientKind target, std::vector<uint8_t> packet) {
        if (!running.load(std::memory_order_acquire)) return;
        {
            std::lock_guard<std::mutex> lk(outMutex);
            if (pendingBroadcasts.size() >= kMaxPendingBroadcasts) {
                pendingBroadcasts.pop_front();
            }
            pendingBroadcasts.push_back(OutgoingBroadcast{target, std::move(packet)});
        }
        wakeLoop();
    }

    void updateClientEpoll(const BridgeClient& cl) {
        if (epollFd < 0 || cl.fd < 0) return;
        struct epoll_event ev{};
        ev.events = EPOLLIN | EPOLLRDHUP | (cl.outQueue.empty() ? 0u : EPOLLOUT);
        ev.data.fd = cl.fd;
        epoll_ctl(epollFd, EPOLL_CTL_MOD, cl.fd, &ev);
    }

    void removeClient(int fd) {
        auto it = clients.find(fd);
        if (it == clients.end()) return;
        if (epollFd >= 0) {
            epoll_ctl(epollFd, EPOLL_CTL_DEL, fd, nullptr);
        }
        ::close(fd);
        clients.erase(it);
    }

    void acceptClients(int listenFd, ClientKind kind) {
        for (;;) {
            int cfd = ::accept4(listenFd, nullptr, nullptr, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (cfd < 0) {
                if (errno == EINTR) continue;
                break;
            }
            BridgeClient cl{};
            cl.fd = cfd;
            cl.kind = kind;
            struct epoll_event ev{};
            ev.events = EPOLLIN | EPOLLRDHUP;
            ev.data.fd = cfd;
            if (epoll_ctl(epollFd, EPOLL_CTL_ADD, cfd, &ev) != 0) {
                ::close(cfd);
                continue;
            }
            clients.emplace(cfd, std::move(cl));
            LOGI("%s bridge client connected fd=%d",
                 (kind == ClientKind::IME ? "IME" : "Clipboard"), cfd);
        }
    }

    bool flushClientOut(BridgeClient& cl) {
        while (!cl.outQueue.empty()) {
            OutChunk& chunk = cl.outQueue.front();
            const size_t rem = chunk.data.size() - chunk.sent;
            ssize_t n = ::send(cl.fd, chunk.data.data() + chunk.sent, rem,
                               MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return true;
                return false;
            }
            if (n == 0) return false;
            chunk.sent += static_cast<size_t>(n);
            cl.outQueueBytes -= static_cast<size_t>(n);
            if (chunk.sent >= chunk.data.size()) {
                cl.outQueue.pop_front();
            }
        }
        return true;
    }

    bool handleClientRead(BridgeClient& cl) {
        uint8_t buf[16384];
        for (;;) {
            ssize_t n = ::recv(cl.fd, buf, sizeof(buf), MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                return false;
            }
            if (n == 0) {
                return false;
            }

            if (cl.kind == ClientKind::IME) {
                // Host -> guest channel; ignore unexpected inbound bytes without unbounded buffering.
                continue;
            }

            if (cl.inBuf.size() + static_cast<size_t>(n) > kMaxInBufBytes) {
                LOGW("Clipboard client exceeded max buffer size; dropping fd=%d", cl.fd);
                return false;
            }
            cl.inBuf.insert(cl.inBuf.end(), buf, buf + n);
        }

        if (cl.kind == ClientKind::CLIP) {
            while (cl.inBuf.size() >= sizeof(PlxClipHdr)) {
                PlxClipHdr hdr{};
                std::memcpy(&hdr, cl.inBuf.data(), sizeof(PlxClipHdr));
                if (hdr.magic != kPlxClipMagic || hdr.len > kMaxPayloadBytes) {
                    LOGW("Invalid PlxClipHdr magic=0x%08x len=%u; dropping fd=%d",
                         hdr.magic, hdr.len, cl.fd);
                    return false;
                }
                const size_t total = sizeof(PlxClipHdr) + static_cast<size_t>(hdr.len);
                if (cl.inBuf.size() < total) {
                    break;
                }

                if (hdr.origin == static_cast<uint32_t>(PlxClipOrigin::GUEST_TO_HOST)) {
                    const uint8_t* payload = cl.inBuf.data() + sizeof(PlxClipHdr);
                    if (hdr.reserved == static_cast<uint32_t>(PlxClipMime::TEXT_UTF8)) {
                        std::string text(reinterpret_cast<const char*>(payload),
                                         static_cast<size_t>(hdr.len));
                        ClipboardCallback cb;
                        {
                            std::lock_guard<std::mutex> clk(cbMutex);
                            cb = clipboardCb;
                        }
                        if (cb) {
                            cb(text);
                        }
                    } else {
                        ClipboardImageCallback icb;
                        {
                            std::lock_guard<std::mutex> clk(cbMutex);
                            icb = clipboardImageCb;
                        }
                        if (icb) {
                            icb(payload, static_cast<size_t>(hdr.len), hdr.reserved);
                        }
                    }
                }
                cl.inBuf.erase(cl.inBuf.begin(), cl.inBuf.begin() + static_cast<std::ptrdiff_t>(total));
            }
        }
        return true;
    }

    void dispatchPendingBroadcasts() {
        std::deque<OutgoingBroadcast> batch;
        {
            std::lock_guard<std::mutex> lk(outMutex);
            batch.swap(pendingBroadcasts);
        }
        if (batch.empty()) return;

        std::vector<int> deadFds;
        while (!batch.empty()) {
            OutgoingBroadcast item = std::move(batch.front());
            batch.pop_front();
            for (auto& [fd, cl] : clients) {
                if (cl.kind != item.target) continue;
                if (cl.outQueueBytes + item.data.size() > kMaxClientOutBytes) {
                    deadFds.push_back(fd);
                    continue;
                }
                cl.outQueueBytes += item.data.size();
                cl.outQueue.push_back(OutChunk{item.data, 0});
            }
        }

        for (int fd : deadFds) {
            removeClient(fd);
        }
        deadFds.clear();

        for (auto& [fd, cl] : clients) {
            if (!cl.outQueue.empty()) {
                if (!flushClientOut(cl)) {
                    deadFds.push_back(fd);
                } else {
                    updateClientEpoll(cl);
                }
            }
        }
        for (int fd : deadFds) {
            removeClient(fd);
        }
    }

    void runLoop() {
        struct epoll_event events[32];
        while (running.load(std::memory_order_acquire)) {
            int n = ::epoll_wait(epollFd, events, 32, 100);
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
                } else if (fd == imeListenFd) {
                    acceptClients(imeListenFd, ClientKind::IME);
                } else if (fd == clipListenFd) {
                    acceptClients(clipListenFd, ClientKind::CLIP);
                } else {
                    auto it = clients.find(fd);
                    if (it == clients.end()) continue;
                    if (evMask & (EPOLLERR | EPOLLHUP | EPOLLRDHUP)) {
                        removeClient(fd);
                        continue;
                    }
                    if (evMask & EPOLLIN) {
                        if (!handleClientRead(it->second)) {
                            removeClient(fd);
                            continue;
                        }
                    }
                    if (evMask & EPOLLOUT) {
                        if (!flushClientOut(it->second)) {
                            removeClient(fd);
                            continue;
                        }
                        updateClientEpoll(it->second);
                    }
                }
            }

            dispatchPendingBroadcasts();
        }
    }
};

ImeClipboardBridge::ImeClipboardBridge(std::string runtimeDir)
    : impl_(std::make_unique<Impl>(std::move(runtimeDir))) {}

ImeClipboardBridge::~ImeClipboardBridge() {
    stop();
}

std::string ImeClipboardBridge::runtimeDirFromWaylandSocket(const std::string& waylandSocketPath) {
    if (waylandSocketPath.empty()) return ".";
    const size_t slash = waylandSocketPath.find_last_of('/');
    if (slash == std::string::npos) return ".";
    if (slash == 0) return "/";
    return waylandSocketPath.substr(0, slash);
}

bool ImeClipboardBridge::start() {
    if (impl_->running.load(std::memory_order_acquire)) return true;

    impl_->wakeFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    impl_->epollFd = ::epoll_create1(EPOLL_CLOEXEC);
    if (impl_->wakeFd < 0 || impl_->epollFd < 0) {
        LOGE("ImeClipboardBridge epoll/eventfd failed: %s", strerror(errno));
        stop();
        return false;
    }

    impl_->imeListenFd = bindUnixStreamSocket(impl_->imeSocketPath);
    impl_->clipListenFd = bindUnixStreamSocket(impl_->clipSocketPath);
    if (impl_->imeListenFd < 0 || impl_->clipListenFd < 0) {
        stop();
        return false;
    }

    auto addListen = [this](int fd) {
        struct epoll_event ev{};
        ev.events = EPOLLIN;
        ev.data.fd = fd;
        return epoll_ctl(impl_->epollFd, EPOLL_CTL_ADD, fd, &ev) == 0;
    };

    if (!addListen(impl_->wakeFd) || !addListen(impl_->imeListenFd) || !addListen(impl_->clipListenFd)) {
        LOGE("ImeClipboardBridge epoll_ctl add failed: %s", strerror(errno));
        stop();
        return false;
    }

    impl_->running.store(true, std::memory_order_release);
    impl_->loopThread = std::thread([this]() { impl_->runLoop(); });
    LOGI("ImeClipboardBridge listening on %s and %s",
         impl_->imeSocketPath.c_str(), impl_->clipSocketPath.c_str());
    return true;
}

void ImeClipboardBridge::stop() {
    if (impl_->running.exchange(false, std::memory_order_acq_rel)) {
        impl_->wakeLoop();
        if (impl_->loopThread.joinable()) {
            impl_->loopThread.join();
        }
    }

    {
        std::lock_guard<std::mutex> lk(impl_->outMutex);
        impl_->pendingBroadcasts.clear();
    }

    for (auto& [fd, _] : impl_->clients) {
        if (fd >= 0) ::close(fd);
    }
    impl_->clients.clear();

    if (impl_->imeListenFd >= 0) {
        ::close(impl_->imeListenFd);
        impl_->imeListenFd = -1;
    }
    if (impl_->clipListenFd >= 0) {
        ::close(impl_->clipListenFd);
        impl_->clipListenFd = -1;
    }
    if (impl_->epollFd >= 0) {
        ::close(impl_->epollFd);
        impl_->epollFd = -1;
    }
    if (impl_->wakeFd >= 0) {
        ::close(impl_->wakeFd);
        impl_->wakeFd = -1;
    }

    ::unlink(impl_->imeSocketPath.c_str());
    ::unlink(impl_->clipSocketPath.c_str());
}

const std::string& ImeClipboardBridge::imeSocketPath() const {
    return impl_->imeSocketPath;
}

const std::string& ImeClipboardBridge::clipSocketPath() const {
    return impl_->clipSocketPath;
}

void ImeClipboardBridge::sendPreedit(const std::string& text, int32_t cursorBegin, int32_t cursorEnd) {
    if (text.size() > kMaxPayloadBytes) return;
    PlxImeHdr hdr{};
    hdr.magic = kPlxImeMagic;
    hdr.type = static_cast<uint16_t>(PlxImeType::PREEDIT);
    hdr.flags = 0;
    hdr.cursor_begin = cursorBegin;
    hdr.cursor_end = cursorEnd;
    hdr.len = static_cast<uint32_t>(text.size());

    std::vector<uint8_t> pkt(sizeof(PlxImeHdr) + text.size());
    std::memcpy(pkt.data(), &hdr, sizeof(PlxImeHdr));
    if (!text.empty()) {
        std::memcpy(pkt.data() + sizeof(PlxImeHdr), text.data(), text.size());
    }
    impl_->enqueueBroadcast(ClientKind::IME, std::move(pkt));
}

void ImeClipboardBridge::sendCommit(const std::string& text) {
    if (text.size() > kMaxPayloadBytes) return;
    PlxImeHdr hdr{};
    hdr.magic = kPlxImeMagic;
    hdr.type = static_cast<uint16_t>(PlxImeType::COMMIT);
    hdr.flags = 0;
    hdr.cursor_begin = 0;
    hdr.cursor_end = 0;
    hdr.len = static_cast<uint32_t>(text.size());

    std::vector<uint8_t> pkt(sizeof(PlxImeHdr) + text.size());
    std::memcpy(pkt.data(), &hdr, sizeof(PlxImeHdr));
    if (!text.empty()) {
        std::memcpy(pkt.data() + sizeof(PlxImeHdr), text.data(), text.size());
    }
    impl_->enqueueBroadcast(ClientKind::IME, std::move(pkt));
}

void ImeClipboardBridge::sendKeyAction(int32_t keycode, bool pressed, uint16_t modifiers) {
    PlxImeHdr hdr{};
    hdr.magic = kPlxImeMagic;
    hdr.type = static_cast<uint16_t>(PlxImeType::KEY_ACTION);
    hdr.flags = modifiers;
    hdr.cursor_begin = keycode;
    hdr.cursor_end = pressed ? 1 : 0;
    hdr.len = 0;

    std::vector<uint8_t> pkt(sizeof(PlxImeHdr));
    std::memcpy(pkt.data(), &hdr, sizeof(PlxImeHdr));
    impl_->enqueueBroadcast(ClientKind::IME, std::move(pkt));
}

void ImeClipboardBridge::sendHostClipboard(const std::string& text) {
    if (text.size() > kMaxPayloadBytes) return;
    PlxClipHdr hdr{};
    hdr.magic = kPlxClipMagic;
    hdr.origin = static_cast<uint32_t>(PlxClipOrigin::HOST_TO_GUEST);
    hdr.len = static_cast<uint32_t>(text.size());
    hdr.reserved = 0;

    std::vector<uint8_t> pkt(sizeof(PlxClipHdr) + text.size());
    std::memcpy(pkt.data(), &hdr, sizeof(PlxClipHdr));
    if (!text.empty()) {
        std::memcpy(pkt.data() + sizeof(PlxClipHdr), text.data(), text.size());
    }
    impl_->enqueueBroadcast(ClientKind::CLIP, std::move(pkt));
}

void ImeClipboardBridge::sendHostClipboardImage(const uint8_t* data, size_t len, uint32_t mimeId) {
    if (!data || len == 0 || len > kMaxPayloadBytes) return;
    if (mimeId == static_cast<uint32_t>(PlxClipMime::TEXT_UTF8)) return;
    PlxClipHdr hdr{};
    hdr.magic = kPlxClipMagic;
    hdr.origin = static_cast<uint32_t>(PlxClipOrigin::HOST_TO_GUEST);
    hdr.len = static_cast<uint32_t>(len);
    hdr.reserved = mimeId;

    std::vector<uint8_t> pkt(sizeof(PlxClipHdr) + len);
    std::memcpy(pkt.data(), &hdr, sizeof(PlxClipHdr));
    std::memcpy(pkt.data() + sizeof(PlxClipHdr), data, len);
    impl_->enqueueBroadcast(ClientKind::CLIP, std::move(pkt));
}

void ImeClipboardBridge::setClipboardCallback(ClipboardCallback cb) {
    std::lock_guard<std::mutex> lk(impl_->cbMutex);
    impl_->clipboardCb = std::move(cb);
}

void ImeClipboardBridge::setClipboardImageCallback(ClipboardImageCallback cb) {
    std::lock_guard<std::mutex> lk(impl_->cbMutex);
    impl_->clipboardImageCb = std::move(cb);
}

} // namespace pocketlx
