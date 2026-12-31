cmake_minimum_required(VERSION 3.22.1)
project(PocketLXNative LANGUAGES C CXX ASM)

# Clear NDK default standard libraries (-latomic -lm) for the freestanding target
set(CMAKE_C_STANDARD_LIBRARIES "")
set(CMAKE_CXX_STANDARD_LIBRARIES "")

# ---------------------------------------------------------------------------
# Target 1: liblxloader.so
# A -nostdlib statically linked ARM64 / x86_64 PIE executable disguised as a .so
# so Android packages it in nativeLibraryDir with execute permission under
# targetSdk >= 29 (W^X compliance) and runs zero Bionic linker syscalls.
# ---------------------------------------------------------------------------
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(LXLOADER_START_ASM lxloader/start.S)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(LXLOADER_START_ASM lxloader/start_x86_64.S)
else()
    message(FATAL_ERROR "Unsupported ANDROID_ABI for lxloader: ${ANDROID_ABI}")
endif()

add_executable(lxloader
    ${LXLOADER_START_ASM}
    lxloader/nostdlib_util.cpp
    lxloader/vfs.cpp
    lxloader/proc_emu.cpp
    lxloader/camera_emu.cpp
    lxloader/page_emu.cpp
    lxloader/seccomp_filter.cpp
    lxloader/sigsys_handler.cpp
    lxloader/elf_loader.cpp
    lxloader/main.cpp
)

set_target_properties(lxloader PROPERTIES
    OUTPUT_NAME "lxloader"
    PREFIX "lib"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)

target_include_directories(lxloader PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/lxloader"
)

target_compile_options(lxloader PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-std=c++20 -fno-exceptions -fno-rtti>
    -O2
    -fPIE
    -ffreestanding
    -fno-stack-protector
    -fno-asynchronous-unwind-tables
    -fno-unwind-tables
    -fno-builtin
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(lxloader PRIVATE
    -nostdlib
    -nodefaultlibs
    -pie
    -Wl,-e,_start
    -Wl,--no-dynamic-linker
    -Wl,--pack-dyn-relocs=none
    -Wl,--no-undefined
    -Wl,--build-id=none
    -Wl,-z,noexecstack
    -Wl,-z,max-page-size=16384
)

# ---------------------------------------------------------------------------
# Target 2: libpocketlx_jni.so
# Standard NDK Bionic shared library providing PTY spawn / I/O / resize and
# streaming .tar.zst rootfs extraction (vendored zstd v1.5.6 decoder).
# ---------------------------------------------------------------------------
add_library(pocketlx_jni SHARED
    jni/pocketlx_jni.cpp
    jni/camera_jni.cpp
    zstd_jni/zstd_tar_jni.cpp
    third_party/zstd/zstddeclib.c
)

target_include_directories(pocketlx_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/zstd"
    "${CMAKE_CURRENT_SOURCE_DIR}/lxroot"
    "${CMAKE_CURRENT_SOURCE_DIR}/lxloader"
)

target_compile_options(pocketlx_jni PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-std=c++20 -O2 -Wall -Wextra>
    $<$<COMPILE_LANGUAGE:C>:-O2>
)

target_link_libraries(pocketlx_jni
    log
    c
    m
)

# ---------------------------------------------------------------------------
# Target 4: liblxroot.so
# Standard Android Bionic PIE executable invoked via `su` for optional
# ROOT_CHROOT engine (private mount namespace + real chroot + real uid=0).
# ---------------------------------------------------------------------------
add_executable(lxroot
    lxroot/lxroot_main.cpp
)

set_target_properties(lxroot PROPERTIES
    OUTPUT_NAME "lxroot"
    PREFIX "lib"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)

target_include_directories(lxroot PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/lxroot"
)

target_compile_options(lxroot PRIVATE
    -std=c++20
    -O2
    -fPIE
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(lxroot PRIVATE
    -pie
    -Wl,-z,noexecstack
    -Wl,-z,max-page-size=16384
)

target_link_libraries(lxroot
    log
    c
)

# ---------------------------------------------------------------------------
# Target 3: libpocketlx_display.so
# Host Native GPU Display Presenter (Vulkan 1.1+ / GLES 3.2), C++20 Wayland
# Compositor, and PocketLxGpuServer (/tmp/.pocketlx_gpu memfd ring + AHB).
# ---------------------------------------------------------------------------
add_library(pocketlx_display SHARED
    display/gpu_presenter.cpp
    display/wayland_wire.cpp
    display/seat_bridge.cpp
    display/ime_clipboard_bridge.cpp
    display/wayland_compositor.cpp
    display/gpu_server.cpp
    display/pulse_audio_server.cpp
    display/display_jni.cpp
)

target_include_directories(pocketlx_display PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/display"
)

target_compile_options(pocketlx_display PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-std=c++20 -O2 -Wall -Wextra -Wno-unused-parameter>
)

target_link_options(pocketlx_display PRIVATE
    -Wl,-z,max-page-size=16384
)

target_link_libraries(pocketlx_display
    android
    aaudio
    EGL
    GLESv3
    vulkan
    log
    c
    m
)
