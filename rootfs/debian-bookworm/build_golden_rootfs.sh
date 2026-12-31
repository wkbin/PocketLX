#!/usr/bin/env bash
set -euo pipefail

# PocketLX Golden Rootfs Builder: Debian 12 (bookworm, arm64 / amd64) + XFCE4 + Native Browsers
# Reuses shared guest-icd, guest-bridges, fontconfig, xfce4-config, and session launcher from rootfs/ubuntu-noble.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SHARED_DIR="$REPO_ROOT/rootfs/ubuntu-noble"

TARGET_ARCH="${TARGET_ARCH:-arm64}"
TARGET_DESKTOP="${TARGET_DESKTOP:-xfce}"
if [ "$TARGET_DESKTOP" != "xfce" ]; then
    echo "ERROR: Unsupported TARGET_DESKTOP='$TARGET_DESKTOP' for Debian 12 (expected 'xfce')." >&2
    exit 1
fi

case "$TARGET_ARCH" in
    arm64)
        ARCH="arm64"
        GNU_TRIPLET="aarch64-linux-gnu"
        VK_ICD_JSON="pocketlx_icd.aarch64.json"
        LIB_SUBDIR="usr/lib/aarch64-linux-gnu"
        ;;
    amd64)
        ARCH="amd64"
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
WORK_DIR="${WORK_DIR:-/tmp/pocketlx-debian-rootfs-build}"
ROOTFS="$WORK_DIR/rootfs"
DEBIAN_MIRROR="${DEBIAN_MIRROR:-http://deb.debian.org/debian}"
DEBIAN_SECURITY_MIRROR="${DEBIAN_SECURITY_MIRROR:-http://deb.debian.org/debian-security}"
ARCHIVE_NAME="debian-12-${TARGET_DESKTOP}-${TARGET_ARCH}.tar.zst"
MANIFEST_NAME="debian-12-${TARGET_DESKTOP}-${TARGET_ARCH}.manifest.json"
SUITE="bookworm"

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

echo "==> [1/8] Bootstrapping Debian $SUITE ($ARCH) into $ROOTFS"
DEBIAN_KEYRING="${DEBIAN_KEYRING:-/usr/share/keyrings/debian-archive-keyring.gpg}"
KEYRING_ARGS=()
if [ -f "$DEBIAN_KEYRING" ]; then
    KEYRING_ARGS+=(--keyring="$DEBIAN_KEYRING")
fi

if command -v mmdebstrap >/dev/null 2>&1; then
    mmdebstrap \
        --arch="$ARCH" \
        --variant=minbase \
        "${KEYRING_ARGS[@]+"${KEYRING_ARGS[@]}"}" \
        --include="ca-certificates,apt-utils,gnupg,curl,debian-archive-keyring" \
        "$SUITE" \
        "$ROOTFS" \
        "$DEBIAN_MIRROR"
elif command -v debootstrap >/dev/null 2>&1; then
    debootstrap \
        --arch="$ARCH" \
        --variant=minbase \
        "${KEYRING_ARGS[@]+"${KEYRING_ARGS[@]}"}" \
        --include="ca-certificates,apt-utils,gnupg,curl,debian-archive-keyring" \
        "$SUITE" \
        "$ROOTFS" \
        "$DEBIAN_MIRROR"
else
    echo "ERROR: Neither mmdebstrap nor debootstrap is installed." >&2
    exit 1
fi

echo "==> [2/8] Configuring chroot environment and Debian deb822 APT sources"
mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev" "$ROOTFS/dev/pts"
mount --bind /proc "$ROOTFS/proc" && MOUNTED_DIRS=("$ROOTFS/proc" "${MOUNTED_DIRS[@]:-}")
mount --bind /sys "$ROOTFS/sys" && MOUNTED_DIRS=("$ROOTFS/sys" "${MOUNTED_DIRS[@]:-}")
mount --bind /dev "$ROOTFS/dev" && MOUNTED_DIRS=("$ROOTFS/dev" "${MOUNTED_DIRS[@]:-}")
mount --bind /dev/pts "$ROOTFS/dev/pts" && MOUNTED_DIRS=("$ROOTFS/dev/pts" "${MOUNTED_DIRS[@]:-}")

