#include "pulse_audio_server.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <map>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "PocketLX_Audio", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  "PocketLX_Audio", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_Audio", __VA_ARGS__)

namespace pocketlx {

namespace {

constexpr uint32_t kPaControlChannel = 0xFFFFFFFFu;
constexpr uint32_t kPaInvalidIndex   = 0xFFFFFFFFu;
constexpr uint32_t kPaVolumeNorm     = 0x10000u;
constexpr uint32_t kPaProtocolMax    = 29u; // Disable memfd/srbchannel/SHM for simple socket PCM.

// PA_SAMPLE_*
enum PaSampleFormat : uint8_t {
    PA_SAMPLE_U8        = 0,
    PA_SAMPLE_ALAW      = 1,
    PA_SAMPLE_ULAW      = 2,
    PA_SAMPLE_S16LE     = 3,
    PA_SAMPLE_S16BE     = 4,
    PA_SAMPLE_FLOAT32LE = 5,
    PA_SAMPLE_FLOAT32BE = 6,
    PA_SAMPLE_S32LE     = 7,
    PA_SAMPLE_S32BE     = 8,
    PA_SAMPLE_S24LE     = 9,
    PA_SAMPLE_S24BE     = 10,
    PA_SAMPLE_S24_32LE  = 11,
    PA_SAMPLE_S24_32BE  = 12,
};

// PA_COMMAND_* (upstream src/pulsecore/native-common.h)
enum PaCommand : uint32_t {
    PA_COMMAND_ERROR = 0,
    PA_COMMAND_TIMEOUT = 1,
    PA_COMMAND_REPLY = 2,
    PA_COMMAND_CREATE_PLAYBACK_STREAM = 3,
    PA_COMMAND_DELETE_PLAYBACK_STREAM = 4,
    PA_COMMAND_CREATE_RECORD_STREAM = 5,
    PA_COMMAND_DELETE_RECORD_STREAM = 6,
    PA_COMMAND_EXIT = 7,
    PA_COMMAND_AUTH = 8,
    PA_COMMAND_SET_CLIENT_NAME = 9,
    PA_COMMAND_LOOKUP_SINK = 10,
    PA_COMMAND_LOOKUP_SOURCE = 11,
    PA_COMMAND_DRAIN_PLAYBACK_STREAM = 12,
    PA_COMMAND_STAT = 13,
    PA_COMMAND_GET_PLAYBACK_LATENCY = 14,
    PA_COMMAND_GET_SERVER_INFO = 20,
    PA_COMMAND_GET_SINK_INFO = 21,
    PA_COMMAND_GET_SINK_INFO_LIST = 22,
    PA_COMMAND_GET_SOURCE_INFO = 23,
    PA_COMMAND_GET_SOURCE_INFO_LIST = 24,
    PA_COMMAND_GET_MODULE_INFO = 25,
    PA_COMMAND_GET_MODULE_INFO_LIST = 26,
    PA_COMMAND_GET_CLIENT_INFO = 27,
    PA_COMMAND_GET_CLIENT_INFO_LIST = 28,
    PA_COMMAND_GET_SINK_INPUT_INFO = 29,
    PA_COMMAND_GET_SINK_INPUT_INFO_LIST = 30,
    PA_COMMAND_GET_SOURCE_OUTPUT_INFO = 31,
    PA_COMMAND_GET_SOURCE_OUTPUT_INFO_LIST = 32,
    PA_COMMAND_GET_SAMPLE_INFO_LIST = 34,
    PA_COMMAND_SUBSCRIBE = 35,
    PA_COMMAND_SET_SINK_VOLUME = 36,
    PA_COMMAND_SET_SINK_INPUT_VOLUME = 37,
    PA_COMMAND_SET_SOURCE_VOLUME = 38,
    PA_COMMAND_SET_SINK_MUTE = 39,
    PA_COMMAND_SET_SOURCE_MUTE = 40,
    PA_COMMAND_CORK_PLAYBACK_STREAM = 41,
    PA_COMMAND_FLUSH_PLAYBACK_STREAM = 42,
    PA_COMMAND_TRIGGER_PLAYBACK_STREAM = 43,
    PA_COMMAND_SET_DEFAULT_SINK = 44,
    PA_COMMAND_SET_DEFAULT_SOURCE = 45,
    PA_COMMAND_SET_PLAYBACK_STREAM_NAME = 46,
    PA_COMMAND_SET_RECORD_STREAM_NAME = 47,
    PA_COMMAND_GET_RECORD_LATENCY = 57,
    PA_COMMAND_CORK_RECORD_STREAM = 58,
    PA_COMMAND_FLUSH_RECORD_STREAM = 59,
    PA_COMMAND_PREBUF_PLAYBACK_STREAM = 60,
    PA_COMMAND_REQUEST = 61,
    PA_COMMAND_SET_SINK_INPUT_MUTE = 69,
    PA_COMMAND_SET_PLAYBACK_STREAM_BUFFER_ATTR = 72,
    PA_COMMAND_SET_RECORD_STREAM_BUFFER_ATTR = 73,
    PA_COMMAND_UPDATE_RECORD_STREAM_PROPLIST = 80,
    PA_COMMAND_UPDATE_PLAYBACK_STREAM_PROPLIST = 81,
    PA_COMMAND_UPDATE_CLIENT_PROPLIST = 82,
    PA_COMMAND_REMOVE_RECORD_STREAM_PROPLIST = 83,
    PA_COMMAND_REMOVE_PLAYBACK_STREAM_PROPLIST = 84,
    PA_COMMAND_REMOVE_CLIENT_PROPLIST = 85,
    PA_COMMAND_STARTED = 86,
    PA_COMMAND_GET_CARD_INFO_LIST = 89,
    PA_COMMAND_SET_SOURCE_OUTPUT_VOLUME = 97,
    PA_COMMAND_SET_SOURCE_OUTPUT_MUTE = 98,
};

enum PaErr : uint32_t {
    PA_ERR_COMMAND = 2,
    PA_ERR_NOENTITY = 5,
    PA_ERR_NOTSUPPORTED = 19,
};

enum PaTag : uint8_t {
    PA_TAG_STRING = 't',
    PA_TAG_STRING_NULL = 'N',
    PA_TAG_U32 = 'L',
    PA_TAG_U8 = 'B',
    PA_TAG_U64 = 'R',
    PA_TAG_S64 = 'r',
    PA_TAG_SAMPLE_SPEC = 'a',
    PA_TAG_ARBITRARY = 'x',
    PA_TAG_BOOLEAN_TRUE = '1',
    PA_TAG_BOOLEAN_FALSE = '0',
    PA_TAG_TIMEVAL = 'T',
    PA_TAG_USEC = 'U',
    PA_TAG_CHANNEL_MAP = 'm',
    PA_TAG_CVOLUME = 'v',
    PA_TAG_PROPLIST = 'P',
    PA_TAG_VOLUME = 'V',
    PA_TAG_FORMAT_INFO = 'f',
};

struct SampleSpec {
    uint8_t format = PA_SAMPLE_S16LE;
    uint8_t channels = 2;
    uint32_t rate = 48000;
};

struct ChannelMap {
    uint8_t channels = 2;
    uint8_t map[32] = {1, 2}; // PA_CHANNEL_POSITION_LEFT=1, RIGHT=2
};

struct CVolume {
    uint8_t channels = 2;
    uint32_t values[32] = {kPaVolumeNorm, kPaVolumeNorm};
};

static size_t sampleSizeBytes(uint8_t format) {
    switch (format) {
        case PA_SAMPLE_U8:
        case PA_SAMPLE_ALAW:
        case PA_SAMPLE_ULAW:
            return 1;
        case PA_SAMPLE_S16LE:
        case PA_SAMPLE_S16BE:
            return 2;
        case PA_SAMPLE_S24LE:
        case PA_SAMPLE_S24BE:
            return 3;
        case PA_SAMPLE_FLOAT32LE:
        case PA_SAMPLE_FLOAT32BE:
        case PA_SAMPLE_S32LE:
        case PA_SAMPLE_S32BE:
        case PA_SAMPLE_S24_32LE:
        case PA_SAMPLE_S24_32BE:
            return 4;
        default:
            return 2;
    }
}

static uint32_t readBe32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

static uint64_t readBe64(const uint8_t* p) {
    return (uint64_t(readBe32(p)) << 32) | uint64_t(readBe32(p + 4));
}

static void writeBe32(uint8_t* p, uint32_t v) {
    p[0] = uint8_t((v >> 24) & 0xFF);
    p[1] = uint8_t((v >> 16) & 0xFF);
    p[2] = uint8_t((v >> 8) & 0xFF);
    p[3] = uint8_t(v & 0xFF);
}

static bool writeAll(int fd, const uint8_t* data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = ::send(fd, data + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static bool readAll(int fd, uint8_t* data, size_t len, const std::atomic<bool>& running) {
    size_t got = 0;
    while (got < len) {
        if (!running.load()) return false;
        struct pollfd pfd{};
        pfd.fd = fd;
        pfd.events = POLLIN;
        int pr = ::poll(&pfd, 1, 200);
        if (pr == 0) continue;
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        ssize_t n = ::recv(fd, data + got, len - got, 0);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        got += static_cast<size_t>(n);
    }
    return true;
}

class TagWriter {
public:
    void putU32(uint32_t v) {
        buf_.push_back(PA_TAG_U32);
        appendBe32(v);
    }
    void putU8(uint8_t v) {
        buf_.push_back(PA_TAG_U8);
        buf_.push_back(v);
    }
    void putU64(uint64_t v) {
        buf_.push_back(PA_TAG_U64);
        appendBe64(v);
    }
    void putS64(int64_t v) {
        buf_.push_back(PA_TAG_S64);
        appendBe64(static_cast<uint64_t>(v));
    }
    void putUsec(uint64_t usec) {
        buf_.push_back(PA_TAG_USEC);
        appendBe64(usec);
    }
    void putTimeval(uint32_t sec, uint32_t usec) {
        buf_.push_back(PA_TAG_TIMEVAL);
        appendBe32(sec);
        appendBe32(usec);
    }
    void putBool(bool v) {
        buf_.push_back(v ? PA_TAG_BOOLEAN_TRUE : PA_TAG_BOOLEAN_FALSE);
    }
    void putString(const char* s) {
        if (!s) {
            buf_.push_back(PA_TAG_STRING_NULL);
            return;
        }
        buf_.push_back(PA_TAG_STRING);
        size_t len = std::strlen(s);
        buf_.insert(buf_.end(), s, s + len);
        buf_.push_back(0);
    }
    void putString(const std::string& s) { putString(s.c_str()); }
    void putSampleSpec(const SampleSpec& ss) {
        buf_.push_back(PA_TAG_SAMPLE_SPEC);
        buf_.push_back(ss.format);
        buf_.push_back(ss.channels);
        appendBe32(ss.rate);
    }
    void putChannelMap(const ChannelMap& cm) {
        buf_.push_back(PA_TAG_CHANNEL_MAP);
        buf_.push_back(cm.channels);
        for (uint8_t i = 0; i < cm.channels; ++i) {
            buf_.push_back(cm.map[i]);
        }
    }
    void putVolume(uint32_t v) {
        buf_.push_back(PA_TAG_VOLUME);
        appendBe32(v);
    }
    void putCVolume(const CVolume& cv) {
        buf_.push_back(PA_TAG_CVOLUME);
        buf_.push_back(cv.channels);
        for (uint8_t i = 0; i < cv.channels; ++i) {
            appendBe32(cv.values[i]);
        }
    }
    void putEmptyProplist() {
        buf_.push_back(PA_TAG_PROPLIST);
        buf_.push_back(PA_TAG_STRING_NULL);
    }
    void putPcmFormatInfo() {
        buf_.push_back(PA_TAG_FORMAT_INFO);
        putU8(1); // PA_ENCODING_PCM
        putEmptyProplist();
    }
    void beginCommand(uint32_t cmd, uint32_t tag) {
        putU32(cmd);
        putU32(tag);
    }
    void beginReply(uint32_t tag) {
        beginCommand(PA_COMMAND_REPLY, tag);
    }
    const std::vector<uint8_t>& data() const { return buf_; }

private:
    void appendBe32(uint32_t v) {
        buf_.push_back(uint8_t((v >> 24) & 0xFF));
        buf_.push_back(uint8_t((v >> 16) & 0xFF));
        buf_.push_back(uint8_t((v >> 8) & 0xFF));
        buf_.push_back(uint8_t(v & 0xFF));
    }
    void appendBe64(uint64_t v) {
        appendBe32(uint32_t(v >> 32));
        appendBe32(uint32_t(v & 0xFFFFFFFFu));
    }
    std::vector<uint8_t> buf_;
};

class TagReader {
public:
    TagReader(const uint8_t* data, size_t len) : data_(data), len_(len) {}

    bool eof() const { return pos_ >= len_; }

    bool getU32(uint32_t& out) {
        if (pos_ + 5 > len_ || data_[pos_] != PA_TAG_U32) return false;
        out = readBe32(data_ + pos_ + 1);
        pos_ += 5;
        return true;
    }
    bool getU8(uint8_t& out) {
        if (pos_ + 2 > len_ || data_[pos_] != PA_TAG_U8) return false;
        out = data_[pos_ + 1];
        pos_ += 2;
        return true;
    }
    bool getBool(bool& out) {
        if (pos_ + 1 > len_) return false;
        if (data_[pos_] == PA_TAG_BOOLEAN_TRUE) { out = true; ++pos_; return true; }
        if (data_[pos_] == PA_TAG_BOOLEAN_FALSE) { out = false; ++pos_; return true; }
        return false;
    }
    bool getString(std::string& out, bool& isNull) {
        if (pos_ + 1 > len_) return false;
        if (data_[pos_] == PA_TAG_STRING_NULL) {
            ++pos_;
            out.clear();
            isNull = true;
            return true;
        }
        if (data_[pos_] != PA_TAG_STRING) return false;
        ++pos_;
        const void* nul = std::memchr(data_ + pos_, 0, len_ - pos_);
        if (!nul) return false;
        const uint8_t* end = static_cast<const uint8_t*>(nul);
        out.assign(reinterpret_cast<const char*>(data_ + pos_), static_cast<size_t>(end - (data_ + pos_)));
        pos_ = static_cast<size_t>(end - data_) + 1;
        isNull = false;
        return true;
    }
    bool getArbitrary(std::vector<uint8_t>& out) {
        if (pos_ + 5 > len_ || data_[pos_] != PA_TAG_ARBITRARY) return false;
        uint32_t n = readBe32(data_ + pos_ + 1);
        if (pos_ + 5 + n > len_) return false;
        out.assign(data_ + pos_ + 5, data_ + pos_ + 5 + n);
        pos_ += 5 + n;
        return true;
    }
    bool getSampleSpec(SampleSpec& out) {
        if (pos_ + 7 > len_ || data_[pos_] != PA_TAG_SAMPLE_SPEC) return false;
        out.format = data_[pos_ + 1];
        out.channels = data_[pos_ + 2];
        out.rate = readBe32(data_ + pos_ + 3);
        pos_ += 7;
        return true;
    }
    bool getChannelMap(ChannelMap& out) {
        if (pos_ + 2 > len_ || data_[pos_] != PA_TAG_CHANNEL_MAP) return false;
        uint8_t ch = data_[pos_ + 1];
        if (ch > 32 || pos_ + 2 + ch > len_) return false;
        out.channels = ch;
        for (uint8_t i = 0; i < ch; ++i) out.map[i] = data_[pos_ + 2 + i];
        pos_ += 2 + ch;
        return true;
    }
    bool getCVolume(CVolume& out) {
        if (pos_ + 2 > len_ || data_[pos_] != PA_TAG_CVOLUME) return false;
        uint8_t ch = data_[pos_ + 1];
        if (ch > 32 || pos_ + 2 + size_t(ch) * 4 > len_) return false;
        out.channels = ch;
        for (uint8_t i = 0; i < ch; ++i) out.values[i] = readBe32(data_ + pos_ + 2 + size_t(i) * 4);
        pos_ += 2 + size_t(ch) * 4;
        return true;
    }
    bool getU64(uint64_t& out) {
        if (pos_ + 9 > len_ || data_[pos_] != PA_TAG_U64) return false;
        out = readBe64(data_ + pos_ + 1);
        pos_ += 9;
        return true;
    }
    bool getUsec(uint64_t& out) {
        if (pos_ + 9 > len_ || data_[pos_] != PA_TAG_USEC) return false;
        out = readBe64(data_ + pos_ + 1);
        pos_ += 9;
        return true;
    }

private:
    const uint8_t* data_;
    size_t len_;
    size_t pos_ = 0;
};

static int16_t decodeSampleToI16(const uint8_t* p, uint8_t format) {
    switch (format) {
        case PA_SAMPLE_U8:
            return static_cast<int16_t>((int(p[0]) - 128) << 8);
        case PA_SAMPLE_S16LE:
            return static_cast<int16_t>(uint16_t(p[0]) | (uint16_t(p[1]) << 8));
        case PA_SAMPLE_S16BE:
            return static_cast<int16_t>((uint16_t(p[0]) << 8) | uint16_t(p[1]));
        case PA_SAMPLE_FLOAT32LE: {
            float f = 0.0f;
            std::memcpy(&f, p, sizeof(float));
            if (f > 1.0f) f = 1.0f;
            if (f < -1.0f) f = -1.0f;
            return static_cast<int16_t>(std::lrintf(f * 32767.0f));
        }
        case PA_SAMPLE_FLOAT32BE: {
            uint8_t le[4] = {p[3], p[2], p[1], p[0]};
            float f = 0.0f;
            std::memcpy(&f, le, sizeof(float));
            if (f > 1.0f) f = 1.0f;
            if (f < -1.0f) f = -1.0f;
            return static_cast<int16_t>(std::lrintf(f * 32767.0f));
        }
        case PA_SAMPLE_S32LE: {
            int32_t v = static_cast<int32_t>(
                uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24));
            return static_cast<int16_t>(v >> 16);
        }
        case PA_SAMPLE_S24LE: {
            int32_t v = (int32_t(p[0]) << 8) | (int32_t(p[1]) << 16) | (int32_t(int8_t(p[2])) << 24);
            return static_cast<int16_t>(v >> 16);
        }
        case PA_SAMPLE_S24_32LE: {
            int32_t v = static_cast<int32_t>(
                uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24));
            return static_cast<int16_t>(v >> 8);
        }
        default:
            return 0;
    }
}

static uint32_t defaultChannelPos(uint8_t idx, uint8_t total) {
    if (total == 1) return 0; // PA_CHANNEL_POSITION_MONO
    if (idx == 0) return 1;   // LEFT
    if (idx == 1) return 2;   // RIGHT
    return 3 + (idx - 2);
}

static void initDefaultChannelMap(ChannelMap& cm, uint8_t ch) {
    cm.channels = std::clamp<uint8_t>(ch, 1, 32);
    for (uint8_t i = 0; i < cm.channels; ++i) {
        cm.map[i] = static_cast<uint8_t>(defaultChannelPos(i, cm.channels));
    }
}

static void getMonotonicTimeval(uint32_t& sec, uint32_t& usec) {
    struct timeval tv{};
    ::gettimeofday(&tv, nullptr);
    sec = static_cast<uint32_t>(tv.tv_sec);
    usec = static_cast<uint32_t>(tv.tv_usec);
}

} // namespace

struct PulseAudioServer::ClientSession {
    PulseAudioServer* owner = nullptr;
    int fd = -1;
    uint32_t clientId = 0;
    uint32_t version = kPaProtocolMax;
    std::atomic<bool> alive{true};
    std::mutex sendMutex;

