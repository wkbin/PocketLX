<p align="center">
  <img src="docs/assets/pocketlx-logo.png" width="128" alt="PocketLX Logo" />
</p>

<h1 align="center">PocketLX</h1>

<p align="center">
  <strong>Run Linux desktops &amp; distributions on Android without root or a virtual machine: ARM64 &amp; x86_64 natively with hardware Vulkan/Zink. A user-mode Linux kernel.</strong><br/>
  Multi-container isolation (Ubuntu KDE/XFCE, Alpine, Debian/Deepin import) via an in-process <code>seccomp-bpf</code> syscall layer and custom <code>-nostdlib</code> ELF loader — no root, no VNC, no VM.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10%2B%20(API%2029–36)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Arch-ARM64%20%7C%20x86__64-0284C7" alt="ARM64 | x86_64" />
  <img src="https://img.shields.io/badge/GPU-Vulkan%20%2F%20Mesa%20Zink-38BDF8" alt="Vulkan / Mesa Zink" />
  <img src="https://img.shields.io/badge/Mode-No%20Root%20·%20No%20VM-0F172A" alt="No Root No VM" />
</p>

<p align="center">
  <strong>English</strong> | <a href="README_zh.md">简体中文</a>
</p>

---

## Preview

### Desktop Experience (Hardware Vulkan / Zink · Zero VNC)

<p align="center">
  <img src="docs/assets/preview-kde-apps.jpg" width="100%" alt="PocketLX KDE Plasma Landscape Desktop with 1.5x HiDPI System Settings" />
  <br/>
  <sub>Ubuntu 24.04 KDE Plasma in landscape mode — 1.5x HiDPI balanced scaling, centered KWin window placement, full-width display fill, crisp Breeze controls.</sub>
</p>

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/assets/preview-splash.jpg" width="280" alt="PocketLX Branded Boot Splash" />
      <br/>
      <sub>Branded Linux Tux Boot Splash</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/assets/preview-kde-desktop.jpg" width="280" alt="PocketLX KDE Plasma Portrait Desktop" />
      <br/>
      <sub>KDE Plasma + PocketLX Wallpaper &amp; HUD Pill</sub>
    </td>
  </tr>
</table>

### Material 3 Expressive Multi-Container Hub (DayNight)

<table align="center">
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/preview-hub-dark.jpg" width="200" alt="Container Hub (Dark Mode)" />
      <br/>
      <sub>Container Hub (Dark)</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-detail-dark.jpg" width="200" alt="Container Detail (Dark Mode)" />
      <br/>
      <sub>Container Detail (CLI)</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-wizard-dark.jpg" width="200" alt="Create Container Wizard" />
      <br/>
      <sub>4-Step Create Wizard</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-settings-light.jpg" width="200" alt="Global Settings (Light Mode)" />
      <br/>
      <sub>Settings (Light DayNight)</sub>
    </td>
  </tr>
</table>

---

## Highlights

- **Zero-Root, Zero-VM In-Process Engine**: Replaces slow `ptrace`-based `PRoot` with a custom `-nostdlib` ELF loader (`liblxloader.so`, zero `PT_INTERP`, zero `DT_NEEDED`, `targetSdk = 36` W^X compliant) and `seccomp-bpf` (`SECCOMP_RET_TRAP` → `SIGSYS`) syscall rewriting. Hot syscalls (`read`, `write`, `mmap`, `futex`, `epoll`, `clock_gettime`, …) execute directly on the host Android kernel with **zero interception overhead**.
- **Isolated Multi-Container Architecture**: Every container lives in its own isolated area at `files/containers/<containerId>/{container.json, rootfs/, logs/}` with independent Wayland / GPU / IME / clipboard sockets, `/tmp`, `/root`, `/etc`, GPU mode, UI scale, and APT mirror:
  - **Online download**: Ubuntu 24.04 LTS (**KDE Plasma** / **XFCE4**), **Debian 12 XFCE4**, **Deepin 27.0 DDE** (official crimson APT suite), **Arch Linux**, and **Alpine Linux 3.21.3** (with China/Global mirror acceleration & SHA-256 verification).
  - **Local archive import**: `.tar.zst` / `.tar.gz` / `.tar` rootfs support for **Debian**, **Deepin**, or custom Linux distributions (with auto desktop detection & fallback session script).
  - **Container cloning & migration**: Full independent rootfs clone (transient sockets skipped, `/etc/machine-id` regenerated) and automatic non-destructive O(1) migration from legacy single-rootfs installs.
