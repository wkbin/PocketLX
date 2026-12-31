#include "root_spec.h"

#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>

#include <string>
#include <vector>

#ifndef CLONE_NEWNS
#define CLONE_NEWNS 0x00020000
#endif
#ifndef CLONE_NEWUTS
#define CLONE_NEWUTS 0x04000000
#endif
#ifndef CLONE_NEWIPC
#define CLONE_NEWIPC 0x08000000
#endif
#ifndef CLONE_NEWUSER
#define CLONE_NEWUSER 0x10000000
#endif
#ifndef CLONE_NEWPID
#define CLONE_NEWPID 0x20000000
#endif
#ifndef CLONE_NEWNET
#define CLONE_NEWNET 0x40000000
#endif
#ifndef MNT_DETACH
#define MNT_DETACH 2
#endif

namespace {

volatile sig_atomic_t gStopRequested = 0;
volatile sig_atomic_t gEnterChildPid = -1;

void handlePid1Signal(int /*sig*/) {
    gStopRequested = 1;
}

void forwardSignalToEnterChild(int sig) {
    pid_t pid = static_cast<pid_t>(gEnterChildPid);
    if (pid > 1) {
        ::kill(pid, sig);
    }
}

bool readFileBytes(const char* path, std::vector<uint8_t>& out, size_t maxBytes = lxroot::kMaxSpecBytes) {
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    out.clear();
    uint8_t buf[8192];
    while (true) {
        ssize_t n = ::read(fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            return false;
        }
        if (n == 0) break;
        if (out.size() + static_cast<size_t>(n) > maxBytes) {
            ::close(fd);
            return false;
        }
        out.insert(out.end(), buf, buf + n);
    }
    ::close(fd);
    return true;
}

bool mkdirP(const std::string& path, mode_t mode = 0755) {
    if (path.empty()) return false;
    std::string cur;
    cur.reserve(path.size());
    size_t i = 0;
    if (path[0] == '/') {
        cur.push_back('/');
        i = 1;
    }
    while (i <= path.size()) {
        if (i == path.size() || path[i] == '/') {
            if (!cur.empty() && cur != "/") {
                if (::mkdir(cur.c_str(), mode) != 0 && errno != EEXIST) {
                    struct stat st{};
                    if (::stat(cur.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) {
                        return false;
                    }
                }
            }
            if (i == path.size()) break;
            if (cur.empty() || cur.back() != '/') {
                cur.push_back('/');
            }
        } else {
            cur.push_back(path[i]);
        }
        ++i;
    }
    return true;
}

bool dirExists(const std::string& path) {
    struct stat st{};
    return ::stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

bool pathExists(const std::string& path) {
    struct stat st{};
    return ::stat(path.c_str(), &st) == 0;
}

bool isExecutableFile(const std::string& path) {
    struct stat st{};
    if (::stat(path.c_str(), &st) != 0) return false;
    return S_ISREG(st.st_mode) && ::access(path.c_str(), X_OK) == 0;
}

bool isSafeCustomGuestPath(const std::string& path) {
    if (path.empty() || path[0] != '/' || path == "/") return false;
    if (path.find("..") != std::string::npos) return false;
    auto matchesPrefix = [&path](const char* prefix) {
        size_t len = strlen(prefix);
        if (path.size() < len || path.compare(0, len, prefix) != 0) return false;
        return path.size() == len || path[len] == '/';
    };
    if (matchesPrefix("/proc") || matchesPrefix("/sys") || matchesPrefix("/dev") || matchesPrefix("/run")) {
        return false;
    }
    return true;
}

bool startsWith(const std::string& s, const char* prefix) {
    size_t len = strlen(prefix);
    return s.size() >= len && s.compare(0, len, prefix) == 0;
}

std::string stripTrailingSlash(std::string s) {
    while (s.size() > 1 && s.back() == '/') {
        s.pop_back();
    }
    return s;
}

std::string canonicalizeIfPossible(const std::string& path) {
    char buf[4096];
    if (::realpath(path.c_str(), buf) != nullptr) {
        return stripTrailingSlash(std::string(buf));
    }
    return stripTrailingSlash(path);
}

void logDebug(bool enabled, const char* msg) {
    if (enabled) {
        fprintf(stderr, "[PocketLX-Root] %s\n", msg);
    }
}

void bindMountDir(const std::string& src, const std::string& dst, bool recursive, bool debug) {
    if (!dirExists(src)) return;
    if (!mkdirP(dst, 0755)) return;
    unsigned long flags = MS_BIND | (recursive ? MS_REC : 0UL);
    if (::mount(src.c_str(), dst.c_str(), nullptr, flags, nullptr) != 0) {
        if (debug) {
            fprintf(stderr, "[PocketLX-Root] bind mount %s -> %s failed: %s\n",
                    src.c_str(), dst.c_str(), strerror(errno));
        }
    }
}

void bindMountFile(const std::string& src, const std::string& dst, bool debug) {
    if (!pathExists(src)) return;
    int fd = ::open(dst.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0666);
    if (fd >= 0) ::close(fd);
    if (::mount(src.c_str(), dst.c_str(), nullptr, MS_BIND, nullptr) != 0) {
        if (debug) {
            fprintf(stderr, "[PocketLX-Root] bind file %s -> %s failed: %s\n",
                    src.c_str(), dst.c_str(), strerror(errno));
        }
    }
}

void mountCustomDirs(const std::string& rootfs, const std::string& customMountsRaw, bool debug) {
    if (customMountsRaw.empty()) return;
    size_t pos = 0;
    while (pos < customMountsRaw.size()) {
        size_t nl = customMountsRaw.find('\n', pos);
        std::string line = (nl == std::string::npos)
            ? customMountsRaw.substr(pos)
            : customMountsRaw.substr(pos, nl - pos);
        pos = (nl == std::string::npos) ? customMountsRaw.size() : nl + 1;
        if (!line.empty() && line.back() == '\r') {
            line.pop_back();
        }
        size_t eq = line.find('=');
        if (eq == std::string::npos || eq == 0 || eq + 1 >= line.size()) continue;
        std::string guestPath = stripTrailingSlash(line.substr(0, eq));
        std::string hostPath = stripTrailingSlash(line.substr(eq + 1));
        if (!isSafeCustomGuestPath(guestPath)) continue;
        if (hostPath.empty() || hostPath[0] != '/') continue;
        bindMountDir(hostPath, rootfs + guestPath, true, debug);
    }
}

void mountSafeDev(const std::string& rootfs, bool debug) {
    const std::string guestDev = rootfs + "/dev";
    mkdirP(guestDev, 0755);
    if (::mount("tmpfs", guestDev.c_str(), "tmpfs", MS_NOSUID | MS_STRICTATIME,
                "mode=0755,size=8m") != 0) {
        logDebug(debug, "tmpfs mount /dev failed; falling back to bind /dev");
        if (::mount("/dev", guestDev.c_str(), nullptr, MS_BIND, nullptr) != 0) {
            fprintf(stderr, "[PocketLX-Root] bind /dev fallback failed: %s\n", strerror(errno));
        }
        const std::string guestDevPts = guestDev + "/pts";
        if (::mkdir(guestDevPts.c_str(), 0755) == 0 || errno == EEXIST) {
            ::mount("/dev/pts", guestDevPts.c_str(), nullptr, MS_BIND, nullptr);
        }
        const std::string guestDevShm = guestDev + "/shm";
        if (::mkdir(guestDevShm.c_str(), 01777) == 0 || errno == EEXIST) {
            ::mount("tmpfs", guestDevShm.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
                    "mode=1777,size=256m");
        }
        return;
    }

    // Bind only safe essential character device nodes and GPU render paths (never /dev/block/*).
    static const char* const kSafeDevNodes[] = {
        "null", "zero", "full", "random", "urandom", "tty",
        "fuse", "ashmem", "kgsl-3d0", "mali0", "ion"
    };
    for (const char* name : kSafeDevNodes) {
        std::string src = std::string("/dev/") + name;
        std::string dst = guestDev + "/" + name;
        bindMountFile(src, dst, debug);
    }

    bindMountDir("/dev/dri", guestDev + "/dri", false, debug);
    bindMountDir("/dev/dma_heap", guestDev + "/dma_heap", false, debug);

    ::symlink("/proc/self/fd", (guestDev + "/fd").c_str());
    ::symlink("/proc/self/fd/0", (guestDev + "/stdin").c_str());
    ::symlink("/proc/self/fd/1", (guestDev + "/stdout").c_str());
    ::symlink("/proc/self/fd/2", (guestDev + "/stderr").c_str());

    const std::string guestDevPts = guestDev + "/pts";
    mkdirP(guestDevPts, 0755);
    if (::mount("devpts", guestDevPts.c_str(), "devpts", MS_NOSUID | MS_NOEXEC,
                "newinstance,ptmxmode=0666,mode=0620") == 0) {
        ::symlink("pts/ptmx", (guestDev + "/ptmx").c_str());
    } else {
        logDebug(debug, "isolated devpts mount failed; falling back to bind host /dev/pts");
        ::mount("/dev/pts", guestDevPts.c_str(), nullptr, MS_BIND, nullptr);
        bindMountFile("/dev/ptmx", guestDev + "/ptmx", debug);
    }

    const std::string guestDevShm = guestDev + "/shm";
    mkdirP(guestDevShm, 01777);
    if (::mount("tmpfs", guestDevShm.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
                "mode=1777,size=256m") != 0) {
        logDebug(debug, "tmpfs mount /dev/shm failed");
    }
}

void switchRootPivotOrChroot(const std::string& rootfs, bool debug) {
    // Try pivot_root first so old host root mount tree is completely detached.
    bool pivoted = false;
    if (::mount(rootfs.c_str(), rootfs.c_str(), nullptr, MS_BIND | MS_REC, nullptr) == 0) {
        if (::chdir(rootfs.c_str()) == 0) {
            const std::string oldRoot = ".lxroot_oldroot";
            if (::mkdir(oldRoot.c_str(), 0700) == 0 || errno == EEXIST) {
                if (::syscall(SYS_pivot_root, ".", oldRoot.c_str()) == 0) {
                    if (::chdir("/") == 0) {
                        ::umount2("/.lxroot_oldroot", MNT_DETACH);
                        ::rmdir("/.lxroot_oldroot");
                        pivoted = true;
                        logDebug(debug, "pivot_root succeeded");
                    }
                } else {
                    ::rmdir(oldRoot.c_str());
                    if (debug) {
                        fprintf(stderr, "[PocketLX-Root] pivot_root failed (%s); falling back to chroot\n",
                                strerror(errno));
                    }
                }
            }
        }
    }
    if (!pivoted) {
        if (::chdir(rootfs.c_str()) != 0) {
            fprintf(stderr, "[PocketLX-Root] chdir(%s) failed: %s\n", rootfs.c_str(), strerror(errno));
            _exit(126);
        }
        if (::chroot(".") != 0) {
            fprintf(stderr, "[PocketLX-Root] chroot(.) failed: %s\n", strerror(errno));
            _exit(126);
        }
    }
    if (::chdir("/root") != 0) {
        if (::chdir("/") != 0) {
            fprintf(stderr, "[PocketLX-Root] chdir(/) failed: %s\n", strerror(errno));
        }
    }
}

bool procHasRootfsMarker(pid_t pid, const std::string& rawRootfs, const std::string& canonRootfs) {
    if (pid <= 1) return false;
    std::string envPath = "/proc/" + std::to_string(pid) + "/environ";
    std::vector<uint8_t> bytes;
    if (!readFileBytes(envPath.c_str(), bytes, 256u * 1024u)) {
        return false;
    }
    const std::string m1 = "__POCKETLX_ROOTFS=" + rawRootfs;
    const std::string m2 = "__POCKETLX_ROOTFS=" + canonRootfs;
    size_t start = 0;
    for (size_t i = 0; i <= bytes.size(); ++i) {
        if (i == bytes.size() || bytes[i] == 0) {
            if (i > start) {
                std::string entry(reinterpret_cast<const char*>(bytes.data() + start), i - start);
                if (entry == m1 || entry == m2) {
                    return true;
                }
            }
            start = i + 1;
        }
    }
    return false;
}

pid_t readPidFile(const std::string& pidFile) {
    std::vector<uint8_t> bytes;
    if (!readFileBytes(pidFile.c_str(), bytes, 64)) return -1;
    std::string s(reinterpret_cast<const char*>(bytes.data()), bytes.size());
    char* endp = nullptr;
    long v = strtol(s.c_str(), &endp, 10);
    if (endp == s.c_str() || v <= 1) return -1;
    return static_cast<pid_t>(v);
}

bool writePidFile(const std::string& pidFile, pid_t pid) {
    int fd = ::open(pidFile.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return false;
    std::string text = std::to_string(pid) + "\n";
    ssize_t n = ::write(fd, text.c_str(), text.size());
    ::close(fd);
    ::chmod(pidFile.c_str(), 0644);
    return n == static_cast<ssize_t>(text.size());
}

bool probeInFork(bool (*fn)()) {
    pid_t pid = ::fork();
    if (pid < 0) return false;
    if (pid == 0) {
        bool ok = fn();
        _exit(ok ? 0 : 1);
    }
    int status = 0;
    while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

bool probeMntNs() { return ::unshare(CLONE_NEWNS) == 0; }
bool probeUtsNs() { return ::unshare(CLONE_NEWUTS) == 0; }
bool probeIpcNs() { return ::unshare(CLONE_NEWIPC) == 0; }
bool probeNetNs() { return ::unshare(CLONE_NEWNET) == 0; }
bool probeUserNs() { return ::unshare(CLONE_NEWUSER) == 0; }

bool probePidNs() {
    if (::unshare(CLONE_NEWPID) != 0) return false;
    pid_t child = ::fork();
    if (child < 0) return false;
    if (child == 0) {
        _exit(::getpid() == 1 ? 0 : 1);
    }
    int st = 0;
    while (::waitpid(child, &st, 0) < 0 && errno == EINTR) {}
    return WIFEXITED(st) && WEXITSTATUS(st) == 0;
}

bool probeCgroupV2() {
    if (pathExists("/sys/fs/cgroup/cgroup.controllers")) return true;
    if (::unshare(CLONE_NEWNS) != 0) return false;
    if (::mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) != 0) return false;
    char tmpl[] = "/data/local/tmp/.plx_cg_XXXXXX";
    char* dir = ::mkdtemp(tmpl);
    if (!dir) return false;
    bool ok = (::mount("cgroup2", dir, "cgroup2", MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) == 0);
    if (ok) ::umount2(dir, MNT_DETACH);
    ::rmdir(dir);
    return ok;
}

bool probeDevptsNewInstance() {
    if (::unshare(CLONE_NEWNS) != 0) return false;
    if (::mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) != 0) return false;
    char tmpl[] = "/data/local/tmp/.plx_pts_XXXXXX";
    char* dir = ::mkdtemp(tmpl);
    if (!dir) return false;
    bool ok = (::mount("devpts", dir, "devpts", MS_NOSUID | MS_NOEXEC,
                       "newinstance,ptmxmode=0666,mode=0620") == 0);
    if (ok) ::umount2(dir, MNT_DETACH);
    ::rmdir(dir);
    return ok;
}

int runProbeKernel() {
    const bool mntNs = probeInFork(probeMntNs);
    const bool pidNs = probeInFork(probePidNs);
    const bool utsNs = probeInFork(probeUtsNs);
    const bool ipcNs = probeInFork(probeIpcNs);
    const bool netNs = probeInFork(probeNetNs);
    const bool userNs = probeInFork(probeUserNs);
    const bool cgroupV2 = probeInFork(probeCgroupV2);
    const bool devptsNi = probeInFork(probeDevptsNewInstance);
    const bool sysvIpc = pathExists("/proc/sysvipc");
    const long pageSize = ::sysconf(_SC_PAGESIZE);
    struct utsname uts{};
    const char* release = (::uname(&uts) == 0) ? uts.release : "unknown";
    const bool pid1Ready = mntNs && pidNs;
    const bool systemdReady = mntNs && pidNs && utsNs && ipcNs && cgroupV2;

    printf("mnt_ns=%d\n", mntNs ? 1 : 0);
    printf("pid_ns=%d\n", pidNs ? 1 : 0);
    printf("uts_ns=%d\n", utsNs ? 1 : 0);
    printf("ipc_ns=%d\n", ipcNs ? 1 : 0);
    printf("net_ns=%d\n", netNs ? 1 : 0);
    printf("user_ns=%d\n", userNs ? 1 : 0);
    printf("cgroup_v2=%d\n", cgroupV2 ? 1 : 0);
    printf("devpts_newinstance=%d\n", devptsNi ? 1 : 0);
    printf("sysvipc=%d\n", sysvIpc ? 1 : 0);
    printf("page_size=%ld\n", pageSize);
    printf("kernel=%s\n", release);
    printf("pid1_ready=%d\n", pid1Ready ? 1 : 0);
    printf("systemd_ready=%d\n", systemdReady ? 1 : 0);
    return 0;
}

int runStopPid1(const std::string& pidFile, const std::string& rawRootfs) {
    if (pidFile.empty() || rawRootfs.empty()) {
        fprintf(stderr, "[PocketLX-Root] --stop-pid1 requires --pidfile and --rootfs\n");
        return 126;
    }
    pid_t pid = readPidFile(pidFile);
    if (pid <= 1) {
        ::unlink(pidFile.c_str());
        return 0;
    }
    std::string raw = stripTrailingSlash(rawRootfs);
    std::string canon = canonicalizeIfPossible(rawRootfs);
    if (!procHasRootfsMarker(pid, raw, canon)) {
        ::unlink(pidFile.c_str());
        return 0;
    }
    ::kill(pid, SIGTERM);
    for (int i = 0; i < 25; ++i) {
        if (::kill(pid, 0) != 0 && errno == ESRCH) {
            ::unlink(pidFile.c_str());
            return 0;
        }
        usleep(100 * 1000);
    }
    ::kill(pid, SIGKILL);
    for (int i = 0; i < 10; ++i) {
        if (::kill(pid, 0) != 0 && errno == ESRCH) break;
        usleep(50 * 1000);
    }
    ::unlink(pidFile.c_str());
    return 0;
}

bool sameNsInode(int fdA, int fdB) {
    struct stat a{}, b{};
    if (::fstat(fdA, &a) != 0 || ::fstat(fdB, &b) != 0) return false;
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
}

void trySetnsOptional(pid_t targetPid, const char* nsName, int nsType, bool debug) {
    std::string targetPath = "/proc/" + std::to_string(targetPid) + "/ns/" + nsName;
    std::string selfPath = std::string("/proc/self/ns/") + nsName;
    int tfd = ::open(targetPath.c_str(), O_RDONLY | O_CLOEXEC);
    if (tfd < 0) return;
    int sfd = ::open(selfPath.c_str(), O_RDONLY | O_CLOEXEC);
    bool same = (sfd >= 0) && sameNsInode(tfd, sfd);
    if (sfd >= 0) ::close(sfd);
    if (!same) {
        if (::setns(tfd, nsType) != 0 && debug) {
            fprintf(stderr, "[PocketLX-Root] optional setns(%s) failed: %s\n", nsName, strerror(errno));
        }
    }
    ::close(tfd);
}

int runEnterPid1(
    pid_t targetPid,
    const lxroot::RootLaunchSpec& spec,
    const std::vector<std::string>& guestEnv,
    bool debug
) {
    if (targetPid <= 1) {
        fprintf(stderr, "[PocketLX-Root] Invalid target PID 1: %d\n", targetPid);
        return 126;
    }

    std::string procBase = "/proc/" + std::to_string(targetPid);
    int rootFd = ::open((procBase + "/root").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int pidNsFd = ::open((procBase + "/ns/pid").c_str(), O_RDONLY | O_CLOEXEC);
    int mntNsFd = ::open((procBase + "/ns/mnt").c_str(), O_RDONLY | O_CLOEXEC);
    if (rootFd < 0 || pidNsFd < 0 || mntNsFd < 0) {
        if (rootFd >= 0) ::close(rootFd);
        if (pidNsFd >= 0) ::close(pidNsFd);
        if (mntNsFd >= 0) ::close(mntNsFd);
        fprintf(stderr, "[PocketLX-Root] Failed to open namespaces for PID %d: %s\n",
                targetPid, strerror(errno));
        return 124;
    }

    trySetnsOptional(targetPid, "ipc", CLONE_NEWIPC, debug);
    trySetnsOptional(targetPid, "uts", CLONE_NEWUTS, debug);

    if (::setns(pidNsFd, CLONE_NEWPID) != 0) {
        fprintf(stderr, "[PocketLX-Root] setns(pid) failed: %s\n", strerror(errno));
        ::close(rootFd);
        ::close(pidNsFd);
        ::close(mntNsFd);
        return 124;
    }
    ::close(pidNsFd);

    if (::setns(mntNsFd, CLONE_NEWNS) != 0) {
        fprintf(stderr, "[PocketLX-Root] setns(mnt) failed: %s\n", strerror(errno));
        ::close(rootFd);
        ::close(mntNsFd);
        return 124;
    }
    ::close(mntNsFd);

    pid_t child = ::fork();
    if (child < 0) {
        fprintf(stderr, "[PocketLX-Root] fork() after setns failed: %s\n", strerror(errno));
        ::close(rootFd);
        return 126;
    }

    if (child == 0) {
        if (::isatty(STDIN_FILENO)) {
            ::setsid();
            ::ioctl(STDIN_FILENO, TIOCSCTTY, 1);
        }
        if (::fchdir(rootFd) != 0 || ::chroot(".") != 0) {
            fprintf(stderr, "[PocketLX-Root] fchdir/chroot into PID 1 root failed: %s\n", strerror(errno));
            ::close(rootFd);
            _exit(126);
        }
        ::close(rootFd);
        if (::chdir("/root") != 0) {
            if (::chdir("/") != 0) {}
        }

        gid_t groups[3] = {0, 3003, 3004};
        ::setgroups(3, groups);
        ::umask(0022);

        std::vector<char*> guestArgv;
        guestArgv.reserve(spec.argv.size() + 2);
        if (spec.argv.empty()) {
            guestArgv.push_back(const_cast<char*>(spec.guestCmd.c_str()));
        } else {
            for (const auto& a : spec.argv) {
                guestArgv.push_back(const_cast<char*>(a.c_str()));
            }
        }
        guestArgv.push_back(nullptr);

        std::vector<char*> guestEnvPtrs;
        guestEnvPtrs.reserve(guestEnv.size() + 1);
        for (const auto& e : guestEnv) {
            guestEnvPtrs.push_back(const_cast<char*>(e.c_str()));
        }
        guestEnvPtrs.push_back(nullptr);

        ::execve(spec.guestCmd.c_str(), guestArgv.data(), guestEnvPtrs.data());
        const int execErr = errno;
        fprintf(stderr, "[PocketLX-Root] setns execve(%s) failed: %s\n",
                spec.guestCmd.c_str(), strerror(execErr));
        _exit(125);
    }

    ::close(rootFd);
    gEnterChildPid = static_cast<sig_atomic_t>(child);
    struct sigaction fwdSa{};
    fwdSa.sa_handler = forwardSignalToEnterChild;
    sigemptyset(&fwdSa.sa_mask);
    fwdSa.sa_flags = SA_RESTART;
    struct sigaction oldTerm{}, oldInt{}, oldHup{};
    ::sigaction(SIGTERM, &fwdSa, &oldTerm);
    ::sigaction(SIGINT, &fwdSa, &oldInt);
    ::sigaction(SIGHUP, &fwdSa, &oldHup);
    int status = 0;
    while (::waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    gEnterChildPid = -1;
    ::sigaction(SIGTERM, &oldTerm, nullptr);
    ::sigaction(SIGINT, &oldInt, nullptr);
    ::sigaction(SIGHUP, &oldHup, nullptr);
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

int runBootPid1(
    const std::string& rootfs,
    const std::string& pidFile,
    const std::string& sharedHost,
    const std::string& customMountsRaw,
    const std::string& customHostname,
    bool useSystemd,
    bool debug
) {
    const std::string canonRootfs = canonicalizeIfPossible(rootfs);
    if (!pidFile.empty()) {
        pid_t existing = readPidFile(pidFile);
        if (existing > 1 && procHasRootfsMarker(existing, rootfs, canonRootfs)) {
            printf("PID1_READY pid=%d mode=existing\n", existing);
            fflush(stdout);
            return 0;
        }
    }

    if (::unshare(CLONE_NEWNS | CLONE_NEWPID) != 0) {
        fprintf(stderr, "[PocketLX-Root] unshare(CLONE_NEWNS|CLONE_NEWPID) failed: %s\n", strerror(errno));
        return 124;
    }

    if (::unshare(CLONE_NEWUTS) == 0) {
        if (!customHostname.empty()) {
            ::sethostname(customHostname.c_str(), customHostname.size());
        }
    } else {
        logDebug(debug, "unshare(CLONE_NEWUTS) unsupported; skipping UTS isolation");
    }
    if (::unshare(CLONE_NEWIPC) != 0) {
        logDebug(debug, "unshare(CLONE_NEWIPC) unsupported; continuing without IPC namespace");
    }

    int readyPipe[2] = {-1, -1};
    if (::pipe2(readyPipe, O_CLOEXEC) != 0) {
        fprintf(stderr, "[PocketLX-Root] pipe2 failed: %s\n", strerror(errno));
        return 126;
    }

    pid_t child = ::fork();
    if (child < 0) {
        ::close(readyPipe[0]);
        ::close(readyPipe[1]);
        fprintf(stderr, "[PocketLX-Root] fork() for PID 1 failed: %s\n", strerror(errno));
        return 126;
    }

    if (child > 0) {
        ::close(readyPipe[1]);
        if (!pidFile.empty()) {
            writePidFile(pidFile, child);
        }
        char buf[128] = {};
        ssize_t n = 0;
        while ((n = ::read(readyPipe[0], buf, sizeof(buf) - 1)) < 0 && errno == EINTR) {}
        ::close(readyPipe[0]);
        if (n > 0) {
            buf[n] = '\0';
            std::string mode(buf);
            while (!mode.empty() && (mode.back() == '\n' || mode.back() == '\r')) mode.pop_back();
            printf("PID1_READY pid=%d mode=%s\n", child, mode.c_str());
            fflush(stdout);
            return 0;
        }
        int st = 0;
        pid_t w = ::waitpid(child, &st, WNOHANG);
        if (w == child) {
            if (!pidFile.empty()) ::unlink(pidFile.c_str());
            fprintf(stderr, "[PocketLX-Root] PID 1 child exited prematurely\n");
            return 125;
        }
        printf("PID1_READY pid=%d mode=reaper\n", child);
        fflush(stdout);
        return 0;
    }

    // --- Child process: true PID 1 inside new PID namespace ---
    ::close(readyPipe[0]);
    ::setsid();

    if (::mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) != 0) {
        fprintf(stderr, "[PocketLX-Root] PID 1 mount(MS_PRIVATE) failed: %s\n", strerror(errno));
        _exit(126);
    }

    mkdirP(rootfs + "/proc", 0755);
    mkdirP(rootfs + "/sys", 0755);
    mkdirP(rootfs + "/dev", 0755);
    mkdirP(rootfs + "/tmp", 01777);
    mkdirP(rootfs + "/run", 0755);
    mkdirP(rootfs + "/root", 0700);
    ::chmod((rootfs + "/tmp").c_str(), 01777);

    // Mount fresh /proc inside new PID namespace so container sees PID 1 only.
    const std::string guestProc = rootfs + "/proc";
    if (::mount("proc", guestProc.c_str(), "proc", MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) != 0) {
        fprintf(stderr, "[PocketLX-Root] PID 1 fresh proc mount failed: %s\n", strerror(errno));
    }

    // Mount /sys and cgroup v2 hierarchy.
    const std::string guestSys = rootfs + "/sys";
    if (::mount("sysfs", guestSys.c_str(), "sysfs", MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) != 0) {
        ::mount("/sys", guestSys.c_str(), nullptr, MS_BIND | MS_REC, nullptr);
    }
    const std::string guestCgroup = rootfs + "/sys/fs/cgroup";
    mkdirP(guestCgroup, 0755);
    if (::mount("cgroup2", guestCgroup.c_str(), "cgroup2",
                MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) != 0) {
        if (dirExists("/sys/fs/cgroup")) {
            ::mount("/sys/fs/cgroup", guestCgroup.c_str(), nullptr, MS_BIND | MS_REC, nullptr);
        }
    }

    // Writable /run tmpfs for systemd, dbus, sshd.
    const std::string guestRun = rootfs + "/run";
    ::mount("tmpfs", guestRun.c_str(), "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755,size=64m");
    mkdirP(guestRun + "/lock", 01777);
    mkdirP(guestRun + "/dbus", 0755);
    mkdirP(guestRun + "/sshd", 0755);

    // Safe tmpfs /dev + isolated devpts + /dev/shm.
    mountSafeDev(rootfs, debug);

    if (!sharedHost.empty()) {
        bindMountDir(sharedHost, rootfs + "/mnt/sdcard", true, debug);
    }
    mountCustomDirs(rootfs, customMountsRaw, debug);

    switchRootPivotOrChroot(rootfs, debug);

    gid_t groups[3] = {0, 3003, 3004};
    ::setgroups(3, groups);
    ::umask(0022);

    // Determine PID 1 init binary if distro init mode requested.
    std::string initBin;
    std::string initMode = "reaper";
    if (useSystemd) {
        if (isExecutableFile("/lib/systemd/systemd")) {
            initBin = "/lib/systemd/systemd";
            initMode = "systemd";
        } else if (isExecutableFile("/sbin/openrc-init")) {
            initBin = "/sbin/openrc-init";
            initMode = "openrc";
        } else if (isExecutableFile("/sbin/init")) {
            initBin = "/sbin/init";
            initMode = "init";
        }
    }

    // Close inherited FDs (except readyPipe[1]) and detach stdio BEFORE signaling parent,
    // so parent `su -c` never hangs waiting for an inherited stdout/stderr pipe EOF.
    for (int fd = 3; fd < 4096; ++fd) {
        if (fd != readyPipe[1]) {
            ::close(fd);
        }
    }
    int devNull = ::open("/dev/null", O_RDONLY);
    if (devNull >= 0) {
        ::dup2(devNull, STDIN_FILENO);
        if (devNull > STDERR_FILENO && devNull != readyPipe[1]) ::close(devNull);
    }
    int logFd = ::open("/tmp/pocketlx_pid1.log", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (logFd >= 0) {
        ::chmod("/tmp/pocketlx_pid1.log", 0666);
        ::dup2(logFd, STDOUT_FILENO);
        ::dup2(logFd, STDERR_FILENO);
        if (logFd > STDERR_FILENO && logFd != readyPipe[1]) ::close(logFd);
    }

    // Notify parent of readiness only after stdio & extra FDs are fully detached.
    std::string readyMsg = initMode + "\n";
    ssize_t ignored = ::write(readyPipe[1], readyMsg.c_str(), readyMsg.size());
    (void)ignored;
    ::close(readyPipe[1]);

    if (!initBin.empty()) {
        std::string eRootfs = "__POCKETLX_ROOTFS=" + rootfs;
        std::string eEngine = "__POCKETLX_ENGINE=root_pid1";
        std::string eContainer = "container=pocketlx";
        std::string ePath = "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
        char* initArgv[] = {const_cast<char*>(initBin.c_str()), nullptr};
        char* initEnv[] = {
            const_cast<char*>(eRootfs.c_str()),
            const_cast<char*>(eEngine.c_str()),
            const_cast<char*>(eContainer.c_str()),
            const_cast<char*>(ePath.c_str()),
            nullptr
        };
        ::execve(initBin.c_str(), initArgv, initEnv);
        fprintf(stderr, "[PocketLX-Root] execve(%s) failed: %s; falling back to built-in PID 1 reaper\n",
                initBin.c_str(), strerror(errno));
    }

    // Built-in lightweight PID 1 init / zombie reaper.
    ::prctl(PR_SET_NAME, "lxroot-init", 0, 0, 0);
    struct sigaction sa{};
    sa.sa_handler = handlePid1Signal;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);
    ::signal(SIGCHLD, SIG_DFL);

    fprintf(stderr, "[PocketLX-Root] built-in PID 1 reaper started (pid=%d)\n", ::getpid());
    fflush(stderr);

    while (!gStopRequested) {
        int st = 0;
        pid_t reaped = ::waitpid(-1, &st, WNOHANG);
        if (reaped > 0) {
            continue;
        }
        usleep(250 * 1000);
    }

    fprintf(stderr, "[PocketLX-Root] PID 1 reaper received stop signal; terminating children\n");
    fflush(stderr);
    ::kill(-1, SIGTERM);
    for (int i = 0; i < 20; ++i) {
        int st = 0;
        while (::waitpid(-1, &st, WNOHANG) > 0) {}
        usleep(100 * 1000);
    }
    ::kill(-1, SIGKILL);
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    bool probeKernel = false;
    bool stopPid1 = false;
    bool bootPid1Flag = false;
    std::string specPath;
    std::string pidFileArg;
    std::string rootfsArg;

    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--probe-kernel") == 0) {
            probeKernel = true;
        } else if (strcmp(argv[i], "--stop-pid1") == 0) {
            stopPid1 = true;
        } else if (strcmp(argv[i], "--boot-pid1") == 0) {
            bootPid1Flag = true;
        } else if (strcmp(argv[i], "--spec") == 0 && i + 1 < argc) {
            specPath = argv[++i];
        } else if (strcmp(argv[i], "--pidfile") == 0 && i + 1 < argc) {
            pidFileArg = argv[++i];
        } else if (strcmp(argv[i], "--rootfs") == 0 && i + 1 < argc) {
            rootfsArg = argv[++i];
        }
    }

    if (probeKernel) {
        if (::geteuid() != 0) {
            fprintf(stderr, "[PocketLX-Root] Root privilege required for --probe-kernel\n");
            return 126;
        }
        return runProbeKernel();
    }

    if (stopPid1) {
        if (::geteuid() != 0) {
            fprintf(stderr, "[PocketLX-Root] Root privilege required for --stop-pid1\n");
            return 126;
        }
        return runStopPid1(pidFileArg, rootfsArg);
    }

    if (specPath.empty()) {
        fprintf(stderr, "[PocketLX-Root] Missing --spec <path> argument\n");
        return 126;
    }

    std::vector<uint8_t> raw;
    bool readOk = readFileBytes(specPath.c_str(), raw);
    ::unlink(specPath.c_str());

    if (!readOk) {
        fprintf(stderr, "[PocketLX-Root] Failed to read spec file: %s\n", strerror(errno));
        return 126;
    }

    lxroot::RootLaunchSpec spec;
    if (!lxroot::deserializeRootSpec(raw.data(), raw.size(), spec)) {
        fprintf(stderr, "[PocketLX-Root] Invalid or corrupted root launch spec\n");
        return 126;
    }

    const bool debug = (spec.flags & lxroot::kSpecFlagDebug) != 0;
    const bool bootPid1 = bootPid1Flag || (spec.flags & lxroot::kSpecFlagPid1Boot) != 0;
    const bool safeDev = (spec.flags & lxroot::kSpecFlagSafeDev) != 0;
    bool useSystemd = (spec.flags & lxroot::kSpecFlagUseSystemd) != 0;

    if (::geteuid() != 0) {
        fprintf(stderr,
                "[PocketLX-Root] Root privilege required (euid=%u). Grant root in Magisk/KernelSU/APatch.\n",
                static_cast<unsigned>(::geteuid()));
        return 126;
    }

    const std::string rootfs = stripTrailingSlash(spec.rootfsPath);
    if (rootfs.empty() || rootfs[0] != '/' || !dirExists(rootfs)) {
        fprintf(stderr, "[PocketLX-Root] Invalid rootfs directory: %s\n", rootfs.c_str());
        return 126;
    }

    std::string sharedHost;
    std::string customMountsRaw;
    std::string customHostname;
    std::string pidFileEnv = pidFileArg;
    pid_t enterPid = -1;
    std::vector<std::string> guestEnv;
    guestEnv.reserve(spec.envp.size() + 6);
    bool hasRootfsEnv = false;
    bool hasEngineEnv = false;
    bool hasContainerEnv = false;

    for (const auto& entry : spec.envp) {
        if (startsWith(entry, "__POCKETLX_SHARED_HOST=")) {
            sharedHost = entry.substr(strlen("__POCKETLX_SHARED_HOST="));
            continue;
        }
        if (startsWith(entry, "__POCKETLX_MOUNTS=")) {
            customMountsRaw = entry.substr(strlen("__POCKETLX_MOUNTS="));
            continue;
        }
        if (startsWith(entry, "__POCKETLX_HOSTNAME=")) {
            customHostname = entry.substr(strlen("__POCKETLX_HOSTNAME="));
            continue;
        }
        if (startsWith(entry, "__POCKETLX_PIDFILE=")) {
            pidFileEnv = entry.substr(strlen("__POCKETLX_PIDFILE="));
            continue;
        }
        if (startsWith(entry, "__POCKETLX_USE_SYSTEMD=")) {
            useSystemd = entry.substr(strlen("__POCKETLX_USE_SYSTEMD=")) == "1";
            continue;
        }
        if (startsWith(entry, "__POCKETLX_ENTER_PID=")) {
            long v = strtol(entry.substr(strlen("__POCKETLX_ENTER_PID=")).c_str(), nullptr, 10);
            if (v > 1) enterPid = static_cast<pid_t>(v);
            continue;
        }
        if (startsWith(entry, "LD_PRELOAD=") || startsWith(entry, "LD_LIBRARY_PATH=")) {
            continue;
        }
        if (startsWith(entry, "__POCKETLX_ROOTFS=")) {
            hasRootfsEnv = true;
        } else if (startsWith(entry, "__POCKETLX_ENGINE=")) {
            hasEngineEnv = true;
        } else if (startsWith(entry, "container=")) {
            hasContainerEnv = true;
        }
        guestEnv.push_back(entry);
    }

    if (bootPid1) {
        return runBootPid1(rootfs, pidFileEnv, sharedHost, customMountsRaw, customHostname, useSystemd, debug);
    }

    if (spec.guestCmd.empty()) {
        fprintf(stderr, "[PocketLX-Root] Empty guest command\n");
        return 126;
    }

    if (!hasRootfsEnv) {
        guestEnv.push_back("__POCKETLX_ROOTFS=" + rootfs);
    }
    if (!hasEngineEnv) {
        guestEnv.push_back(enterPid > 1 ? "__POCKETLX_ENGINE=root_pid1" : "__POCKETLX_ENGINE=root_chroot");
    }
    if (!hasContainerEnv && enterPid > 1) {
        guestEnv.push_back("container=pocketlx");
    }

    if (enterPid > 1 || (spec.flags & lxroot::kSpecFlagEnterPid1) != 0) {
        return runEnterPid1(enterPid, spec, guestEnv, debug);
    }

    // --- Default legacy ROOT_CHROOT mode (mount-namespace-isolated chroot) ---
    if (::unshare(CLONE_NEWNS) != 0) {
        fprintf(stderr, "[PocketLX-Root] unshare(CLONE_NEWNS) failed: %s\n", strerror(errno));
        return 126;
    }
    if (::mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) != 0) {
        fprintf(stderr, "[PocketLX-Root] mount(MS_REC|MS_PRIVATE) failed: %s\n", strerror(errno));
        return 126;
    }

    if (!customHostname.empty()) {
        if (::unshare(CLONE_NEWUTS) == 0) {
            if (::sethostname(customHostname.c_str(), customHostname.size()) != 0) {
                logDebug(debug, "sethostname failed inside UTS namespace");
            }
        } else {
            logDebug(debug, "unshare(CLONE_NEWUTS) unsupported; skipping sethostname");
        }
    }

    mkdirP(rootfs + "/proc", 0755);
    mkdirP(rootfs + "/sys", 0755);
    mkdirP(rootfs + "/dev", 0755);
    mkdirP(rootfs + "/tmp", 01777);
    mkdirP(rootfs + "/run", 0755);
    mkdirP(rootfs + "/root", 0700);
    ::chmod((rootfs + "/tmp").c_str(), 01777);

    const std::string guestProc = rootfs + "/proc";
    if (::mount("proc", guestProc.c_str(), "proc", MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) != 0) {
        logDebug(debug, "WARNING: fresh proc mount failed; falling back to bind host /proc");
        if (::mount("/proc", guestProc.c_str(), nullptr, MS_BIND | MS_REC, nullptr) != 0) {
            fprintf(stderr, "[PocketLX-Root] mount /proc failed: %s\n", strerror(errno));
        }
    }

    const std::string guestSys = rootfs + "/sys";
    if (::mount("/sys", guestSys.c_str(), nullptr, MS_BIND | MS_REC, nullptr) != 0) {
        if (::mount("sysfs", guestSys.c_str(), "sysfs", MS_NOSUID | MS_NOEXEC | MS_NODEV, nullptr) != 0) {
            fprintf(stderr, "[PocketLX-Root] mount /sys failed: %s\n", strerror(errno));
        }
    }

    if (safeDev) {
        mountSafeDev(rootfs, debug);
    } else {
        const std::string guestDev = rootfs + "/dev";
        if (::mount("/dev", guestDev.c_str(), nullptr, MS_BIND, nullptr) != 0) {
            fprintf(stderr, "[PocketLX-Root] mount /dev failed: %s\n", strerror(errno));
        }
        const std::string guestDevPts = rootfs + "/dev/pts";
        if (::mkdir(guestDevPts.c_str(), 0755) == 0 || errno == EEXIST) {
            if (::mount("/dev/pts", guestDevPts.c_str(), nullptr, MS_BIND, nullptr) != 0) {
                logDebug(debug, "bind mount /dev/pts failed");
            }
        }
        const std::string guestDevShm = rootfs + "/dev/shm";
        if (::mkdir(guestDevShm.c_str(), 01777) == 0 || errno == EEXIST) {
            if (::mount("tmpfs", guestDevShm.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
                        "mode=1777,size=256m") != 0) {
                logDebug(debug, "tmpfs mount /dev/shm failed");
            }
        }
    }

    if (!sharedHost.empty()) {
        bindMountDir(sharedHost, rootfs + "/mnt/sdcard", true, debug);
    }
    mountCustomDirs(rootfs, customMountsRaw, debug);

    gid_t groups[3] = {0, 3003, 3004};
    ::setgroups(3, groups);

    if (::chdir(rootfs.c_str()) != 0) {
        fprintf(stderr, "[PocketLX-Root] chdir(%s) failed: %s\n", rootfs.c_str(), strerror(errno));
        return 126;
    }
    if (::chroot(".") != 0) {
        fprintf(stderr, "[PocketLX-Root] chroot(.) failed: %s\n", strerror(errno));
        return 126;
    }
    if (::chdir("/root") != 0) {
        if (::chdir("/") != 0) {
            fprintf(stderr, "[PocketLX-Root] chdir(/) failed: %s\n", strerror(errno));
        }
    }

    ::umask(0022);

    std::vector<char*> guestArgv;
    guestArgv.reserve(spec.argv.size() + 2);
    if (spec.argv.empty()) {
        guestArgv.push_back(spec.guestCmd.data());
    } else {
        for (auto& a : spec.argv) {
            guestArgv.push_back(a.data());
        }
    }
    guestArgv.push_back(nullptr);

    std::vector<char*> guestEnvPtrs;
    guestEnvPtrs.reserve(guestEnv.size() + 1);
    for (auto& e : guestEnv) {
        guestEnvPtrs.push_back(e.data());
    }
    guestEnvPtrs.push_back(nullptr);

    if (debug) {
        fprintf(stderr, "[PocketLX-Root] chroot exec %s in %s\n", spec.guestCmd.c_str(), rootfs.c_str());
    }

    ::execve(spec.guestCmd.c_str(), guestArgv.data(), guestEnvPtrs.data());

    const int execErr = errno;
    fprintf(stderr, "[PocketLX-Root] execve(%s) failed: %s\n", spec.guestCmd.c_str(), strerror(execErr));
    const long pageSize = ::sysconf(_SC_PAGESIZE);
    if ((execErr == ENOEXEC || execErr == EINVAL) && pageSize > 4096) {
        fprintf(stderr,
                "[PocketLX-Root] Hint: host page size is %ld bytes (16KB). "
                "4KB-aligned guest binaries may not run under native chroot; "
                "switch this container back to the rootless engine.\n",
                pageSize);
    }
    return 125;
}