    uint32_t sinkVolume = kPaVolumeNorm;
    bool sinkMuted = false;
    uint32_t sourceVolume = kPaVolumeNorm;
    bool sourceMuted = false;

    struct PlaybackStream {
        ClientSession* client = nullptr;
        uint32_t channel = 0;
        uint32_t streamIndex = 0;
        SampleSpec ss{};
        ChannelMap cm{};
        uint32_t maxlength = 4 * 1024 * 1024;
        uint32_t tlength = 16384;
        uint32_t prebuf = 4096;
        uint32_t minreq = 4096;
        uint32_t bytesPerFrame = 4;
        std::atomic<bool> corked{false};
        std::atomic<bool> muted{false};
        std::atomic<float> gain{1.0f};
        std::atomic<bool> active{true};
        std::atomic<int64_t> bytesWritten{0};
        std::atomic<int64_t> bytesConsumed{0};
        std::atomic<uint32_t> creditOwed{0};

        AAudioStream* aaudio = nullptr;
        std::mutex ringMutex;
        std::vector<int16_t> ring;
        size_t readPos = 0;
        size_t writePos = 0;
        size_t count = 0;
        uint32_t outChannels = 2;
        uint32_t outRate = 48000;

        ~PlaybackStream() {
            active.store(false);
            if (aaudio) {
                AAudioStream_requestStop(aaudio);
                AAudioStream_close(aaudio);
                aaudio = nullptr;
            }
        }
    };

