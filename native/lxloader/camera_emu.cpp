#include "camera_emu.h"
#include "camera_proto.h"
#include "nostdlib_util.h"
#include "vfs.h"

namespace lx {

namespace {

// Minimal Linux UAPI V4L2 definitions (LP64 ARM64 / x86_64) for freestanding -nostdlib builds.
constexpr uint32_t kV4l2BufTypeVideoCapture = 1U;
constexpr uint32_t kV4l2MemoryMmap = 1U;
constexpr uint32_t kV4l2FieldNone = 1U;
constexpr uint32_t kV4l2ColorspaceSrgb = 8U;
constexpr uint32_t kV4l2InputTypeCamera = 2U;
constexpr uint32_t kV4l2PriorityDefault = 2U;
constexpr uint32_t kV4l2FrmsizeTypeDiscrete = 1U;
constexpr uint32_t kV4l2FrmivalTypeDiscrete = 1U;

constexpr uint32_t kV4l2CapVideoCapture = 0x00000001U;
constexpr uint32_t kV4l2CapExtPixFormat = 0x00200000U;
constexpr uint32_t kV4l2CapStreaming    = 0x04000000U;
constexpr uint32_t kV4l2CapDeviceCaps   = 0x80000000U;
constexpr uint32_t kV4l2CapTimeperframe = 0x1000U;
constexpr uint32_t kV4l2BufCapSupportsMmap = 1U;

constexpr uint32_t kV4l2BufFlagMapped             = 0x00000001U;
constexpr uint32_t kV4l2BufFlagQueued             = 0x00000002U;
constexpr uint32_t kV4l2BufFlagDone               = 0x00000004U;
constexpr uint32_t kV4l2BufFlagTimestampMonotonic = 0x00002000U;

struct lx_v4l2_capability {
    uint8_t driver[16];
    uint8_t card[32];
    uint8_t bus_info[32];
    uint32_t version;
    uint32_t capabilities;
    uint32_t device_caps;
    uint32_t reserved[3];
};
static_assert(sizeof(lx_v4l2_capability) == 104, "v4l2_capability size mismatch");

struct lx_v4l2_fmtdesc {
    uint32_t index;
    uint32_t type;
    uint32_t flags;
    uint8_t description[32];
    uint32_t pixelformat;
    uint32_t mbus_code;
    uint32_t reserved[3];
};
static_assert(sizeof(lx_v4l2_fmtdesc) == 64, "v4l2_fmtdesc size mismatch");

struct lx_v4l2_pix_format {
    uint32_t width;
    uint32_t height;
    uint32_t pixelformat;
    uint32_t field;
    uint32_t bytesperline;
    uint32_t sizeimage;
    uint32_t colorspace;
    uint32_t priv;
    uint32_t flags;
    uint32_t ycbcr_enc;
    uint32_t quantization;
    uint32_t xfer_func;
};
static_assert(sizeof(lx_v4l2_pix_format) == 48, "v4l2_pix_format size mismatch");

struct lx_v4l2_format {
    uint32_t type;
    uint32_t pad;
    union {
        lx_v4l2_pix_format pix;
        uint8_t raw_data[200];
    } fmt;
};
static_assert(sizeof(lx_v4l2_format) == 208, "v4l2_format size mismatch");

struct lx_v4l2_fract {
    uint32_t numerator;
    uint32_t denominator;
};

struct lx_v4l2_frmsizeenum {
    uint32_t index;
    uint32_t pixel_format;
    uint32_t type;
    uint32_t discrete_width;
    uint32_t discrete_height;
    uint32_t pad[4];
    uint32_t reserved[2];
};
static_assert(sizeof(lx_v4l2_frmsizeenum) == 44, "v4l2_frmsizeenum size mismatch");

struct lx_v4l2_frmivalenum {
    uint32_t index;
    uint32_t pixel_format;
    uint32_t width;
    uint32_t height;
    uint32_t type;
    lx_v4l2_fract discrete;
    uint32_t pad[4];
    uint32_t reserved[2];
};
static_assert(sizeof(lx_v4l2_frmivalenum) == 52, "v4l2_frmivalenum size mismatch");

struct lx_v4l2_captureparm {
    uint32_t capability;
    uint32_t capturemode;
    lx_v4l2_fract timeperframe;
    uint32_t extendedmode;
    uint32_t readbuffers;
    uint32_t reserved[4];
};

struct lx_v4l2_streamparm {
    uint32_t type;
    union {
        lx_v4l2_captureparm capture;
        uint8_t raw_data[200];
    } parm;
};
static_assert(sizeof(lx_v4l2_streamparm) == 204, "v4l2_streamparm size mismatch");

struct lx_v4l2_input {
    uint32_t index;
    uint8_t name[32];
    uint32_t type;
    uint32_t audioset;
    uint32_t tuner;
    uint64_t std;
    uint32_t status;
    uint32_t capabilities;
    uint32_t reserved[3];
};
static_assert(sizeof(lx_v4l2_input) == 80, "v4l2_input size mismatch");

struct lx_v4l2_requestbuffers {
    uint32_t count;
    uint32_t type;
    uint32_t memory;
    uint32_t capabilities;
    uint8_t flags;
    uint8_t reserved[3];
};
static_assert(sizeof(lx_v4l2_requestbuffers) == 20, "v4l2_requestbuffers size mismatch");

struct lx_v4l2_timecode {
    uint32_t type;
    uint32_t flags;
    uint8_t frames;
    uint8_t seconds;
    uint8_t minutes;
    uint8_t hours;
    uint8_t userbits[4];
};

struct lx_v4l2_buffer {
    uint32_t index;
    uint32_t type;
    uint32_t bytesused;
    uint32_t flags;
    uint32_t field;
    uint32_t pad0;
    lx_timeval timestamp;
    lx_v4l2_timecode timecode;
    uint32_t sequence;
    uint32_t memory;
    union {
        uint32_t offset;
        unsigned long userptr;
        int32_t fd;
        uint64_t raw;
    } m;
    uint32_t length;
    uint32_t reserved2;
    union {
        int32_t request_fd;
        uint32_t reserved;
    } r;
    uint32_t pad1;
};
static_assert(sizeof(lx_v4l2_buffer) == 88, "v4l2_buffer size mismatch");

constexpr uint32_t lx_ioc(uint32_t dir, uint32_t type, uint32_t nr, uint32_t size) {
    return (dir << 30) | (size << 16) | (type << 8) | nr;
}
constexpr uint32_t kVidiocQueryCap   = lx_ioc(2U, 'V', 0U, sizeof(lx_v4l2_capability));
constexpr uint32_t kVidiocEnumFmt    = lx_ioc(3U, 'V', 2U, sizeof(lx_v4l2_fmtdesc));
constexpr uint32_t kVidiocGFmt       = lx_ioc(3U, 'V', 4U, sizeof(lx_v4l2_format));
constexpr uint32_t kVidiocSFmt       = lx_ioc(3U, 'V', 5U, sizeof(lx_v4l2_format));
constexpr uint32_t kVidiocReqBufs    = lx_ioc(3U, 'V', 8U, sizeof(lx_v4l2_requestbuffers));
constexpr uint32_t kVidiocQueryBuf   = lx_ioc(3U, 'V', 9U, sizeof(lx_v4l2_buffer));
constexpr uint32_t kVidiocQBuf       = lx_ioc(3U, 'V', 15U, sizeof(lx_v4l2_buffer));
constexpr uint32_t kVidiocDQBuf      = lx_ioc(3U, 'V', 17U, sizeof(lx_v4l2_buffer));
constexpr uint32_t kVidiocStreamOn   = lx_ioc(1U, 'V', 18U, sizeof(int32_t));
constexpr uint32_t kVidiocStreamOff  = lx_ioc(1U, 'V', 19U, sizeof(int32_t));
constexpr uint32_t kVidiocGParm      = lx_ioc(3U, 'V', 21U, sizeof(lx_v4l2_streamparm));
constexpr uint32_t kVidiocSParm      = lx_ioc(3U, 'V', 22U, sizeof(lx_v4l2_streamparm));
constexpr uint32_t kVidiocEnumInput  = lx_ioc(3U, 'V', 26U, sizeof(lx_v4l2_input));
constexpr uint32_t kVidiocGInput     = lx_ioc(2U, 'V', 38U, sizeof(int32_t));
constexpr uint32_t kVidiocSInput     = lx_ioc(3U, 'V', 39U, sizeof(int32_t));
constexpr uint32_t kVidiocTryFmt     = lx_ioc(3U, 'V', 64U, sizeof(lx_v4l2_format));
constexpr uint32_t kVidiocGPriority  = lx_ioc(2U, 'V', 67U, sizeof(uint32_t));
constexpr uint32_t kVidiocSPriority  = lx_ioc(1U, 'V', 68U, sizeof(uint32_t));
constexpr uint32_t kVidiocEnumFrmSz  = lx_ioc(3U, 'V', 74U, sizeof(lx_v4l2_frmsizeenum));
constexpr uint32_t kVidiocEnumFrmIv  = lx_ioc(3U, 'V', 75U, sizeof(lx_v4l2_frmivalenum));

struct CamSize { uint16_t w; uint16_t h; };
static constexpr CamSize kCamSizes[] = {
    {640, 480}, {1280, 720}, {1920, 1080}, {320, 240}, {720, 1280}
};
static constexpr uint32_t kCamFormats[] = {
    plxcam::kFourccYuv420,
    plxcam::kFourccNv12,
    plxcam::kFourccYuyv
};
static constexpr const char* kCamFormatNames[] = {
    "Planar YUV 4:2:0",
    "Y/UV 4:2:0",
    "YUYV 4:2:2"
};

static uint64_t cam_now_us() {
    lx_timespec ts{};
    lx_raw_syscall6(NR_clock_gettime, LX_CLOCK_MONOTONIC, reinterpret_cast<long>(&ts));
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

static bool cam_known_fmt(uint32_t f) {
    for (uint32_t fmt : kCamFormats) {
        if (fmt == f) return true;
    }
    return false;
}

static void cam_fit_format(lx_v4l2_pix_format* p) {
    int best = 0;
    uint32_t best_dist = ~0U;
    for (size_t i = 0; i < sizeof(kCamSizes) / sizeof(kCamSizes[0]); ++i) {
        int dw = static_cast<int>(p->width) - static_cast<int>(kCamSizes[i].w);
        int dh = static_cast<int>(p->height) - static_cast<int>(kCamSizes[i].h);
        uint32_t dist = static_cast<uint32_t>(dw < 0 ? -dw : dw) +
                        static_cast<uint32_t>(dh < 0 ? -dh : dh);
        if (p->width > 65535U || p->height > 65535U) {
            dist = (i == 2) ? 0U : 1U;
        }
        if (dist < best_dist) {
            best_dist = dist;
            best = static_cast<int>(i);
        }
    }
    uint32_t fmt = cam_known_fmt(p->pixelformat) ? p->pixelformat : kCamFormats[0];
    uint32_t w = kCamSizes[best].w;
    uint32_t h = kCamSizes[best].h;
    lx_memset(p, 0, sizeof(*p));
    p->width = w;
    p->height = h;
    p->pixelformat = fmt;
    p->field = kV4l2FieldNone;
    p->colorspace = kV4l2ColorspaceSrgb;
    p->bytesperline = (fmt == plxcam::kFourccYuyv) ? (w * 2U) : w;
    p->sizeimage = (fmt == plxcam::kFourccYuyv) ? (w * h * 2U) : (w * h * 3U / 2U);
}

static void cam_fill_buf(plxcam::PlxCameraShared* c, lx_v4l2_buffer* b, uint32_t i) {
    uint32_t st = c->b[i].state;
    uint32_t type = b->type;
    lx_memset(b, 0, sizeof(*b));
    b->type = type;
    b->index = i;
    b->memory = kV4l2MemoryMmap;
    b->length = c->size;
    b->m.offset = plxcam::kPlxCamDataOffset + i * c->step;
    b->field = kV4l2FieldNone;
    b->flags = kV4l2BufFlagMapped | kV4l2BufFlagTimestampMonotonic |
               ((st == plxcam::kCamStateQueued) ? kV4l2BufFlagQueued :
                (st == plxcam::kCamStateDone)   ? kV4l2BufFlagDone : 0U);
    b->bytesused = c->size;
    b->sequence = c->b[i].sequence;
    b->timestamp.tv_sec = static_cast<long>(c->b[i].timestamp_us / 1000000ULL);
    b->timestamp.tv_usec = static_cast<long>(c->b[i].timestamp_us % 1000000ULL);
}

struct lx_iovec {
    void* iov_base;
    size_t iov_len;
};

struct lx_cmsg_fd {
    size_t cmsg_len;
    int32_t cmsg_level;
    int32_t cmsg_type;
    int32_t fd;
    int32_t pad;
};

static void cam_attach(plxcam::PlxCameraShared* c, int fd) {
    if (g_rootfs_len == 0) return;
    long sock = lx_raw_syscall6(NR_socket, LX_AF_UNIX, LX_SOCK_STREAM | LX_SOCK_CLOEXEC, 0);
    if (sock < 0) return;

    struct {
        uint16_t family;
        char path[108];
    } addr{};
    addr.family = LX_AF_UNIX;
    lx_strlcpy(addr.path, g_rootfs, sizeof(addr.path));
    if (lx_strlcat(addr.path, plxcam::kPlxCamSocketRel, sizeof(addr.path)) >= sizeof(addr.path)) {
        lx_raw_syscall6(NR_close, sock);
        return;
    }
    size_t addr_len = sizeof(addr.family) + lx_strlen(addr.path) + 1;

    char tag = 0;
    lx_iovec iov{&tag, 1};
    lx_cmsg_fd cmsg{20, LX_SOL_SOCKET, LX_SCM_RIGHTS, fd, 0};
    lx_msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = &cmsg;
    msg.msg_controllen = sizeof(cmsg);

    c->served = c->gen;
    long r = lx_raw_syscall6(NR_connect, sock, reinterpret_cast<long>(&addr),
                             static_cast<long>(addr_len));
    if (r == 0) {
        r = lx_raw_syscall6(NR_sendmsg, sock, reinterpret_cast<long>(&msg), LX_MSG_NOSIGNAL);
    }
    if (r < 0) {
        c->served = 0;
    }
    lx_raw_syscall6(NR_close, sock);
}

static long cam_dequeue(plxcam::PlxCameraShared* c, lx_v4l2_buffer* b, int fd, uint64_t mask) {
    if (b->type != kV4l2BufTypeVideoCapture || !c->streaming) return -LX_EINVAL;
    long fl = lx_raw_syscall6(NR_fcntl, fd, LX_F_GETFL, 0);
    bool blocking = (fl >= 0) && ((fl & LX_O_NONBLOCK) == 0);

    for (int turn = 0;; ++turn) {
        uint32_t bell = c->bell;
        c->beat_ms = cam_now_us() / 1000ULL;
        __sync_synchronize();

        int best = -1;
        for (uint32_t i = 0; i < c->count; ++i) {
            if (c->b[i].state == plxcam::kCamStateDone) {
                if (best < 0 ||
                    static_cast<int32_t>(c->b[i].sequence - c->b[best].sequence) < 0) {
                    best = static_cast<int>(i);
                }
            }
        }
        if (best >= 0) {
            c->b[best].state = plxcam::kCamStateMine;
            cam_fill_buf(c, b, static_cast<uint32_t>(best));
            return 0;
        }
        if (c->served != c->gen) {
            cam_attach(c, fd);
        }
        if (!blocking && turn > 0) {
            return -LX_EAGAIN;
        }
        uint64_t pending = 0;
        lx_raw_syscall6(NR_rt_sigpending, reinterpret_cast<long>(&pending), 8);
        if ((pending & ~mask) != 0) {
            return -LX_EINTR;
        }
        lx_timespec timeout{0, 100000000L}; // 100 ms
        lx_raw_syscall6(NR_futex, reinterpret_cast<long>(&c->bell), LX_FUTEX_WAIT,
                        static_cast<long>(bell), reinterpret_cast<long>(&timeout));
        if (!c->streaming) {
            return -LX_EINVAL;
        }
    }
}

static long cam_answer(plxcam::PlxCameraShared* c, int fd, uint32_t cmd, void* arg, uint64_t mask) {
    if (!arg) return -LX_EFAULT;
    switch (cmd) {
        case kVidiocQueryCap: {
            auto* q = reinterpret_cast<lx_v4l2_capability*>(arg);
            lx_memset(q, 0, sizeof(*q));
            lx_strlcpy(reinterpret_cast<char*>(q->driver), "pocketlx", sizeof(q->driver));
            lx_strlcpy(reinterpret_cast<char*>(q->card),
                       c->cam ? "Back Camera" : "Front Camera", sizeof(q->card));
            lx_strlcpy(reinterpret_cast<char*>(q->bus_info),
                       c->cam ? "platform:pocketlx-1" : "platform:pocketlx-0",
                       sizeof(q->bus_info));
            q->version = (6U << 16) | (6U << 8);
            q->device_caps = kV4l2CapVideoCapture | kV4l2CapStreaming | kV4l2CapExtPixFormat;
            q->capabilities = q->device_caps | kV4l2CapDeviceCaps;
            return 0;
        }
        case kVidiocEnumFmt: {
            auto* f = reinterpret_cast<lx_v4l2_fmtdesc*>(arg);
            constexpr uint32_t kNumFmts = sizeof(kCamFormats) / sizeof(kCamFormats[0]);
            if (f->type != kV4l2BufTypeVideoCapture || f->index >= kNumFmts) return -LX_EINVAL;
            f->flags = 0;
            lx_memset(f->description, 0, sizeof(f->description));
            lx_strlcpy(reinterpret_cast<char*>(f->description),
                       kCamFormatNames[f->index], sizeof(f->description));
            f->pixelformat = kCamFormats[f->index];
            return 0;
        }
        case kVidiocEnumFrmSz: {
            auto* f = reinterpret_cast<lx_v4l2_frmsizeenum*>(arg);
            constexpr uint32_t kNumSz = sizeof(kCamSizes) / sizeof(kCamSizes[0]);
            if (f->index >= kNumSz || !cam_known_fmt(f->pixel_format)) return -LX_EINVAL;
            f->type = kV4l2FrmsizeTypeDiscrete;
            f->discrete_width = kCamSizes[f->index].w;
            f->discrete_height = kCamSizes[f->index].h;
            return 0;
        }
        case kVidiocEnumFrmIv: {
            auto* f = reinterpret_cast<lx_v4l2_frmivalenum*>(arg);
            bool ok = false;
            for (const auto& s : kCamSizes) {
                if (f->width == s.w && f->height == s.h) ok = true;
            }
            if (f->index != 0 || !ok || !cam_known_fmt(f->pixel_format)) return -LX_EINVAL;
            f->type = kV4l2FrmivalTypeDiscrete;
            f->discrete.numerator = 1;
            f->discrete.denominator = 30;
            return 0;
        }
        case kVidiocGFmt:
        case kVidiocSFmt:
        case kVidiocTryFmt: {
            auto* f = reinterpret_cast<lx_v4l2_format*>(arg);
            if (f->type != kV4l2BufTypeVideoCapture) return -LX_EINVAL;
            lx_v4l2_pix_format* p = &f->fmt.pix;
            if (cmd == kVidiocGFmt) {
                p->width = c->w;
                p->height = c->h;
                p->pixelformat = c->fourcc;
            }
            cam_fit_format(p);
            if (cmd != kVidiocSFmt) return 0;
            if (c->count != 0) return -LX_EBUSY;
            c->w = p->width;
            c->h = p->height;
            c->fourcc = p->pixelformat;
            c->line = p->bytesperline;
            c->size = p->sizeimage;
            return 0;
        }
        case kVidiocGParm:
        case kVidiocSParm: {
            auto* p = reinterpret_cast<lx_v4l2_streamparm*>(arg);
            if (p->type != kV4l2BufTypeVideoCapture) return -LX_EINVAL;
            lx_memset(&p->parm, 0, sizeof(p->parm));
            p->parm.capture.capability = kV4l2CapTimeperframe;
            p->parm.capture.timeperframe.numerator = 1;
            p->parm.capture.timeperframe.denominator = 30;
            p->parm.capture.readbuffers = 4;
            return 0;
        }
        case kVidiocEnumInput: {
            auto* in = reinterpret_cast<lx_v4l2_input*>(arg);
            if (in->index != 0) return -LX_EINVAL;
            lx_memset(in, 0, sizeof(*in));
            lx_strlcpy(reinterpret_cast<char*>(in->name), "Camera", sizeof(in->name));
            in->type = kV4l2InputTypeCamera;
            return 0;
        }
        case kVidiocGInput:
            *reinterpret_cast<int32_t*>(arg) = 0;
            return 0;
        case kVidiocSInput:
            return (*reinterpret_cast<int32_t*>(arg) == 0) ? 0 : -LX_EINVAL;
        case kVidiocGPriority:
            *reinterpret_cast<uint32_t*>(arg) = kV4l2PriorityDefault;
            return 0;
        case kVidiocSPriority:
            return 0;
        case kVidiocReqBufs: {
            auto* q = reinterpret_cast<lx_v4l2_requestbuffers*>(arg);
            q->capabilities = kV4l2BufCapSupportsMmap;
            q->flags = 0;
            if (q->type != kV4l2BufTypeVideoCapture || q->memory != kV4l2MemoryMmap) {
                return -LX_EINVAL;
            }
            if (c->streaming) return -LX_EBUSY;
            if (q->count > plxcam::kPlxCamBufs) q->count = plxcam::kPlxCamBufs;
            if (q->count == 1) q->count = 2;
            uint32_t step = (c->size + plxcam::kPlxCamDataOffset - 1U) /
                            plxcam::kPlxCamDataOffset * plxcam::kPlxCamDataOffset;
            c->step = step;
            if (q->count > 0) {
                long new_size = static_cast<long>(plxcam::kPlxCamDataOffset) +
                                static_cast<long>(step) * static_cast<long>(q->count);
                long r = lx_raw_syscall6(NR_ftruncate, fd, new_size);
                if (r < 0) return r;
            }
            c->count = q->count;
            for (uint32_t i = 0; i < plxcam::kPlxCamBufs; ++i) {
                c->b[i].state = plxcam::kCamStateMine;
            }
            return 0;
        }
        case kVidiocQueryBuf: {
            auto* b = reinterpret_cast<lx_v4l2_buffer*>(arg);
            if (b->type != kV4l2BufTypeVideoCapture || b->index >= c->count) return -LX_EINVAL;
            cam_fill_buf(c, b, b->index);
            return 0;
        }
        case kVidiocQBuf: {
            auto* b = reinterpret_cast<lx_v4l2_buffer*>(arg);
            if (b->type != kV4l2BufTypeVideoCapture || b->memory != kV4l2MemoryMmap ||
                b->index >= c->count) {
                return -LX_EINVAL;
            }
            uint32_t ord = c->order;
            c->order = ord + 1U;
            c->b[b->index].order = ord;
            __sync_synchronize();
            c->b[b->index].state = plxcam::kCamStateQueued;
            cam_fill_buf(c, b, b->index);
            return 0;
        }
        case kVidiocDQBuf:
            return cam_dequeue(c, reinterpret_cast<lx_v4l2_buffer*>(arg), fd, mask);
        case kVidiocStreamOn: {
            if (*reinterpret_cast<int32_t*>(arg) != static_cast<int32_t>(kV4l2BufTypeVideoCapture) ||
                c->count == 0) {
                return -LX_EINVAL;
            }
            if (!c->streaming) {
                uint32_t next_gen = c->gen + 1U;
                c->gen = next_gen;
                c->beat_ms = cam_now_us() / 1000ULL;
                c->streaming = 1U;
                cam_attach(c, fd);
            }
            return 0;
        }
        case kVidiocStreamOff:
            if (*reinterpret_cast<int32_t*>(arg) != static_cast<int32_t>(kV4l2BufTypeVideoCapture)) {
                return -LX_EINVAL;
            }
            c->streaming = 0U;
            for (uint32_t i = 0; i < plxcam::kPlxCamBufs; ++i) {
                c->b[i].state = plxcam::kCamStateMine;
            }
            return 0;
        default:
            return -LX_ENOTTY;
    }
}

} // namespace

static volatile uint32_t g_camera_opened = 0;

static bool has_camera_bridge() {
    if (g_rootfs_len == 0) return false;
    char buf[512];
    lx_strlcpy(buf, g_rootfs, sizeof(buf));
    if (lx_strlcat(buf, plxcam::kPlxCamSocketRel, sizeof(buf)) >= sizeof(buf)) {
        return false;
    }
    return lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD, reinterpret_cast<long>(buf), LX_F_OK) == 0;
}

int camera_emu_match_path(const char* path) {
    if (!path) return -1;
    int cam = -1;
    if (lx_strcmp(path, "/dev/video0") == 0) cam = 0;
    else if (lx_strcmp(path, "/dev/video1") == 0) cam = 1;
    if (cam < 0) return -1;
    return has_camera_bridge() ? cam : -1;
}

int camera_emu_match_fd(int fd) {
    if (lx_atomic_load_acq32(&g_camera_opened) == 0U || fd < 0) return -1;
    struct {
        uint64_t magic;
        uint32_t cam;
        uint32_t pad;
    } head{};
    if (lx_raw_syscall6(NR_pread64, fd, reinterpret_cast<long>(&head),
                        static_cast<long>(sizeof(head)), 0) != static_cast<long>(sizeof(head))) {
        return -1;
    }
    if (head.magic != plxcam::kPlxCamMagic) return -1;
    if (head.cam != 0U && head.cam != 1U) return -1;
    return static_cast<int>(head.cam);
}

long camera_emu_open(int cam, int flags) {
    if (cam != 0 && cam != 1) return -LX_ENOENT;
    unsigned int mflags = (flags & LX_O_CLOEXEC) ? LX_MFD_CLOEXEC : 0U;
    long fd = lx_raw_syscall6(NR_memfd_create, reinterpret_cast<long>("video"), mflags);
    if (fd < 0) return fd;

    plxcam::PlxCameraShared hdr{};
    hdr.magic = plxcam::kPlxCamMagic;
    hdr.cam = static_cast<uint32_t>(cam);
    hdr.w = 640U;
    hdr.h = 480U;
    hdr.fourcc = plxcam::kFourccYuv420;
    hdr.line = 640U;
    hdr.size = 460800U;

    long r = lx_raw_syscall6(NR_ftruncate, fd, static_cast<long>(plxcam::kPlxCamDataOffset));
    if (r == 0) {
        long w = lx_raw_syscall6(NR_pwrite64, fd, reinterpret_cast<long>(&hdr),
                                 static_cast<long>(sizeof(hdr)), 0);
        if (w != static_cast<long>(sizeof(hdr))) r = -LX_EINVAL;
    }
    if (r < 0) {
        lx_raw_syscall6(NR_close, fd);
        return r;
    }
    if (flags & LX_O_NONBLOCK) {
        lx_raw_syscall6(NR_fcntl, fd, LX_F_SETFL, LX_O_NONBLOCK);
    }
    lx_atomic_store_rel32(&g_camera_opened, 1U);
    return fd;
}

void camera_emu_fill_stat(lx_stat* st, int cam) {
    if (!st) return;
    lx_memset(st, 0, sizeof(*st));
    st->st_mode = LX_S_IFCHR | 0666U;
    st->st_nlink = 1;
    st->st_uid = 0;
    st->st_gid = 0;
    st->st_rdev = (81ULL << 8) | static_cast<uint64_t>(0x40 + cam);
    st->st_size = 0;
    st->st_blksize = 4096;
}

void camera_emu_fill_statx(lx_statx* sx, int cam) {
    if (!sx) return;
    lx_memset(sx, 0, sizeof(*sx));
    sx->stx_mask = LX_STATX_BASIC_STATS;
    sx->stx_mode = static_cast<uint16_t>(LX_S_IFCHR | 0666U);
    sx->stx_nlink = 1;
    sx->stx_uid = 0;
    sx->stx_gid = 0;
    sx->stx_rdev_major = 81U;
    sx->stx_rdev_minor = static_cast<uint32_t>(0x40 + cam);
    sx->stx_size = 0;
    sx->stx_blksize = 4096U;
}

long camera_emu_ioctl(int fd, uint32_t cmd, void* arg, uint64_t caller_sigmask) {
    uint64_t magic = 0;
    if (lx_raw_syscall6(NR_pread64, fd, reinterpret_cast<long>(&magic), 8, 0) != 8 ||
        magic != plxcam::kPlxCamMagic) {
        return lx_raw_syscall6(NR_ioctl, fd, static_cast<long>(cmd),
                               reinterpret_cast<long>(arg));
    }
    long mapped = lx_raw_syscall6(NR_mmap, 0, static_cast<long>(plxcam::kPlxCamDataOffset),
                                  LX_PROT_READ | LX_PROT_WRITE, LX_MAP_SHARED, fd, 0);
    if (mapped < 0 && mapped > -4096) {
        return mapped;
    }
    auto* hdr = reinterpret_cast<plxcam::PlxCameraShared*>(mapped);
    long res = cam_answer(hdr, fd, cmd, arg, caller_sigmask);
    lx_raw_syscall6(NR_munmap, mapped, static_cast<long>(plxcam::kPlxCamDataOffset));
    return res;
}

} // namespace lx
