#pragma once

#include "gpu_presenter.h"
#include "wayland_compositor.h"

#include <memory>
#include <string>

namespace pocketlx {

class PocketLxGpuServer {
public:
    PocketLxGpuServer(std::string socketPath, GpuPresenter& presenter, WaylandCompositor& compositor);
    ~PocketLxGpuServer();

    PocketLxGpuServer(const PocketLxGpuServer&) = delete;
    PocketLxGpuServer& operator=(const PocketLxGpuServer&) = delete;

    bool start();
    void stop();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace pocketlx
