<p align="center">
  <img src="docs/assets/pocketlx-logo.png" width="128" alt="PocketLX Logo" />
</p>

<h1 align="center">PocketLX</h1>

<p align="center">
  <strong>免 Root、无虚拟机在 Android 上运行 Linux 桌面与发行版：原生 ARM64 / x86_64 + 硬件 Vulkan/Zink 渲染，一个用户态 Linux 内核。</strong><br/>
  支持多容器完全隔离（Ubuntu KDE/XFCE、Alpine、Debian/Deepin 本地导入），基于进程内 <code>seccomp-bpf</code> 系统调用重写与自定义 <code>-nostdlib</code> ELF 加载器——无 VNC、无 PRoot、无 VM。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10%2B%20(API%2029–36)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Arch-ARM64%20%7C%20x86__64-0284C7" alt="ARM64 | x86_64" />
  <img src="https://img.shields.io/badge/GPU-Vulkan%20%2F%20Mesa%20Zink-38BDF8" alt="Vulkan / Mesa Zink" />
  <img src="https://img.shields.io/badge/Mode-免%20Root%20·%20无%20VM-0F172A" alt="免 Root 无 VM" />
</p>

<p align="center">
  <a href="README.md">English</a> | <strong>简体中文</strong>
</p>

---

## 界面预览

### 全屏 Linux 桌面体验（原生 Vulkan / Zink 渲染 · 无 VNC）

<p align="center">
  <img src="docs/assets/preview-kde-apps.jpg" width="100%" alt="PocketLX KDE Plasma 横屏桌面与 1.5x HiDPI 系统设置" />
  <br/>
  <sub>Ubuntu 24.04 KDE Plasma 横屏实机效果 — 1.5x HiDPI 均衡缩放、KWin 窗口自动居中、短边满幅无多余黑边、清晰 Breeze 控件。</sub>
</p>

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/assets/preview-splash.jpg" width="280" alt="PocketLX 品牌启动闪屏动画" />
      <br/>
      <sub>Linux 企鹅品牌启动闪屏</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/assets/preview-kde-desktop.jpg" width="280" alt="PocketLX KDE Plasma 竖屏桌面" />
      <br/>
      <sub>KDE Plasma + 定制高清壁纸与控制悬浮球</sub>
    </td>
  </tr>
</table>

### Material 3 Expressive 多容器管理中心（浅色 / 深色自动跟随系统）

<table align="center">
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/preview-hub-dark.jpg" width="200" alt="容器列表（深色模式）" />
      <br/>
      <sub>容器列表（深色）</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-detail-dark.jpg" width="200" alt="容器详情（纯终端）" />
      <br/>
      <sub>容器详情（CLI）</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-wizard-dark.jpg" width="200" alt="创建容器 4 步向导" />
      <br/>
      <sub>4 步创建向导</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/preview-settings-light.jpg" width="200" alt="全局设置（浅色模式）" />
      <br/>
      <sub>设置页（浅色跟随系统）</sub>
    </td>
  </tr>
</table>

---

## 核心特性

- **免 Root、无虚拟机进程内引擎**：用自定义 `-nostdlib` ELF 加载器（`liblxloader.so`，零 `PT_INTERP`、零 `DT_NEEDED`，完全符合 `targetSdk = 36` W^X 规范）与 `seccomp-bpf`（`SECCOMP_RET_TRAP` → `SIGSYS`）取代慢速 `ptrace` PRoot。高频系统调用（`read`、`write`、`mmap`、`futex`、`epoll`、`clock_gettime` 等）直通宿主内核，**零拦截开销**。
- **完全隔离的多容器架构**：每个容器拥有独立的 `files/containers/<containerId>/{container.json, rootfs/, logs/}` 区域，Wayland / GPU / IME / 剪贴板 Socket、`/tmp`、`/root`、`/etc`、GPU 模式、显示缩放与软件源互不污染：
  - **在线下载**：Ubuntu 24.04 LTS（**KDE Plasma** / **XFCE4**）、**Debian 12 XFCE4**、**Deepin 27.0 DDE**（官方 crimson 源）、**Arch Linux** 与 **Alpine Linux 3.21.3**，支持国内加速与 GitHub 直连及 SHA-256 校验。
  - **本地镜像导入**：支持 `.tar.zst` / `.tar.gz` / `.tar` rootfs 导入 **Debian**、**Deepin** 或自定义 Linux 发行版（自动识别桌面环境并生成兜底启动脚本）。
  - **克隆与无损迁移**：支持完整克隆已有容器（跳过临时 Socket 并重新生成 `/etc/machine-id`），并自动以 O(1) 重命名方式无损迁移旧版单系统目录。
