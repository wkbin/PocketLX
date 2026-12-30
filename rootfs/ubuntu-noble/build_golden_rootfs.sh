#!/usr/bin/env bash
set -euo pipefail

# PocketLX Golden Rootfs Builder: Ubuntu 24.04 LTS (noble, arm64 / amd64) + XFCE4 / KDE Plasma + Native Browsers
# Designed to run natively on arm64 (e.g. ubuntu-24.04-arm) or amd64 (e.g. ubuntu-latest) as root.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

TARGET_ARCH="${TARGET_ARCH:-arm64}"
TARGET_DESKTOP="${TARGET_DESKTOP:-xfce}"
case "$TARGET_DESKTOP" in
    xfce|kde) ;;
    *)
        echo "ERROR: Unsupported TARGET_DESKTOP='$TARGET_DESKTOP' (expected 'xfce' or 'kde')." >&2
        exit 1
        ;;
esac
case "$TARGET_ARCH" in
    arm64)
        ARCH="arm64"
        DEFAULT_MIRROR="http://ports.ubuntu.com/ubuntu-ports"
        GNU_TRIPLET="aarch64-linux-gnu"
        VK_ICD_JSON="pocketlx_icd.aarch64.json"
        LIB_SUBDIR="usr/lib/aarch64-linux-gnu"
        ;;
    amd64)
        ARCH="amd64"
        DEFAULT_MIRROR="http://archive.ubuntu.com/ubuntu"
        GNU_TRIPLET="x86_64-linux-gnu"
        VK_ICD_JSON="pocketlx_icd.x86_64.json"
        LIB_SUBDIR="usr/lib/x86_64-linux-gnu"
        ;;
    *)
        echo "ERROR: Unsupported TARGET_ARCH='$TARGET_ARCH' (expected 'arm64' or 'amd64')." >&2
        exit 1
        ;;
esac

OUT_DIR="${OUT_DIR:-$REPO_ROOT/build/golden-rootfs}"
WORK_DIR="${WORK_DIR:-/tmp/pocketlx-rootfs-build}"
ROOTFS="$WORK_DIR/rootfs"
UBUNTU_MIRROR="${UBUNTU_MIRROR:-$DEFAULT_MIRROR}"
ARCHIVE_NAME="ubuntu-24.04-${TARGET_DESKTOP}-${TARGET_ARCH}.tar.zst"
MANIFEST_NAME="ubuntu-24.04-${TARGET_DESKTOP}-${TARGET_ARCH}.manifest.json"
SUITE="noble"

if [ "$(id -u)" -ne 0 ]; then
    echo "ERROR: build_golden_rootfs.sh must be run as root (e.g. sudo)." >&2
    exit 1
fi

HOST_UNAME_M="$(uname -m)"
if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ]; then
    echo "WARNING: Host architecture is $HOST_UNAME_M; building arm64 rootfs requires qemu-user-static/binfmt." >&2
elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ]; then
    echo "WARNING: Host architecture is $HOST_UNAME_M; building amd64 rootfs requires qemu-user-static/binfmt." >&2
fi

mkdir -p "$OUT_DIR"
rm -rf "$WORK_DIR"
mkdir -p "$ROOTFS"

