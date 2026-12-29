#include "wayland_wire.h"

#include <errno.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cstring>

namespace pocketlx::wl {

namespace {
constexpr size_t kMaxInBufBytes = 2u * 1024u * 1024u;
constexpr size_t kMaxOutQueueChunks = 4096u;
constexpr size_t kMaxPendingFds = 128u;
} // namespace

WireConnection::WireConnection(int fd) : fd_(fd) {}

WireConnection::~WireConnection() {
    closeConn();
}

void WireConnection::closeConn() {
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
    closed_ = true;
    for (int f : inFds_) {
        if (f >= 0) ::close(f);
    }
    inFds_.clear();
    for (auto& ch : outQueue_) {
        if (!ch.fdsSent) {
            for (int f : ch.fds) {
                if (f >= 0) ::close(f);
            }
        }
    }
    outQueue_.clear();
}

bool WireConnection::recvMore() {
    if (closed_ || fd_ < 0) return false;

    uint8_t buf[16384];
    char cmsgBuf[CMSG_SPACE(sizeof(int) * 32)]{};

    for (;;) {
        struct iovec iov{};
        iov.iov_base = buf;
        iov.iov_len = sizeof(buf);

        struct msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsgBuf;
        msg.msg_controllen = sizeof(cmsgBuf);

        ssize_t n = ::recvmsg(fd_, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            closed_ = true;
            return false;
        }
        if (n == 0) {
            closed_ = true;
            return false;
        }

        if (inBuf_.size() + static_cast<size_t>(n) > kMaxInBufBytes) {
            closed_ = true;
            return false;
        }
        inBuf_.insert(inBuf_.end(), buf, buf + n);

        for (struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
            if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                size_t dataLen = cmsg->cmsg_len - CMSG_LEN(0);
                size_t count = dataLen / sizeof(int);
                const int* fds = reinterpret_cast<const int*>(CMSG_DATA(cmsg));
                for (size_t i = 0; i < count; ++i) {
                    if (inFds_.size() < kMaxPendingFds) {
                        inFds_.push_back(fds[i]);
                    } else if (fds[i] >= 0) {
                        ::close(fds[i]);
                    }
                }
            }
        }
    }
    return true;
}

bool WireConnection::nextMessage(uint32_t& outObjectId, uint16_t& outOpcode, std::vector<uint8_t>& outPayload) {
    if (inBuf_.size() < 8) return false;
    uint32_t hdr[2];
    std::memcpy(hdr, inBuf_.data(), 8);
    uint32_t objId = hdr[0];
    uint32_t sizeAndOp = hdr[1];
    uint32_t msgSize = sizeAndOp >> 16;
    uint16_t opcode = static_cast<uint16_t>(sizeAndOp & 0xFFFFu);

    if (msgSize < 8 || msgSize > 65536 || (msgSize & 3u) != 0) {
        closed_ = true;
        return false;
    }
    if (inBuf_.size() < msgSize) {
        return false;
    }

    outObjectId = objId;
    outOpcode = opcode;
    outPayload.assign(inBuf_.begin() + 8, inBuf_.begin() + msgSize);
    inBuf_.erase(inBuf_.begin(), inBuf_.begin() + msgSize);
    return true;
}

void WireConnection::enqueue(MsgWriter& msg) {
    if (closed_) {
        for (int f : msg.fds()) {
            if (f >= 0) ::close(f);
        }
        return;
    }
    msg.finalize();
    if (outQueue_.size() >= kMaxOutQueueChunks) {
        for (int f : msg.fds()) {
            if (f >= 0) ::close(f);
        }
        return;
    }
    OutChunk ch;
    ch.data = msg.bytes();
    ch.fds = msg.fds();
    outQueue_.push_back(std::move(ch));
}

bool WireConnection::flushOut() {
    if (closed_ || fd_ < 0) return false;

    while (!outQueue_.empty()) {
        OutChunk& ch = outQueue_.front();
        struct iovec iov{};
        iov.iov_base = ch.data.data() + ch.sent;
        iov.iov_len = ch.data.size() - ch.sent;

        struct msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;

        std::vector<char> cmsgBuf;
        if (!ch.fdsSent && !ch.fds.empty()) {
            size_t fdBytes = ch.fds.size() * sizeof(int);
            cmsgBuf.resize(CMSG_SPACE(fdBytes), 0);
            msg.msg_control = cmsgBuf.data();
            msg.msg_controllen = static_cast<socklen_t>(cmsgBuf.size());
            struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
            cmsg->cmsg_level = SOL_SOCKET;
            cmsg->cmsg_type = SCM_RIGHTS;
            cmsg->cmsg_len = CMSG_LEN(fdBytes);
            std::memcpy(CMSG_DATA(cmsg), ch.fds.data(), fdBytes);
        }

        ssize_t n = ::sendmsg(fd_, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) return true;
            closed_ = true;
            return false;
        }
        if (!ch.fdsSent && !ch.fds.empty()) {
            ch.fdsSent = true;
            for (int f : ch.fds) {
                if (f >= 0) ::close(f);
            }
            ch.fds.clear();
        }
        ch.sent += static_cast<size_t>(n);
        if (ch.sent >= ch.data.size()) {
            outQueue_.pop_front();
        }
    }
    return true;
}

bool WireConnection::hasPendingOut() const {
    return !outQueue_.empty();
}

} // namespace pocketlx::wl
