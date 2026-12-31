# PocketLX Architecture

## Design Philosophy

Android and modern desktop ARM64 Linux share the exact same CPU instruction set **and** the same underlying Linux kernel family. Unlike `iDroid` (Darwin XNU → Linux) or `PocketNT` (Windows NT → Linux), PocketLX only needs to bridge three narrow gaps:

1. **Android `W^X` / SELinux (`targetSdk >= 29`)**: Apps cannot `execve()` binaries stored in writable `filesDir`.
2. **No Root / No User Namespaces**: Cannot call `chroot()`, `mount()`, or `unshare(CLONE_NEWUSER)`.
3. **Android Zygote Seccomp Allowlist**: Modern syscalls (e.g. `close_range`, `openat2`) trigger `SIGSYS` (`SYS_SECCOMP`).

By combining a custom `-nostdlib` ARM64 ELF loader with an in-process `seccomp-bpf` traplist, PocketLX bridges all three gaps while letting ~90% of hot-path syscalls pass straight through to the host kernel at native speed.

## Memory & Process Layout

```text
+-------------------------------------------------------------------+
|  Host Android Kernel (ARM64 Linux, e.g. 6.6)                      |
|  - Zygote seccomp allowlist (SECCOMP_RET_TRAP -> SIGSYS)          |
|  - PocketLX seccomp traplist (installed once per process tree)    |
+-------------------------------------------------------------------+
          ^                          ^                    |
   SECCOMP_RET_ALLOW          SECCOMP_RET_ALLOW     SECCOMP_RET_TRAP
   (hot syscalls: read,       (IP in trampoline     (path/exec/uid/
    write, mmap, futex,        0x6e00000000..+4K)    AF_UNIX/sigsys)
    epoll, clock_gettime)            |                    v
          |                  +---------------+    +------------------+
          |                  | Trampoline    |    | SIGSYS Handler   |
          |                  | 0x6e00000000  |<---| (lxkernel)       |
          |                  | svc #0 ; ret  |    | - VFS rewrite    |
          |                  +---------------+    | - execve/#! wrap |
          |                                       | - AF_UNIX rewrite|
+--------------------------------------------+    | - fake uid=0     |
|  Guest ELF (glibc / musl / busybox / ...)  |    | - sigmask guard  |
|  Loaded by liblxloader.so into anon memory |    | - close_range    |
|  via mmap(RW) -> mprotect(PF_R|W|X)        |    | - -ENOSYS guard  |
+--------------------------------------------+    +------------------+
```

## Key Invariants

1. **Zero Bionic in `liblxloader.so`**:
   - Built with `-nostdlib -ffreestanding -fno-exceptions -fno-rtti -fno-stack-protector -pie -Wl,-e,_start -Wl,--no-dynamic-linker -Wl,--pack-dyn-relocs=none`.
   - Zero `PT_INTERP`, zero `DT_NEEDED`, 11 plain `DT_RELA` `R_AARCH64_RELATIVE` entries (no `ANDROID_RELR`).
   - `_start` applies `R_AARCH64_RELATIVE` self-relocations from `_DYNAMIC` before entering `lx_main`.
   - `lx_enter_guest` zeroes `x0..x30` and jumps to `AT_ENTRY` (or `PT_INTERP` entry) with a freshly allocated guest stack containing authentic `argc`, `argv`, `envp`, and `auxv`.

2. **Single-Install `seccomp-bpf` + Fixed-VA Trampoline**:
   - `kTrampolineBase = 0x6e00000000ULL` is mapped with `MAP_FIXED_NOREPLACE | MAP_PRIVATE | MAP_ANONYMOUS`, populated with `raw_syscall6`, changed to `PROT_READ | PROT_EXEC`, and flushed via `dc cvau` / `ic ivau`.
   - BPF filter (72 instructions) checks `instruction_pointer` against `[kTrampolineBase, kTrampolineBase + 0x1000)` before checking syscall numbers.
   - `__POCKETLX_SECCOMP=1` is propagated across every re-`execve` into `liblxloader.so` so the BPF program is only stacked once per process tree.

3. **Async-Signal-Safe `SIGSYS` Handler**:
   - Zero heap allocation; path normalization and symlink expansion use bounded stack buffers, and `execve` argv/envp staging uses temporary `mmap`/`munmap` so small guest thread stacks stay safe.
   - Re-entrancy is avoided because every host syscall inside `lxkernel` executes from `kTrampolineBase`.

