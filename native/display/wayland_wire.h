#pragma once

#include <cstdint>
#include <cstring>
#include <deque>
#include <string>
#include <vector>

namespace pocketlx::wl {

inline int32_t fixedFromDouble(double v) {
    return static_cast<int32_t>(v * 256.0);
}

inline double fixedToDouble(int32_t f) {
    return static_cast<double>(f) / 256.0;
}

class MsgReader {
public:
    MsgReader(const uint8_t* data, size_t size, std::deque<int>& fds)
        : data_(data), size_(size), fds_(fds) {}

    bool readU32(uint32_t& out) {
        if (pos_ + 4 > size_) return false;
        std::memcpy(&out, data_ + pos_, 4);
        pos_ += 4;
        return true;
    }

    bool readI32(int32_t& out) {
        if (pos_ + 4 > size_) return false;
        std::memcpy(&out, data_ + pos_, 4);
        pos_ += 4;
        return true;
    }

    bool readFixed(double& out) {
        int32_t raw = 0;
        if (!readI32(raw)) return false;
        out = fixedToDouble(raw);
        return true;
    }

    bool readString(std::string& out) {
        uint32_t len = 0;
        if (!readU32(len)) return false;
        if (len == 0) {
            out.clear();
            return true;
        }
        size_t padded = (static_cast<size_t>(len) + 3u) & ~size_t(3u);
        if (padded > size_ - pos_) return false;
        out.assign(reinterpret_cast<const char*>(data_ + pos_), len > 0 ? len - 1 : 0);
        pos_ += padded;
        return true;
    }

    bool readArray(std::vector<uint8_t>& out) {
        uint32_t len = 0;
        if (!readU32(len)) return false;
        size_t padded = (static_cast<size_t>(len) + 3u) & ~size_t(3u);
        if (padded > size_ - pos_) return false;
        out.assign(data_ + pos_, data_ + pos_ + len);
        pos_ += padded;
        return true;
    }

    bool readFd(int& outFd) {
        if (fds_.empty()) return false;
        outFd = fds_.front();
        fds_.pop_front();
        return true;
    }

    size_t remaining() const { return size_ - pos_; }

private:
    const uint8_t* data_;
    size_t size_;
    size_t pos_ = 0;
    std::deque<int>& fds_;
};

class MsgWriter {
public:
    explicit MsgWriter(uint32_t objectId, uint16_t opcode)
        : objectId_(objectId), opcode_(opcode) {
        buf_.resize(8, 0);
    }

    void writeU32(uint32_t v) {
        const size_t off = buf_.size();
        buf_.resize(off + 4);
        std::memcpy(buf_.data() + off, &v, 4);
    }

    void writeI32(int32_t v) {
        const size_t off = buf_.size();
        buf_.resize(off + 4);
        std::memcpy(buf_.data() + off, &v, 4);
    }

    void writeFixed(double v) {
        writeI32(fixedFromDouble(v));
    }

    void writeString(const std::string& s) {
        uint32_t len = static_cast<uint32_t>(s.size() + 1);
        writeU32(len);
        size_t padded = (static_cast<size_t>(len) + 3u) & ~size_t(3u);
        const size_t off = buf_.size();
        buf_.resize(off + padded, 0);
        std::memcpy(buf_.data() + off, s.data(), s.size());
    }

    void writeArray(const void* data, size_t len) {
        writeU32(static_cast<uint32_t>(len));
        if (len == 0) return;
        size_t padded = (len + 3u) & ~size_t(3u);
        const size_t off = buf_.size();
        buf_.resize(off + padded, 0);
        std::memcpy(buf_.data() + off, data, len);
    }

    void writeFd(int fd) {
        fds_.push_back(fd);
    }

    void finalize() {
        uint32_t sz = static_cast<uint32_t>(buf_.size());
        uint32_t hdr[2] = {objectId_, (sz << 16) | static_cast<uint32_t>(opcode_)};
        std::memcpy(buf_.data(), hdr, 8);
    }

    const std::vector<uint8_t>& bytes() const { return buf_; }
    const std::vector<int>& fds() const { return fds_; }

private:
    uint32_t objectId_;
    uint16_t opcode_;
    std::vector<uint8_t> buf_;
    std::vector<int> fds_;
};

class WireConnection {
public:
    explicit WireConnection(int fd);
    ~WireConnection();

    WireConnection(const WireConnection&) = delete;
    WireConnection& operator=(const WireConnection&) = delete;

    int fd() const { return fd_; }
    bool isClosed() const { return closed_; }

    // Reads available bytes + SCM_RIGHTS FDs from non-blocking socket.
    // Returns false if EOF or fatal error.
    bool recvMore();

    // Attempts to extract next complete Wayland message.
    // Returns true if a message was extracted into outObjectId/outOpcode/outPayload.
    bool nextMessage(uint32_t& outObjectId, uint16_t& outOpcode, std::vector<uint8_t>& outPayload);

    std::deque<int>& incomingFds() { return inFds_; }

    // Queues an outgoing event message (duplicates or takes ownership? duplicates FDs or consumes caller-owned FDs).
    // Note: MsgWriter fds are sent immediately or queued; caller should pass dup'd FDs which WireConnection closes after send.
    void enqueue(MsgWriter& msg);
    bool flushOut();
    bool hasPendingOut() const;

    void closeConn();

private:
    struct OutChunk {
        std::vector<uint8_t> data;
        size_t sent = 0;
        std::vector<int> fds;
        bool fdsSent = false;
    };

    int fd_ = -1;
    bool closed_ = false;
    std::vector<uint8_t> inBuf_;
    std::deque<int> inFds_;
    std::deque<OutChunk> outQueue_;
};

} // namespace pocketlx::wl
