package io.github.wkbin.pocketlx.apps

import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.devserver.DevServerHelper
import java.io.File

enum class AppCategory {
    DEV,
    OFFICE_MEDIA,
    CHINESE_SYSTEM
}

data class LinuxAppSpec(
    val id: String,
    val nameZh: String,
    val nameEn: String,
    val descZh: String,
    val descEn: String,
    val category: AppCategory,
    val supportedDistros: Set<ContainerDistro>,
    val checkBinaryPaths: List<String>,
    val installCommand: String,
    val uninstallCommand: String,
    val desktopFileHint: String? = null
) {
    fun localizedName(isZh: Boolean): String = if (isZh) nameZh else nameEn
    fun localizedDesc(isZh: Boolean): String = if (isZh) descZh else descEn

    fun isInstalled(rootfsDir: File): Boolean {
        return checkBinaryPaths.any { rel ->
            val f = File(rootfsDir, rel)
            f.exists()
        }
    }
}

object LinuxAppCatalog {

    private val DEB_DISTROS = setOf(
        ContainerDistro.UBUNTU,
        ContainerDistro.DEBIAN,
        ContainerDistro.DEEPIN,
        ContainerDistro.CUSTOM
    )

    private val ALPINE_DISTROS = setOf(ContainerDistro.ALPINE)

    private val ARCH_DISTROS = setOf(ContainerDistro.ARCH)

    private const val PACMAN_PREFIX =
        "(/usr/local/bin/pocketlx-arch-init || true) && pacman -Sy --noconfirm --needed "

    private const val PACMAN_REMOVE_PREFIX =
        "pacman -Rns --noconfirm "

    private const val APT_PREFIX =
        "DEBIAN_FRONTEND=noninteractive apt-get update -o APT::Sandbox::User=root && " +
            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -o APT::Sandbox::User=root "

    private const val APT_REMOVE_PREFIX =
        "DEBIAN_FRONTEND=noninteractive apt-get remove -y -o APT::Sandbox::User=root "