- **Native GPU Display (No VNC)**: Native Android `SurfaceView` Wayland compositor + custom guest Vulkan ICD forwarding directly to host **Vulkan / Mesa Zink** (tested on **Mali-G925 Immortalis** and Adreno). Per-container render modes: `Hardware Vulkan` (default), `Vulkan Sync Safe`, and `Software LLVMpipe` fallback.
- **Mobile-First HiDPI & Workstation Input**:
  - Auto-selected **1.0x / 1.5x / 2.0x** HiDPI scaling with proportional Breeze titlebar buttons, `36px`/`48px` cursor, centered KWin work-area rules, and full short-axis display fill.
  - Virtual trackpad (1-finger relative cursor, 2-finger scroll, pinch zoom, 3-finger menu trigger), hardware mouse `PointerCapture`, native Android IME bridge, bidirectional clipboard sync, and USB-C DP Alt Mode external display support.
- **Material 3 Expressive DayNight UI**: Follows system Light / Dark mode automatically (`Arctic Ice` Light & `Polar Obsidian` Dark), pinned headers, configurable menu trigger (`Three-finger` / `Button` / `Both`), auto-start with guaranteed Back escape menu, per-container `root Shell`, and one-tap diagnostic log export.

## Roadmap

| Milestone | Scope | Status |
| :--- | :--- | :--- |
| **M1** | `-nostdlib` ELF loader (`liblxloader.so`), fixed-VA trampoline, `seccomp-bpf` + `SIGSYS` `lxkernel`, Alpine 3.21 bootstrap, PTY shell & automated self-test/benchmark | Verified on `V2419A` (Android 17) |
| **M2** | Ubuntu 24.04 `.tar.zst` golden image (XFCE4 & KDE Plasma), native `SurfaceView` Wayland renderer (no VNC), HiDPI scaling, trackpad/keyboard/mouse/IME/clipboard, DP Alt Mode | Verified on `V2419A` (Android 17) |
| **M3** | Host Vulkan / Mesa Zink GPU acceleration (Mali-G925 verified), isolated multi-container architecture & Material 3 DayNight Hub UI, local `.tar.zst`/`.tar.gz` import (Debian/Deepin/Custom) | Verified on `V2419A` (Android 17) |
| **M4** | Official online Debian 12 / Deepin 27.0 DDE / Arch presets, AAudio/PulseAudio sound bridge, one-click app center | Implemented (Deepin DDE on-device launch pending verification) |

## Real-Device Verification (`V2419A` · Dimensity 9400 / Mali-G925 · Android 17 / SDK 37)

- `liblxloader.so`: ARM64 PIE, **zero `PT_INTERP`**, **zero `DT_NEEDED`**, 11 plain `DT_RELA` `R_AARCH64_RELATIVE` entries, `targetSdk = 36` W^X compliant.
- `seccomp-bpf`: 72 BPF instructions, single-install per process tree (`__POCKETLX_SECCOMP=1`).
- 5,000 symlink-resolved `test -e /etc/os-release` (`newfstatat` `SIGSYS` trap) iterations → **157 ms** total wall-clock.
- Verified Ubuntu 24.04 **KDE Plasma** on hardware Vulkan/Zink (`systemsettings` centered at 1.5x HiDPI, crisp 2688×1512 wallpaper, zero flicker, two-finger scroll, O(1) migration into `files/containers/ubuntu-legacy/rootfs`).

## Architecture Highlights

- **Zero Bionic / Zero `PT_INTERP`**: `liblxloader.so` is compiled `-nostdlib -ffreestanding -pie -Wl,-e,_start -Wl,--no-dynamic-linker -Wl,--pack-dyn-relocs=none`.
- **Fixed-VA Syscall Trampoline (`0x6e00000000`)**: Whitelists exact `instruction_pointer` range across every `fork()` and `execve()` descendant.
- **W^X Compliant (`targetSdk = 36`)**: Guest ELF segments load into `PROT_READ|PROT_WRITE` memory, then switch to exact `PF_R|PF_W|PF_X` via `mprotect()` with ARM64 icache invalidation.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for full technical details.

## Building

Requirements:
- Android Studio JBR / JDK 17–25
- Android SDK (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`)
- Android NDK `29.0.14206865`
- CMake `3.22.1`
- ARM64 or x86_64 Android device

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Automated Verification via ADB

```bash
# Container Hub (skipping auto-start)
adb shell am start -n io.github.wkbin.pocketlx/.MainActivity --ez extra_skip_auto_start true

# M1 Alpine self-test
adb shell am start -n io.github.wkbin.pocketlx/.MainActivity --ez auto_bootstrap true --ez run_selftest true
adb logcat -s PocketLX
```

## Inspiration & Credits

Inspired by [tiann/iDroid](https://github.com/tiann/iDroid), [everettjf/PocketNT](https://github.com/everettjf/PocketNT), and [NarYuki/Droidmony](https://github.com/NarYuki/Droidmony).

## License

MIT (to be finalized)