    struct RecordStream {
        ClientSession* client = nullptr;
        uint32_t channel = 0;
        uint32_t streamIndex = 0;
        SampleSpec ss{};
        ChannelMap cm{};
        uint32_t maxlength = 1024 * 1024;
        uint32_t fragsize = 4096;
        std::atomic<bool> corked{false};
        std::atomic<bool> active{true};
        std::atomic<int64_t> bytesSent{0};
        std::thread worker;

        ~RecordStream() {
            active.store(false);
            if (worker.joinable()) worker.join();
        }
    };

    std::mutex streamsMutex;
    std::map<uint32_t, std::shared_ptr<PlaybackStream>> playbackStreams;
    std::map<uint32_t, std::shared_ptr<RecordStream>> recordStreams;
    uint32_t nextChannel = 0;

    bool sendPacket(uint32_t channel, const uint8_t* payload, size_t len) {
        if (!alive.load() || fd < 0) return false;
        uint8_t hdr[20]{};
        writeBe32(hdr + 0, static_cast<uint32_t>(len));
        writeBe32(hdr + 4, channel);
        writeBe32(hdr + 8, 0);
        writeBe32(hdr + 12, 0);
        writeBe32(hdr + 16, 0);
        std::lock_guard<std::mutex> lk(sendMutex);
        if (!alive.load() || fd < 0) return false;
        return writeAll(fd, hdr, sizeof(hdr)) && (len == 0 || writeAll(fd, payload, len));
    }

