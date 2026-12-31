#include <android/log.h>
#include <errno.h>
#include <jni.h>
#include <linux/futex.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <string>
#include <vector>

#include "camera_proto.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_CameraJNI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_CameraJNI", __VA_ARGS__)

namespace {

struct CameraServer {
    int listenFd = -1;
    int wakeFd = -1;
    std::string socketPath;
    std::atomic<bool> closed{false};
    std::atomic<bool> unlinked{false};
};

struct CameraSession {
    plxcam::PlxCameraShared* shared = nullptr;
    size_t mapSize = 0;
    uint32_t gen = 0;
    uint32_t w = 0;
    uint32_t h = 0;
    uint32_t fourcc = 0;
    uint32_t step = 0;
    uint32_t count = 0;
};

uint64_t nowUs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

bool isSessionLive(const CameraSession* s) {
    if (!s || !s->shared) return false;
    return s->shared->streaming != 0U &&
           s->shared->gen == s->gen &&
           (nowUs() / 1000ULL) - s->shared->beat_ms < 3000ULL;
}

void buildSampleMap(int* ox, int* oy, int w, int h, int sw, int sh,
                    int turn, int lineStride, int pixelStride) {
    if (w <= 0 || h <= 0 || sw <= 0 || sh <= 0) return;
    int uw = (turn % 180 != 0) ? sh : sw;
    int uh = (turn % 180 != 0) ? sw : sh;
    int cw = uw;
    int ch = static_cast<int>(static_cast<int64_t>(uw) * h / w);
    if (ch > uh) {
        ch = uh;
        cw = static_cast<int>(static_cast<int64_t>(uh) * w / h);
    }
    if (cw < 1) cw = 1;
    if (ch < 1) ch = 1;
    int cx = (uw - cw) / 2;
    int cy = (uh - ch) / 2;
    for (int x = 0; x < w; ++x) {
        int u = cx + (2 * x + 1) * cw / (2 * w);
        if (u < 0) u = 0;
        if (u >= uw) u = uw - 1;
        ox[x] = (turn == 0)   ? (u * pixelStride) :
                (turn == 180) ? ((sw - 1 - u) * pixelStride) :
                (turn == 90)  ? ((sh - 1 - u) * lineStride) :
                                (u * lineStride);
    }
    for (int y = 0; y < h; ++y) {
        int v = cy + (2 * y + 1) * ch / (2 * h);
        if (v < 0) v = 0;
        if (v >= uh) v = uh - 1;
        oy[y] = (turn == 0)   ? (v * lineStride) :
                (turn == 180) ? ((sh - 1 - v) * lineStride) :
                (turn == 90)  ? (v * pixelStride) :
                                ((sw - 1 - v) * pixelStride);
    }
}

void copyPlane(uint8_t* dst, int dstLine, int dstPx,
               const uint8_t* src, const int* ox, const int* oy, int w, int h) {
    for (int y = 0; y < h; ++y, dst += dstLine) {
        const uint8_t* row = src + oy[y];
        for (int x = 0; x < w; ++x) {
            dst[x * dstPx] = row[ox[x]];
        }
    }
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeCreateServer(
        JNIEnv* env, jobject /*thiz*/, jstring jSocketPath) {
    if (!jSocketPath) return 0L;
    const char* raw = env->GetStringUTFChars(jSocketPath, nullptr);
    std::string path = raw ? raw : "";
    if (raw) env->ReleaseStringUTFChars(jSocketPath, raw);
    if (path.empty()) return 0L;

    struct sockaddr_un addr{};
    if (path.size() >= sizeof(addr.sun_path)) {
        LOGE("Camera socket path too long: %s", path.c_str());
        return 0L;
    }

    // Ensure parent directory exists.
    size_t slash = path.find_last_of('/');
    if (slash != std::string::npos && slash > 0) {
        std::string dir = path.substr(0, slash);
        std::string cur;
        for (size_t i = 0; i <= dir.size(); ++i) {
            if (i == dir.size() || dir[i] == '/') {
                if (!cur.empty() && cur != "/") {
                    mkdir(cur.c_str(), 0755);
                }
            }
            if (i < dir.size()) cur.push_back(dir[i]);
        }
    }

    unlink(path.c_str());
    int listenFd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (listenFd < 0) {
        LOGE("socket() failed: %s", strerror(errno));
        return 0L;
    }
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, path.c_str(), sizeof(addr.sun_path) - 1);
    if (bind(listenFd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0 ||
        listen(listenFd, 8) != 0) {
        LOGE("bind/listen(%s) failed: %s", path.c_str(), strerror(errno));
        close(listenFd);
        return 0L;
    }
    chmod(path.c_str(), 0666);

    int wakeFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (wakeFd < 0) {
        close(listenFd);
        unlink(path.c_str());
        return 0L;
    }

    auto* srv = new CameraServer();
    srv->listenFd = listenFd;
    srv->wakeFd = wakeFd;
    srv->socketPath = std::move(path);
    LOGI("Camera server listening on %s", srv->socketPath.c_str());
    return reinterpret_cast<jlong>(srv);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeAcceptSession(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong serverHandle) {
    auto* srv = reinterpret_cast<CameraServer*>(serverHandle);
    if (!srv) return 0L;

    while (!srv->closed.load(std::memory_order_acquire)) {
        struct pollfd pfds[2]{};
        pfds[0].fd = srv->listenFd;
        pfds[0].events = POLLIN;
        pfds[1].fd = srv->wakeFd;
        pfds[1].events = POLLIN;

        int pr = poll(pfds, 2, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return 0L;
        }
        if (srv->closed.load(std::memory_order_acquire) || (pfds[1].revents & POLLIN)) {
            return 0L;
        }
        if (!(pfds[0].revents & POLLIN)) continue;

        int cfd = accept4(srv->listenFd, nullptr, nullptr, SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return 0L;
        }
        struct timeval tv{1, 0};
        setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

        char tag = 0;
        char cmsgBuf[CMSG_SPACE(sizeof(int))]{};
        struct iovec iov{&tag, 1};
        struct msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsgBuf;
        msg.msg_controllen = sizeof(cmsgBuf);
        ssize_t n = recvmsg(cfd, &msg, MSG_CMSG_CLOEXEC);
        close(cfd);

        struct cmsghdr* cmsg = (n > 0) ? CMSG_FIRSTHDR(&msg) : nullptr;
        if (!cmsg || cmsg->cmsg_type != SCM_RIGHTS || cmsg->cmsg_len != CMSG_LEN(sizeof(int))) {
            continue;
        }
        int memFd = -1;
        memcpy(&memFd, CMSG_DATA(cmsg), sizeof(int));
        if (memFd < 0) continue;

        struct stat st{};
        void* mapped = MAP_FAILED;
        if (fstat(memFd, &st) == 0 && st.st_size > static_cast<off_t>(plxcam::kPlxCamDataOffset)) {
            mapped = mmap(nullptr, static_cast<size_t>(st.st_size),
                          PROT_READ | PROT_WRITE, MAP_SHARED, memFd, 0);
        }
        close(memFd);
        if (mapped == MAP_FAILED) continue;

        auto* shared = reinterpret_cast<plxcam::PlxCameraShared*>(mapped);
        CameraSession tmp{
            shared,
            static_cast<size_t>(st.st_size),
            shared->gen,
            shared->w,
            shared->h,
            shared->fourcc,
            shared->step,
            shared->count
        };
        uint64_t needBytes = static_cast<uint64_t>(tmp.w) * tmp.h * 2ULL;
        if (tmp.fourcc != plxcam::kFourccYuyv) {
            needBytes = needBytes * 3ULL / 4ULL;
        }
        if (shared->magic != plxcam::kPlxCamMagic ||
            tmp.count == 0 || tmp.count > plxcam::kPlxCamBufs ||
            tmp.w == 0 || tmp.h == 0 || tmp.w > 4096 || tmp.h > 4096 ||
            ((tmp.w | tmp.h) & 1U) != 0 ||
            tmp.step < needBytes ||
            static_cast<uint64_t>(plxcam::kPlxCamDataOffset) +
                static_cast<uint64_t>(tmp.step) * tmp.count > tmp.mapSize) {
            munmap(mapped, static_cast<size_t>(st.st_size));
            continue;
        }

        auto* session = new CameraSession(tmp);
        return reinterpret_cast<jlong>(session);
    }
    return 0L;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeSignalStop(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong serverHandle) {
    auto* srv = reinterpret_cast<CameraServer*>(serverHandle);
    if (!srv) return;
    srv->closed.store(true, std::memory_order_release);
    if (srv->wakeFd >= 0) {
        uint64_t one = 1;
        ssize_t wn = write(srv->wakeFd, &one, sizeof(one));
        (void)wn;
    }
    if (!srv->unlinked.exchange(true, std::memory_order_acq_rel) && !srv->socketPath.empty()) {
        unlink(srv->socketPath.c_str());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeCloseServer(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong serverHandle) {
    auto* srv = reinterpret_cast<CameraServer*>(serverHandle);
    if (!srv) return;
    srv->closed.store(true, std::memory_order_release);
    if (srv->listenFd >= 0) {
        close(srv->listenFd);
        srv->listenFd = -1;
    }
    if (srv->wakeFd >= 0) {
        close(srv->wakeFd);
        srv->wakeFd = -1;
    }
    if (!srv->unlinked.exchange(true, std::memory_order_acq_rel) && !srv->socketPath.empty()) {
        unlink(srv->socketPath.c_str());
    }
    delete srv;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeSessionInfo(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong sessionHandle, jint what) {
    auto* s = reinterpret_cast<CameraSession*>(sessionHandle);
    if (!s || !s->shared) return 0;
    if (what == 0) return static_cast<jint>(s->shared->cam);
    if (what == 1) return static_cast<jint>(s->w);
    return static_cast<jint>(s->h);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeSessionLive(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong sessionHandle) {
    auto* s = reinterpret_cast<CameraSession*>(sessionHandle);
    return isSessionLive(s) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeEndSession(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong sessionHandle) {
    auto* s = reinterpret_cast<CameraSession*>(sessionHandle);
    if (!s) return;
    if (s->shared) {
        __sync_bool_compare_and_swap(&s->shared->served, s->gen, 0U);
        munmap(s->shared, s->mapSize);
    }
    delete s;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_wkbin_pocketlx_camera_PocketLxCameraNative_nativeSubmitFrame(
        JNIEnv* env, jobject /*thiz*/, jlong sessionHandle,
        jobject jY, jobject jU, jobject jV,
        jint yLine, jint cLine, jint cPx,
        jint vLine, jint vPx,
        jint sw, jint sh, jint turn) {
    auto* s = reinterpret_cast<CameraSession*>(sessionHandle);
    if (!isSessionLive(s)) return JNI_FALSE;
    if (sw < 2 || sh < 2 || yLine <= 0 || cLine <= 0 || cPx <= 0 || vLine <= 0 || vPx <= 0) {
        return JNI_TRUE;
    }
    auto* c = s->shared;

    int slot = -1;
    for (uint32_t i = 0; i < s->count; ++i) {
        if (c->b[i].state == plxcam::kCamStateQueued) {
            if (slot < 0 ||
                static_cast<int32_t>(c->b[i].order - c->b[slot].order) < 0) {
                slot = static_cast<int>(i);
            }
        }
    }
    if (slot < 0) {
        // Guest hasn't queued a buffer; drop this frame gracefully.
        return JNI_TRUE;
    }

    auto* Y = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(jY));
    auto* U = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(jU));
    auto* V = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(jV));
    if (!Y || !U || !V) return JNI_TRUE;

    jlong yCap = env->GetDirectBufferCapacity(jY);
    jlong uCap = env->GetDirectBufferCapacity(jU);
    jlong vCap = env->GetDirectBufferCapacity(jV);
    int csw = sw / 2;
    int csh = sh / 2;
    jlong yNeed = static_cast<jlong>(sh - 1) * static_cast<jlong>(yLine) + static_cast<jlong>(sw);
    jlong uNeed = static_cast<jlong>(csh - 1) * static_cast<jlong>(cLine) +
                  static_cast<jlong>(csw - 1) * static_cast<jlong>(cPx) + 1;
    jlong vNeed = static_cast<jlong>(csh - 1) * static_cast<jlong>(vLine) +
                  static_cast<jlong>(csw - 1) * static_cast<jlong>(vPx) + 1;
    if (yCap < yNeed || uCap < uNeed || vCap < vNeed) {
        return JNI_TRUE;
    }

    uint64_t ts = nowUs();
    __sync_synchronize();

    int w = static_cast<int>(s->w);
    int h = static_cast<int>(s->h);
    uint8_t* dst = reinterpret_cast<uint8_t*>(c) + plxcam::kPlxCamDataOffset +
                   static_cast<size_t>(s->step) * static_cast<size_t>(slot);

    const bool distinctV = (vLine != cLine) || (vPx != cPx);
    std::vector<int> maps(static_cast<size_t>(w + h) * (distinctV ? 3u : 2u));
    int* ox = maps.data();
    int* oy = ox + w;
    int* cx = oy + h;
    int* cy = cx + (w / 2);
    int* vx = cx;
    int* vy = cy;

    buildSampleMap(ox, oy, w, h, sw, sh, turn, yLine, 1);
    if (s->fourcc == plxcam::kFourccYuyv) {
        buildSampleMap(cx, cy, w / 2, h, csw, csh, turn, cLine, cPx);
        if (distinctV) {
            vx = cy + h;
            vy = vx + (w / 2);
            buildSampleMap(vx, vy, w / 2, h, csw, csh, turn, vLine, vPx);
        }
        copyPlane(dst, w * 2, 2, Y, ox, oy, w, h);
        copyPlane(dst + 1, w * 2, 4, U, cx, cy, w / 2, h);
        copyPlane(dst + 3, w * 2, 4, V, vx, vy, w / 2, h);
    } else {
        buildSampleMap(cx, cy, w / 2, h / 2, csw, csh, turn, cLine, cPx);
        if (distinctV) {
            vx = cy + (h / 2);
            vy = vx + (w / 2);
            buildSampleMap(vx, vy, w / 2, h / 2, csw, csh, turn, vLine, vPx);
        }
        copyPlane(dst, w, 1, Y, ox, oy, w, h);
        uint8_t* uv = dst + static_cast<size_t>(w) * static_cast<size_t>(h);
        if (s->fourcc == plxcam::kFourccNv12) {
            copyPlane(uv, w, 2, U, cx, cy, w / 2, h / 2);
            copyPlane(uv + 1, w, 2, V, vx, vy, w / 2, h / 2);
        } else {
            copyPlane(uv, w / 2, 1, U, cx, cy, w / 2, h / 2);
            copyPlane(uv + static_cast<size_t>(w) * static_cast<size_t>(h) / 4u,
                      w / 2, 1, V, vx, vy, w / 2, h / 2);
        }
    }

    if (c->gen != s->gen) return JNI_FALSE;
    c->b[slot].timestamp_us = ts;
    uint32_t seq = c->pictures;
    c->pictures = seq + 1U;
    c->b[slot].sequence = seq;
    __sync_synchronize();
    c->b[slot].state = plxcam::kCamStateDone;
    __sync_fetch_and_add(&c->bell, 1U);
    syscall(__NR_futex, &c->bell, FUTEX_WAKE, 0x3FFFFFFF, nullptr, nullptr, 0);
    return JNI_TRUE;
}
