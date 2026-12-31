#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <atomic>
#include <string>
#include <vector>

#include "root_spec.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_JNI", __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "PocketLX_JNI", __VA_ARGS__)

static std::string jstr_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeSpawn(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring jLoaderPath,
        jstring jRootfsPath,
        jstring jGuestCmd,
        jobjectArray jArgs,
        jobjectArray jEnv,
        jint rows,
        jint cols,
        jboolean debugLog) {

    std::string loaderPath = jstr_to_std(env, jLoaderPath);
    std::string rootfsPath = jstr_to_std(env, jRootfsPath);
    std::string guestCmd   = jstr_to_std(env, jGuestCmd);

    std::vector<std::string> argvStorage;
    argvStorage.push_back(loaderPath);
    argvStorage.push_back("--rootfs");
    argvStorage.push_back(rootfsPath);
    if (debugLog) {
        argvStorage.push_back("--debug");
    }
    argvStorage.push_back(guestCmd);

    if (jArgs != nullptr) {
        jsize argc = env->GetArrayLength(jArgs);
        for (jsize i = 0; i < argc; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jArgs, i));
            argvStorage.push_back(jstr_to_std(env, s));
            env->DeleteLocalRef(s);
        }
    }

    std::vector<std::string> customEnv;
    if (jEnv != nullptr) {
        jsize envc = env->GetArrayLength(jEnv);
        customEnv.reserve(static_cast<size_t>(envc));
        for (jsize i = 0; i < envc; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jEnv, i));
            std::string entry = jstr_to_std(env, s);
            if (!entry.empty()) {
                customEnv.push_back(std::move(entry));
            }
            env->DeleteLocalRef(s);
        }
    }

    auto hasEnvOverride = [&customEnv](const char* keyEq) -> bool {
        const size_t prefixLen = strlen(keyEq);
        for (const auto& e : customEnv) {
            if (e.size() >= prefixLen && e.compare(0, prefixLen, keyEq) == 0) {
                return true;
            }
        }
        return false;
    };

    std::vector<std::string> envStorage;
    if (!hasEnvOverride("TERM="))    envStorage.push_back("TERM=xterm-256color");
    if (!hasEnvOverride("HOME="))    envStorage.push_back("HOME=/root");
    if (!hasEnvOverride("PATH="))    envStorage.push_back("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    if (!hasEnvOverride("LANG="))    envStorage.push_back("LANG=C.UTF-8");
    if (!hasEnvOverride("USER="))    envStorage.push_back("USER=root");
    if (!hasEnvOverride("LOGNAME=")) envStorage.push_back("LOGNAME=root");
    if (debugLog && !hasEnvOverride("__POCKETLX_DEBUG=")) {
        envStorage.push_back("__POCKETLX_DEBUG=1");
    }
    for (auto& e : customEnv) {
        envStorage.push_back(std::move(e));
    }

    // Open master PTY
    int masterFd = posix_openpt(O_RDWR | O_NOCTTY);
    if (masterFd < 0) {
        LOGE("posix_openpt failed: %s", strerror(errno));
        return nullptr;
    }
    if (grantpt(masterFd) != 0 || unlockpt(masterFd) != 0) {
        LOGE("grantpt/unlockpt failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    char slaveName[128] = {};
    int ptn = -1;
    if (ioctl(masterFd, TIOCGPTN, &ptn) == 0) {
        snprintf(slaveName, sizeof(slaveName), "/dev/pts/%d", ptn);
    } else if (ptsname_r(masterFd, slaveName, sizeof(slaveName)) != 0) {
        LOGE("ptsname_r failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    struct winsize ws{};
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 32);
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 96);
    ioctl(masterFd, TIOCSWINSZ, &ws);

    // Prepare C pointer arrays before fork (async-signal-safe in child)
    std::vector<char*> argvPtrs;
    argvPtrs.reserve(argvStorage.size() + 1);
    for (auto& s : argvStorage) argvPtrs.push_back(s.data());
    argvPtrs.push_back(nullptr);

    std::vector<char*> envPtrs;
    envPtrs.reserve(envStorage.size() + 1);
    for (auto& s : envStorage) envPtrs.push_back(s.data());
    envPtrs.push_back(nullptr);

    LOGI("spawning loader=%s rootfs=%s cmd=%s", loaderPath.c_str(), rootfsPath.c_str(), guestCmd.c_str());

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    if (pid == 0) {
        // Child process
        close(masterFd);
        setsid();

        int slaveFd = open(slaveName, O_RDWR);
        if (slaveFd < 0) {
            _exit(126);
        }
        ioctl(slaveFd, TIOCSCTTY, 0);

        // Disable ONLCR/echo? Leave canonical tty defaults so interactive shell works naturally.
        dup2(slaveFd, STDIN_FILENO);
        dup2(slaveFd, STDOUT_FILENO);
        dup2(slaveFd, STDERR_FILENO);
        if (slaveFd > STDERR_FILENO) {
            close(slaveFd);
        }

        // Close inherited host FDs (Binder, ashmem, sockets, etc.) before execve.
        for (int fd = 3; fd < 4096; ++fd) {
            close(fd);
        }

        // Start inside rootfs
        if (chdir(rootfsPath.c_str()) != 0) {
            const char msg[] = "[PocketLX] chdir(rootfs) failed\n";
            write(STDERR_FILENO, msg, sizeof(msg) - 1);
        }

        execve(loaderPath.c_str(), argvPtrs.data(), envPtrs.data());

        // Only reached if execve failed
        const char* err = strerror(errno);
        write(STDERR_FILENO, "[PocketLX] execve(liblxloader.so) failed: ", 42);
        write(STDERR_FILENO, err, strlen(err));
        write(STDERR_FILENO, "\n", 1);
        _exit(125);
    }

    // Parent process
    int fcntlFlags = fcntl(masterFd, F_GETFD);
    if (fcntlFlags >= 0) {
        fcntl(masterFd, F_SETFD, fcntlFlags | FD_CLOEXEC);
    }

    jintArray result = env->NewIntArray(2);
    jint vals[2] = {masterFd, static_cast<jint>(pid)};
    env->SetIntArrayRegion(result, 0, 2, vals);
    return result;
}

static std::string shellSingleQuote(const std::string& input) {
    std::string out;
    out.reserve(input.size() + 2);
    out.push_back('\'');
    for (char c : input) {
        if (c == '\'') {
            out += "'\\''";
        } else {
            out.push_back(c);
        }
    }
    out.push_back('\'');
    return out;
}

static bool writeAllFd(int fd, const uint8_t* data, size_t size) {
    size_t written = 0;
    while (written < size) {
        ssize_t n = write(fd, data + written, size - written);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        written += static_cast<size_t>(n);
    }
    return true;
}

static std::atomic<uint32_t> gRootSpecSeq{0};

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeSpawnRoot(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring jSuPath,
        jstring jRootHelperPath,
        jstring jRootfsPath,
        jstring jGuestCmd,
        jobjectArray jArgs,
        jobjectArray jEnv,
        jint rows,
        jint cols,
        jboolean debugLog) {

    std::string suPath         = jstr_to_std(env, jSuPath);
    std::string rootHelperPath = jstr_to_std(env, jRootHelperPath);
    std::string rootfsPath     = jstr_to_std(env, jRootfsPath);
    std::string guestCmd       = jstr_to_std(env, jGuestCmd);

    if (rootHelperPath.empty() || rootfsPath.empty() || guestCmd.empty()) {
        LOGE("nativeSpawnRoot invalid empty path/command");
        return nullptr;
    }

    lxroot::RootLaunchSpec spec;
    spec.flags = debugLog ? lxroot::kSpecFlagDebug : 0u;
    spec.rootfsPath = rootfsPath;
    spec.guestCmd = guestCmd;
    spec.argv.push_back(guestCmd);

    if (jArgs != nullptr) {
        jsize argc = env->GetArrayLength(jArgs);
        for (jsize i = 0; i < argc; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jArgs, i));
            spec.argv.push_back(jstr_to_std(env, s));
            env->DeleteLocalRef(s);
        }
    }

    std::vector<std::string> customEnv;
    if (jEnv != nullptr) {
        jsize envc = env->GetArrayLength(jEnv);
        customEnv.reserve(static_cast<size_t>(envc));
        for (jsize i = 0; i < envc; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jEnv, i));
            std::string entry = jstr_to_std(env, s);
            if (!entry.empty()) {
                customEnv.push_back(std::move(entry));
            }
            env->DeleteLocalRef(s);
        }
    }

    auto hasEnvOverride = [&customEnv](const char* keyEq) -> bool {
        const size_t prefixLen = strlen(keyEq);
        for (const auto& e : customEnv) {
            if (e.size() >= prefixLen && e.compare(0, prefixLen, keyEq) == 0) {
                return true;
            }
        }
        return false;
    };

    if (!hasEnvOverride("TERM="))    spec.envp.push_back("TERM=xterm-256color");
    if (!hasEnvOverride("HOME="))    spec.envp.push_back("HOME=/root");
    if (!hasEnvOverride("PATH="))    spec.envp.push_back("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    if (!hasEnvOverride("LANG="))    spec.envp.push_back("LANG=C.UTF-8");
    if (!hasEnvOverride("USER="))    spec.envp.push_back("USER=root");
    if (!hasEnvOverride("LOGNAME=")) spec.envp.push_back("LOGNAME=root");
    for (auto& e : customEnv) {
        spec.envp.push_back(std::move(e));
    }

    std::vector<uint8_t> specBytes;
    if (!lxroot::serializeRootSpec(spec, specBytes)) {
        LOGE("nativeSpawnRoot serializeRootSpec failed");
        return nullptr;
    }

    std::string tmpDir = rootfsPath;
    if (!tmpDir.empty() && tmpDir.back() == '/') tmpDir.pop_back();
    tmpDir += "/tmp";
    if (mkdir(tmpDir.c_str(), 01777) != 0 && errno != EEXIST) {
        LOGE("nativeSpawnRoot mkdir(%s) failed: %s", tmpDir.c_str(), strerror(errno));
    }
    chmod(tmpDir.c_str(), 01777);

    uint32_t seq = gRootSpecSeq.fetch_add(1, std::memory_order_relaxed);
    std::string specPath = tmpDir + "/.pocketlx_root_spec_" +
            std::to_string(static_cast<long long>(getpid())) + "_" +
            std::to_string(seq) + ".bin";

    int specFd = open(specPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (specFd < 0) {
        LOGE("nativeSpawnRoot open(%s) failed: %s", specPath.c_str(), strerror(errno));
        return nullptr;
    }
    bool writeOk = writeAllFd(specFd, specBytes.data(), specBytes.size());
    close(specFd);
    if (!writeOk) {
        unlink(specPath.c_str());
        LOGE("nativeSpawnRoot write spec failed: %s", strerror(errno));
        return nullptr;
    }

    // Open master PTY
    int masterFd = posix_openpt(O_RDWR | O_NOCTTY);
    if (masterFd < 0) {
        unlink(specPath.c_str());
        LOGE("nativeSpawnRoot posix_openpt failed: %s", strerror(errno));
        return nullptr;
    }
    if (grantpt(masterFd) != 0 || unlockpt(masterFd) != 0) {
        unlink(specPath.c_str());
        LOGE("nativeSpawnRoot grantpt/unlockpt failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    char slaveName[128] = {};
    int ptn = -1;
    if (ioctl(masterFd, TIOCGPTN, &ptn) == 0) {
        snprintf(slaveName, sizeof(slaveName), "/dev/pts/%d", ptn);
    } else if (ptsname_r(masterFd, slaveName, sizeof(slaveName)) != 0) {
        unlink(specPath.c_str());
        LOGE("nativeSpawnRoot ptsname_r failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    struct winsize ws{};
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 32);
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 96);
    ioctl(masterFd, TIOCSWINSZ, &ws);

    std::string suBin = suPath.empty() ? "su" : suPath;
    std::string cmdStr = "exec " + shellSingleQuote(rootHelperPath) + " --spec " + shellSingleQuote(specPath);

    LOGI("spawning root su=%s helper=%s rootfs=%s cmd=%s",
         suBin.c_str(), rootHelperPath.c_str(), rootfsPath.c_str(), guestCmd.c_str());

    pid_t pid = fork();
    if (pid < 0) {
        unlink(specPath.c_str());
        LOGE("nativeSpawnRoot fork failed: %s", strerror(errno));
        close(masterFd);
        return nullptr;
    }

    if (pid == 0) {
        close(masterFd);
        setsid();

        int slaveFd = open(slaveName, O_RDWR);
        if (slaveFd < 0) {
            _exit(126);
        }
        ioctl(slaveFd, TIOCSCTTY, 0);

        dup2(slaveFd, STDIN_FILENO);
        dup2(slaveFd, STDOUT_FILENO);
        dup2(slaveFd, STDERR_FILENO);
        if (slaveFd > STDERR_FILENO) {
            close(slaveFd);
        }

        for (int fd = 3; fd < 4096; ++fd) {
            close(fd);
        }

        char* suArgv[] = {
            suBin.data(),
            const_cast<char*>("-c"),
            cmdStr.data(),
            nullptr
        };
        execvp(suBin.c_str(), suArgv);

        const char* err = strerror(errno);
        write(STDERR_FILENO, "[PocketLX-Root] execvp(su) failed: ", 35);
        write(STDERR_FILENO, err, strlen(err));
        write(STDERR_FILENO, "\n", 1);
        _exit(125);
    }

    int fcntlFlags = fcntl(masterFd, F_GETFD);
    if (fcntlFlags >= 0) {
        fcntl(masterFd, F_SETFD, fcntlFlags | FD_CLOEXEC);
    }

    jintArray result = env->NewIntArray(2);
    jint vals[2] = {masterFd, static_cast<jint>(pid)};
    env->SetIntArrayRegion(result, 0, 2, vals);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeRead(
        JNIEnv* env, jobject /*thiz*/, jint fd, jbyteArray buf) {
    if (fd < 0 || !buf) return -1;
    jsize cap = env->GetArrayLength(buf);
    if (cap <= 0) return 0;

    std::vector<jbyte> tmp(static_cast<size_t>(cap));
    ssize_t n;
    do {
        n = read(fd, tmp.data(), static_cast<size_t>(cap));
    } while (n < 0 && errno == EINTR);

    if (n > 0) {
        env->SetByteArrayRegion(buf, 0, static_cast<jsize>(n), tmp.data());
        return static_cast<jint>(n);
    }
    if (n == 0) return 0;
    if (errno == EIO) return 0; // PTY slave closed
    return -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeWrite(
        JNIEnv* env, jobject /*thiz*/, jint fd, jbyteArray data) {
    if (fd < 0 || !data) return -1;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return 0;

    jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return -1;

    ssize_t total = 0;
    while (total < len) {
        ssize_t n = write(fd, bytes + total, static_cast<size_t>(len - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
            return -1;
        }
        total += n;
    }

    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    return static_cast<jint>(total);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeResize(
        JNIEnv* /*env*/, jobject /*thiz*/, jint fd, jint rows, jint cols) {
    if (fd < 0) return;
    struct winsize ws{};
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 24);
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 80);
    ioctl(fd, TIOCSWINSZ, &ws);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeWaitPid(
        JNIEnv* /*env*/, jobject /*thiz*/, jint pid, jboolean noHang) {
    if (pid <= 0) return -1;
    int status = 0;
    int opts = noHang ? WNOHANG : 0;
    pid_t r = waitpid(static_cast<pid_t>(pid), &status, opts);
    if (r == 0) return -2; // still running
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeKill(
        JNIEnv* /*env*/, jobject /*thiz*/, jint pid, jint sig) {
    if (pid > 0) {
        kill(-static_cast<pid_t>(pid), sig); // kill process group
        kill(static_cast<pid_t>(pid), sig);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeClose(
        JNIEnv* /*env*/, jobject /*thiz*/, jint fd) {
    if (fd >= 0) {
        close(fd);
    }
}
