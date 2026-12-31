#pragma once

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace lxroot {

constexpr char kSpecMagic[6] = {'P', 'L', 'X', 'R', '1', '\0'};
constexpr uint32_t kSpecFlagDebug      = 1u << 0;
constexpr uint32_t kSpecFlagPid1Boot   = 1u << 1;
constexpr uint32_t kSpecFlagEnterPid1  = 1u << 2;
constexpr uint32_t kSpecFlagUseSystemd = 1u << 3;
constexpr uint32_t kSpecFlagSafeDev    = 1u << 4;
constexpr size_t kMaxSpecBytes = 4u * 1024u * 1024u;
constexpr uint32_t kMaxArgOrEnvCount = 16384u;

struct RootLaunchSpec {
    uint32_t flags = 0;
    std::string rootfsPath;
    std::string guestCmd;
    std::vector<std::string> argv;
    std::vector<std::string> envp;
};

inline void appendU32Le(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>(v & 0xFFu));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

inline void appendString(std::vector<uint8_t>& out, const std::string& s) {
    appendU32Le(out, static_cast<uint32_t>(s.size()));
    out.insert(out.end(), s.begin(), s.end());
}

inline bool serializeRootSpec(const RootLaunchSpec& spec, std::vector<uint8_t>& out) {
    out.clear();
    if (spec.argv.size() > kMaxArgOrEnvCount || spec.envp.size() > kMaxArgOrEnvCount) {
        return false;
    }
    out.insert(out.end(), kSpecMagic, kSpecMagic + sizeof(kSpecMagic));
    appendU32Le(out, spec.flags);
    appendString(out, spec.rootfsPath);
    appendString(out, spec.guestCmd);
    appendU32Le(out, static_cast<uint32_t>(spec.argv.size()));
    for (const auto& a : spec.argv) {
        appendString(out, a);
    }
    appendU32Le(out, static_cast<uint32_t>(spec.envp.size()));
    for (const auto& e : spec.envp) {
        appendString(out, e);
    }
    return out.size() <= kMaxSpecBytes;
}

inline bool readU32Le(const uint8_t* data, size_t size, size_t& offset, uint32_t& out) {
    if (offset > size || size - offset < 4u) return false;
    out = static_cast<uint32_t>(data[offset])
        | (static_cast<uint32_t>(data[offset + 1]) << 8)
        | (static_cast<uint32_t>(data[offset + 2]) << 16)
        | (static_cast<uint32_t>(data[offset + 3]) << 24);
    offset += 4u;
    return true;
}

inline bool readString(const uint8_t* data, size_t size, size_t& offset, std::string& out) {
    uint32_t len = 0;
    if (!readU32Le(data, size, offset, len)) return false;
    if (len > kMaxSpecBytes || offset > size || size - offset < len) return false;
    out.assign(reinterpret_cast<const char*>(data + offset), len);
    offset += len;
    return true;
}

inline bool deserializeRootSpec(const uint8_t* data, size_t size, RootLaunchSpec& spec) {
    if (!data || size < sizeof(kSpecMagic) + 4u || size > kMaxSpecBytes) {
        return false;
    }
    if (std::memcmp(data, kSpecMagic, sizeof(kSpecMagic)) != 0) {
        return false;
    }
    size_t offset = sizeof(kSpecMagic);
    if (!readU32Le(data, size, offset, spec.flags)) return false;
    if (!readString(data, size, offset, spec.rootfsPath)) return false;
    if (!readString(data, size, offset, spec.guestCmd)) return false;

    uint32_t argc = 0;
    if (!readU32Le(data, size, offset, argc) || argc > kMaxArgOrEnvCount) return false;
    spec.argv.clear();
    spec.argv.reserve(argc);
    for (uint32_t i = 0; i < argc; ++i) {
        std::string arg;
        if (!readString(data, size, offset, arg)) return false;
        spec.argv.push_back(std::move(arg));
    }

    uint32_t envc = 0;
    if (!readU32Le(data, size, offset, envc) || envc > kMaxArgOrEnvCount) return false;
    spec.envp.clear();
    spec.envp.reserve(envc);
    for (uint32_t i = 0; i < envc; ++i) {
        std::string envEntry;
        if (!readString(data, size, offset, envEntry)) return false;
        spec.envp.push_back(std::move(envEntry));
    }

    return offset == size;
}

} // namespace lxroot
