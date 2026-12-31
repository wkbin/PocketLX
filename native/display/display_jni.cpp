#include "gpu_presenter.h"
#include "gpu_server.h"
#include "pulse_audio_server.h"
#include "wayland_compositor.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_DisplayJNI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_DisplayJNI", __VA_ARGS__)

namespace {

JavaVM* gJavaVm = nullptr;

std::string jstrToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jchar* chars = env->GetStringChars(s, nullptr);
    const jsize len = env->GetStringLength(s);
    if (!chars || len <= 0) {
        if (chars) env->ReleaseStringChars(s, chars);
        return {};
    }
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3u);
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu && i + 1 < len) {
            uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00u && lo <= 0xDFFFu) {
                cp = 0x10000u + (((cp - 0xD800u) << 10) | (lo - 0xDC00u));
                ++i;
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }
        if (cp <= 0x7Fu) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

jstring stdToJstr(JNIEnv* env, const std::string& utf8) {
    if (utf8.empty()) {
        return env->NewString(nullptr, 0);
    }
    std::vector<jchar> u16;
    u16.reserve(utf8.size());
    const size_t n = utf8.size();
    size_t i = 0;
    while (i < n) {
        uint8_t b0 = static_cast<uint8_t>(utf8[i]);
        uint32_t cp = 0xFFFDu;
        if (b0 < 0x80u) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n) {
            uint8_t b1 = static_cast<uint8_t>(utf8[i + 1]);
            if ((b1 & 0xC0u) == 0x80u) {
                cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu);
                if (cp < 0x80u) cp = 0xFFFDu;
                i += 2;
            } else {
                i += 1;
            }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n) {
            uint8_t b1 = static_cast<uint8_t>(utf8[i + 1]);
            uint8_t b2 = static_cast<uint8_t>(utf8[i + 2]);
            if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u) {
                cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
                if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) cp = 0xFFFDu;
                i += 3;
            } else {
                i += 1;
            }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n) {
            uint8_t b1 = static_cast<uint8_t>(utf8[i + 1]);
            uint8_t b2 = static_cast<uint8_t>(utf8[i + 2]);
            uint8_t b3 = static_cast<uint8_t>(utf8[i + 3]);
            if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u && (b3 & 0xC0u) == 0x80u) {
                cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) | ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
                if (cp < 0x10000u || cp > 0x10FFFFu) cp = 0xFFFDu;
                i += 4;
            } else {
                i += 1;
            }
        } else {
            i += 1;
        }
        if (cp <= 0xFFFFu) {
            u16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000u;
            u16.push_back(static_cast<jchar>(0xD800u + (cp >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00u + (cp & 0x3FFu)));
        }
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

struct PocketLxDisplayEngine {
    pocketlx::GpuPresenter presenter;
    std::unique_ptr<pocketlx::WaylandCompositor> compositor;
    std::unique_ptr<pocketlx::PocketLxGpuServer> gpuServer;
    std::unique_ptr<pocketlx::PulseAudioServer> audioServer;

    bool gpuReady = false;
    bool serversReady = false;
    std::string initError;

    std::mutex cbMutex;
    jobject clipboardListener = nullptr;
    jmethodID clipboardMethod = nullptr;
    jobject clipboardImageListener = nullptr;
    jmethodID clipboardImageMethod = nullptr;

    ~PocketLxDisplayEngine() {
        if (audioServer) audioServer->stop();
        if (gpuServer) gpuServer->stop();
        if (compositor) compositor->stop();
        presenter.shutdown();
    }
};

PocketLxDisplayEngine* fromHandle(jlong handle) {
    if (handle == 0) return nullptr;
    return reinterpret_cast<PocketLxDisplayEngine*>(static_cast<intptr_t>(handle));
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gJavaVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeCreate(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring jWaylandSocketPath,
        jstring jGpuSocketPath) {
    std::string waylandPath = jstrToStd(env, jWaylandSocketPath);
    std::string gpuPath = jstrToStd(env, jGpuSocketPath);

    auto engine = std::make_unique<PocketLxDisplayEngine>();
    engine->gpuReady = engine->presenter.initialize();
    if (!engine->gpuReady) {
        engine->initError = "Hardware GPU initialization failed (zero CPU fallback)";
        LOGE("%s: %s", engine->initError.c_str(), engine->presenter.getGpuInfoJson().c_str());
        return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
    }

    if (!waylandPath.empty()) {
        engine->compositor = std::make_unique<pocketlx::WaylandCompositor>(waylandPath, engine->presenter);
        if (!engine->compositor->start()) {
            engine->initError = "WaylandCompositor failed to listen on " + waylandPath;
            LOGE("%s", engine->initError.c_str());
            return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
        }
    }

    if (!gpuPath.empty() && engine->compositor) {
        engine->gpuServer = std::make_unique<pocketlx::PocketLxGpuServer>(
            gpuPath, engine->presenter, *engine->compositor);
        if (!engine->gpuServer->start()) {
            engine->initError = "PocketLxGpuServer failed to listen on " + gpuPath;
            LOGE("%s", engine->initError.c_str());
            return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
        }
    }

    engine->serversReady = true;
    LOGI("PocketLxDisplayEngine created: %s", engine->presenter.getGpuInfoJson().c_str());
    return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeAttachSurface(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jobject jSurface,
        jint width,
        jint height,
        jint dpi,
        jfloat refreshHz) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->gpuReady || !jSurface || width <= 0 || height <= 0) {
        return JNI_FALSE;
    }

    ANativeWindow* win = ANativeWindow_fromSurface(env, jSurface);
    if (!win) {
        LOGE("ANativeWindow_fromSurface returned null for displayId=%d", displayId);
        return JNI_FALSE;
    }

    bool ok = eng->presenter.attachSurface(displayId, win, width, height, dpi, refreshHz);
    ANativeWindow_release(win); // GpuPresenter::attachSurface acquires its own reference
    if (!ok) {
        return JNI_FALSE;
    }

    if (eng->compositor) {
        eng->compositor->onDisplayAttached(displayId, width, height, dpi, refreshHz);
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeAttachSurfaceScaled(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jobject jSurface,
        jint width,
        jint height,
        jint logicalWidth,
        jint logicalHeight,
        jint dpi,
        jfloat refreshHz) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->gpuReady || !jSurface || width <= 0 || height <= 0) {
        return JNI_FALSE;
    }

    ANativeWindow* win = ANativeWindow_fromSurface(env, jSurface);
    if (!win) {
        LOGE("ANativeWindow_fromSurface returned null for displayId=%d", displayId);
        return JNI_FALSE;
    }

    int effW = (logicalWidth > 0) ? logicalWidth : width;
    int effH = (logicalHeight > 0) ? logicalHeight : height;
    bool ok = eng->presenter.attachSurface(displayId, win, width, height, dpi, refreshHz, effW, effH);
    ANativeWindow_release(win); // GpuPresenter::attachSurface acquires its own reference
    if (!ok) {
        return JNI_FALSE;
    }

    if (eng->compositor) {
        eng->compositor->onDisplayAttached(displayId, effW, effH, dpi, refreshHz);
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeResizeSurface(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jint width,
        jint height,
        jint dpi,
        jfloat refreshHz) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->gpuReady || width <= 0 || height <= 0) return;

    if (eng->presenter.resizeSurface(displayId, width, height, dpi, refreshHz)) {
        if (eng->compositor) {
            eng->compositor->onDisplayResized(displayId, width, height, dpi, refreshHz);
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeResizeSurfaceScaled(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jint width,
        jint height,
        jint logicalWidth,
        jint logicalHeight,
        jint dpi,
        jfloat refreshHz) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->gpuReady || width <= 0 || height <= 0) return;

    int effW = (logicalWidth > 0) ? logicalWidth : width;
    int effH = (logicalHeight > 0) ? logicalHeight : height;
    if (eng->presenter.resizeSurface(displayId, width, height, dpi, refreshHz, effW, effH)) {
        if (eng->compositor) {
            eng->compositor->onDisplayResized(displayId, effW, effH, dpi, refreshHz);
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeDetachSurface(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint displayId) {
    auto* eng = fromHandle(handle);
    if (!eng) return;

    if (eng->compositor) {
        eng->compositor->onDisplayDetached(displayId);
    }
    eng->presenter.detachSurface(displayId);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeGetGpuInfoJson(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle) {
    auto* eng = fromHandle(handle);
    if (!eng) {
        return env->NewStringUTF("{\"backend\":\"none\",\"vendor\":\"\",\"device\":\"\",\"driver\":\"\",\"active\":false,\"error\":\"invalid display handle\"}");
    }
    std::string json = eng->presenter.getGpuInfoJson();
    if (!eng->initError.empty()) {
        const size_t pos = json.rfind(",\"active\":");
        if (pos != std::string::npos) {
            json = json.substr(0, pos) + ",\"active\":false,\"error\":\"" + jsonEscape(eng->initError) + "\"}";
        } else {
            json = "{\"backend\":\"none\",\"vendor\":\"\",\"device\":\"\",\"driver\":\"\",\"active\":false,\"error\":\"" +
                   jsonEscape(eng->initError) + "\"}";
        }
    }
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetViewportTransform(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jfloat scale,
        jfloat panX,
        jfloat panY) {
    auto* eng = fromHandle(handle);
    if (!eng) return;
    eng->presenter.setViewportTransform(displayId, scale, panX, panY);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeInjectPointer(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint displayId,
        jfloat x,
        jfloat y,
        jfloat dx,
        jfloat dy,
        jint buttons,
        jfloat vscroll,
        jfloat hscroll,
        jboolean isRelative) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor) return;
    eng->compositor->injectPointer(displayId, x, y, dx, dy, buttons, vscroll, hscroll, isRelative == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeInjectKey(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jint linuxKeycode,
        jboolean pressed,
        jint modifiers) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor) return;
    eng->compositor->injectKey(linuxKeycode, pressed == JNI_TRUE, modifiers);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeInjectTextPreedit(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jstring jText,
        jint cursorBegin,
        jint cursorEnd) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor) return;
    eng->compositor->injectTextPreedit(jstrToStd(env, jText), cursorBegin, cursorEnd);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeInjectTextCommit(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jstring jText) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor) return;
    eng->compositor->injectTextCommit(jstrToStd(env, jText));
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetHostClipboard(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jstring jText) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor) return;
    eng->compositor->setHostClipboard(jstrToStd(env, jText));
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetHostClipboardImage(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jbyteArray jData,
        jint mimeId) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->compositor || !jData || mimeId <= 0) return;
    jsize len = env->GetArrayLength(jData);
    if (len <= 0) return;
    jbyte* bytes = env->GetByteArrayElements(jData, nullptr);
    if (!bytes) return;
    eng->compositor->setHostClipboardImage(
        reinterpret_cast<const uint8_t*>(bytes),
        static_cast<size_t>(len),
        static_cast<uint32_t>(mimeId));
    env->ReleaseByteArrayElements(jData, bytes, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetClipboardImageCallback(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jobject callback) {
    auto* eng = fromHandle(handle);
    if (!eng) return;

    {
        std::lock_guard<std::mutex> lk(eng->cbMutex);
        if (eng->clipboardImageListener) {
            env->DeleteGlobalRef(eng->clipboardImageListener);
            eng->clipboardImageListener = nullptr;
            eng->clipboardImageMethod = nullptr;
        }
        if (callback) {
            jclass cls = env->GetObjectClass(callback);
            jmethodID mid = env->GetMethodID(cls, "onGuestClipboardImageChanged", "([BI)V");
            if (!mid) {
                env->ExceptionClear();
            }
            env->DeleteLocalRef(cls);
            if (mid) {
                eng->clipboardImageListener = env->NewGlobalRef(callback);
                eng->clipboardImageMethod = mid;
            }
        }
    }

    if (eng->compositor) {
        if (!callback) {
            eng->compositor->setClipboardImageCallback(nullptr);
        } else {
            eng->compositor->setClipboardImageCallback(
                [eng](const uint8_t* data, size_t len, uint32_t mimeId) {
                    if (!gJavaVm || !data || len == 0) return;
                    JNIEnv* cbEnv = nullptr;
                    bool attached = false;
                    jint st = gJavaVm->GetEnv(reinterpret_cast<void**>(&cbEnv), JNI_VERSION_1_6);
                    if (st == JNI_EDETACHED) {
                        if (gJavaVm->AttachCurrentThread(&cbEnv, nullptr) != JNI_OK) return;
                        attached = true;
                    } else if (st != JNI_OK || !cbEnv) {
                        return;
                    }

                    jobject listenerRef = nullptr;
                    jmethodID mid = nullptr;
                    {
                        std::lock_guard<std::mutex> lk(eng->cbMutex);
                        if (eng->clipboardImageListener && eng->clipboardImageMethod) {
                            listenerRef = cbEnv->NewLocalRef(eng->clipboardImageListener);
                            mid = eng->clipboardImageMethod;
                        }
                    }
                    if (listenerRef && mid) {
                        jbyteArray arr = cbEnv->NewByteArray(static_cast<jsize>(len));
                        if (arr) {
                            cbEnv->SetByteArrayRegion(
                                arr, 0, static_cast<jsize>(len),
                                reinterpret_cast<const jbyte*>(data));
                            cbEnv->CallVoidMethod(listenerRef, mid, arr, static_cast<jint>(mimeId));
                            cbEnv->DeleteLocalRef(arr);
                        }
                        if (cbEnv->ExceptionCheck()) {
                            cbEnv->ExceptionClear();
                        }
                        cbEnv->DeleteLocalRef(listenerRef);
                    }

                    if (attached) {
                        gJavaVm->DetachCurrentThread();
                    }
                });
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetClipboardCallback(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jobject callback) {
    auto* eng = fromHandle(handle);
    if (!eng) return;

    {
        std::lock_guard<std::mutex> lk(eng->cbMutex);
        if (eng->clipboardListener) {
            env->DeleteGlobalRef(eng->clipboardListener);
            eng->clipboardListener = nullptr;
            eng->clipboardMethod = nullptr;
        }
        if (callback) {
            jclass cls = env->GetObjectClass(callback);
            jmethodID mid = env->GetMethodID(cls, "onClipboardChanged", "(Ljava/lang/String;)V");
            if (!mid) {
                env->ExceptionClear();
                mid = env->GetMethodID(cls, "onGuestClipboardChanged", "(Ljava/lang/String;)V");
            }
            if (!mid) {
                env->ExceptionClear();
            }
            env->DeleteLocalRef(cls);
            if (mid) {
                eng->clipboardListener = env->NewGlobalRef(callback);
                eng->clipboardMethod = mid;
            }
        }
    }

    if (eng->compositor) {
        if (!callback) {
            eng->compositor->setClipboardCallback(nullptr);
        } else {
            eng->compositor->setClipboardCallback([eng](const std::string& text) {
                if (!gJavaVm) return;
                JNIEnv* cbEnv = nullptr;
                bool attached = false;
                jint st = gJavaVm->GetEnv(reinterpret_cast<void**>(&cbEnv), JNI_VERSION_1_6);
                if (st == JNI_EDETACHED) {
                    if (gJavaVm->AttachCurrentThread(&cbEnv, nullptr) != JNI_OK) return;
                    attached = true;
                } else if (st != JNI_OK || !cbEnv) {
                    return;
                }

                jobject listenerRef = nullptr;
                jmethodID mid = nullptr;
                {
                    std::lock_guard<std::mutex> lk(eng->cbMutex);
                    if (eng->clipboardListener && eng->clipboardMethod) {
                        listenerRef = cbEnv->NewLocalRef(eng->clipboardListener);
                        mid = eng->clipboardMethod;
                    }
                }
                if (listenerRef && mid) {
                    jstring jText = stdToJstr(cbEnv, text);
                    if (jText) {
                        cbEnv->CallVoidMethod(listenerRef, mid, jText);
                        cbEnv->DeleteLocalRef(jText);
                    }
                    if (cbEnv->ExceptionCheck()) {
                        cbEnv->ExceptionClear();
                    }
                    cbEnv->DeleteLocalRef(listenerRef);
                }

                if (attached) {
                    gJavaVm->DetachCurrentThread();
                }
            });
        }
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeStartAudioServer(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle,
        jstring jPulseSocketPath,
        jboolean playbackEnabled,
        jboolean micEnabled) {
    auto* eng = fromHandle(handle);
    if (!eng) return JNI_FALSE;
    std::string pulsePath = jstrToStd(env, jPulseSocketPath);
    if (pulsePath.empty()) return JNI_FALSE;
    if (eng->audioServer) {
        eng->audioServer->setConfig(playbackEnabled == JNI_TRUE, micEnabled == JNI_TRUE);
        return eng->audioServer->isRunning() ? JNI_TRUE : JNI_FALSE;
    }
    auto srv = std::make_unique<pocketlx::PulseAudioServer>(
        pulsePath, playbackEnabled == JNI_TRUE, micEnabled == JNI_TRUE);
    if (!srv->start()) {
        LOGE("PulseAudioServer failed to start on %s", pulsePath.c_str());
        return JNI_FALSE;
    }
    eng->audioServer = std::move(srv);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeSetAudioConfig(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle,
        jboolean playbackEnabled,
        jboolean micEnabled) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->audioServer) return;
    eng->audioServer->setConfig(playbackEnabled == JNI_TRUE, micEnabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeStopAudioServer(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto* eng = fromHandle(handle);
    if (!eng || !eng->audioServer) return;
    eng->audioServer->stop();
    eng->audioServer.reset();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeDestroy(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle) {
    auto* eng = fromHandle(handle);
    if (!eng) return;

    if (eng->compositor) {
        eng->compositor->setClipboardCallback(nullptr);
        eng->compositor->setClipboardImageCallback(nullptr);
    }
    {
        std::lock_guard<std::mutex> lk(eng->cbMutex);
        if (eng->clipboardListener) {
            env->DeleteGlobalRef(eng->clipboardListener);
            eng->clipboardListener = nullptr;
            eng->clipboardMethod = nullptr;
        }
        if (eng->clipboardImageListener) {
            env->DeleteGlobalRef(eng->clipboardImageListener);
            eng->clipboardImageListener = nullptr;
            eng->clipboardImageMethod = nullptr;
        }
    }
    delete eng;
}
