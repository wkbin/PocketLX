#include "gpu_presenter.h"
#include "gpu_server.h"
#include "wayland_compositor.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PocketLX_DisplayJNI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_DisplayJNI", __VA_ARGS__)

namespace {

JavaVM* gJavaVm = nullptr;

std::string jstrToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

struct PocketLxDisplayEngine {
    pocketlx::GpuPresenter presenter;
    std::unique_ptr<pocketlx::WaylandCompositor> compositor;
    std::unique_ptr<pocketlx::PocketLxGpuServer> gpuServer;

    bool gpuReady = false;
    bool serversReady = false;
    std::string error;

    std::mutex cbMutex;
    jobject clipboardListener = nullptr;
    jmethodID clipboardMethod = nullptr;

    ~PocketLxDisplayEngine() {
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
        engine->error = "Hardware GPU initialization failed (zero CPU fallback)";
        LOGE("%s: %s", engine->error.c_str(), engine->presenter.getGpuInfoJson().c_str());
        return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
    }

    if (!waylandPath.empty()) {
        engine->compositor = std::make_unique<pocketlx::WaylandCompositor>(waylandPath, engine->presenter);
        if (!engine->compositor->start()) {
            engine->error = "WaylandCompositor failed to listen on " + waylandPath;
            LOGE("%s", engine->error.c_str());
            return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
        }
    }

    if (!gpuPath.empty() && engine->compositor) {
        engine->gpuServer = std::make_unique<pocketlx::PocketLxGpuServer>(
            gpuPath, engine->presenter, *engine->compositor);
        if (!engine->gpuServer->start()) {
            engine->error = "PocketLxGpuServer failed to listen on " + gpuPath;
            LOGE("%s", engine->error.c_str());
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
                    jstring jText = cbEnv->NewStringUTF(text.c_str());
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

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_display_PocketLxDisplayNative_nativeDestroy(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handle) {
    auto* eng = fromHandle(handle);
    if (!eng) return;

    if (eng->compositor) {
        eng->compositor->setClipboardCallback(nullptr);
    }
    {
        std::lock_guard<std::mutex> lk(eng->cbMutex);
        if (eng->clipboardListener) {
            env->DeleteGlobalRef(eng->clipboardListener);
            eng->clipboardListener = nullptr;
            eng->clipboardMethod = nullptr;
        }
    }
    delete eng;
}