MOUNTED_DIRS=()
cleanup() {
    set +e
    for mnt in "${MOUNTED_DIRS[@]:-}"; do
        if mountpoint -q "$mnt" 2>/dev/null; then
            umount -lf "$mnt" 2>/dev/null || true
        fi
    done
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT INT TERM

echo "==> [1/8] Bootstrapping Ubuntu $SUITE ($ARCH) into $ROOTFS"
if command -v mmdebstrap >/dev/null 2>&1; then
    mmdebstrap \
        --arch="$ARCH" \
        --variant=minbase \
        --include="ca-certificates,apt-utils,gnupg,curl" \
        "$SUITE" \
        "$ROOTFS" \
        "$UBUNTU_MIRROR"
elif command -v debootstrap >/dev/null 2>&1; then
    debootstrap \
        --arch="$ARCH" \
        --variant=minbase \
        --include="ca-certificates,apt-utils,gnupg,curl" \
        "$SUITE" \
        "$ROOTFS" \
        "$UBUNTU_MIRROR"
else
    echo "ERROR: Neither mmdebstrap nor debootstrap is installed." >&2
    exit 1
fi

echo "==> [2/8] Configuring chroot environment, anti-Snap pinning, and APT repositories"
mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev" "$ROOTFS/dev/pts"
mount --bind /proc "$ROOTFS/proc" && MOUNTED_DIRS=("$ROOTFS/proc" "${MOUNTED_DIRS[@]:-}")
mount --bind /sys "$ROOTFS/sys" && MOUNTED_DIRS=("$ROOTFS/sys" "${MOUNTED_DIRS[@]:-}")
mount --bind /dev "$ROOTFS/dev" && MOUNTED_DIRS=("$ROOTFS/dev" "${MOUNTED_DIRS[@]:-}")
mount --bind /dev/pts "$ROOTFS/dev/pts" && MOUNTED_DIRS=("$ROOTFS/dev/pts" "${MOUNTED_DIRS[@]:-}")

# Prevent daemon auto-starts inside chroot during package installation
cat > "$ROOTFS/usr/sbin/policy-rc.d" <<'EOF'
#!/bin/sh
exit 101
EOF
chmod 0755 "$ROOTFS/usr/sbin/policy-rc.d"

# Use host resolv.conf during chroot build
cp -L /etc/resolv.conf "$ROOTFS/etc/resolv.conf"

# Canonical Ubuntu 24.04 deb822 sources
rm -f "$ROOTFS/etc/apt/sources.list"
mkdir -p "$ROOTFS/etc/apt/sources.list.d" "$ROOTFS/etc/apt/preferences.d" "$ROOTFS/etc/apt/keyrings"

cat > "$ROOTFS/etc/apt/sources.list.d/ubuntu.sources" <<EOF
Types: deb
URIs: $UBUNTU_MIRROR
Suites: noble noble-updates noble-security
Components: main universe restricted multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
EOF

# Anti-Snap pinning
install -m 0644 "$SCRIPT_DIR/nosnap.pref" "$ROOTFS/etc/apt/preferences.d/nosnap.pref"

# Official Mozilla APT repository for native Firefox .deb (arm64 & amd64)
curl -fsSL https://packages.mozilla.org/apt/repo-signing-key.gpg \
    | gpg --dearmor -o "$ROOTFS/etc/apt/keyrings/packages.mozilla.org.gpg"
chmod 0644 "$ROOTFS/etc/apt/keyrings/packages.mozilla.org.gpg"

cat > "$ROOTFS/etc/apt/sources.list.d/mozilla.sources" <<'EOF'
Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main
Signed-By: /etc/apt/keyrings/packages.mozilla.org.gpg
EOF

cat > "$ROOTFS/etc/apt/preferences.d/mozilla" <<'EOF'
Package: firefox*
Pin: origin packages.mozilla.org
Pin-Priority: 1001
EOF

# XtraDeb PPA (ppa:xtradeb/apps) for native Chromium .deb (arm64 & amd64)
curl -fsSL "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x5301FA4FD93244FBC6F6149982BB6851C64F6880" \
    | gpg --dearmor -o "$ROOTFS/etc/apt/keyrings/xtradeb-apps.gpg"
chmod 0644 "$ROOTFS/etc/apt/keyrings/xtradeb-apps.gpg"

cat > "$ROOTFS/etc/apt/sources.list.d/xtradeb-apps.sources" <<'EOF'
Types: deb
URIs: https://ppa.launchpadcontent.net/xtradeb/apps/ubuntu
Suites: noble
Components: main
Signed-By: /etc/apt/keyrings/xtradeb-apps.gpg
EOF

cat > "$ROOTFS/etc/apt/preferences.d/xtradeb" <<'EOF'
Package: chromium*
Pin: release o=LP-PPA-xtradeb-apps
Pin-Priority: 700
EOF

echo "==> [3/8] Installing desktop ($TARGET_DESKTOP), Vulkan/Mesa, CJK fonts, and native browsers"
chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive TARGET_DESKTOP="$TARGET_DESKTOP" bash -euo pipefail -c '
    apt-get update
    apt-get purge -y snapd || true
    BASE_PKGS=(
        xwayland
        dbus-x11
        mesa-vulkan-drivers
        libgl1-mesa-dri
        libegl1
        libegl-mesa0
        libgles2
        libgl1
        libglx0
        libglx-mesa0
        mesa-utils
        libvulkan1
        libx11-xcb1
        libx11-6
        libxfixes3
        libxtst6
        x11-utils
        x11-xserver-utils
        vulkan-tools
        fonts-noto-cjk
        fonts-wqy-zenhei
        fonts-wqy-microhei
        xclip
        ca-certificates
        curl
        sudo
        locales
        firefox
        chromium
        adwaita-icon-theme
        papirus-icon-theme
        librsvg2-common
    )
    if [ "$TARGET_DESKTOP" = "kde" ]; then
        DESKTOP_PKGS=(
            kde-plasma-desktop
            plasma-workspace
            kwin-x11
            dolphin
            konsole
            breeze
            breeze-icon-theme
            breeze-gtk-theme
            kde-config-gtk-style
            qml-module-org-kde-kirigami2
            systemsettings
        )
    else
        DESKTOP_PKGS=(
            xfce4
            xfce4-terminal
            xfce4-whiskermenu-plugin
            thunar
        )
    fi
    apt-get install -y --no-install-recommends "${BASE_PKGS[@]}" "${DESKTOP_PKGS[@]}"

    if [ "$TARGET_DESKTOP" = "xfce" ]; then
        if apt-cache show greybird-gtk-theme >/dev/null 2>&1; then
            apt-get install -y --no-install-recommends greybird-gtk-theme
        elif apt-cache show arc-theme >/dev/null 2>&1; then
            apt-get install -y --no-install-recommends arc-theme
        fi
    fi
'

echo "==> [4/8] Running strict CI chroot verification gates"
FIREFOX_POLICY="$(chroot "$ROOTFS" apt-cache policy firefox)"
CHROMIUM_POLICY="$(chroot "$ROOTFS" apt-cache policy chromium)"
echo "$FIREFOX_POLICY"
echo "$CHROMIUM_POLICY"

FF_INSTALLED="$(echo "$FIREFOX_POLICY" | awk -F': ' '/Installed:/ {print $2; exit}')"
FF_CANDIDATE="$(echo "$FIREFOX_POLICY" | awk -F': ' '/Candidate:/ {print $2; exit}')"
FF_SELECTED="$(echo "$FIREFOX_POLICY" | awk '/^\s*\*\*\*/ {getline; print; exit}')"

CR_INSTALLED="$(echo "$CHROMIUM_POLICY" | awk -F': ' '/Installed:/ {print $2; exit}')"
CR_CANDIDATE="$(echo "$CHROMIUM_POLICY" | awk -F': ' '/Candidate:/ {print $2; exit}')"
CR_SELECTED="$(echo "$CHROMIUM_POLICY" | awk '/^\s*\*\*\*/ {getline; print; exit}')"

if [ -z "$FF_INSTALLED" ] || [ "$FF_INSTALLED" = "(none)" ] || echo "$FF_INSTALLED" | grep -qi "snap"; then
    echo "ERROR: firefox Installed version invalid or snap: '$FF_INSTALLED'" >&2
    exit 1
fi
if [ -z "$FF_CANDIDATE" ] || [ "$FF_CANDIDATE" = "(none)" ] || echo "$FF_CANDIDATE" | grep -qi "snap"; then
    echo "ERROR: firefox Candidate version invalid or snap: '$FF_CANDIDATE'" >&2
    exit 1
fi
if ! echo "$FF_SELECTED" | grep -q "packages.mozilla.org"; then
    echo "ERROR: firefox selected source is not packages.mozilla.org: '$FF_SELECTED'" >&2
    exit 1
fi

if [ -z "$CR_INSTALLED" ] || [ "$CR_INSTALLED" = "(none)" ] || echo "$CR_INSTALLED" | grep -qi "snap"; then
    echo "ERROR: chromium Installed version invalid or snap: '$CR_INSTALLED'" >&2
    exit 1
fi
if [ -z "$CR_CANDIDATE" ] || [ "$CR_CANDIDATE" = "(none)" ] || echo "$CR_CANDIDATE" | grep -qi "snap"; then
    echo "ERROR: chromium Candidate version invalid or snap: '$CR_CANDIDATE'" >&2
    exit 1
fi
if ! echo "$CR_SELECTED" | grep -qi "xtradeb"; then
    echo "ERROR: chromium selected source is not xtradeb PPA: '$CR_SELECTED'" >&2
    exit 1
fi

if chroot "$ROOTFS" dpkg -l | grep -qE '^ii[[:space:]]+(snapd|tightvncserver|tigervnc[^[:space:]]*|x11vnc|vnc4server)([[:space:]]|$)'; then
    echo "ERROR: Forbidden snapd or VNC package found in rootfs!" >&2
    exit 1
fi

chroot "$ROOTFS" fc-cache -f
if [ -z "$(chroot "$ROOTFS" fc-list :lang=zh)" ]; then
    echo "ERROR: fc-list :lang=zh returned empty; Chinese fonts missing!" >&2
    exit 1
fi

echo "==> [5/8] Generating locales, fontconfig, dark XFCE4 theme, and session launcher"
chroot "$ROOTFS" bash -euo pipefail -c '
    sed -i "s/^# *\(en_US.UTF-8 UTF-8\)/\1/" /etc/locale.gen
    sed -i "s/^# *\(zh_CN.UTF-8 UTF-8\)/\1/" /etc/locale.gen
    locale-gen en_US.UTF-8 zh_CN.UTF-8
    update-locale LANG=zh_CN.UTF-8 LC_ALL=zh_CN.UTF-8
    dbus-uuidgen --ensure=/etc/machine-id
    mkdir -p /var/lib/dbus
    ln -sf /etc/machine-id /var/lib/dbus/machine-id
'

mkdir -p "$ROOTFS/etc/fonts"
install -m 0644 "$SCRIPT_DIR/fontconfig/local.conf" "$ROOTFS/etc/fonts/local.conf"
chroot "$ROOTFS" fc-cache -f

if [ "$TARGET_DESKTOP" = "kde" ]; then
    # Install KDE Plasma dark, non-systemd, non-compositing defaults globally (/etc/xdg) and for root (/root/.config)
    for kde_cfg in "$ROOTFS/etc/xdg" "$ROOTFS/root/.config"; do
        mkdir -p "$kde_cfg"
        printf '[General]\nsystemdBoot=false\n' > "$kde_cfg/startkderc"
        printf '[Compositing]\nEnabled=false\nOpenGLIsUnsafe=true\n\n[Windows]\nPlacement=Centered\n' > "$kde_cfg/kwinrc"
        printf '[General]\nforceFontDPI=96\n' > "$kde_cfg/kcmfonts"
        printf '[Theme]\nname=breeze-dark\n' > "$kde_cfg/plasmarc"
        printf '[Daemon]\nAutolock=false\nLockOnResume=false\n' > "$kde_cfg/kscreenlockerrc"
        cat > "$kde_cfg/kdeglobals" <<'EOF'
[General]
ColorScheme=BreezeDark
font=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
fixed=Noto Sans Mono CJK SC,10,-1,5,50,0,0,0,0,0
menuFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
smallestReadableFont=Noto Sans CJK SC,9,-1,5,50,0,0,0,0,0
toolBarFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
BrowserApplication=firefox.desktop

[Icons]
Theme=breeze-dark

[KDE]
SingleClick=false
widgetStyle=Breeze
EOF
    done
else
    # Install XFCE4 dark configs globally (/etc/xdg) and for root (/root/.config)
    for xfce_base in "$ROOTFS/etc/xdg/xfce4" "$ROOTFS/root/.config/xfce4"; do
        mkdir -p "$xfce_base/xfconf/xfce-perchannel-xml" "$xfce_base/terminal"
        install -m 0644 "$SCRIPT_DIR/xfce4-config/xsettings.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xsettings.xml"
        install -m 0644 "$SCRIPT_DIR/xfce4-config/xfwm4.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfwm4.xml"
        install -m 0644 "$SCRIPT_DIR/xfce4-config/xfce4-panel.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-panel.xml"
        install -m 0644 "$SCRIPT_DIR/xfce4-config/xfce4-desktop.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
        install -m 0644 "$SCRIPT_DIR/xfce4-config/terminalrc" "$xfce_base/terminal/terminalrc"
    done

    # Fallback theme name adjustment if greybird-gtk-theme was unavailable
    if [ ! -d "$ROOTFS/usr/share/themes/Greybird-dark" ]; then
        FALLBACK_THEME="Adwaita-dark"
        if [ -d "$ROOTFS/usr/share/themes/Arc-Dark" ]; then
            FALLBACK_THEME="Arc-Dark"
        fi
        for xml in \
            "$ROOTFS/etc/xdg/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml" \
            "$ROOTFS/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml" \
            "$ROOTFS/etc/xdg/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml" \
            "$ROOTFS/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml"; do
            sed -i "s/Greybird-dark/$FALLBACK_THEME/g" "$xml"
        done
    fi
fi

# Install pocketlx-session-start launcher
mkdir -p "$ROOTFS/usr/local/bin"
install -m 0755 "$SCRIPT_DIR/pocketlx-session-start" "$ROOTFS/usr/local/bin/pocketlx-session-start"

# Ensure static DNS fallback for Android guest runtime (no systemd-resolved)
cat > "$ROOTFS/etc/resolv.conf" <<'EOF'
nameserver 223.5.5.5
nameserver 8.8.8.8
nameserver 1.1.1.1
EOF

# Standard runtime directories
mkdir -p "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm" "$ROOTFS/run/dbus"
chmod 1777 "$ROOTFS/tmp" "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm"

echo "==> [6/8] Running M3/M4 guest component build hooks (when present)"
if [ -d "$SCRIPT_DIR/guest-icd" ]; then
    echo "Building M3 guest-icd ($TARGET_ARCH / $GNU_TRIPLET)..."
    if [ -f "$SCRIPT_DIR/guest-icd/build.sh" ]; then
        ROOTFS="$ROOTFS" TARGET_ARCH="$TARGET_ARCH" GNU_TRIPLET="$GNU_TRIPLET" VK_ICD_JSON="$VK_ICD_JSON" bash "$SCRIPT_DIR/guest-icd/build.sh"
    elif [ -f "$SCRIPT_DIR/guest-icd/CMakeLists.txt" ]; then
        cmake -S "$SCRIPT_DIR/guest-icd" -B "$WORK_DIR/build-guest-icd" -DCMAKE_BUILD_TYPE=Release
        cmake --build "$WORK_DIR/build-guest-icd" --parallel
        cmake --install "$WORK_DIR/build-guest-icd" --prefix "$ROOTFS/usr"
    elif [ -f "$SCRIPT_DIR/guest-icd/Makefile" ]; then
        ICD_CC="${CC:-gcc}"
        if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ] && command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
            ICD_CC="aarch64-linux-gnu-gcc"
        elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ] && command -v x86_64-linux-gnu-gcc >/dev/null 2>&1; then
            ICD_CC="x86_64-linux-gnu-gcc"
        fi
        make -C "$SCRIPT_DIR/guest-icd" clean
        make -C "$SCRIPT_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" all
        make -C "$SCRIPT_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" install DESTDIR="$ROOTFS"
        make -C "$SCRIPT_DIR/guest-icd" clean
    fi
    if [ ! -s "$ROOTFS/$LIB_SUBDIR/libvulkan_pocketlx.so" ] || \
       [ ! -s "$ROOTFS/usr/share/vulkan/icd.d/$VK_ICD_JSON" ]; then
        echo "ERROR: M3 guest-icd artifacts missing after install ($LIB_SUBDIR, $VK_ICD_JSON)!" >&2
        exit 1
    fi
    if ! chroot "$ROOTFS" test -e "/$LIB_SUBDIR/libEGL.so.1" || \
       ! chroot "$ROOTFS" test -e "/$LIB_SUBDIR/libGLESv2.so.2"; then
        echo "ERROR: libEGL.so.1 or libGLESv2.so.2 missing from /$LIB_SUBDIR/!" >&2
        exit 1
    fi
    if grep -qE 'LIBGL_ALWAYS_SOFTWARE=(1|true|yes)' "$ROOTFS/usr/local/bin/pocketlx-session-start" 2>/dev/null; then
        echo "ERROR: Forbidden LIBGL_ALWAYS_SOFTWARE reference in pocketlx-session-start!" >&2
        exit 1
    fi
