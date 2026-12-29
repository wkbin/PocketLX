#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include <algorithm>
#include <string>
#include <vector>

#include "zstd.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "PocketLX_JNI", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  "PocketLX_JNI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PocketLX_JNI", __VA_ARGS__)

namespace {

constexpr size_t kZstdInChunkSize = 128 * 1024;
constexpr size_t kZstdOutChunkSize = 256 * 1024;
constexpr uint64_t kMaxMetaBytes = 16ULL * 1024ULL * 1024ULL;
constexpr uint64_t kProgressStepBytes = 256ULL * 1024ULL;

constexpr int kErrOk = 0;
constexpr int kErrInvalidArg = -1;
constexpr int kErrOpenArchive = -2;
constexpr int kErrZstd = -3;
constexpr int kErrTruncated = -4;
constexpr int kErrMalformedTar = -5;
constexpr int kErrIoWrite = -6;

struct DeferredHardLink {
    std::string targetPath;
    std::string linkPath;
};

static std::string jstring_to_utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

static bool is_all_zero(const uint8_t* buf, size_t len) {
    for (size_t i = 0; i < len; ++i) {
        if (buf[i] != 0) return false;
    }
    return true;
}

static std::string read_tar_cstr(const uint8_t* buf, size_t len) {
    size_t end = 0;
    while (end < len && buf[end] != 0) {
        ++end;
    }
    return std::string(reinterpret_cast<const char*>(buf), end);
}

static bool parse_tar_numeric(const uint8_t* field, size_t len, uint64_t* out) {
    if (!field || len == 0 || !out) return false;
    // GNU base-256 encoding (used for files >= 8 GiB or large UIDs)
    if ((field[0] & 0x80u) != 0) {
        if ((field[0] & 0x40u) != 0) {
            // Negative base-256 value is invalid for sizes/modes
            return false;
        }
        uint64_t val = static_cast<uint64_t>(field[0] & 0x3Fu);
        for (size_t i = 1; i < len; ++i) {
            if (val > (UINT64_MAX >> 8)) return false;
            val = (val << 8) | static_cast<uint64_t>(field[i]);
        }
        *out = val;
        return true;
    }

    // Standard POSIX octal
    size_t i = 0;
    while (i < len && (field[i] == 0 || field[i] == ' ')) {
        ++i;
    }
    uint64_t val = 0;
    while (i < len) {
        uint8_t c = field[i];
        if (c == 0 || c == ' ') break;
        if (c < '0' || c > '7') return false;
        if (val > (UINT64_MAX >> 3)) return false;
        val = (val << 3) | static_cast<uint64_t>(c - '0');
        ++i;
    }
    *out = val;
    return true;
}

static bool parse_decimal_u64(const std::string& s, uint64_t* out) {
    if (s.empty() || !out) return false;
    uint64_t val = 0;
    for (char c : s) {
        if (c < '0' || c > '9') return false;
        uint64_t digit = static_cast<uint64_t>(c - '0');
        if (val > (UINT64_MAX - digit) / 10ULL) return false;
        val = val * 10ULL + digit;
    }
    *out = val;
    return true;
}

static std::string sanitize_rel_path(const std::string& raw) {
    if (raw.empty()) return {};
    if (raw.find('\0') != std::string::npos) return {};

    std::vector<std::string> parts;
    size_t i = 0;
    const size_t n = raw.size();
    while (i < n) {
        while (i < n && raw[i] == '/') ++i;
        if (i >= n) break;
        size_t j = i;
        while (j < n && raw[j] != '/') ++j;
        std::string seg = raw.substr(i, j - i);
        i = j;

        if (seg.empty() || seg == ".") continue;
        if (seg == "..") {
            // Strictly reject path traversal
            return {};
        }
        parts.push_back(std::move(seg));
    }

    if (parts.empty()) return {};
    std::string result;
    for (size_t k = 0; k < parts.size(); ++k) {
        if (k > 0) result.push_back('/');
        result.append(parts[k]);
    }
    return result;
}

static bool is_within_root(const std::string& path, const std::string& rootPrefix) {
    return path.size() > rootPrefix.size() &&
           path.compare(0, rootPrefix.size(), rootPrefix) == 0;
}

static bool check_resolved_within_dest(const std::string& path, const std::string& realDestRoot) {
    char resolved[PATH_MAX];
    errno = 0;
    if (!realpath(path.c_str(), resolved)) {
        return false;
    }
    errno = 0;
    std::string resStr(resolved);
    if (resStr == realDestRoot) return true;
    std::string prefix = realDestRoot;
    if (!prefix.empty() && prefix.back() != '/') prefix.push_back('/');
    return resStr.size() > prefix.size() && resStr.compare(0, prefix.size(), prefix) == 0;
}

static std::string parent_dir_of(const std::string& path) {
    size_t slash = path.rfind('/');
    if (slash == std::string::npos) return ".";
    if (slash == 0) return "/";
    return path.substr(0, slash);
}

static bool mkdir_p_safe(
        const std::string& destRoot,
        const std::string& realDestRoot,
        const std::string& relDir) {
    if (relDir.empty()) return true;

    std::string cur = destRoot;
    size_t i = 0;
    const size_t n = relDir.size();
    while (i < n) {
        while (i < n && relDir[i] == '/') ++i;
        if (i >= n) break;
        size_t j = i;
        while (j < n && relDir[j] != '/') ++j;
        std::string seg = relDir.substr(i, j - i);
        i = j;

        cur.push_back('/');
        cur.append(seg);

        struct stat st{};
        if (lstat(cur.c_str(), &st) == 0) {
            if (S_ISDIR(st.st_mode)) {
                continue;
            }
            if (S_ISLNK(st.st_mode)) {
                struct stat targetSt{};
                if (stat(cur.c_str(), &targetSt) == 0 && S_ISDIR(targetSt.st_mode)) {
                    if (!check_resolved_within_dest(cur, realDestRoot)) {
                        LOGE("Symlink directory escape blocked: %s", cur.c_str());
                        return false;
                    }
                    continue;
                }
                // Dangling or non-dir symlink in directory position: replace safely
                unlink(cur.c_str());
                if (mkdir(cur.c_str(), 0755) != 0 && errno != EEXIST) {
                    return false;
                }
                continue;
            }
            // Regular file or other non-dir in dir position
            unlink(cur.c_str());
        } else if (errno != ENOENT) {
            return false;
        }

        if (mkdir(cur.c_str(), 0755) != 0 && errno != EEXIST) {
            return false;
        }
    }
    return true;
}

static bool mkdir_parent_safe(
        const std::string& destRoot,
        const std::string& realDestRoot,
        const std::string& relPath) {
    size_t slash = relPath.rfind('/');
    if (slash == std::string::npos || slash == 0) return true;
    return mkdir_p_safe(destRoot, realDestRoot, relPath.substr(0, slash));
}

static void parse_pax_headers(
        const std::string& data,
        std::string* outPath,
        std::string* outLinkPath,
        uint64_t* outSize,
        bool* outHasSize) {
    size_t idx = 0;
    const size_t n = data.size();
    while (idx < n) {
        size_t space = data.find(' ', idx);
        if (space == std::string::npos || space == idx) break;
        uint64_t recLen = 0;
        if (!parse_decimal_u64(data.substr(idx, space - idx), &recLen) || recLen == 0) {
            break;
        }
        size_t end = (recLen > n - idx) ? n : (idx + static_cast<size_t>(recLen));
        if (end <= space + 1) {
            idx = end;
            continue;
        }
        std::string kv = data.substr(space + 1, end - (space + 1));
        while (!kv.empty() && (kv.back() == '\n' || kv.back() == '\0')) {
            kv.pop_back();
        }
        size_t eq = kv.find('=');
        if (eq != std::string::npos && eq > 0) {
            std::string key = kv.substr(0, eq);
            std::string val = kv.substr(eq + 1);
            if (key == "path" && outPath) {
                *outPath = std::move(val);
            } else if (key == "linkpath" && outLinkPath) {
                *outLinkPath = std::move(val);
            } else if (key == "size" && outSize && outHasSize) {
                uint64_t parsed = 0;
                if (parse_decimal_u64(val, &parsed)) {
                    *outSize = parsed;
                    *outHasSize = true;
                }
            }
        }
        idx = end;
    }
}

static bool write_all_fd(int fd, const uint8_t* data, size_t len) {
    size_t written = 0;
    while (written < len) {
        ssize_t n = write(fd, data + written, len - written);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        written += static_cast<size_t>(n);
    }
    return true;
}

static bool copy_file_fallback(const std::string& srcPath, const std::string& dstPath) {
    struct stat st{};
    if (stat(srcPath.c_str(), &st) != 0) return false;
    int inFd = open(srcPath.c_str(), O_RDONLY | O_CLOEXEC);
    if (inFd < 0) return false;
    int outFd = open(dstPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (outFd < 0) {
        close(inFd);
        return false;
    }
    uint8_t buf[65536];
    bool ok = true;
    while (true) {
        ssize_t r = read(inFd, buf, sizeof(buf));
        if (r == 0) break;
        if (r < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        if (!write_all_fd(outFd, buf, static_cast<size_t>(r))) {
            ok = false;
            break;
        }
    }
    close(inFd);
    close(outFd);
    if (ok) {
        chmod(dstPath.c_str(), (st.st_mode & 0777u) | 0600u);
    }
    return ok;
}

enum class TarState {
    HEADER,
    META_DATA,
    FILE_DATA,
    SKIP_DATA,
    PAD
};

class TarStreamExtractor {
public:
    TarStreamExtractor(std::string destRoot, std::string realDestRoot)
        : destRoot_(std::move(destRoot)),
          realDestRoot_(std::move(realDestRoot)),
          rootPrefix_(destRoot_ + "/") {}

    ~TarStreamExtractor() {
        if (outFd_ >= 0) {
            close(outFd_);
            outFd_ = -1;
        }
    }

    int feed(const uint8_t* data, size_t len) {
        size_t off = 0;
        while (off < len && !finished_) {
            switch (state_) {
                case TarState::HEADER: {
                    size_t take = std::min<size_t>(512u - hdrPos_, len - off);
                    memcpy(hdrBuf_ + hdrPos_, data + off, take);
                    hdrPos_ += take;
                    off += take;
                    if (hdrPos_ == 512u) {
                        hdrPos_ = 0;
                        int rc = process_header();
                        if (rc != kErrOk) return rc;
                    }
                    break;
                }
                case TarState::META_DATA: {
                    size_t take = std::min<size_t>(
                            static_cast<size_t>(metaRemaining_), len - off);
                    metaBuf_.insert(metaBuf_.end(), data + off, data + off + take);
                    metaRemaining_ -= take;
                    off += take;
                    if (metaRemaining_ == 0) {
                        apply_meta_block();
                        metaBuf_.clear();
                        state_ = (padRemaining_ > 0) ? TarState::PAD : TarState::HEADER;
                    }
                    break;
                }
                case TarState::FILE_DATA: {
                    size_t take = static_cast<size_t>(
                            std::min<uint64_t>(dataRemaining_, static_cast<uint64_t>(len - off)));
                    if (!write_all_fd(outFd_, data + off, take)) {
                        LOGE("Write failed on %s: %s", currentOutPath_.c_str(), strerror(errno));
                        close(outFd_);
                        outFd_ = -1;
                        return kErrIoWrite;
                    }
                    dataRemaining_ -= take;
                    off += take;
                    if (dataRemaining_ == 0) {
                        close(outFd_);
                        outFd_ = -1;
                        chmod(currentOutPath_.c_str(), pendingFileMode_);
                        state_ = (padRemaining_ > 0) ? TarState::PAD : TarState::HEADER;
                    }
                    break;
                }
                case TarState::SKIP_DATA: {
                    size_t take = static_cast<size_t>(
                            std::min<uint64_t>(dataRemaining_, static_cast<uint64_t>(len - off)));
                    dataRemaining_ -= take;
                    off += take;
                    if (dataRemaining_ == 0) {
                        state_ = (padRemaining_ > 0) ? TarState::PAD : TarState::HEADER;
                    }
                    break;
                }
                case TarState::PAD: {
                    size_t take = static_cast<size_t>(
                            std::min<uint64_t>(padRemaining_, static_cast<uint64_t>(len - off)));
                    padRemaining_ -= take;
                    off += take;
                    if (padRemaining_ == 0) {
                        state_ = TarState::HEADER;
                    }
                    break;
                }
            }
        }
        return kErrOk;
    }

    int finish() {
        if (state_ == TarState::FILE_DATA || state_ == TarState::META_DATA) {
            LOGE("Truncated tar entry at EOF");
            return kErrTruncated;
        }
        if (state_ == TarState::HEADER && hdrPos_ != 0) {
            LOGE("Partial tar header (%zu bytes) at EOF", hdrPos_);
            return kErrTruncated;
        }
        for (const auto& hl : deferredHardLinks_) {
            std::string targetParent = parent_dir_of(hl.targetPath);
            if (!check_resolved_within_dest(targetParent, realDestRoot_)) {
                if (errno != ENOENT) {
                    LOGE("Blocked hardlink target parent escape: %s", hl.targetPath.c_str());
                    return kErrMalformedTar;
                }
                LOGW("Skipping hardlink with missing target parent: %s", hl.targetPath.c_str());
                continue;
            }
            std::string linkParent = parent_dir_of(hl.linkPath);
            if (!check_resolved_within_dest(linkParent, realDestRoot_)) {
                LOGE("Blocked hardlink link parent escape: %s", hl.linkPath.c_str());
                return kErrMalformedTar;
            }
            struct stat targetLst{};
            if (lstat(hl.targetPath.c_str(), &targetLst) == 0 && S_ISLNK(targetLst.st_mode)) {
                if (!check_resolved_within_dest(hl.targetPath, realDestRoot_)) {
                    LOGE("Blocked hardlink to escaping symlink: %s", hl.targetPath.c_str());
                    return kErrMalformedTar;
                }
            }
            unlink(hl.linkPath.c_str());
            if (link(hl.targetPath.c_str(), hl.linkPath.c_str()) != 0) {
                if (errno == EPERM || errno == EACCES) {
                    if (!copy_file_fallback(hl.targetPath, hl.linkPath)) {
                        LOGW("hardlink+copy fallback failed %s -> %s: %s",
                             hl.linkPath.c_str(), hl.targetPath.c_str(), strerror(errno));
                    }
                } else {
                    LOGW("hardlink failed %s -> %s: %s",
                         hl.linkPath.c_str(), hl.targetPath.c_str(), strerror(errno));
                }
            }
        }
        return kErrOk;
    }

private:
    int process_header() {
        if (is_all_zero(hdrBuf_, 512u)) {
            ++zeroBlocks_;
            if (zeroBlocks_ >= 2) {
                finished_ = true;
            }
            return kErrOk;
        }
        zeroBlocks_ = 0;

        uint64_t modeVal = 0;
        uint64_t hdrSize = 0;
        if (!parse_tar_numeric(hdrBuf_ + 100, 8, &modeVal) ||
            !parse_tar_numeric(hdrBuf_ + 124, 12, &hdrSize)) {
            LOGE("Malformed tar numeric header field");
            return kErrMalformedTar;
        }

        char typeFlag = static_cast<char>(hdrBuf_[156]);
        std::string rawName = read_tar_cstr(hdrBuf_ + 0, 100);
        std::string rawLink = read_tar_cstr(hdrBuf_ + 157, 100);
        std::string magic = read_tar_cstr(hdrBuf_ + 257, 6);
        std::string prefix = (magic.compare(0, 5, "ustar") == 0)
                ? read_tar_cstr(hdrBuf_ + 345, 155)
                : std::string();

        if (typeFlag == 'L' || typeFlag == 'K' || typeFlag == 'x' || typeFlag == 'g') {
            if (hdrSize > kMaxMetaBytes) {
                LOGE("Tar metadata block too large: %llu", static_cast<unsigned long long>(hdrSize));
                return kErrMalformedTar;
            }
            metaType_ = typeFlag;
            metaRemaining_ = hdrSize;
            padRemaining_ = (512ULL - (hdrSize % 512ULL)) % 512ULL;
            metaBuf_.clear();
            metaBuf_.reserve(static_cast<size_t>(hdrSize));
            if (metaRemaining_ > 0) {
                state_ = TarState::META_DATA;
            } else {
                apply_meta_block();
                state_ = (padRemaining_ > 0) ? TarState::PAD : TarState::HEADER;
            }
            return kErrOk;
        }

        std::string defaultName = prefix.empty() ? rawName : (prefix + "/" + rawName);
        std::string effectiveRawName = hasPaxPath_
                ? paxPath_
                : (hasLongName_ ? longName_ : defaultName);
        std::string effectiveLink = hasPaxLink_
                ? paxLink_
                : (hasLongLink_ ? longLink_ : rawLink);
        uint64_t effectiveSize = hasPaxSize_ ? paxSize_ : hdrSize;

        clear_per_entry_meta();

        padRemaining_ = (512ULL - (effectiveSize % 512ULL)) % 512ULL;
        dataRemaining_ = effectiveSize;

        std::string relPath = sanitize_rel_path(effectiveRawName);
        if (relPath.empty()) {
            // Skip "." root entry or rejected traversal path safely
            if (dataRemaining_ > 0) {
                state_ = TarState::SKIP_DATA;
            } else if (padRemaining_ > 0) {
                state_ = TarState::PAD;
            }
            return kErrOk;
        }

        std::string outPath = destRoot_ + "/" + relPath;
        if (!is_within_root(outPath, rootPrefix_)) {
            LOGW("Blocked path escape: %s", outPath.c_str());
            if (dataRemaining_ > 0) {
                state_ = TarState::SKIP_DATA;
            } else if (padRemaining_ > 0) {
                state_ = TarState::PAD;
            }
            return kErrOk;
        }

        switch (typeFlag) {
            case '5': {
                if (!mkdir_p_safe(destRoot_, realDestRoot_, relPath)) {
                    LOGE("Failed to create dir %s", outPath.c_str());
                    return kErrIoWrite;
                }
                chmod(outPath.c_str(), static_cast<mode_t>((modeVal & 0777u) | 0700u));
                if (dataRemaining_ > 0) {
                    state_ = TarState::SKIP_DATA;
                } else if (padRemaining_ > 0) {
                    state_ = TarState::PAD;
                }
                break;
            }
            case '2': {
                if (!mkdir_parent_safe(destRoot_, realDestRoot_, relPath)) {
                    LOGE("Failed to create parent for symlink %s", outPath.c_str());
                    return kErrIoWrite;
                }
                unlink(outPath.c_str());
                if (symlink(effectiveLink.c_str(), outPath.c_str()) != 0) {
                    LOGW("symlink failed %s -> %s: %s",
                         outPath.c_str(), effectiveLink.c_str(), strerror(errno));
                }
                if (dataRemaining_ > 0) {
                    state_ = TarState::SKIP_DATA;
                } else if (padRemaining_ > 0) {
                    state_ = TarState::PAD;
                }
                break;
            }
            case '1': {
                if (!mkdir_parent_safe(destRoot_, realDestRoot_, relPath)) {
                    LOGE("Failed to create parent for hardlink %s", outPath.c_str());
                    return kErrIoWrite;
                }
                std::string cleanTarget = sanitize_rel_path(effectiveLink);
                if (!cleanTarget.empty()) {
                    std::string targetFull = destRoot_ + "/" + cleanTarget;
                    if (is_within_root(targetFull, rootPrefix_)) {
                        deferredHardLinks_.push_back({std::move(targetFull), std::move(outPath)});
                    }
                }
                if (dataRemaining_ > 0) {
                    state_ = TarState::SKIP_DATA;
                } else if (padRemaining_ > 0) {
                    state_ = TarState::PAD;
                }
                break;
            }
            case '0':
            case '\0': {
                if (!mkdir_parent_safe(destRoot_, realDestRoot_, relPath)) {
                    LOGE("Failed to create parent for file %s", outPath.c_str());
                    return kErrIoWrite;
                }
                unlink(outPath.c_str());
                int fd = open(outPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
                if (fd < 0) {
                    LOGE("Failed to open output file %s: %s", outPath.c_str(), strerror(errno));
                    return kErrIoWrite;
                }
                pendingFileMode_ = static_cast<mode_t>((modeVal & 0777u) | 0600u);
                currentOutPath_ = std::move(outPath);
                if (dataRemaining_ > 0) {
                    outFd_ = fd;
                    state_ = TarState::FILE_DATA;
                } else {
                    close(fd);
                    chmod(currentOutPath_.c_str(), pendingFileMode_);
                    if (padRemaining_ > 0) {
                        state_ = TarState::PAD;
                    }
                }
                break;
            }
            default: {
                // Device nodes ('3', '4'), FIFOs ('6'), GNU sparse/vol headers: skip safely
                if (dataRemaining_ > 0) {
                    state_ = TarState::SKIP_DATA;
                } else if (padRemaining_ > 0) {
                    state_ = TarState::PAD;
                }
                break;
            }
        }
        return kErrOk;
    }

    void apply_meta_block() {
        std::string text(reinterpret_cast<const char*>(metaBuf_.data()), metaBuf_.size());
        if (metaType_ == 'L') {
            while (!text.empty() && (text.back() == '\0' || text.back() == '\n')) {
                text.pop_back();
            }
            longName_ = std::move(text);
            hasLongName_ = true;
        } else if (metaType_ == 'K') {
            while (!text.empty() && (text.back() == '\0' || text.back() == '\n')) {
                text.pop_back();
            }
            longLink_ = std::move(text);
            hasLongLink_ = true;
        } else if (metaType_ == 'x') {
            std::string path;
            std::string link;
            uint64_t sz = 0;
            bool hasSz = false;
            parse_pax_headers(text, &path, &link, &sz, &hasSz);
            if (!path.empty()) {
                paxPath_ = std::move(path);
                hasPaxPath_ = true;
            }
            if (!link.empty()) {
                paxLink_ = std::move(link);
                hasPaxLink_ = true;
            }
            if (hasSz) {
                paxSize_ = sz;
                hasPaxSize_ = true;
            }
        }
        // 'g' global PAX headers: parsed/ignored cleanly without overwriting per-file metadata
    }

    void clear_per_entry_meta() {
        longName_.clear();
        longLink_.clear();
        paxPath_.clear();
        paxLink_.clear();
        hasLongName_ = false;
        hasLongLink_ = false;
        hasPaxPath_ = false;
        hasPaxLink_ = false;
        hasPaxSize_ = false;
        paxSize_ = 0;
    }

    std::string destRoot_;
    std::string realDestRoot_;
    std::string rootPrefix_;

    TarState state_ = TarState::HEADER;
    uint8_t hdrBuf_[512]{};
    size_t hdrPos_ = 0;
    int zeroBlocks_ = 0;
    bool finished_ = false;

    char metaType_ = 0;
    uint64_t metaRemaining_ = 0;
    std::vector<uint8_t> metaBuf_;

    std::string longName_;
    std::string longLink_;
    std::string paxPath_;
    std::string paxLink_;
    bool hasLongName_ = false;
    bool hasLongLink_ = false;
    bool hasPaxPath_ = false;
    bool hasPaxLink_ = false;
    bool hasPaxSize_ = false;
    uint64_t paxSize_ = 0;

    int outFd_ = -1;
    mode_t pendingFileMode_ = 0600;
    std::string currentOutPath_;
    uint64_t dataRemaining_ = 0;
    uint64_t padRemaining_ = 0;

    std::vector<DeferredHardLink> deferredHardLinks_;
};

static jint extract_tar_zst_impl(
        JNIEnv* env,
        jstring jArchivePath,
        jstring jDestDir,
        jobject jProgressCallback) {
    std::string archivePath = jstring_to_utf8(env, jArchivePath);
    std::string destDir = jstring_to_utf8(env, jDestDir);
    if (archivePath.empty() || destDir.empty()) {
        LOGE("extract_tar_zst: empty archivePath or destDir");
        return kErrInvalidArg;
    }

    while (destDir.size() > 1 && destDir.back() == '/') {
        destDir.pop_back();
    }

    if (mkdir(destDir.c_str(), 0755) != 0 && errno != EEXIST) {
        LOGE("extract_tar_zst: mkdir(%s) failed: %s", destDir.c_str(), strerror(errno));
        return kErrIoWrite;
    }

    char realDestBuf[PATH_MAX];
    if (!realpath(destDir.c_str(), realDestBuf)) {
        LOGE("extract_tar_zst: realpath(%s) failed: %s", destDir.c_str(), strerror(errno));
        return kErrIoWrite;
    }
    std::string realDestRoot(realDestBuf);

    int inFd = open(archivePath.c_str(), O_RDONLY | O_CLOEXEC);
    if (inFd < 0) {
        LOGE("extract_tar_zst: open(%s) failed: %s", archivePath.c_str(), strerror(errno));
        return kErrOpenArchive;
    }

    struct stat archiveStat{};
    if (fstat(inFd, &archiveStat) != 0) {
        LOGE("extract_tar_zst: fstat(%s) failed: %s", archivePath.c_str(), strerror(errno));
        close(inFd);
        return kErrOpenArchive;
    }
    const uint64_t totalBytes = static_cast<uint64_t>(archiveStat.st_size > 0 ? archiveStat.st_size : 0);

    jmethodID onProgressMethod = nullptr;
    if (jProgressCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(jProgressCallback);
        if (cbClass != nullptr) {
            onProgressMethod = env->GetMethodID(cbClass, "onProgress", "(JJ)V");
            env->DeleteLocalRef(cbClass);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            onProgressMethod = nullptr;
        }
    }

    ZSTD_DStream* dstream = ZSTD_createDStream();
    if (!dstream) {
        LOGE("extract_tar_zst: ZSTD_createDStream failed");
        close(inFd);
        return kErrZstd;
    }
    size_t initRes = ZSTD_initDStream(dstream);
    if (ZSTD_isError(initRes)) {
        LOGE("extract_tar_zst: ZSTD_initDStream error: %s", ZSTD_getErrorName(initRes));
        ZSTD_freeDStream(dstream);
        close(inFd);
        return kErrZstd;
    }

    std::vector<uint8_t> inBuf(kZstdInChunkSize);
    std::vector<uint8_t> outBuf(kZstdOutChunkSize);
    TarStreamExtractor extractor(destDir, realDestRoot);

    uint64_t bytesRead = 0;
    uint64_t lastReported = 0;
    size_t lastZstdRet = 0;
    bool eofReached = false;
    int result = kErrOk;

    while (!eofReached) {
        ssize_t n = read(inFd, inBuf.data(), inBuf.size());
        if (n < 0) {
            if (errno == EINTR) continue;
            LOGE("extract_tar_zst: read(%s) failed: %s", archivePath.c_str(), strerror(errno));
            result = kErrOpenArchive;
            break;
        }
        if (n == 0) {
            eofReached = true;
            break;
        }

        bytesRead += static_cast<uint64_t>(n);
        ZSTD_inBuffer input{inBuf.data(), static_cast<size_t>(n), 0};

        while (input.pos < input.size) {
            ZSTD_outBuffer output{outBuf.data(), outBuf.size(), 0};
            size_t ret = ZSTD_decompressStream(dstream, &output, &input);
            if (ZSTD_isError(ret)) {
                LOGE("extract_tar_zst: ZSTD_decompressStream error: %s", ZSTD_getErrorName(ret));
                result = kErrZstd;
                break;
            }
            lastZstdRet = ret;
            if (output.pos > 0) {
                int feedRc = extractor.feed(outBuf.data(), output.pos);
                if (feedRc != kErrOk) {
                    result = feedRc;
                    break;
                }
            }
        }
        if (result != kErrOk) break;

        if (onProgressMethod != nullptr &&
            (bytesRead - lastReported >= kProgressStepBytes || bytesRead == totalBytes)) {
            lastReported = bytesRead;
            env->CallVoidMethod(
                    jProgressCallback,
                    onProgressMethod,
                    static_cast<jlong>(bytesRead),
                    static_cast<jlong>(totalBytes));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }

    if (result == kErrOk) {
        if (bytesRead == 0) {
            LOGE("extract_tar_zst: empty 0-byte archive: %s", archivePath.c_str());
            result = kErrTruncated;
        } else if (lastZstdRet != 0) {
            LOGE("extract_tar_zst: truncated zstd frame at EOF (ret=%zu)", lastZstdRet);
            result = kErrTruncated;
        } else {
            result = extractor.finish();
        }
    }

    if (result == kErrOk && onProgressMethod != nullptr) {
        env->CallVoidMethod(
                jProgressCallback,
                onProgressMethod,
                static_cast<jlong>(totalBytes),
                static_cast<jlong>(totalBytes));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    ZSTD_freeDStream(dstream);
    close(inFd);
    LOGI("extract_tar_zst finished archive=%s dest=%s rc=%d bytes=%llu",
         archivePath.c_str(), destDir.c_str(), result,
         static_cast<unsigned long long>(bytesRead));
    return result;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_PocketLxZstdNative_nativeExtractTarZst(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring jArchivePath,
        jstring jDestDir,
        jobject jProgressCallback) {
    return extract_tar_zst_impl(env, jArchivePath, jDestDir, jProgressCallback);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_wkbin_pocketlx_PocketLxNative_nativeExtractTarZst(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring jArchivePath,
        jstring jDestDir,
        jobject jProgressCallback) {
    return extract_tar_zst_impl(env, jArchivePath, jDestDir, jProgressCallback);
}