cat > "$ROOTFS/usr/sbin/policy-rc.d" <<'EOF'
#!/bin/sh
exit 101
EOF
chmod 0755 "$ROOTFS/usr/sbin/policy-rc.d"

cp -L /etc/resolv.conf "$ROOTFS/etc/resolv.conf"

rm -f "$ROOTFS/etc/apt/sources.list"
mkdir -p "$ROOTFS/etc/apt/sources.list.d"

cat > "$ROOTFS/etc/apt/sources.list.d/debian.sources" <<EOF
Types: deb
URIs: $DEBIAN_MIRROR
Suites: bookworm bookworm-updates bookworm-backports
Components: main contrib non-free non-free-firmware
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

Types: deb
URIs: $DEBIAN_SECURITY_MIRROR
Suites: bookworm-security
Components: main contrib non-free non-free-firmware
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
EOF

echo "==> [3/8] Installing XFCE4, Vulkan/Mesa, audio plugins, CJK fonts, and native browsers"
chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive bash -euo pipefail -c '
    apt-get update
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
        firefox-esr
        chromium
        libasound2-plugins
        pulseaudio-utils
        adwaita-icon-theme
        papirus-icon-theme
        librsvg2-common
        xfce4
        xfce4-terminal
        xfce4-whiskermenu-plugin
        thunar
    )
    apt-get install -y --no-install-recommends "${BASE_PKGS[@]}"
    if apt-cache show greybird-gtk-theme >/dev/null 2>&1; then
        apt-get install -y --no-install-recommends greybird-gtk-theme
    elif apt-cache show arc-theme >/dev/null 2>&1; then
        apt-get install -y --no-install-recommends arc-theme
    fi
    if [ ! -e /usr/local/bin/firefox ] && [ -x /usr/bin/firefox-esr ]; then
        ln -sf /usr/bin/firefox-esr /usr/local/bin/firefox
    fi
'

echo "==> [4/8] Running strict CI chroot verification gates"
if chroot "$ROOTFS" dpkg -l | grep -qE '^ii[[:space:]]+(snapd|tightvncserver|tigervnc[^[:space:]]*|x11vnc|vnc4server)([[:space:]]|$)'; then
    echo "ERROR: Forbidden snapd or VNC package found in Debian rootfs!" >&2
    exit 1
fi
if ! chroot "$ROOTFS" test -x /usr/bin/firefox-esr; then
    echo "ERROR: firefox-esr missing in Debian rootfs!" >&2
    exit 1
fi
if ! chroot "$ROOTFS" test -x /usr/bin/chromium; then
    echo "ERROR: chromium missing in Debian rootfs!" >&2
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
install -m 0644 "$SHARED_DIR/fontconfig/local.conf" "$ROOTFS/etc/fonts/local.conf"
chroot "$ROOTFS" fc-cache -f

for xfce_base in "$ROOTFS/etc/xdg/xfce4" "$ROOTFS/root/.config/xfce4"; do
    mkdir -p "$xfce_base/xfconf/xfce-perchannel-xml" "$xfce_base/terminal"
    install -m 0644 "$SHARED_DIR/xfce4-config/xsettings.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xsettings.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfwm4.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfwm4.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfce4-panel.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-panel.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfce4-desktop.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/terminalrc" "$xfce_base/terminal/terminalrc"
done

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

mkdir -p "$ROOTFS/usr/local/bin"
install -m 0755 "$SHARED_DIR/pocketlx-session-start" "$ROOTFS/usr/local/bin/pocketlx-session-start"

cat > "$ROOTFS/etc/resolv.conf" <<'EOF'
nameserver 223.5.5.5
nameserver 8.8.8.8
nameserver 1.1.1.1
EOF

