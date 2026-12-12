#!/usr/bin/env bash
# Kalidroid Installer - Downloads, verifies, and installs real Kali Linux ARM64 (proot)

set -euo pipefail

VARIANT="${KALIDROID_VARIANT:-full}"
KALIDROID_HOME="${KALIDROID_HOME:-$HOME/.kalidroid}"
KALIDROID_ROOT="${KALIDROID_ROOT:-$KALIDROID_HOME/kali-arm64}"
CACHE_DIR="${KALIDROID_CACHE:-$KALIDROID_HOME/cache}"
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

BASE_URL="https://kali.download/nethunter-images/current/rootfs"

usage() {
    cat <<'EOF'
Kalidroid Installer

Usage:
  ./install.sh [--variant full|nano|minimal] [--with-desktop] [--skip-pkg]

Options:
  --variant <name>   Kali ARM64 rootfs variant: full (default), nano, or minimal
  --with-desktop     Also verify/install XFCE4 + TigerVNC + noVNC inside Kali
  --skip-pkg         Do not run pkg install for host dependencies
EOF
}

WITH_DESKTOP=0
SKIP_PKG=0

while [ "$#" -gt 0 ]; do
    case "$1" in
        --variant)
            VARIANT="${2:-}"
            shift 2
            ;;
        --with-desktop)
            WITH_DESKTOP=1
            shift
            ;;
        --skip-pkg)
            SKIP_PKG=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage
            exit 1
            ;;
    esac
done

case "$VARIANT" in
    full|nano|minimal) ;;
    *)
        echo "Invalid variant: $VARIANT (expected full, nano, or minimal)" >&2
        exit 1
        ;;
esac

ARCH="$(uname -m)"
if [ "$ARCH" != "aarch64" ] && [ "$ARCH" != "arm64" ]; then
    echo "[kalidroid] Unsupported architecture: $ARCH (expected aarch64/arm64)" >&2
    exit 1
fi

if [ "$SKIP_PKG" -eq 0 ] && command -v pkg >/dev/null 2>&1; then
    echo "[kalidroid] Installing host prerequisites (proot, curl, tar, xz-utils, ttyd)..."
    pkg install -y proot curl tar xz-utils ttyd
fi

TARBALL="kali-nethunter-rootfs-${VARIANT}-arm64.tar.xz"
mkdir -p "$CACHE_DIR" "$KALIDROID_HOME"

echo "[kalidroid] Fetching SHA256SUMS..."
curl -fsSL "$BASE_URL/SHA256SUMS" -o "$CACHE_DIR/SHA256SUMS"

if [ ! -f "$CACHE_DIR/$TARBALL" ] || ! (cd "$CACHE_DIR" && grep " $TARBALL\$" SHA256SUMS | sha256sum -c - >/dev/null 2>&1); then
    echo "[kalidroid] Downloading $TARBALL from $BASE_URL..."
    curl -fLC - -o "$CACHE_DIR/$TARBALL" "$BASE_URL/$TARBALL"
    echo "[kalidroid] Verifying SHA256 checksum..."
    (cd "$CACHE_DIR" && grep " $TARBALL\$" SHA256SUMS | sha256sum -c -)
else
    echo "[kalidroid] Using verified cached archive: $CACHE_DIR/$TARBALL"
fi

if [ ! -f "$KALIDROID_ROOT/.kalidroid_extracted" ] || [ ! -d "$KALIDROID_ROOT/etc" ]; then
    echo "[kalidroid] Extracting Kali Linux ARM64 rootfs to $KALIDROID_ROOT (this may take a few minutes)..."
    rm -rf "$KALIDROID_ROOT"
    mkdir -p "$KALIDROID_ROOT"
    unset LD_PRELOAD
    xz -dc -T1 --memlimit-decompress=128MiB "$CACHE_DIR/$TARBALL" | \
        nice -n 19 proot --link2symlink tar -xf - -C "$KALIDROID_ROOT" \
        --exclude='dev/*' --exclude='./dev/*' --exclude='kali-arm64/dev/*' \
        --checkpoint=10000 --checkpoint-action=echo="[kalidroid] Extracted %u tar blocks..." || true

    # Normalize if the archive contained a single top-level directory (e.g. kali-arm64/)
    if [ ! -d "$KALIDROID_ROOT/etc" ]; then
        top_dir="$(find "$KALIDROID_ROOT" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
        if [ -n "$top_dir" ] && [ -d "$top_dir/etc" ]; then
            shopt -s dotglob nullglob
            mv "$top_dir"/* "$KALIDROID_ROOT"/
            shopt -u dotglob nullglob
            rmdir "$top_dir" 2>/dev/null || true
        fi
    fi

    [ -d "$KALIDROID_ROOT/etc" ] || {
        echo "[kalidroid] ERROR: Extraction failed (/etc not found in $KALIDROID_ROOT)" >&2
        exit 1
    }
    touch "$KALIDROID_ROOT/.kalidroid_extracted"
else
    echo "[kalidroid] Existing Kali rootfs detected at $KALIDROID_ROOT; skipping extraction."
fi

chmod +x "$REPO_DIR/bin/kalidroid" "$REPO_DIR/scripts/setup-kali-inner.sh"
if [ -n "${PREFIX:-}" ] && [ -d "$PREFIX/bin" ]; then
    ln -sf "$REPO_DIR/bin/kalidroid" "$PREFIX/bin/kalidroid"
    echo "[kalidroid] Installed launcher to $PREFIX/bin/kalidroid"
fi

echo "[kalidroid] Configuring Kali Linux guest environment..."
if [ "$WITH_DESKTOP" -eq 1 ]; then
    "$REPO_DIR/bin/kalidroid" exec /bin/bash /opt/kalidroid/scripts/setup-kali-inner.sh --desktop
else
    "$REPO_DIR/bin/kalidroid" exec /bin/bash /opt/kalidroid/scripts/setup-kali-inner.sh
fi

echo ""
echo "[kalidroid] Setup complete!"
echo "  Run CLI shell:      kalidroid"
echo "  Start XFCE + noVNC: kalidroid vnc start"
echo "  Start Web Terminal: kalidroid web start"
echo "  Show status/info:   kalidroid info"