else
    echo "ERROR: M3 guest-icd directory missing at $SCRIPT_DIR/guest-icd" >&2
    exit 1
fi

if [ -d "$SCRIPT_DIR/guest-bridges" ]; then
    echo "Building M4 guest-bridges ($TARGET_ARCH / $GNU_TRIPLET)..."
    if [ -f "$SCRIPT_DIR/guest-bridges/build.sh" ]; then
        ROOTFS="$ROOTFS" TARGET_ARCH="$TARGET_ARCH" GNU_TRIPLET="$GNU_TRIPLET" bash "$SCRIPT_DIR/guest-bridges/build.sh"
    elif [ -f "$SCRIPT_DIR/guest-bridges/CMakeLists.txt" ]; then
        cmake -S "$SCRIPT_DIR/guest-bridges" -B "$WORK_DIR/build-guest-bridges" -DCMAKE_BUILD_TYPE=Release
        cmake --build "$WORK_DIR/build-guest-bridges" --parallel
        cmake --install "$WORK_DIR/build-guest-bridges" --prefix "$ROOTFS/usr/local"
    elif [ -f "$SCRIPT_DIR/guest-bridges/Makefile" ]; then
        BRIDGE_CC="${CC:-gcc}"
        if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ] && command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
            BRIDGE_CC="aarch64-linux-gnu-gcc"
        elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ] && command -v x86_64-linux-gnu-gcc >/dev/null 2>&1; then
            BRIDGE_CC="x86_64-linux-gnu-gcc"
        fi
        make -C "$SCRIPT_DIR/guest-bridges" clean
        make -C "$SCRIPT_DIR/guest-bridges" CC="$BRIDGE_CC" all
        make -C "$SCRIPT_DIR/guest-bridges" CC="$BRIDGE_CC" install DESTDIR="$ROOTFS"
        make -C "$SCRIPT_DIR/guest-bridges" clean
    fi
    if [ ! -x "$ROOTFS/usr/local/bin/pocketlx-ime-bridge" ] || \
       [ ! -x "$ROOTFS/usr/local/bin/pocketlx-clip-bridge" ]; then
        echo "ERROR: M4 guest-bridges artifacts missing after install!" >&2
        exit 1
    fi
