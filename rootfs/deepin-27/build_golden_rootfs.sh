#!/usr/bin/env bash
set -euo pipefail

# PocketLX Golden Rootfs Builder: Deepin 27.0.0 (crimson, arm64 / amd64) + official DDE
# Starts from deepin-community's official rootfs tarball (mmdebstrap-built), installs
# the official DDE/XFCE desktop packages from Deepin's APT repo, and injects PocketLX
# guest-icd, guest-bridges, and session launcher. Final artifact is a .tar.zst rootfs.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SHARED_DIR="$REPO_ROOT/rootfs/ubuntu-noble"

TARGET_ARCH="${TARGET_ARCH:-arm64}"
TARGET_DESKTOP="${TARGET_DESKTOP:-dde}"
if [ "$TARGET_DESKTOP" != "dde" ]; then
    echo "ERROR: Unsupported TARGET_DESKTOP='$TARGET_DESKTOP' for Deepin 27.0.0 (expected 'dde')." >&2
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

DEEPIN_VERSION="${DEEPIN_VERSION:-27.0.0}"
DEEPIN_ROOTFS_TAG="${DEEPIN_ROOTFS_TAG:-v1.7.0}"
DEEPIN_ROOTFS_BASE="${DEEPIN_ROOTFS_BASE:-https://github.com/deepin-community/deepin-rootfs/releases/download/$DEEPIN_ROOTFS_TAG}"
DEEPIN_ROOTFS_NAME="deepin-wsl-rootfs-$ARCH.tar.gz"
DEEPIN_ROOTFS_URL="${DEEPIN_ROOTFS_URL:-$DEEPIN_ROOTFS_BASE/$DEEPIN_ROOTFS_NAME}"
DEEPIN_APT_URI="${DEEPIN_APT_URI:-https://community-packages.deepin.com/deepin/beige/}"
DEEPIN_APT_SUITE="${DEEPIN_APT_SUITE:-crimson}"

OUT_DIR="${OUT_DIR:-$REPO_ROOT/build/golden-rootfs}"
WORK_DIR="${WORK_DIR:-/tmp/pocketlx-deepin-rootfs-build}"
ROOTFS="$WORK_DIR/rootfs"
TARBALL_PATH="$WORK_DIR/$DEEPIN_ROOTFS_NAME"
ARCHIVE_NAME="deepin-$DEEPIN_VERSION-$TARGET_DESKTOP-$ARCH.tar.zst"
MANIFEST_NAME="deepin-$DEEPIN_VERSION-$TARGET_DESKTOP-$ARCH.manifest.json"

if [ "$(id -u)" -ne 0 ]; then
    echo "ERROR: build_golden_rootfs.sh must be run as root (e.g. sudo)." >&2
    exit 1
fi

HOST_UNAME_M="$(uname -m)"
if [ "$TARGET_ARCH" = "arm64" ] && [ "$HOST_UNAME_M" != "aarch64" ] && [ "$HOST_UNAME_M" != "arm64" ]; then
    echo "ERROR: Host architecture $HOST_UNAME_M cannot chroot into arm64 rootfs; use a native arm64 runner." >&2
    exit 1
elif [ "$TARGET_ARCH" = "amd64" ] && [ "$HOST_UNAME_M" != "x86_64" ] && [ "$HOST_UNAME_M" != "amd64" ]; then
    echo "ERROR: Host architecture $HOST_UNAME_M cannot chroot into amd64 rootfs; use a native amd64 runner." >&2
    exit 1
fi

mkdir -p "$OUT_DIR"
rm -rf "$WORK_DIR"
mkdir -p "$ROOTFS"

