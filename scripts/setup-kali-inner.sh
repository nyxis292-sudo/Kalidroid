#!/usr/bin/env bash
# Runs inside the Kali Linux proot guest to configure DNS, apt, and optional XFCE/VNC desktop.

set -euo pipefail

INSTALL_DESKTOP=0
if [ "${1:-}" = "--desktop" ]; then
    INSTALL_DESKTOP=1
fi

export DEBIAN_FRONTEND=noninteractive

# Fix DNS (Kali rootfs sometimes ships a broken symlink to /run/systemd/resolve/stub-resolv.conf)
rm -f /etc/resolv.conf
cat > /etc/resolv.conf <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF

if ! grep -q "localhost" /etc/hosts 2>/dev/null; then
    cat > /etc/hosts <<'EOF'
127.0.0.1 localhost kali
::1       localhost ip6-localhost ip6-loopback
EOF
fi

# Prevent apt from dropping privileges to _apt inside proot (which lacks setgroups)
mkdir -p /etc/apt/apt.conf.d
cat > /etc/apt/apt.conf.d/99kalidroid-proot <<'EOF'
APT::Sandbox::User "root";
EOF

# Ensure groups for Android/Termux sockets if needed
groupadd -g 3003 inet 2>/dev/null || true

# Help glycin / gdk-pixbuf detect that user-namespace sandboxing is unavailable in proot
if [ -x /usr/bin/bwrap ] && [ ! -e /usr/local/bin/bwrap ]; then
    mkdir -p /usr/local/bin
    cat > /usr/local/bin/bwrap <<'EOF'
#!/bin/sh
if [ ! -r /proc/sys/kernel/overflowuid ]; then
    echo "bwrap: No permissions to create a new namespace" >&2
    exit 1
fi
exec /usr/bin/bwrap "$@"
EOF
    chmod 755 /usr/local/bin/bwrap
fi

if [ "$INSTALL_DESKTOP" -eq 1 ]; then
    echo "[kalidroid-inner] Updating apt package index..."
    apt-get update -y
    echo "[kalidroid-inner] Ensuring XFCE4, TigerVNC, DBus, and noVNC are installed..."
    apt-get install -y --no-install-recommends \
        xfce4 \
        xfce4-terminal \
        dbus-x11 \
        tigervnc-standalone-server \
        tigervnc-common \
        novnc \
        websockify \
        x11-xserver-utils
    echo "[kalidroid-inner] Desktop & VNC dependencies ready."
fi