else
    echo "ERROR: M4 guest-bridges directory missing at $SCRIPT_DIR/guest-bridges" >&2
    exit 1
fi

echo "==> [7/8] Cleaning caches and unmounting pseudo-filesystems"
chroot "$ROOTFS" bash -euo pipefail -c '
    apt-get autoremove -y
    apt-get clean
    rm -rf /var/lib/apt/lists/* /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/* /var/cache/apt/*.bin
    rm -rf /tmp/* /var/tmp/*
    mkdir -p /tmp/.X11-unix
    chmod 1777 /tmp /tmp/.X11-unix /var/tmp
'
rm -f "$ROOTFS/usr/sbin/policy-rc.d"

# Unmount chroot bind mounts before archiving
for mnt in "${MOUNTED_DIRS[@]:-}"; do
    if mountpoint -q "$mnt" 2>/dev/null; then
        umount -lf "$mnt"
    fi
done
MOUNTED_DIRS=()

echo "==> [8/8] Packing $ARCHIVE_NAME, SHA256, and $MANIFEST_NAME"
ARCHIVE_PATH="$OUT_DIR/$ARCHIVE_NAME"
MANIFEST_PATH="$OUT_DIR/$MANIFEST_NAME"
rm -f "$ARCHIVE_PATH" "$ARCHIVE_PATH.sha256" "$MANIFEST_PATH"
if [ "$TARGET_ARCH" = "arm64" ] && [ "$TARGET_DESKTOP" = "xfce" ]; then
    rm -f "$OUT_DIR/manifest.json"
fi

tar --numeric-owner -cf - -C "$ROOTFS" . | zstd -T0 -12 -o "$ARCHIVE_PATH"

(
    cd "$OUT_DIR"
    sha256sum "$ARCHIVE_NAME" > "$ARCHIVE_NAME.sha256"
)

SHA256_HEX="$(awk '{print $1}' "$ARCHIVE_PATH.sha256")"
SIZE_BYTES="$(stat -c '%s' "$ARCHIVE_PATH")"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
FIREFOX_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' firefox 2>/dev/null || echo 'unknown')"
CHROMIUM_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' chromium 2>/dev/null || echo 'unknown')"
if [ "$TARGET_DESKTOP" = "kde" ]; then
    DESKTOP_META="kde"
    DESKTOP_PKG_KEY="plasma_workspace"
    DESKTOP_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' plasma-workspace 2>/dev/null || echo 'unknown')"
else
    DESKTOP_META="xfce4"
    DESKTOP_PKG_KEY="xfce4_session"
    DESKTOP_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' xfce4-session 2>/dev/null || echo 'unknown')"
fi

cat > "$MANIFEST_PATH" <<EOF
{
  "distro": "ubuntu",
  "codename": "$SUITE",
  "version": "24.04",
  "arch": "$ARCH",
  "desktop": "$DESKTOP_META",
  "archive": "$ARCHIVE_NAME",
  "sha256": "$SHA256_HEX",
  "size_bytes": $SIZE_BYTES,
  "built_at": "$BUILT_AT",
  "git_sha": "${GIT_SHA:-unknown}",
  "packages": {
    "firefox": "$FIREFOX_VER",
    "chromium": "$CHROMIUM_VER",
    "$DESKTOP_PKG_KEY": "$DESKTOP_VER"
  }
}
EOF

if [ "$TARGET_ARCH" = "arm64" ] && [ "$TARGET_DESKTOP" = "xfce" ]; then
    cp -f "$MANIFEST_PATH" "$OUT_DIR/manifest.json"
fi

echo "Golden rootfs build complete:"
ls -lh "$OUT_DIR"