4. **Virtual Rootfs Semantics**:
   - Passthrough: `/proc`, `/sys`, `/dev` (with `/dev/shm` redirected to `<rootfs>/dev/shm`).
   - Absolute paths and symlinks are clamped inside `<rootfs>` (`..` cannot escape guest `/`).
   - `getcwd` and `readlinkat` strip `<rootfs>` prefix so guest tools see clean virtual paths; `/proc/self/exe` resolves to the guest executable path.

5. **`execve` / `execveat` Continuation**:
   - Resolves guest executable, detects `#!` shebangs (supporting interpreter + optional single argument), validates ELF64 magic, builds a fresh `envp` containing `__POCKETLX_ROOTFS`, `__POCKETLX_ELF`, `__POCKETLX_HOST_ELF`, `__POCKETLX_LOADER`, `__POCKETLX_SECCOMP=1`, and `__POCKETLX_ARGV0`, then invokes real `execve(g_loader_path, ...)`.
   - Guest processes do not see internal `__POCKETLX_*` variables in their visible `envp`.

## Distribution & Desktop Design (Direction B)

1. **Primary OS**: **Ubuntu 24.04 LTS (Noble, ARM64)**
   - Pre-configured with APT pinning (`nosnap.pref`) blocking `snapd` and native `.deb` sources for desktop apps (Firefox/Chromium, VS Code, LibreOffice, Python/Node toolchains).
   - **Alpine 3.21 (ARM64)** is retained as the fast M1 runtime self-test / minimal CLI engine.
2. **Desktop Environment**: **XFCE 4.18** with modern dark theme and CJK fonts, avoiding hard `systemd`/DRM dependencies while maintaining 100% compatibility with Electron/GTK/Qt apps.
3. **CI Golden Image Pipeline**: GitHub Actions (ARM64 runner) pre-builds the rootfs (`ubuntu-24.04-xfce-arm64.tar.zst`) for release hosting with China/Global mirror selection, cutting first-run setup to under a minute without fragile on-device `dpkg` postinst scripts.
4. **Input & Display Strategy**: Primary target is **Android Tablet + Keyboard/Mouse + External Display (DP Alt Mode)** (`PointerCapture`, native Android IME bridge, bidirectional clipboard), with virtual trackpad gestures on phones.
5. **GPU Strategy**: Target **both ARM Mali** (tested on Dimensity 9400 `mt6991`) **and Qualcomm Adreno** via universal Vulkan/GLES pass-through rather than Adreno-only drivers.

## 3-Milestone Roadmap

- **M1 (Verified on `V2419A` / Android 17)**: Core `seccomp-bpf` + `SIGSYS` `-nostdlib` ARM64 ELF engine (`liblxloader.so`), JNI PTY terminal (`libpocketlx_jni.so`), Alpine 3.21 bootstrap, self-test suite & 5,000-stat benchmark (**157 ms** wall-clock).
- **M2 (Next)**: GitHub Actions Ubuntu 24.04 + XFCE 4.18 `.tar.zst` golden image, native zero-copy display renderer into Android `SurfaceView` (no VNC), keyboard/mouse `PointerCapture`, virtual trackpad, Android Chinese IME bridge, and bidirectional clipboard.
- **M3 (Planned)**: Universal Mali + Adreno Vulkan/GLES GPU acceleration, AAudio/PulseAudio audio bridge, one-click desktop app center, and DP Alt Mode external display adaptation.

> **Current status (v0.3.0+)**: M2/M3 and the online presets are implemented; see `README.md` / `README_zh.md` for the up-to-date M4 table. Online golden rootfs presets include Ubuntu 24.04 (XFCE/KDE), Debian 12 (XFCE), Deepin 27.0.0 (DDE, official `crimson` APT suite from `https://community-packages.deepin.com/deepin/beige/`), Arch Linux, and Alpine 3.21.3, all with SHA-256 verification. Deepin 27 golden rootfs is built from the official ISO by `rootfs/deepin-27/build_golden_rootfs.sh` and uses `dde-session` (X11 legacy) with `startxfce4` fallback because `systemd --user` is unavailable in `lxkernel`; on-device DDE launch is still pending verification.