cleanup() {
    set +e
    for mnt in "$ROOTFS/dev/pts" "$ROOTFS/dev" "$ROOTFS/proc" "$ROOTFS/sys"; do
        if mountpoint -q "$mnt" 2>/dev/null; then
            umount -lf "$mnt" 2>/dev/null || true
        fi
    done
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT INT TERM

echo "==> [1/8] Downloading official Deepin rootfs tarball ($ARCH, $DEEPIN_ROOTFS_TAG)"
curl -fL --retry 3 --retry-delay 2 -o "$TARBALL_PATH" "$DEEPIN_ROOTFS_URL"
TARBALL_SHA256="$(sha256sum "$TARBALL_PATH" | awk '{print $1}')"
if [ -n "${DEEPIN_ROOTFS_SHA256:-}" ] && [ "$TARBALL_SHA256" != "$DEEPIN_ROOTFS_SHA256" ]; then
    echo "ERROR: Deepin rootfs tarball SHA256 mismatch (expected $DEEPIN_ROOTFS_SHA256, got $TARBALL_SHA256)." >&2
    exit 1
fi
tar -xzf "$TARBALL_PATH" -C "$ROOTFS"
rm -f "$TARBALL_PATH"

echo "==> [2/8] Configuring official Deepin APT source and keyring ($DEEPIN_APT_SUITE)"
mkdir -p "$ROOTFS/etc/apt/sources.list.d" "$ROOTFS/etc/apt/keyrings" "$ROOTFS/usr/share/keyrings"
CLEAN_URI="${DEEPIN_APT_URI%/}"
KEYRING_PATH="$ROOTFS/usr/share/keyrings/deepin-archive-keyring.gpg"

# deepin-wsl-rootfs minbase omits deepin-keyring; fetch it from the same official
# APT repo so both crimson and camel signing keys are available.
PACKAGES_GZ="$WORK_DIR/Packages.gz"
curl -fsSL "$CLEAN_URI/dists/$DEEPIN_APT_SUITE/main/binary-$ARCH/Packages.gz" -o "$PACKAGES_GZ"
KEYRING_DEB_FILENAME="$(gzip -dc "$PACKAGES_GZ" | awk '/^Package: deepin-keyring$/{found=1} found && /^Filename: /{print $2; found=0}')"
if [ -n "$KEYRING_DEB_FILENAME" ]; then
    KEYRING_DEB="$WORK_DIR/deepin-keyring.deb"
    curl -fL --retry 3 --retry-delay 2 -o "$KEYRING_DEB" "$CLEAN_URI/$KEYRING_DEB_FILENAME"
    dpkg -x "$KEYRING_DEB" "$ROOTFS"
    rm -f "$KEYRING_DEB"
fi
: > "$KEYRING_PATH"
for kr in "$ROOTFS"/usr/share/keyrings/deepin-*.gpg "$ROOTFS"/etc/apt/trusted.gpg.d/deepin-*.gpg; do
    if [ -s "$kr" ] && [ "$kr" != "$KEYRING_PATH" ]; then
        cat "$kr" >> "$KEYRING_PATH"
    fi
done
if [ ! -s "$KEYRING_PATH" ]; then
    curl -fL --retry 3 -o "$KEYRING_PATH" \
        "https://raw.githubusercontent.com/deepin-community/deepin-rootfs/master/deepin.gpg"
fi
if [ ! -s "$KEYRING_PATH" ]; then
    echo "ERROR: Failed to obtain Deepin APT keyring." >&2
    exit 1
fi
chmod 0644 "$KEYRING_PATH"
cat > "$ROOTFS/etc/apt/sources.list.d/deepin.sources" <<EOF
Types: deb
URIs: $CLEAN_URI
Suites: $DEEPIN_APT_SUITE
Components: main community commercial
Signed-By: /usr/share/keyrings/deepin-archive-keyring.gpg
EOF
if [ -f "$ROOTFS/etc/apt/sources.list" ]; then
    sed -i -E 's#^(deb(-src)?[[:space:]]+https?://(community-packages\.deepin\.com|ci\.deepin\.com|cdimage\.deepin\.com))#\# Disabled by PocketLX (managed via /etc/apt/sources.list.d/deepin.sources): \1#' \
        "$ROOTFS/etc/apt/sources.list" || true
fi
if [ -f "$ROOTFS/etc/apt/sources.list.d/deepin-community.list" ]; then
    mv "$ROOTFS/etc/apt/sources.list.d/deepin-community.list" "$ROOTFS/etc/apt/sources.list.d/deepin-community.list.disabled"
fi

echo "==> [3/8] Installing official DDE desktop, XFCE fallback, Mesa/Zink, and CJK fonts"
mkdir -p "$ROOTFS/dev/pts" "$ROOTFS/proc" "$ROOTFS/sys"
mount --bind /dev "$ROOTFS/dev"
mount --bind /dev/pts "$ROOTFS/dev/pts"
mount -t proc proc "$ROOTFS/proc"
mount -t sysfs sysfs "$ROOTFS/sys"
cp /etc/resolv.conf "$ROOTFS/etc/resolv.conf"
cat > "$ROOTFS/usr/sbin/policy-rc.d" <<'EOF'
#!/bin/sh
exit 101
EOF
chmod 0755 "$ROOTFS/usr/sbin/policy-rc.d"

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
        xauth
        xclip
        fonts-noto-cjk
        fonts-wqy-zenhei
        fonts-wqy-microhei
        ca-certificates
        curl
        sudo
        locales
        libasound2-plugins
        pulseaudio-utils
        adwaita-icon-theme
        librsvg2-common
        xfce4
        xfce4-session
        xfce4-terminal
        xfwm4
        xfdesktop4
        xfce4-panel
        thunar
    )
    DDE_PKGS=(
        dde-session
        dde-shell
        dde-kwin
        dde-qt6integration
        dde-desktop
        dde-launchpad
        dde-file-manager
        dde-control-center
        dde-daemon
        dde-appearance
        dde-application-manager
        dde-dconfig-daemon
        dde-clipboard
        dde-grand-search
        deepin-service-manager
        polkitd
        deepin-terminal
        deepin-desktop-base
        deepin-desktop-schemas
        deepin-desktop-theme
        deepin-icon-theme
        deepin-gtk-theme
    )
    apt-get install -y --no-install-recommends "${BASE_PKGS[@]}" "${DDE_PKGS[@]}"
    apt-get clean
