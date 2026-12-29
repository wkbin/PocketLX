# PocketLX

**PocketLX** is a rootless, store-compliant (`targetSdk = 36`) **zero-config mobile Linux workstation for Android**. Inspired by [tiann/iDroid](https://github.com/tiann/iDroid) and [everettjf/PocketNT](https://github.com/everettjf/PocketNT), it replaces slow `ptrace`-based `PRoot` with an in-process **`seccomp-bpf` (`SECCOMP_RET_TRAP` → `SIGSYS`) user-space kernel layer + custom `-nostdlib` ARM64 ELF loader**.

Hot syscalls (`read`, `write`, `mmap`, `futex`, `epoll`, `clock_gettime`, ...) execute directly on the host Android Linux kernel with **zero interception overhead**, while path/exec/identity/AF_UNIX syscalls are rewritten safely inside the process.

## Product Specification (Direction B)

- **Primary Distribution**: **Ubuntu 24.04 LTS (Noble, ARM64)** with anti-Snap APT pinning (`nosnap.pref`) and native `.deb` sources (Mozilla / Chromium / VS Code). Alpine 3.21 remains as the lightweight M1 runtime self-test & minimal CLI engine.
- **Desktop & Rendering**: **XFCE 4.18** (modern dark theme + CJK fonts) presented natively into Android `SurfaceView` (**no VNC**).
- **Zero-Config Delivery**: **GitHub Actions ARM64 prebuilt golden image (`.tar.zst`)** with China/Global mirror acceleration for <1-minute first launch and zero `dpkg` first-boot breakage.
- **Hardware & Input Focus**: **Android Tablet + Keyboard/Mouse + External Display (DP Alt Mode)** primary (`PointerCapture`, native Android IME bridge, bidirectional clipboard), with virtual trackpad gestures on phones.

### Roadmap

| Milestone | Scope | Status |
| :--- | :--- | :--- |
| **M1** | `-nostdlib` ARM64 ELF loader (`liblxloader.so`), fixed-VA trampoline, `seccomp-bpf` + `SIGSYS` `lxkernel`, Alpine 3.21 bootstrap, PTY terminal & automated self-test/benchmark | Verified on `V2419A` (Android 17) |
| **M2** | GitHub Actions Ubuntu 24.04 + XFCE 4.18 `.tar.zst` golden image + zero-copy native `SurfaceView` display renderer + keyboard/mouse/trackpad/Chinese IME/clipboard | Next |
| **M3** | Universal Mali + Adreno Vulkan/GLES GPU acceleration (tested on Dimensity 9400 Mali) + AAudio/PulseAudio bridge + one-click app center + DP Alt Mode external display | Planned |

## M1 Real-Device Verification (`V2419A` · Dimensity 9400 `mt6991` · Android 17 / SDK 37 · Kernel `6.6.127`)

- `liblxloader.so`: ARM64 PIE, **zero `PT_INTERP`**, **zero `DT_NEEDED`**, 11 plain `DT_RELA` `R_AARCH64_RELATIVE` entries, `targetSdk = 36` W^X compliant.
- `seccomp-bpf`: 72 BPF instructions, single-install per process tree (`__POCKETLX_SECCOMP=1`).
- Verified guest execution results:
  - `id` → `uid=0(root) gid=0(root) groups=0(root)`
  - `grep PRETTY_NAME /etc/os-release` → `PRETTY_NAME="Alpine Linux v3.21"`
  - `pwd` → `/`
  - `ls /bin | wc -l` → `82` (`fork + exec + pipe`)
  - Shebang script `/tmp/test.sh` (`#!/bin/sh`) → `POCKETLX_OK`
  - `readlink /etc/os-release` → `../usr/lib/os-release`; `/proc/self`, `/dev/null`, `/dev/shm` accessible
  - `apk --version` → `apk-tools 2.14.6, compiled for aarch64.`
  - 5,000 symlink-resolved `test -e /etc/os-release` (`newfstatat` SIGSYS trap) iterations → **157 ms** wall-clock total, exit `0`, zero crashes.

## Architecture Highlights

- **Zero Bionic / Zero `PT_INTERP`**: `liblxloader.so` is compiled `-nostdlib -ffreestanding -pie -Wl,-e,_start -Wl,--no-dynamic-linker -Wl,--pack-dyn-relocs=none`. After `execve`, no dynamic linker syscalls run and `TPIDR_EL0` TLS is never clobbered.
- **Fixed-VA Syscall Trampoline (`0x6e00000000`)**: On startup, `lxloader` maps a tiny executable page containing the `svc #0; ret` gadget at a fixed virtual address. The `seccomp-bpf` filter whitelists that exact `instruction_pointer` range across every `fork()` and `execve()` descendant.
- **W^X Compliant (`targetSdk = 36`)**: Guest binaries are loaded from `filesDir/rootfs` into anonymous `PROT_READ|PROT_WRITE` memory, then flipped to exact `PF_R|PF_W|PF_X` via `mprotect()` with ARM64 icache invalidation. Only `liblxloader.so` (packaged in `nativeLibraryDir` via `useLegacyPackaging = true`) is ever passed to kernel `execve()`.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for full technical details.

## Building

Requirements:
- Android Studio JBR / JDK 17–25
- Android SDK (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`)
- Android NDK `29.0.14206865`
- CMake `3.22.1`
- ARM64 Android device (`arm64-v8a`)

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Automated Verification via ADB

```bash
adb shell am start -n io.github.wkbin.pocketlx/.MainActivity --ez auto_bootstrap true --ez run_selftest true
adb logcat -s PocketLX
```

## License

MIT (to be finalized)