mkdir -p "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm" "$ROOTFS/run/dbus"
chmod 1777 "$ROOTFS/tmp" "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm"

echo "==> [6/8] Building shared M3 guest-icd and M4 guest-bridges"
if [ -d "$SHARED_DIR/guest-icd" ]; then
    ICD_CC="${CC:-gcc}"
    if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ] && command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
        ICD_CC="aarch64-linux-gnu-gcc"
    elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ] && command -v x86_64-linux-gnu-gcc >/dev/null 2>&1; then
        ICD_CC="x86_64-linux-gnu-gcc"
    fi
    make -C "$SHARED_DIR/guest-icd" clean
    make -C "$SHARED_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" all
    make -C "$SHARED_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" install DESTDIR="$ROOTFS"
    make -C "$SHARED_DIR/guest-icd" clean
    if [ ! -s "$ROOTFS/$LIB_SUBDIR/libvulkan_pocketlx.so" ] || \
       [ ! -s "$ROOTFS/usr/share/vulkan/icd.d/$VK_ICD_JSON" ]; then
        echo "ERROR: M3 guest-icd artifacts missing after install ($LIB_SUBDIR, $VK_ICD_JSON)!" >&2
        exit 1
    fi
else
    echo "ERROR: Shared guest-icd directory missing at $SHARED_DIR/guest-icd" >&2
    exit 1
fi

if [ -d "$SHARED_DIR/guest-bridges" ]; then
    BRIDGE_CC="${CC:-gcc}"
    if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ] && command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
        BRIDGE_CC="aarch64-linux-gnu-gcc"
    elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ] && command -v x86_64-linux-gnu-gcc >/dev/null 2>&1; then
        BRIDGE_CC="x86_64-linux-gnu-gcc"
    fi
    make -C "$SHARED_DIR/guest-bridges" clean
    make -C "$SHARED_DIR/guest-bridges" CC="$BRIDGE_CC" all
    make -C "$SHARED_DIR/guest-bridges" CC="$BRIDGE_CC" install DESTDIR="$ROOTFS"
    make -C "$SHARED_DIR/guest-bridges" clean
    if [ ! -x "$ROOTFS/usr/local/bin/pocketlx-ime-bridge" ] || \
       [ ! -x "$ROOTFS/usr/local/bin/pocketlx-clip-bridge" ]; then
        echo "ERROR: M4 guest-bridges artifacts missing after install!" >&2
        exit 1
    fi
else
    echo "ERROR: Shared guest-bridges directory missing at $SHARED_DIR/guest-bridges" >&2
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

tar --numeric-owner -cf - -C "$ROOTFS" . | zstd -T0 -12 -o "$ARCHIVE_PATH"

(
    cd "$OUT_DIR"
    sha256sum "$ARCHIVE_NAME" > "$ARCHIVE_NAME.sha256"
)

SHA256_HEX="$(awk '{print $1}' "$ARCHIVE_PATH.sha256")"
SIZE_BYTES="$(stat -c '%s' "$ARCHIVE_PATH")"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
FIREFOX_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' firefox-esr 2>/dev/null || echo 'unknown')"
CHROMIUM_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' chromium 2>/dev/null || echo 'unknown')"
DESKTOP_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' xfce4-session 2>/dev/null || echo 'unknown')"

cat > "$MANIFEST_PATH" <<EOF
{
  "distro": "debian",
  "codename": "$SUITE",
  "version": "12",
  "arch": "$ARCH",
  "desktop": "xfce4",
  "archive": "$ARCHIVE_NAME",
  "sha256": "$SHA256_HEX",
  "size_bytes": $SIZE_BYTES,
  "built_at": "$BUILT_AT",
  "git_sha": "${GIT_SHA:-unknown}",
  "packages": {
    "firefox_esr": "$FIREFOX_VER",
    "chromium": "$CHROMIUM_VER",
    "xfce4_session": "$DESKTOP_VER"
  }
}
EOF

echo "Debian Golden rootfs build complete:"
ls -lh "$OUT_DIR"