'
rm -f "$ROOTFS/usr/sbin/policy-rc.d"
for mnt in "$ROOTFS/dev/pts" "$ROOTFS/dev" "$ROOTFS/proc" "$ROOTFS/sys"; do
    if mountpoint -q "$mnt" 2>/dev/null; then
        umount -lf "$mnt"
    fi
done

echo "==> [4/8] Verifying Deepin DDE rootfs"
if [ ! -x "$ROOTFS/usr/bin/startdde" ] && [ ! -x "$ROOTFS/usr/bin/dde-session" ]; then
    echo "ERROR: Neither startdde nor dde-session found in installed rootfs!" >&2
    exit 1
fi
FOUND_DDE_DAEMON=0
for dde_bin in usr/lib/deepin-daemon/dde-session-daemon usr/libexec/deepin/dde-session-daemon; do
    if [ -x "$ROOTFS/$dde_bin" ]; then
        FOUND_DDE_DAEMON=1
    fi
done
if [ ! -x "$ROOTFS/usr/bin/dde-shell" ] || [ ! -x "$ROOTFS/usr/bin/kwin_x11" ]; then
    echo "ERROR: DDE X11 components missing (need dde-shell + kwin_x11 from dde-kwin)!" >&2
    exit 1
fi
if [ "${FOUND_DDE_DAEMON:-0}" != "1" ]; then
    echo "ERROR: dde-session-daemon (dde-daemon) not found in installed rootfs!" >&2
    exit 1
fi
if [ ! -x "$ROOTFS/usr/lib/deepin-daemon/dde-system-daemon" ]; then
    echo "ERROR: dde-system-daemon (dde-daemon) not found in installed rootfs!" >&2
    exit 1
fi
for dde_required in \
    usr/bin/dde-dconfig-daemon \
    usr/bin/dde-application-manager \
    usr/bin/deepin-service-manager \
    usr/lib/polkit-1/polkitd \
    usr/lib/polkit-1-dde/dde-polkit-agent; do
    if [ ! -x "$ROOTFS/$dde_required" ]; then
        echo "ERROR: required DDE component missing: $dde_required" >&2
        exit 1
    fi
done
for linker in "$LIB_SUBDIR/ld-linux-aarch64.so.1" "$LIB_SUBDIR/ld-linux-x86-64.so.2" "lib/$GNU_TRIPLET/ld-linux-aarch64.so.1" "lib64/ld-linux-x86-64.so.2"; do
    if [ -e "$ROOTFS/$linker" ]; then
        FOUND_LINKER=1
        break
    fi
done
if [ "${FOUND_LINKER:-0}" != "1" ]; then
    echo "ERROR: Missing dynamic linker for $GNU_TRIPLET in Deepin rootfs!" >&2
    exit 1
fi

echo "==> [5/8] Installing PocketLX session launcher, fontconfig, and fallback XFCE config"
mkdir -p "$ROOTFS/etc/fonts" "$ROOTFS/usr/local/bin"
install -m 0644 "$SHARED_DIR/fontconfig/local.conf" "$ROOTFS/etc/fonts/local.conf"
install -m 0755 "$SHARED_DIR/pocketlx-session-start" "$ROOTFS/usr/local/bin/pocketlx-session-start"
for xfce_base in "$ROOTFS/etc/xdg/xfce4" "$ROOTFS/root/.config/xfce4"; do
    mkdir -p "$xfce_base/xfconf/xfce-perchannel-xml" "$xfce_base/terminal"
    install -m 0644 "$SHARED_DIR/xfce4-config/xsettings.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xsettings.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfwm4.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfwm4.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfce4-panel.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-panel.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/xfce4-desktop.xml" "$xfce_base/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
    install -m 0644 "$SHARED_DIR/xfce4-config/terminalrc" "$xfce_base/terminal/terminalrc"