    bool sendTag(const TagWriter& w) {
        return sendPacket(kPaControlChannel, w.data().data(), w.data().size());
    }

    void sendSimpleReply(uint32_t tag) {
        TagWriter w;
        w.beginReply(tag);
        sendTag(w);
    }

    void sendError(uint32_t tag, uint32_t errCode) {
        TagWriter w;
        w.beginCommand(PA_COMMAND_ERROR, tag);
        w.putU32(errCode);
        sendTag(w);
    }

    void sendRequestBytes(uint32_t channel, uint32_t bytes) {
        if (bytes == 0) return;
        TagWriter w;
        w.beginCommand(PA_COMMAND_REQUEST, kPaInvalidIndex);
        w.putU32(channel);
        w.putU32(bytes);
        sendTag(w);
    }

    void sendStarted(uint32_t channel) {
        TagWriter w;
        w.beginCommand(PA_COMMAND_STARTED, kPaInvalidIndex);
        w.putU32(channel);
        sendTag(w);
    }

    void writeSinkInfo(TagWriter& w) const {
        SampleSpec ss{PA_SAMPLE_S16LE, 2, 48000};
        ChannelMap cm{};
        initDefaultChannelMap(cm, 2);
        CVolume cv{};
        cv.channels = 2;
        cv.values[0] = sinkVolume;
        cv.values[1] = sinkVolume;
        w.putU32(0); // index
        w.putString("pocketlx_speaker");
        w.putString("PocketLX Android Audio");
        w.putSampleSpec(ss);
        w.putChannelMap(cm);
        w.putU32(0); // owner_module
        w.putCVolume(cv);
        w.putBool(sinkMuted);
        w.putU32(1); // monitor_source index
        w.putString("pocketlx_speaker.monitor");
        w.putUsec(20000); // latency
        w.putString("pocketlx-aaudio");
        w.putU32(0x0004u | 0x0008u); // PA_SINK_HARDWARE | PA_SINK_LATENCY
        if (version >= 13) {
            w.putEmptyProplist();
            w.putUsec(20000); // configured_latency
        }
        if (version >= 15) {
            w.putVolume(kPaVolumeNorm); // base_volume
            w.putU32(0); // PA_SINK_RUNNING
            w.putU32(kPaVolumeNorm + 1); // n_volume_steps
            w.putU32(kPaInvalidIndex); // card
        }
        if (version >= 16) {
            w.putU32(0); // n_ports
            w.putString(nullptr); // active_port
        }
        if (version >= 21) {
            w.putU8(1); // n_formats
            w.putPcmFormatInfo();
        }
    }

    void writeSourceInfo(TagWriter& w) const {
        SampleSpec ss{PA_SAMPLE_S16LE, 1, 48000};
        ChannelMap cm{};
        initDefaultChannelMap(cm, 1);
        CVolume cv{};
        cv.channels = 1;
        cv.values[0] = sourceVolume;
        w.putU32(0); // index
        w.putString("pocketlx_mic");
        w.putString("PocketLX Android Microphone");
        w.putSampleSpec(ss);
        w.putChannelMap(cm);
        w.putU32(0); // owner_module
        w.putCVolume(cv);
        w.putBool(sourceMuted);
        w.putU32(kPaInvalidIndex); // monitor_of_sink
        w.putString(nullptr); // monitor_of_sink_name
        w.putUsec(20000); // latency
        w.putString("pocketlx-aaudio");
        w.putU32(0x0004u | 0x0008u); // PA_SOURCE_HARDWARE | PA_SOURCE_LATENCY
        if (version >= 13) {
            w.putEmptyProplist();
            w.putUsec(20000);
        }
        if (version >= 15) {
            w.putVolume(kPaVolumeNorm);
            w.putU32(0); // PA_SOURCE_RUNNING
            w.putU32(kPaVolumeNorm + 1);
            w.putU32(kPaInvalidIndex);
        }
        if (version >= 16) {
            w.putU32(0); // n_ports
            w.putString(nullptr); // active_port
        }
        if (version >= 22) {
            w.putU8(1); // n_formats
            w.putPcmFormatInfo();
        }
    }