    val ALL_APPS: List<LinuxAppSpec> = listOf(
        LinuxAppSpec(
            id = "vscode",
            nameZh = "Visual Studio Code",
            nameEn = "Visual Studio Code",
            descZh = "官方 Microsoft 仓库安装，自动配置无沙盒桌面启动参数",
            descEn = "Official Microsoft repo with auto no-sandbox desktop flags",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/code", "usr/share/code/code"),
            installCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -o APT::Sandbox::User=root
                apt-get install -y --no-install-recommends -o APT::Sandbox::User=root wget gpg ca-certificates apt-transport-https
                mkdir -p /etc/apt/keyrings
                wget -qO- https://packages.microsoft.com/keys/microsoft.asc | gpg --dearmor --yes -o /etc/apt/keyrings/packages.microsoft.gpg
                chmod 644 /etc/apt/keyrings/packages.microsoft.gpg
                echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/packages.microsoft.gpg] https://packages.microsoft.com/repos/code stable main" > /etc/apt/sources.list.d/vscode.list
                apt-get update -o APT::Sandbox::User=root
                apt-get install -y -o APT::Sandbox::User=root code
                cat <<'EOF' > /usr/local/bin/pocketlx-code
                #!/bin/sh
                mkdir -p /root/.vscode-data
                unset ELECTRON_RUN_AS_NODE WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS
                export ELECTRON_DISABLE_SANDBOX=1
                export ELECTRON_OZONE_PLATFORM_HINT=x11
                export GTK_IM_MODULE=gtk-im-context-simple
                export LIBGL_ALWAYS_SOFTWARE=1
                if [ ! -t 2 ]; then
                    exec /usr/share/code/code \
                        --no-sandbox \
                        --disable-chromium-sandbox \
                        --disable-gpu-sandbox \
                        --disable-gpu \
                        --disable-gpu-compositing \
                        --disable-dev-shm-usage \
                        --ozone-platform=x11 \
                        --password-store=basic \
                        --user-data-dir=/root/.vscode-data \
                        "${'$'}@" >/tmp/pocketlx_vscode.log 2>&1
                fi
                exec /usr/share/code/code \
                    --no-sandbox \
                    --disable-chromium-sandbox \
                    --disable-gpu-sandbox \
                    --disable-gpu \
                    --disable-gpu-compositing \
                    --disable-dev-shm-usage \
                    --ozone-platform=x11 \
                    --password-store=basic \
                    --user-data-dir=/root/.vscode-data \
                    "${'$'}@"
                EOF
                chmod 755 /usr/local/bin/pocketlx-code
                cp /usr/local/bin/pocketlx-code /usr/local/bin/code
                chmod 755 /usr/local/bin/code
                for f in /usr/share/applications/code.desktop /usr/share/applications/code-url-handler.desktop /usr/share/applications/com.microsoft.VSCode.desktop /usr/share/applications/com.microsoft.VSCode.UrlHandler.desktop; do
                    if [ -f "${'$'}f" ]; then
                        sed -i -E 's#^Exec=("?/usr/share/code/code"?|"?/usr/bin/code"?)( --no-sandbox| --disable-chromium-sandbox| --no-zygote| --disable-gpu-sandbox| --disable-gpu| --disable-gpu-compositing| --disable-dev-shm-usage| --ozone-platform=x11| --password-store=basic| --user-data-dir=/root/\.vscode-data)*#Exec=/usr/local/bin/pocketlx-code#g' "${'$'}f"
                    fi
                done
                rm -f /root/.cache/ksycoca5_*
                if command -v kbuildsycoca5 >/dev/null 2>&1; then
                    kbuildsycoca5 --noincremental >/dev/null 2>&1 || true
                fi
                echo "VS Code installed successfully."
            """.trimIndent(),
            uninstallCommand = "${APT_REMOVE_PREFIX}code",
            desktopFileHint = "code"
        ),
        LinuxAppSpec(
            id = "python3-dev",
            nameZh = "Python 3 开发环境",
            nameEn = "Python 3 & pip",
            descZh = "Python 3、pip、venv 与基础开发包",
            descEn = "Python 3 runtime, pip package manager, and venv",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/python3", "usr/bin/pip3"),
            installCommand = "${APT_PREFIX}python3 python3-pip python3-venv",
            uninstallCommand = "${APT_REMOVE_PREFIX}python3-pip python3-venv"
        ),
        LinuxAppSpec(
            id = "nodejs",
            nameZh = "Node.js 与 npm",
            nameEn = "Node.js & npm",
            descZh = "JavaScript / TypeScript 运行环境与包管理器",
            descEn = "JavaScript runtime and npm package manager",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/node"),
            installCommand = "${APT_PREFIX}nodejs npm",
            uninstallCommand = "${APT_REMOVE_PREFIX}nodejs npm"
        ),
        LinuxAppSpec(
            id = "build-tools",
            nameZh = "Git 与 C/C++ 构建套装",
            nameEn = "Git & C/C++ Toolchain",
            descZh = "git、gcc、g++、make、cmake 与 pkg-config",
            descEn = "git, gcc, g++, make, cmake, and pkg-config",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/gcc", "usr/bin/cmake"),
            installCommand = "${APT_PREFIX}git build-essential cmake pkg-config",
            uninstallCommand = "${APT_REMOVE_PREFIX}build-essential cmake"
        ),
        LinuxAppSpec(
            id = "golang",
            nameZh = "Go 语言工具链",
            nameEn = "Go Toolchain",
            descZh = "官方 Go 编译器与标准工具集",
            descEn = "Go compiler and standard developer tools",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/go"),
            installCommand = "${APT_PREFIX}golang",
            uninstallCommand = "${APT_REMOVE_PREFIX}golang"
        ),
        LinuxAppSpec(
            id = "code-server",
            nameZh = "code-server (VS Code 网页版)",
            nameEn = "code-server (VS Code Web)",
            descZh = "浏览器访问的 VS Code 开发服务，支持国内代理加速下载",
            descEn = "Browser-based VS Code server with mirror-accelerated download",
            category = AppCategory.DEV,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf(
                "usr/bin/code-server",
                "usr/local/bin/code-server",
                "opt/code-server/bin/code-server"
            ),
            installCommand = DevServerHelper.buildCodeServerInstallCommand(ContainerDistro.UBUNTU),
            uninstallCommand = "${APT_REMOVE_PREFIX}code-server || rm -rf /opt/code-server /usr/local/bin/code-server"
        ),
        LinuxAppSpec(
            id = "linuxqq",
            nameZh = "Linux QQ（官方版）",
            nameEn = "Linux QQ (Official)",
            descZh = "官方 Electron 原生版，自动签名下载并配置无沙盒与中文输入",
            descEn = "Official Electron build with auto signed download, no-sandbox & CJK input",
            category = AppCategory.OFFICE_MEDIA,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("opt/QQ/qq"),
            installCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -o APT::Sandbox::User=root
                apt-get install -y --no-install-recommends -o APT::Sandbox::User=root curl ca-certificates fonts-noto-cjk libgbm1 libdrm2 libxkbcommon0
                ARCH="${'$'}(dpkg --print-architecture)"
                CFG="${'$'}(curl -fsSL https://cdn-go.cn/qq-web/im.qq.com_new/latest/rainbow/linuxConfig.js)"
                if [ "${'$'}ARCH" = "arm64" ]; then
                    RAW_URL="${'$'}(printf '%s' "${'$'}CFG" | grep -oE '"armDownloadUrl":\{[^}]*\}' | grep -oE 'https://[^"]+_arm64_[^"]+\.deb' | head -n 1)"
                else
                    RAW_URL="${'$'}(printf '%s' "${'$'}CFG" | grep -oE '"x64DownloadUrl":\{[^}]*\}' | grep -oE 'https://[^"]+_amd64_[^"]+\.deb' | head -n 1)"
                fi
                if [ -z "${'$'}RAW_URL" ]; then
                    echo "Failed to parse official Linux QQ download URL for ${'$'}ARCH" >&2
                    exit 1
                fi
                SIGN_RESP="${'$'}(curl -fsSL -X POST "https://im.qq.com/http2rpc/gotrpc/noauth/trpc.qqntv2.urlsign.UrlSign/GetSign" -H "Content-Type: application/json" -H 'x-oidb: {"uint32_command":"0x9b8e","uint32_service_type":1}' -d "{\"url\":\"${'$'}RAW_URL\"}" || true)"
                SIGNED_URL="${'$'}(printf '%s' "${'$'}SIGN_RESP" | grep -oE '"url":"https://[^"]+"' | head -n 1 | sed 's/^"url":"//; s/"$//; s/\\u0026/\&/g')"
                DL_URL="${'$'}{SIGNED_URL:-${'$'}RAW_URL}"
                echo "Downloading Linux QQ (${'$'}ARCH)..."
                curl -fL --retry 3 -o /tmp/pocketlx_linuxqq.deb "${'$'}DL_URL"
                apt-get install -y -o APT::Sandbox::User=root /tmp/pocketlx_linuxqq.deb
                rm -f /tmp/pocketlx_linuxqq.deb
                cat <<'EOF' > /usr/local/bin/pocketlx-qq
                #!/bin/sh
                unset ELECTRON_RUN_AS_NODE WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS
                export ELECTRON_DISABLE_SANDBOX=1
                export ELECTRON_OZONE_PLATFORM_HINT=x11
                export GTK_IM_MODULE=gtk-im-context-simple
                export LIBGL_ALWAYS_SOFTWARE=1
                if [ ! -t 2 ]; then
                    exec /opt/QQ/qq \
                        --no-sandbox \
                        --disable-chromium-sandbox \
                        --disable-gpu-sandbox \
                        --disable-gpu \
                        --disable-gpu-compositing \
                        --disable-dev-shm-usage \
                        --ozone-platform=x11 \
                        --password-store=basic \
                        "${'$'}@" >/tmp/pocketlx_qq.log 2>&1
                fi
                exec /opt/QQ/qq \
                    --no-sandbox \
                    --disable-chromium-sandbox \
                    --disable-gpu-sandbox \
                    --disable-gpu \
                    --disable-gpu-compositing \
                    --disable-dev-shm-usage \
                    --ozone-platform=x11 \
                    --password-store=basic \
                    "${'$'}@"
                EOF
                chmod 755 /usr/local/bin/pocketlx-qq
                cp /usr/local/bin/pocketlx-qq /usr/local/bin/qq
                chmod 755 /usr/local/bin/qq
                if [ -f /usr/share/applications/qq.desktop ]; then
                    sed -i -E 's#^Exec=("?/opt/QQ/qq"?|"?/usr/bin/qq"?|qq)( --no-sandbox| --disable-chromium-sandbox| --no-zygote| --disable-gpu-sandbox| --disable-gpu| --disable-gpu-compositing| --disable-dev-shm-usage| --ozone-platform=x11| --password-store=basic)*#Exec=/usr/local/bin/pocketlx-qq#g' /usr/share/applications/qq.desktop
                fi
                rm -f /root/.cache/ksycoca5_*
                if command -v kbuildsycoca5 >/dev/null 2>&1; then
                    kbuildsycoca5 --noincremental >/dev/null 2>&1 || true
                fi
                echo "Linux QQ installed successfully."
            """.trimIndent(),
            uninstallCommand = "${APT_REMOVE_PREFIX}linuxqq && rm -f /usr/local/bin/pocketlx-qq /usr/local/bin/qq /root/.cache/ksycoca5_*",
            desktopFileHint = "qq"
        ),
        LinuxAppSpec(
            id = "wechat",
            nameZh = "微信 Linux 原生版",
            nameEn = "WeChat for Linux",
            descZh = "腾讯官方原生版，自动补齐运行库、Qt 缩放与中文输入适配",
            descEn = "Official Tencent native client with runtime libs, Qt XCB & CJK input",
            category = AppCategory.OFFICE_MEDIA,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("opt/wechat/wechat", "usr/bin/wechat"),
            installCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -o APT::Sandbox::User=root
                apt-get install -y --no-install-recommends -o APT::Sandbox::User=root \
                    curl ca-certificates fonts-noto-cjk libatomic1 libnss3 libnspr4 \
                    libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 libgbm1 \
                    libxkbcommon0 libxkbcommon-x11-0 libxcb-icccm4 libxcb-image0 \
                    libxcb-keysyms1 libxcb-randr0 libxcb-render-util0 libxcb-shape0 \
                    libxcb-xfixes0 libxcb-xinerama0 libxcomposite1 libxdamage1 \
                    libxrandr2 libxtst6 libxfixes3 libxrender1 libatspi2.0-0 libdbus-1-3
                apt-get install -y --no-install-recommends -o APT::Sandbox::User=root libxcb-cursor0 || true
                apt-get install -y --no-install-recommends -o APT::Sandbox::User=root libasound2t64 || \
                    apt-get install -y --no-install-recommends -o APT::Sandbox::User=root libasound2 || true
                ARCH="${'$'}(dpkg --print-architecture)"
                if [ "${'$'}ARCH" = "arm64" ]; then
                    DL_URL="https://dldir1v6.qq.com/weixin/Universal/Linux/WeChatLinux_arm64.deb"
                else
                    DL_URL="https://dldir1v6.qq.com/weixin/Universal/Linux/WeChatLinux_x86_64.deb"
                fi
                echo "Downloading WeChat (${'$'}ARCH)..."
                curl -fL --retry 3 -o /tmp/pocketlx_wechat.deb "${'$'}DL_URL"
                apt-get install -y -o APT::Sandbox::User=root /tmp/pocketlx_wechat.deb
                rm -f /tmp/pocketlx_wechat.deb
                cat <<'EOF' > /usr/local/bin/pocketlx-wechat
                #!/bin/sh
                unset WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS QT_IM_MODULE
                export QT_QPA_PLATFORM=xcb
                export QT_AUTO_SCREEN_SCALE_FACTOR=0
                export QT_OPENGL=software
                export QTWEBENGINE_DISABLE_SANDBOX=1
                export QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox --disable-gpu-sandbox --disable-gpu --disable-dev-shm-usage"
                export ELECTRON_DISABLE_SANDBOX=1
                export LIBGL_ALWAYS_SOFTWARE=1
                if [ ! -t 2 ]; then
                    exec /opt/wechat/wechat "${'$'}@" >/tmp/pocketlx_wechat.log 2>&1
                fi
                exec /opt/wechat/wechat "${'$'}@"
                EOF
                chmod 755 /usr/local/bin/pocketlx-wechat
                cp /usr/local/bin/pocketlx-wechat /usr/local/bin/wechat
                chmod 755 /usr/local/bin/wechat
                if [ -f /usr/share/applications/wechat.desktop ]; then
                    sed -i -E 's#^Exec=("?/opt/wechat/wechat"?|"?/usr/bin/wechat"?|wechat)( --no-sandbox| --disable-gpu-sandbox| --disable-gpu| --disable-dev-shm-usage)*#Exec=/usr/local/bin/pocketlx-wechat#g' /usr/share/applications/wechat.desktop
                fi
                rm -f /root/.cache/ksycoca5_*
                if command -v kbuildsycoca5 >/dev/null 2>&1; then
                    kbuildsycoca5 --noincremental >/dev/null 2>&1 || true
                fi
                echo "WeChat installed successfully."
            """.trimIndent(),
            uninstallCommand = "${APT_REMOVE_PREFIX}wechat && rm -f /usr/local/bin/pocketlx-wechat /usr/local/bin/wechat /root/.cache/ksycoca5_*",
            desktopFileHint = "wechat"
        ),
        LinuxAppSpec(
            id = "libreoffice",
            nameZh = "LibreOffice 办公套件",
            nameEn = "LibreOffice Suite",
            descZh = "文档 / 表格 / 演示文稿全套办公软件（含简体中文）",
            descEn = "Writer, Calc, and Impress with Chinese language pack",
            category = AppCategory.OFFICE_MEDIA,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/libreoffice"),
            installCommand = "${APT_PREFIX}libreoffice libreoffice-l10n-zh-cn",
            uninstallCommand = "${APT_REMOVE_PREFIX}libreoffice libreoffice-l10n-zh-cn",
            desktopFileHint = "libreoffice-startcenter"
        ),
        LinuxAppSpec(
            id = "gimp",
            nameZh = "GIMP 图像编辑",
            nameEn = "GIMP Image Editor",
            descZh = "专业开源位图修图与设计工具",
            descEn = "Open-source raster graphics editor",
            category = AppCategory.OFFICE_MEDIA,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/gimp"),
            installCommand = "${APT_PREFIX}gimp",
            uninstallCommand = "${APT_REMOVE_PREFIX}gimp",
            desktopFileHint = "gimp"
        ),
        LinuxAppSpec(
            id = "vlc",
            nameZh = "VLC 媒体播放器",
            nameEn = "VLC Media Player",
            descZh = "全格式音视频播放器，配合 AAudio 音频桥接直接发声",
            descEn = "Universal media player routed through AAudio bridge",
            category = AppCategory.OFFICE_MEDIA,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/vlc"),
            installCommand = "${APT_PREFIX}vlc pulseaudio-utils",
            uninstallCommand = "${APT_REMOVE_PREFIX}vlc",
            desktopFileHint = "vlc"
        ),
        LinuxAppSpec(
            id = "audio-utils",
            nameZh = "ALSA / PulseAudio 音频插件",
            nameEn = "ALSA & PulseAudio Bridge Tools",
            descZh = "补齐 ALSA→PulseAudio 转发插件与 pactl / paplay 调试工具",
            descEn = "ALSA PulseAudio plugin and pactl/paplay CLI utilities",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf(
                "usr/lib/aarch64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so",
                "usr/lib/x86_64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so"
            ),
            installCommand = """
                set -e
                ${APT_PREFIX}libasound2-plugins pulseaudio-utils
                printf 'pcm.!default {\n    type pulse\n}\nctl.!default {\n    type pulse\n}\n' > /etc/asound.conf
                echo "ALSA -> PulseAudio routing configured."
            """.trimIndent(),
            uninstallCommand = "${APT_REMOVE_PREFIX}libasound2-plugins pulseaudio-utils"
        ),
        LinuxAppSpec(
            id = "fcitx5-zh",
            nameZh = "Fcitx5 中文拼音输入法",
            nameEn = "Fcitx5 Chinese Pinyin IME",
            descZh = "在 Linux 桌面内原生使用拼音输入中文",
            descEn = "Native Chinese Pinyin input method for Linux apps",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/fcitx5"),
            installCommand = "${APT_PREFIX}fcitx5 fcitx5-chinese-addons fcitx5-config-qt",
            uninstallCommand = "${APT_REMOVE_PREFIX}fcitx5 fcitx5-chinese-addons fcitx5-config-qt",
            desktopFileHint = "org.fcitx.Fcitx5"
        ),
        LinuxAppSpec(
            id = "cli-tools",
            nameZh = "常用终端效率套装",
            nameEn = "Essential CLI Tools",
            descZh = "htop、tmux、vim、curl、wget、unzip、p7zip",
            descEn = "htop, tmux, vim, curl, wget, unzip, and 7-Zip",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf("usr/bin/htop", "usr/bin/tmux"),
            installCommand = "${APT_PREFIX}htop tmux vim curl wget unzip p7zip-full",
            uninstallCommand = "${APT_REMOVE_PREFIX}htop tmux p7zip-full"
        ),
        // Alpine presets
        LinuxAppSpec(
            id = "alpine-python",
            nameZh = "Python 3 & pip",
            nameEn = "Python 3 & pip",
            descZh = "Alpine 轻量 Python 3 运行环境",
            descEn = "Lightweight Python 3 and pip for Alpine",
            category = AppCategory.DEV,
            supportedDistros = ALPINE_DISTROS,
            checkBinaryPaths = listOf("usr/bin/python3"),
            installCommand = "apk add --no-cache python3 py3-pip",
            uninstallCommand = "apk del python3 py3-pip"
        ),
        LinuxAppSpec(
            id = "alpine-node",
            nameZh = "Node.js & npm",
            nameEn = "Node.js & npm",
            descZh = "Alpine Node.js 与 npm 包管理器",
            descEn = "Node.js and npm for Alpine Linux",
            category = AppCategory.DEV,
            supportedDistros = ALPINE_DISTROS,
            checkBinaryPaths = listOf("usr/bin/node"),
            installCommand = "apk add --no-cache nodejs npm",
            uninstallCommand = "apk del nodejs npm"
        ),
        LinuxAppSpec(
            id = "alpine-build",
            nameZh = "Git 与 C/C++ 构建套装",
            nameEn = "Git & C/C++ Toolchain",
            descZh = "git、build-base、cmake 与 pkgconf",
            descEn = "git, build-base, cmake, and pkgconf",
            category = AppCategory.DEV,
            supportedDistros = ALPINE_DISTROS,
            checkBinaryPaths = listOf("usr/bin/gcc", "usr/bin/git"),
            installCommand = "apk add --no-cache git build-base cmake pkgconf",
            uninstallCommand = "apk del git build-base cmake"
        ),
        LinuxAppSpec(
            id = "alpine-cli",
            nameZh = "常用终端效率套装",
            nameEn = "Essential CLI Tools",
            descZh = "htop、tmux、vim、curl 与 openssh",
            descEn = "htop, tmux, vim, curl, and OpenSSH",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = ALPINE_DISTROS,
            checkBinaryPaths = listOf("usr/bin/htop", "usr/bin/tmux"),
            installCommand = "apk add --no-cache htop tmux vim curl openssh-client",
            uninstallCommand = "apk del htop tmux vim"
        ),
        // Arch Linux presets (rolling release via pacman)
        LinuxAppSpec(
            id = "arch-python",
            nameZh = "Python 3 & pip",
            nameEn = "Python 3 & pip",
            descZh = "Arch 最新滚动版 Python 3 与 pip",
            descEn = "Rolling Python 3 and pip via pacman",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/python3", "usr/bin/pip"),
            installCommand = "${PACMAN_PREFIX}python python-pip",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}python-pip python"
        ),
        LinuxAppSpec(
            id = "arch-node",
            nameZh = "Node.js & npm",
            nameEn = "Node.js & npm",
            descZh = "Arch 最新滚动版 Node.js 与 npm 包管理器",
            descEn = "Rolling Node.js and npm via pacman",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/node"),
            installCommand = "${PACMAN_PREFIX}nodejs npm",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}nodejs npm"
        ),
        LinuxAppSpec(
            id = "arch-build",
            nameZh = "Git 与 C/C++ 构建套装",
            nameEn = "Git & C/C++ Toolchain",
            descZh = "git、base-devel、cmake 与 pkgconf",
            descEn = "git, base-devel, cmake, and pkgconf",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/gcc", "usr/bin/cmake"),
            installCommand = "${PACMAN_PREFIX}git base-devel cmake pkgconf",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}cmake base-devel"
        ),
        LinuxAppSpec(
            id = "arch-golang",
            nameZh = "Go 语言工具链",
            nameEn = "Go Toolchain",
            descZh = "Arch 最新滚动版 Go 编译器与标准工具集",
            descEn = "Rolling Go compiler and standard tools via pacman",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/go"),
            installCommand = "${PACMAN_PREFIX}go",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}go"
        ),
        LinuxAppSpec(
            id = "arch-rust",
            nameZh = "Rust 工具链",
            nameEn = "Rust Toolchain",
            descZh = "Arch 最新滚动版 rustc 与 Cargo",
            descEn = "Rolling rustc and Cargo via pacman",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/rustc"),
            installCommand = "${PACMAN_PREFIX}rust",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}rust"
        ),
        LinuxAppSpec(
            id = "arch-code-server",
            nameZh = "code-server (VS Code 网页版)",
            nameEn = "code-server (VS Code Web)",
            descZh = "浏览器访问的 VS Code 开发服务，支持国内代理加速下载",
            descEn = "Browser-based VS Code server with mirror-accelerated download",
            category = AppCategory.DEV,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf(
                "usr/bin/code-server",
                "usr/local/bin/code-server",
                "opt/code-server/bin/code-server"
            ),
            installCommand = DevServerHelper.buildCodeServerInstallCommand(ContainerDistro.ARCH),
            uninstallCommand = "rm -rf /opt/code-server /usr/local/bin/code-server"
        ),
        LinuxAppSpec(
            id = "arch-cli",
            nameZh = "常用终端效率套装",
            nameEn = "Essential CLI Tools",
            descZh = "htop、tmux、vim、neovim、curl、wget、unzip、p7zip 与 openssh",
            descEn = "htop, tmux, vim, neovim, curl, wget, unzip, 7-Zip, and OpenSSH",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/htop", "usr/bin/tmux"),
            installCommand = "${PACMAN_PREFIX}htop tmux vim neovim curl wget unzip p7zip openssh",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}htop tmux neovim p7zip"
        ),
        LinuxAppSpec(
            id = "arch-xfce",
            nameZh = "XFCE4 桌面环境（实验）",
            nameEn = "XFCE4 Desktop (Experimental)",
            descZh = "安装 xorg-xwayland、xfce4、dbus 与中文字体",
            descEn = "Install xorg-xwayland, xfce4, dbus, and CJK fonts",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf("usr/bin/startxfce4"),
            installCommand = "${PACMAN_PREFIX}xorg-xwayland xfce4 xfce4-terminal dbus noto-fonts-cjk",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}xfce4 xfce4-terminal"
        ),
        LinuxAppSpec(
            id = "mesa-turnip",
            nameZh = "Mesa Turnip 驱动（高通骁龙）",
            nameEn = "Mesa Turnip Driver (Snapdragon)",
            descZh = "安装 freedreno / Turnip Vulkan 驱动，供高通 Adreno 直通模式使用",
            descEn = "Install freedreno / Turnip Vulkan ICD for Snapdragon Adreno direct mode",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = DEB_DISTROS,
            checkBinaryPaths = listOf(
                "usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
                "usr/share/vulkan/icd.d/freedreno_icd.json"
            ),
            installCommand = "${APT_PREFIX}mesa-vulkan-drivers vulkan-tools",
            uninstallCommand = "${APT_REMOVE_PREFIX}mesa-vulkan-drivers"
        ),
        LinuxAppSpec(
            id = "arch-turnip",
            nameZh = "Mesa Turnip 驱动（高通骁龙）",
            nameEn = "Mesa Turnip Driver (Snapdragon)",
            descZh = "通过 pacman 安装 vulkan-freedreno，供高通 Adreno 直通模式使用",
            descEn = "Install vulkan-freedreno via pacman for Snapdragon Adreno direct mode",
            category = AppCategory.CHINESE_SYSTEM,
            supportedDistros = ARCH_DISTROS,
            checkBinaryPaths = listOf(
                "usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
                "usr/share/vulkan/icd.d/freedreno_icd.json"
            ),
            installCommand = "${PACMAN_PREFIX}vulkan-freedreno vulkan-tools",
            uninstallCommand = "${PACMAN_REMOVE_PREFIX}vulkan-freedreno"
        )
    )

    fun appsForDistro(distro: ContainerDistro, category: AppCategory? = null): List<LinuxAppSpec> {
        return ALL_APPS.filter { spec ->
            distro in spec.supportedDistros && (category == null || spec.category == category)
        }
    }
}