done
if [ -f "$REPO_ROOT/app/src/main/assets/wallpapers/pocketlx_wallpaper.jpg" ]; then
    mkdir -p "$ROOTFS/usr/share/backgrounds"
    install -m 0644 "$REPO_ROOT/app/src/main/assets/wallpapers/pocketlx_wallpaper.jpg" \
        "$ROOTFS/usr/share/backgrounds/pocketlx_wallpaper.jpg"
fi

cat > "$ROOTFS/etc/resolv.conf" <<'EOF'
nameserver 223.5.5.5
nameserver 8.8.8.8
nameserver 1.1.1.1
EOF
mkdir -p "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm" "$ROOTFS/run/dbus"
chmod 1777 "$ROOTFS/tmp" "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm"

echo "==> [6/8] Building guest-icd and guest-bridges"
if [ -d "$SHARED_DIR/guest-icd" ]; then
    ICD_CC="${CC:-gcc}"
    make -C "$SHARED_DIR/guest-icd" clean
    make -C "$SHARED_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" all
    make -C "$SHARED_DIR/guest-icd" CC="$ICD_CC" LIBDIR="/usr/lib/$GNU_TRIPLET" ICD_JSON="$VK_ICD_JSON" install DESTDIR="$ROOTFS"
    make -C "$SHARED_DIR/guest-icd" clean
    if [ ! -s "$ROOTFS/$LIB_SUBDIR/libvulkan_pocketlx.so" ] || \
       [ ! -s "$ROOTFS/usr/share/vulkan/icd.d/$VK_ICD_JSON" ]; then
        echo "ERROR: guest-icd artifacts missing after install!" >&2
        exit 1
    fi
else
    echo "ERROR: Shared guest-icd directory missing at $SHARED_DIR/guest-icd" >&2
    exit 1
fi

if [ -d "$SHARED_DIR/guest-bridges" ]; then
    BRIDGE_CC="${CC:-gcc}"
    make -C "$SHARED_DIR/guest-bridges" clean
    make -C "$SHARED_DIR/guest-bridges" CC="$BRIDGE_CC" all
    make -C "$SHARED_DIR/guest-bridges" CC="$BRIDGE_CC" install DESTDIR="$ROOTFS"
    make -C "$SHARED_DIR/guest-bridges" clean
    if [ ! -x "$ROOTFS/usr/local/bin/pocketlx-ime-bridge" ] || \
       [ ! -x "$ROOTFS/usr/local/bin/pocketlx-clip-bridge" ]; then
        echo "ERROR: guest-bridges artifacts missing after install!" >&2
        exit 1
    fi
else
    echo "ERROR: Shared guest-bridges directory missing at $SHARED_DIR/guest-bridges" >&2
    exit 1
fi

echo "==> [7/8] Cleaning host kernel/boot payloads and package caches"
rm -rf "$ROOTFS/boot" "$ROOTFS/lib/modules" "$ROOTFS/usr/lib/modules"
rm -rf "$ROOTFS/var/lib/apt/lists/"* "$ROOTFS/var/cache/apt/archives/"*.deb "$ROOTFS/var/cache/apt/archives/partial/"*
rm -rf "$ROOTFS/tmp/"* "$ROOTFS/var/tmp/"* "$ROOTFS/live" "$ROOTFS/casper"
mkdir -p "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm" "$ROOTFS/run/dbus"
chmod 1777 "$ROOTFS/tmp" "$ROOTFS/tmp/.X11-unix" "$ROOTFS/var/tmp" "$ROOTFS/dev/shm"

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
DDE_VER="$(chroot "$ROOTFS" dpkg-query -W -f='${Version}' dde-session 2>/dev/null || chroot "$ROOTFS" dpkg-query -W -f='${Version}' startdde 2>/dev/null || echo 'unknown')"

cat > "$MANIFEST_PATH" <<EOF
{
  "distro": "deepin",
  "codename": "$DEEPIN_APT_SUITE",
  "version": "$DEEPIN_VERSION",
  "arch": "$ARCH",
  "desktop": "dde",
  "apt_uri": "$CLEAN_URI",
  "archive": "$ARCHIVE_NAME",
  "sha256": "$SHA256_HEX",
  "size_bytes": $SIZE_BYTES,
  "built_at": "$BUILT_AT",
  "git_sha": "${GIT_SHA:-unknown}",
  "base_rootfs": "$DEEPIN_ROOTFS_URL",
  "base_rootfs_sha256": "$TARBALL_SHA256",
  "packages": {
    "dde_session": "$DDE_VER"
  }
}
EOF

echo "Deepin Golden rootfs build complete:"
ls -lh "$OUT_DIR"