- **原生硬件 GPU 渲染（无 VNC）**：Android `SurfaceView` 原生 Wayland 合成器 + 客端 Vulkan ICD 直连宿主 **Vulkan / Mesa Zink**（已在 **天玑 9400 / Mali-G925 Immortalis** 真机验证）。支持按容器单独切换 `硬件 Vulkan`（默认）、`Vulkan 同步兼容` 与 `软件渲染应急（LLVMpipe）`。
- **手机端 HiDPI 与桌面级输入**：
  - 自动选择 **1.0x / 1.5x / 2.0x** HiDPI 缩放，适配 Breeze 标题栏按钮、`36px`/`48px` 光标尺寸与 KWin 窗口工作区居中规则。
  - 内置虚拟触控板（单指移动、双指滚动、双指缩放、三指呼出菜单）、外接鼠标 `PointerCapture`、原生 Android 中文输入法桥接、双向剪贴板及 USB-C DP Alt Mode 外接显示器扩展。
- **Material 3 Expressive 浅/深色自适应界面**：自动跟随系统切换 `Arctic Ice` 浅色与 `Polar Obsidian` 深色主题，固定标题栏、可选菜单呼出方式（`三指` / `按钮` / `两者`）、自动启动防锁死返回菜单、每容器独立 `root Shell` 与一键诊断日志导出。

## 路线图

| 里程碑 | 范围 | 状态 |
| :--- | :--- | :--- |
| **M1** | `-nostdlib` ELF 加载器（`liblxloader.so`）、固定地址跳板、`seccomp-bpf` + `SIGSYS` `lxkernel`、Alpine 3.21 终端与自检基准测试 | 已在 `V2419A` (Android 17) 验证 |
| **M2** | Ubuntu 24.04 `.tar.zst` 黄金镜像（XFCE4 & KDE Plasma）、原生 `SurfaceView` Wayland 渲染（无 VNC）、HiDPI 缩放、键鼠/触控板/中文输入法/剪贴板、DP 外接屏 | 已在 `V2419A` (Android 17) 验证 |
| **M3** | 宿主 Vulkan / Mesa Zink 硬件加速（Mali-G925 验证）、隔离多容器架构与 Material 3 DayNight 管理中心、本地镜像包导入（Debian / Deepin / 自定义） | 已在 `V2419A` (Android 17) 验证 |
| **M4** | 官方在线 Debian 12 / Deepin 27.0 DDE / Arch 镜像源、AAudio/PulseAudio 音频桥接、一键应用中心 | 已实现（Deepin DDE 真机启动待验证） |

## 真机验证数据（`V2419A` · 天玑 9400 / Mali-G925 · Android 17 / SDK 37）

- `liblxloader.so`：ARM64 PIE，**零 `PT_INTERP`**、**零 `DT_NEEDED`**、仅 11 条 `DT_RELA` `R_AARCH64_RELATIVE`，符合 `targetSdk = 36` W^X 规范。
- `seccomp-bpf`：72 条 BPF 指令，整个进程树仅安装一次（`__POCKETLX_SECCOMP=1`）。
- 5,000 次软链接解析 `test -e /etc/os-release`（`newfstatat` `SIGSYS` 拦截）总耗时 **157 ms**。
- Ubuntu 24.04 **KDE Plasma** 在硬件 Vulkan / Zink 下稳定运行（1.5x HiDPI 居中系统设置、2688×1512 高清壁纸、无闪屏、双指滚动顺畅、旧目录 O(1) 无损迁移至 `files/containers/ubuntu-legacy/rootfs`）。

技术架构细节请查看 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 编译与运行

环境要求：
- Android Studio JBR / JDK 17–25
- Android SDK（`compileSdk = 36`，`targetSdk = 36`，`minSdk = 29`）
- Android NDK `29.0.14206865`
- CMake `3.22.1`
- ARM64 或 x86_64 Android 设备

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### ADB 常用调试命令

```bash
# 打开容器列表主页（跳过自动启动）
adb shell am start -n io.github.wkbin.pocketlx/.MainActivity --ez extra_skip_auto_start true

# 运行 M1 Alpine 自检套件
adb shell am start -n io.github.wkbin.pocketlx/.MainActivity --ez auto_bootstrap true --ez run_selftest true
adb logcat -s PocketLX
```

## 致谢与参考

项目灵感与交互参考：[tiann/iDroid](https://github.com/tiann/iDroid)、[everettjf/PocketNT](https://github.com/everettjf/PocketNT)、[NarYuki/Droidmony](https://github.com/NarYuki/Droidmony)。

## 许可证

MIT（待最终确认）