    static aaudio_data_callback_result_t onPlaybackData(
            AAudioStream* /*stream*/, void* userData, void* audioData, int32_t numFrames) {
        auto* ps = static_cast<PlaybackStream*>(userData);
        auto* out = static_cast<int16_t*>(audioData);
        const size_t totalSamples = static_cast<size_t>(numFrames) * ps->outChannels;

        if (!ps->active.load() || ps->corked.load() || ps->muted.load() ||
            !ps->client->owner->playbackEnabled_.load()) {
            std::memset(out, 0, totalSamples * sizeof(int16_t));
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }

        size_t popped = 0;
        {
            std::lock_guard<std::mutex> lk(ps->ringMutex);
            const size_t cap = ps->ring.size();
            if (cap > 0 && ps->count > 0) {
                popped = std::min(totalSamples, ps->count);
                for (size_t i = 0; i < popped; ++i) {
                    out[i] = ps->ring[ps->readPos];
                    if (++ps->readPos == cap) ps->readPos = 0;
                }
                ps->count -= popped;
            }
        }
        if (popped < totalSamples) {
            std::memset(out + popped, 0, (totalSamples - popped) * sizeof(int16_t));
        }

        if (popped > 0) {
            const float gain = ps->gain.load();
            if (std::fabs(gain - 1.0f) > 0.005f) {
                for (size_t i = 0; i < popped; ++i) {
                    float v = static_cast<float>(out[i]) * gain;
                    v = std::clamp(v, -32768.0f, 32767.0f);
                    out[i] = static_cast<int16_t>(v);
                }
            }
            size_t framesPopped = popped / ps->outChannels;
            uint32_t guestBytes = static_cast<uint32_t>(framesPopped * ps->bytesPerFrame);
            ps->bytesConsumed.fetch_add(guestBytes);
            ps->creditOwed.fetch_add(guestBytes);
        }
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void onPlaybackError(
            AAudioStream* /*stream*/, void* /*userData*/, aaudio_result_t error) {
        LOGW("AAudio playback error: %s", AAudio_convertResultToText(error));
    }

    bool openPlaybackAAudio(const std::shared_ptr<PlaybackStream>& ps) {
        AAudioStreamBuilder* builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
            LOGE("AAudio_createStreamBuilder failed");
            return false;
        }
        ps->outChannels = std::clamp<uint32_t>(ps->ss.channels, 1, 2);
        ps->outRate = std::clamp<uint32_t>(ps->ss.rate, 8000, 96000);
        size_t ringSamples = static_cast<size_t>(ps->outRate) * ps->outChannels / 2; // 0.5s buffer
        ps->ring.assign(std::max<size_t>(ringSamples, 8192), 0);

        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setChannelCount(builder, static_cast<int32_t>(ps->outChannels));
        AAudioStreamBuilder_setSampleRate(builder, static_cast<int32_t>(ps->outRate));
        AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setDataCallback(builder, onPlaybackData, ps.get());
        AAudioStreamBuilder_setErrorCallback(builder, onPlaybackError, ps.get());

        AAudioStream* stream = nullptr;
        aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK || !stream) {
            LOGW("AAudio playback open failed: %s (using silent sink)", AAudio_convertResultToText(res));
            return false;
        }
        ps->outChannels = static_cast<uint32_t>(AAudioStream_getChannelCount(stream));
        ps->outRate = static_cast<uint32_t>(AAudioStream_getSampleRate(stream));
        ps->aaudio = stream;
        if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
            LOGW("AAudio playback start failed");
            AAudioStream_close(stream);
            ps->aaudio = nullptr;
            return false;
        }
        LOGI("Playback stream started: %u Hz, %u ch (guest fmt=%u)", ps->outRate, ps->outChannels, ps->ss.format);
        return true;
    }

    void startRecordWorker(const std::shared_ptr<RecordStream>& rs) {
        rs->worker = std::thread([this, rs]() {
            const uint32_t ch = std::clamp<uint32_t>(rs->ss.channels, 1, 2);
            const uint32_t rate = std::clamp<uint32_t>(rs->ss.rate, 8000, 48000);
            const size_t chunkFrames = std::clamp<size_t>(rs->fragsize / (ch * 2), 256, 2048);
            std::vector<int16_t> pcm(chunkFrames * ch, 0);

            AAudioStream* inStream = nullptr;
            bool micActive = owner->micEnabled_.load();
            if (micActive) {
                AAudioStreamBuilder* builder = nullptr;
                if (AAudio_createStreamBuilder(&builder) == AAUDIO_OK && builder) {
                    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_INPUT);
                    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
                    AAudioStreamBuilder_setChannelCount(builder, static_cast<int32_t>(ch));
                    AAudioStreamBuilder_setSampleRate(builder, static_cast<int32_t>(rate));
                    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
                    AAudioStreamBuilder_setInputPreset(builder, AAUDIO_INPUT_PRESET_VOICE_RECOGNITION);
                    if (AAudioStreamBuilder_openStream(builder, &inStream) == AAUDIO_OK && inStream) {
                        if (AAudioStream_requestStart(inStream) != AAUDIO_OK) {
                            AAudioStream_close(inStream);
                            inStream = nullptr;
                        }
                    }
                    AAudioStreamBuilder_delete(builder);
                }
            }

            const auto sleepDur = std::chrono::microseconds((chunkFrames * 1000000ULL) / rate);
            while (alive.load() && rs->active.load()) {
                if (rs->corked.load()) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(15));
                    continue;
                }
                if (inStream && owner->micEnabled_.load() && !sourceMuted) {
                    aaudio_result_t n = AAudioStream_read(inStream, pcm.data(), static_cast<int32_t>(chunkFrames), 50'000'000LL);
                    if (n > 0) {
                        size_t bytes = static_cast<size_t>(n) * ch * sizeof(int16_t);
                        sendPacket(rs->channel, reinterpret_cast<const uint8_t*>(pcm.data()), bytes);
                        rs->bytesSent.fetch_add(bytes);
                    }
                } else {
                    std::fill(pcm.begin(), pcm.end(), 0);
                    size_t bytes = pcm.size() * sizeof(int16_t);
                    sendPacket(rs->channel, reinterpret_cast<const uint8_t*>(pcm.data()), bytes);
                    rs->bytesSent.fetch_add(bytes);
                    std::this_thread::sleep_for(sleepDur);
                }
            }
            if (inStream) {
                AAudioStream_requestStop(inStream);
                AAudioStream_close(inStream);
            }
        });
    }

    void handlePlaybackData(uint32_t channel, const uint8_t* payload, size_t len) {
        std::shared_ptr<PlaybackStream> ps;
        {
            std::lock_guard<std::mutex> lk(streamsMutex);
            auto it = playbackStreams.find(channel);
            if (it == playbackStreams.end()) return;
            ps = it->second;
        }
        ps->bytesWritten.fetch_add(len);

        if (!ps->aaudio) {
            // Silent drain when hardware audio couldn't open.
            sendRequestBytes(channel, static_cast<uint32_t>(len));
            return;
        }

        const size_t bps = sampleSizeBytes(ps->ss.format);
        const size_t guestCh = std::max<size_t>(1, ps->ss.channels);
        const size_t frameBytes = bps * guestCh;
        const size_t frames = len / frameBytes;

        if (frames > 0) {
            std::lock_guard<std::mutex> lk(ps->ringMutex);
            const size_t cap = ps->ring.size();
            if (cap > 0) {
                for (size_t f = 0; f < frames; ++f) {
                    const uint8_t* fp = payload + f * frameBytes;
                    for (uint32_t oc = 0; oc < ps->outChannels; ++oc) {
                        uint32_t sc = (oc < guestCh) ? oc : (guestCh - 1);
                        int16_t sample = decodeSampleToI16(fp + sc * bps, ps->ss.format);
                        if (ps->count < cap) {
                            ps->ring[ps->writePos] = sample;
                            if (++ps->writePos == cap) ps->writePos = 0;
                            ++ps->count;
                        }
                    }
                }
            }
        }

        uint32_t owed = ps->creditOwed.exchange(0);
        if (owed > 0) {
            sendRequestBytes(channel, owed);
        }
    }

    void flushPlaybackCredits() {
        std::vector<std::pair<uint32_t, uint32_t>> pending;
        {
            std::lock_guard<std::mutex> lk(streamsMutex);
            for (auto& [ch, ps] : playbackStreams) {
                uint32_t owed = ps->creditOwed.exchange(0);
                if (owed > 0) pending.emplace_back(ch, owed);
            }
        }
        for (auto& [ch, owed] : pending) {
            sendRequestBytes(ch, owed);
        }
    }

    void handleCommand(const uint8_t* payload, size_t len) {
        TagReader r(payload, len);
        uint32_t cmd = 0, tag = 0;
        if (!r.getU32(cmd) || !r.getU32(tag)) return;

        switch (cmd) {
            case PA_COMMAND_AUTH: {
                uint32_t clientVer = 0;
                r.getU32(clientVer);
                uint32_t baseVer = clientVer & 0x0000FFFFu;
                version = std::min<uint32_t>(baseVer > 0 ? baseVer : kPaProtocolMax, kPaProtocolMax);
                // Keep upper 16 bits zero to disable SHM, memfd, and srbchannel!
                TagWriter w;
                w.beginReply(tag);
                w.putU32(version);
                sendTag(w);
                break;
            }
            case PA_COMMAND_SET_CLIENT_NAME: {
                TagWriter w;
                w.beginReply(tag);
                if (version >= 13) w.putU32(clientId);
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_SERVER_INFO: {
                SampleSpec ss{PA_SAMPLE_S16LE, 2, 48000};
                ChannelMap cm{};
                initDefaultChannelMap(cm, 2);
                TagWriter w;
                w.beginReply(tag);
                w.putString("pulseaudio");
                w.putString("16.1.0-pocketlx");
                w.putString("root");
                w.putString("pocketlx");
                w.putSampleSpec(ss);
                w.putString("pocketlx_speaker");
                w.putString("pocketlx_mic");
                w.putU32(0); // cookie
                if (version >= 15) w.putChannelMap(cm);
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_SINK_INFO: {
                TagWriter w;
                w.beginReply(tag);
                writeSinkInfo(w);
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_SINK_INFO_LIST: {
                TagWriter w;
                w.beginReply(tag);
                writeSinkInfo(w);
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_SOURCE_INFO: {
                TagWriter w;
                w.beginReply(tag);
                writeSourceInfo(w);
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_SOURCE_INFO_LIST: {
                TagWriter w;
                w.beginReply(tag);
                writeSourceInfo(w);
                sendTag(w);
                break;
            }
            case PA_COMMAND_LOOKUP_SINK:
            case PA_COMMAND_LOOKUP_SOURCE: {
                TagWriter w;
                w.beginReply(tag);
                w.putU32(0);
                sendTag(w);
                break;
            }
            case PA_COMMAND_STAT: {
                TagWriter w;
                w.beginReply(tag);
                for (int i = 0; i < 5; ++i) w.putU32(0);
                sendTag(w);
                break;
            }
            case PA_COMMAND_CREATE_PLAYBACK_STREAM: {
                if (version < 13) {
                    std::string oldName;
                    bool isNull = false;
                    r.getString(oldName, isNull);
                }
                SampleSpec ss{};
                ChannelMap cm{};
                uint32_t sinkIdx = kPaInvalidIndex;
                std::string sinkName;
                bool isNull = false;
                uint32_t maxlength = 4 * 1024 * 1024;
                bool corked = false;
                uint32_t tlength = kPaInvalidIndex;
                uint32_t prebuf = kPaInvalidIndex;
                uint32_t minreq = kPaInvalidIndex;
                uint32_t syncId = 0;
                CVolume cv{};

                if (!r.getSampleSpec(ss) || !r.getChannelMap(cm) ||
                    !r.getU32(sinkIdx) || !r.getString(sinkName, isNull) ||
                    !r.getU32(maxlength) || !r.getBool(corked)) {
                    sendError(tag, PA_ERR_COMMAND);
                    return;
                }
                r.getU32(tlength);
                r.getU32(prebuf);
                r.getU32(minreq);
                r.getU32(syncId);
                bool hasVol = r.getCVolume(cv);

                if (ss.channels == 0 || ss.rate == 0) {
                    ss = {PA_SAMPLE_S16LE, 2, 48000};
                    initDefaultChannelMap(cm, 2);
                }
                uint32_t bpf = static_cast<uint32_t>(sampleSizeBytes(ss.format) * ss.channels);
                uint32_t defaultBuf = std::max<uint32_t>(bpf * ss.rate / 20, 4096); // ~50ms
                if (maxlength == kPaInvalidIndex || maxlength == 0) maxlength = 4 * 1024 * 1024;
                if (tlength == kPaInvalidIndex || tlength == 0) tlength = defaultBuf;
                if (tlength > maxlength) tlength = maxlength;
                if (minreq == kPaInvalidIndex || minreq == 0) minreq = std::max<uint32_t>(tlength / 4, bpf * 256);
                if (prebuf == kPaInvalidIndex) prebuf = minreq;

                auto ps = std::make_shared<PlaybackStream>();
                ps->client = this;
                ps->ss = ss;
                ps->cm = cm;
                ps->maxlength = maxlength;
                ps->tlength = tlength;
                ps->prebuf = prebuf;
                ps->minreq = minreq;
                ps->bytesPerFrame = bpf;
                ps->corked.store(corked);
                if (hasVol && cv.channels > 0 && cv.values[0] != kPaInvalidIndex) {
                    float g = static_cast<float>(cv.values[0]) / static_cast<float>(kPaVolumeNorm);
                    ps->gain.store(std::clamp(g, 0.0f, 1.5f));
                }

                {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    ps->channel = nextChannel++;
                    ps->streamIndex = owner->nextStreamId_.fetch_add(1);
                    playbackStreams[ps->channel] = ps;
                }

                openPlaybackAAudio(ps);

                uint32_t initialReq = std::max<uint32_t>(tlength * 2, 16384);
                TagWriter w;
                w.beginReply(tag);
                w.putU32(ps->channel);
                w.putU32(ps->streamIndex);
                w.putU32(initialReq);
                if (version >= 9) {
                    w.putU32(ps->maxlength);
                    w.putU32(ps->tlength);
                    w.putU32(ps->prebuf);
                    w.putU32(ps->minreq);
                }
                if (version >= 12) {
                    w.putSampleSpec(ps->ss);
                    w.putChannelMap(ps->cm);
                    w.putU32(0);
                    w.putString("pocketlx_speaker");
                    w.putBool(false); // suspended
                }
                if (version >= 13) {
                    w.putUsec(20000);
                }
                if (version >= 21) {
                    w.putPcmFormatInfo();
                }
                sendTag(w);
                if (!corked) sendStarted(ps->channel);
                break;
            }
            case PA_COMMAND_DELETE_PLAYBACK_STREAM: {
                uint32_t ch = 0;
                if (r.getU32(ch)) {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    playbackStreams.erase(ch);
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_CREATE_RECORD_STREAM: {
                if (version < 13) {
                    std::string oldName;
                    bool isNull = false;
                    r.getString(oldName, isNull);
                }
                SampleSpec ss{};
                ChannelMap cm{};
                uint32_t srcIdx = kPaInvalidIndex;
                std::string srcName;
                bool isNull = false;
                uint32_t maxlength = 1024 * 1024;
                bool corked = false;
                uint32_t fragsize = kPaInvalidIndex;

                if (!r.getSampleSpec(ss) || !r.getChannelMap(cm) ||
                    !r.getU32(srcIdx) || !r.getString(srcName, isNull) ||
                    !r.getU32(maxlength) || !r.getBool(corked)) {
                    sendError(tag, PA_ERR_COMMAND);
                    return;
                }
                r.getU32(fragsize);
                if (ss.channels == 0 || ss.rate == 0) {
                    ss = {PA_SAMPLE_S16LE, 1, 48000};
                    initDefaultChannelMap(cm, 1);
                }
                // Record stream emits 16-bit LE PCM to guest.
                ss.format = PA_SAMPLE_S16LE;
                if (fragsize == kPaInvalidIndex || fragsize == 0) fragsize = 4096;

                auto rs = std::make_shared<RecordStream>();
                rs->client = this;
                rs->ss = ss;
                rs->cm = cm;
                rs->maxlength = maxlength == kPaInvalidIndex ? 1024 * 1024 : maxlength;
                rs->fragsize = fragsize;
                rs->corked.store(corked);

                {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    rs->channel = nextChannel++;
                    rs->streamIndex = owner->nextStreamId_.fetch_add(1);
                    recordStreams[rs->channel] = rs;
                }

                TagWriter w;
                w.beginReply(tag);
                w.putU32(rs->channel);
                w.putU32(rs->streamIndex);
                if (version >= 9) {
                    w.putU32(rs->maxlength);
                    w.putU32(rs->fragsize);
                }
                if (version >= 12) {
                    w.putSampleSpec(rs->ss);
                    w.putChannelMap(rs->cm);
                    w.putU32(0);
                    w.putString("pocketlx_mic");
                    w.putBool(false);
                }
                if (version >= 13) {
                    w.putUsec(20000);
                }
                if (version >= 22) {
                    w.putPcmFormatInfo();
                }
                sendTag(w);
                startRecordWorker(rs);
                if (!corked) sendStarted(rs->channel);
                break;
            }
            case PA_COMMAND_DELETE_RECORD_STREAM: {
                uint32_t ch = 0;
                if (r.getU32(ch)) {
                    std::shared_ptr<RecordStream> toStop;
                    {
                        std::lock_guard<std::mutex> lk(streamsMutex);
                        auto it = recordStreams.find(ch);
                        if (it != recordStreams.end()) {
                            toStop = std::move(it->second);
                            recordStreams.erase(it);
                        }
                    }
                    toStop.reset();
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_CORK_PLAYBACK_STREAM: {
                uint32_t ch = 0;
                bool cork = false;
                if (r.getU32(ch) && r.getBool(cork)) {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    auto it = playbackStreams.find(ch);
                    if (it != playbackStreams.end()) {
                        it->second->corked.store(cork);
                        if (!cork) sendStarted(ch);
                    }
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_CORK_RECORD_STREAM: {
                uint32_t ch = 0;
                bool cork = false;
                if (r.getU32(ch) && r.getBool(cork)) {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    auto it = recordStreams.find(ch);
                    if (it != recordStreams.end()) {
                        it->second->corked.store(cork);
                        if (!cork) sendStarted(ch);
                    }
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_FLUSH_PLAYBACK_STREAM: {
                uint32_t ch = 0;
                if (r.getU32(ch)) {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    auto it = playbackStreams.find(ch);
                    if (it != playbackStreams.end()) {
                        std::lock_guard<std::mutex> rlk(it->second->ringMutex);
                        it->second->readPos = 0;
                        it->second->writePos = 0;
                        it->second->count = 0;
                    }
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_GET_PLAYBACK_LATENCY: {
                uint32_t ch = 0;
                r.getU32(ch);
                uint32_t tvSec = 0, tvUsec = 0;
                getMonotonicTimeval(tvSec, tvUsec);
                int64_t written = 0, readIdx = 0;
                bool playing = false;
                {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    auto it = playbackStreams.find(ch);
                    if (it != playbackStreams.end()) {
                        written = it->second->bytesWritten.load();
                        readIdx = it->second->bytesConsumed.load();
                        playing = !it->second->corked.load();
                    }
                }
                TagWriter w;
                w.beginReply(tag);
                w.putUsec(20000); // sink_usec
                w.putUsec(0);     // source_usec
                w.putBool(playing);
                w.putTimeval(tvSec, tvUsec);
                w.putTimeval(tvSec, tvUsec);
                w.putS64(written);
                w.putS64(readIdx);
                if (version >= 13) {
                    w.putU64(0); // underrun_for
                    w.putU64(playing ? 20000 : 0); // playing_for
                }
                sendTag(w);
                break;
            }
            case PA_COMMAND_GET_RECORD_LATENCY: {
                uint32_t ch = 0;
                r.getU32(ch);
                uint32_t tvSec = 0, tvUsec = 0;
                getMonotonicTimeval(tvSec, tvUsec);
                int64_t sent = 0;
                bool playing = false;
                {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    auto it = recordStreams.find(ch);
                    if (it != recordStreams.end()) {
                        sent = it->second->bytesSent.load();
                        playing = !it->second->corked.load();
                    }
                }
                TagWriter w;
                w.beginReply(tag);
                w.putUsec(0);
                w.putUsec(20000);
                w.putBool(playing);
                w.putTimeval(tvSec, tvUsec);
                w.putTimeval(tvSec, tvUsec);
                w.putS64(sent);
                w.putS64(sent);
                sendTag(w);
                break;
            }
            case PA_COMMAND_SET_SINK_VOLUME: {
                uint32_t idx = 0;
                std::string name;
                bool isNull = false;
                CVolume cv{};
                r.getU32(idx);
                r.getString(name, isNull);
                if (r.getCVolume(cv) && cv.channels > 0) {
                    sinkVolume = cv.values[0];
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_SINK_MUTE: {
                uint32_t idx = 0;
                std::string name;
                bool isNull = false;
                bool mute = false;
                r.getU32(idx);
                r.getString(name, isNull);
                if (r.getBool(mute)) sinkMuted = mute;
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_SINK_INPUT_VOLUME: {
                uint32_t idx = 0;
                CVolume cv{};
                if (r.getU32(idx) && r.getCVolume(cv) && cv.channels > 0 && cv.values[0] != kPaInvalidIndex) {
                    float g = std::clamp(
                        static_cast<float>(cv.values[0]) / static_cast<float>(kPaVolumeNorm),
                        0.0f, 1.5f);
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    for (auto& [_, ps] : playbackStreams) {
                        if (ps->streamIndex == idx) ps->gain.store(g);
                    }
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_SINK_INPUT_MUTE: {
                uint32_t idx = 0;
                bool mute = false;
                if (r.getU32(idx) && r.getBool(mute)) {
                    std::lock_guard<std::mutex> lk(streamsMutex);
                    for (auto& [_, ps] : playbackStreams) {
                        if (ps->streamIndex == idx) ps->muted.store(mute);
                    }
                }
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_SOURCE_VOLUME: {
                uint32_t idx = 0;
                std::string name;
                bool isNull = false;
                CVolume cv{};
                r.getU32(idx);
                r.getString(name, isNull);
                if (r.getCVolume(cv) && cv.channels > 0) sourceVolume = cv.values[0];
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_SOURCE_MUTE: {
                uint32_t idx = 0;
                std::string name;
                bool isNull = false;
                bool mute = false;
                r.getU32(idx);
                r.getString(name, isNull);
                if (r.getBool(mute)) sourceMuted = mute;
                sendSimpleReply(tag);
                break;
            }
            case PA_COMMAND_SET_PLAYBACK_STREAM_BUFFER_ATTR: {
                uint32_t ch = 0, maxlength = 0, tlength = 0, prebuf = 0, minreq = 0;
                r.getU32(ch);
                r.getU32(maxlength);
                r.getU32(tlength);
                r.getU32(prebuf);
                r.getU32(minreq);
                TagWriter w;
                w.beginReply(tag);
                w.putU32(maxlength);
                w.putU32(tlength);
                w.putU32(prebuf);
                w.putU32(minreq);
                if (version >= 13) w.putUsec(20000);
                sendTag(w);
                break;
            }
            case PA_COMMAND_SET_RECORD_STREAM_BUFFER_ATTR: {
                uint32_t ch = 0, maxlength = 0, fragsize = 0;
                r.getU32(ch);
                r.getU32(maxlength);
                r.getU32(fragsize);
                TagWriter w;
                w.beginReply(tag);
                w.putU32(maxlength);
                w.putU32(fragsize);
                if (version >= 13) w.putUsec(20000);
                sendTag(w);
                break;
            }
            case PA_COMMAND_EXIT: {
                sendSimpleReply(tag);
                alive.store(false);
                break;
            }
            case PA_COMMAND_GET_MODULE_INFO_LIST:
            case PA_COMMAND_GET_CLIENT_INFO_LIST:
            case PA_COMMAND_GET_SINK_INPUT_INFO_LIST:
            case PA_COMMAND_GET_SOURCE_OUTPUT_INFO_LIST:
            case PA_COMMAND_GET_SAMPLE_INFO_LIST:
            case PA_COMMAND_GET_CARD_INFO_LIST:
            case PA_COMMAND_DRAIN_PLAYBACK_STREAM:
            case PA_COMMAND_TRIGGER_PLAYBACK_STREAM:
            case PA_COMMAND_PREBUF_PLAYBACK_STREAM:
            case PA_COMMAND_FLUSH_RECORD_STREAM:
            case PA_COMMAND_SUBSCRIBE:
            case PA_COMMAND_SET_DEFAULT_SINK:
            case PA_COMMAND_SET_DEFAULT_SOURCE:
            case PA_COMMAND_SET_PLAYBACK_STREAM_NAME:
            case PA_COMMAND_SET_RECORD_STREAM_NAME:
            case PA_COMMAND_UPDATE_PLAYBACK_STREAM_PROPLIST:
            case PA_COMMAND_UPDATE_RECORD_STREAM_PROPLIST:
            case PA_COMMAND_UPDATE_CLIENT_PROPLIST:
            case PA_COMMAND_REMOVE_PLAYBACK_STREAM_PROPLIST:
            case PA_COMMAND_REMOVE_RECORD_STREAM_PROPLIST:
            case PA_COMMAND_REMOVE_CLIENT_PROPLIST:
            case PA_COMMAND_SET_SOURCE_OUTPUT_VOLUME:
            case PA_COMMAND_SET_SOURCE_OUTPUT_MUTE: {
                sendSimpleReply(tag);
                break;
            }
            default: {
                sendError(tag, PA_ERR_NOTSUPPORTED);
                break;
            }
        }
    }

    void closeAll() {
        alive.store(false);
        std::map<uint32_t, std::shared_ptr<PlaybackStream>> pCopy;
        std::map<uint32_t, std::shared_ptr<RecordStream>> rCopy;
        {
            std::lock_guard<std::mutex> lk(streamsMutex);
            pCopy.swap(playbackStreams);
            rCopy.swap(recordStreams);
        }
        rCopy.clear();
        pCopy.clear();
        std::lock_guard<std::mutex> lk(sendMutex);
        if (fd >= 0) {
            ::shutdown(fd, SHUT_RDWR);
            ::close(fd);
            fd = -1;
        }
    }
};

PulseAudioServer::PulseAudioServer(std::string socketPath, bool playbackEnabled, bool micEnabled)
    : socketPath_(std::move(socketPath)),
      playbackEnabled_(playbackEnabled),
      micEnabled_(micEnabled) {}

PulseAudioServer::~PulseAudioServer() {
    stop();
}

void PulseAudioServer::setConfig(bool playbackEnabled, bool micEnabled) {
    playbackEnabled_.store(playbackEnabled);
    micEnabled_.store(micEnabled);
    LOGI("Audio config updated: playback=%d mic=%d", playbackEnabled ? 1 : 0, micEnabled ? 1 : 0);
}

bool PulseAudioServer::start() {
    if (running_.load()) return true;
    if (socketPath_.empty()) return false;

    ::unlink(socketPath_.c_str());

    struct sockaddr_un addr{};
    if (socketPath_.size() >= sizeof(addr.sun_path)) {
        LOGE("Pulse socket path too long (%zu): %s", socketPath_.size(), socketPath_.c_str());
        return false;
    }

    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        LOGE("socket() failed: %s", strerror(errno));
        return false;
    }

    addr.sun_family = AF_UNIX;
    std::memcpy(addr.sun_path, socketPath_.c_str(), socketPath_.size());

    if (::bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        LOGE("bind(%s) failed: %s", socketPath_.c_str(), strerror(errno));
        ::close(fd);
        return false;
    }
    ::chmod(socketPath_.c_str(), 0666);

    if (::listen(fd, 16) != 0) {
        LOGE("listen(%s) failed: %s", socketPath_.c_str(), strerror(errno));
        ::close(fd);
        ::unlink(socketPath_.c_str());
        return false;
    }

    listenFd_ = fd;
    running_.store(true);
    acceptThread_ = std::thread(&PulseAudioServer::acceptLoop, this);
    LOGI("PulseAudioServer listening on %s (playback=%d mic=%d)",
         socketPath_.c_str(), playbackEnabled_.load() ? 1 : 0, micEnabled_.load() ? 1 : 0);
    return true;
}

void PulseAudioServer::stop() {
    if (!running_.exchange(false)) return;

    if (listenFd_ >= 0) {
        ::shutdown(listenFd_, SHUT_RDWR);
        ::close(listenFd_);
        listenFd_ = -1;
    }
    if (acceptThread_.joinable()) {
        acceptThread_.join();
    }

    std::vector<std::shared_ptr<ClientSession>> copy;
    {
        std::lock_guard<std::mutex> lk(clientsMutex_);
        copy.swap(clients_);
    }
    for (auto& c : copy) {
        c->closeAll();
    }
    if (!socketPath_.empty()) {
        ::unlink(socketPath_.c_str());
    }
    LOGI("PulseAudioServer stopped");
}

void PulseAudioServer::acceptLoop() {
    while (running_.load()) {
        struct pollfd pfd{};
        pfd.fd = listenFd_;
        pfd.events = POLLIN;
        int pr = ::poll(&pfd, 1, 200);
        if (pr <= 0) continue;

        int clientFd = ::accept4(listenFd_, nullptr, nullptr, SOCK_CLOEXEC);
        if (clientFd < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            if (!running_.load()) break;
            continue;
        }
        std::thread([this, clientFd]() { handleClient(clientFd); }).detach();
    }
}

void PulseAudioServer::handleClient(int clientFd) {
    auto session = std::make_shared<ClientSession>();
    session->owner = this;
    session->fd = clientFd;
    session->clientId = nextClientId_.fetch_add(1);
    {
        std::lock_guard<std::mutex> lk(clientsMutex_);
        clients_.push_back(session);
    }

    uint8_t hdr[20];
    std::vector<uint8_t> payload;
    while (running_.load() && session->alive.load()) {
        session->flushPlaybackCredits();
        if (!readAll(clientFd, hdr, sizeof(hdr), session->alive)) break;
        uint32_t len = readBe32(hdr + 0);
        uint32_t channel = readBe32(hdr + 4);
        if (len > 16u * 1024u * 1024u) break;
        payload.resize(len);
        if (len > 0 && !readAll(clientFd, payload.data(), len, session->alive)) break;

        if (channel == kPaControlChannel) {
            session->handleCommand(payload.data(), payload.size());
        } else {
            session->handlePlaybackData(channel, payload.data(), payload.size());
        }
    }

    session->closeAll();
    {
        std::lock_guard<std::mutex> lk(clientsMutex_);
        clients_.erase(
            std::remove(clients_.begin(), clients_.end(), session),
            clients_.end());
    }
}

} // namespace pocketlx
