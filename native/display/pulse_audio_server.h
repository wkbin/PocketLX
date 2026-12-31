#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace pocketlx {

class PulseAudioServer {
public:
    explicit PulseAudioServer(std::string socketPath, bool playbackEnabled = true, bool micEnabled = false);
    ~PulseAudioServer();

    PulseAudioServer(const PulseAudioServer&) = delete;
    PulseAudioServer& operator=(const PulseAudioServer&) = delete;

    bool start();
    void stop();
    void setConfig(bool playbackEnabled, bool micEnabled);
    bool isRunning() const { return running_.load(); }
    const std::string& socketPath() const { return socketPath_; }

private:
    struct ClientSession;

    void acceptLoop();
    void handleClient(int clientFd);

    std::string socketPath_;
    std::atomic<bool> playbackEnabled_{true};
    std::atomic<bool> micEnabled_{false};
    std::atomic<bool> running_{false};
    std::atomic<uint32_t> nextClientId_{1};
    std::atomic<uint32_t> nextStreamId_{1};

    int listenFd_ = -1;
    std::thread acceptThread_;

    std::mutex clientsMutex_;
    std::vector<std::shared_ptr<ClientSession>> clients_;
};

} // namespace pocketlx
