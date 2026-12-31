#pragma once

#include <stdint.h>
#include "syscalls.h"

namespace lx {

// Returns 0 for /dev/video0 (front), 1 for /dev/video1 (back), or -1 otherwise.
int camera_emu_match_path(const char* path);

// Returns 0/1 if fd refers to an opened virtual camera memfd, or -1 otherwise.
int camera_emu_match_fd(int fd);

// Opens a virtual V4L2 camera memfd for cam (0 or 1).
long camera_emu_open(int cam, int flags);

// Populates synthetic character-device stat / statx metadata for /dev/video0 or /dev/video1.
void camera_emu_fill_stat(lx_stat* st, int cam);
void camera_emu_fill_statx(lx_statx* sx, int cam);

// Handles V4L2 ioctl ('V' magic 0x56xx) on virtual camera memfds; forwards others to host kernel.
long camera_emu_ioctl(int fd, uint32_t cmd, void* arg, uint64_t caller_sigmask);

} // namespace lx
