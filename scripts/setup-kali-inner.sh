#!/usr/bin/env bash
# Runs inside the Kali Linux proot guest to configure DNS, apt, and optional XFCE/VNC desktop.

set -euo pipefail

INSTALL_DESKTOP=0
INSTALL_TOOLS=0
for arg in "$@"; do
    case "$arg" in
        --desktop) INSTALL_DESKTOP=1 ;;
        --tools) INSTALL_TOOLS=1 ;;
    esac
done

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
cat > /etc/apt/apt.conf.d/99kalidroid-dpkg <<'EOF'
Dpkg::Options {
    "--force-confdef";
    "--force-confold";
};
EOF

# Prevent dpkg/apt service postinst scripts from hanging or failing in proot
mkdir -p /usr/sbin
cat > /usr/sbin/policy-rc.d <<'EOF'
#!/bin/sh
exit 101
EOF
chmod 755 /usr/sbin/policy-rc.d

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

mkdir -p /etc/profile.d /usr/local/bin
cat > /etc/profile.d/kalidroid-browser.sh <<'EOF'
export MOZ_FAKE_NO_SANDBOX=1
export MOZ_DISABLE_CONTENT_SANDBOX=1
export MOZ_DISABLE_GMP_SANDBOX=1
export MOZ_DISABLE_RDD_SANDBOX=1
export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1
export MOZ_DISABLE_UTILITY_SANDBOX=1
export ELECTRON_DISABLE_SANDBOX=1
export WINEPREFIX=/root/.wine
export WINEDEBUG=-all
EOF

cat > /usr/local/bin/pkexec <<'EOF'
#!/bin/sh
if [ "$(id -u)" = "0" ]; then
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --disable-internal-agent|--keep-cwd) shift ;;
            --user) shift 2 ;;
            --) shift; break ;;
            -*) shift ;;
            *) break ;;
        esac
    done
    if [ "$#" -gt 0 ]; then
        exec "$@"
    fi
fi
exec /usr/bin/pkexec "$@"
EOF
chmod 755 /usr/local/bin/pkexec

cat > /usr/local/bin/synaptic-pkexec <<'EOF'
#!/bin/sh
if [ -x /usr/bin/synaptic ]; then
    exec /usr/bin/synaptic "$@"
fi
exec /usr/sbin/synaptic "$@"
EOF
chmod 755 /usr/local/bin/synaptic-pkexec

cat > /usr/local/bin/kalidroid-run-exe <<'EOF'
#!/bin/sh
export HOME="${HOME:-/root}"
export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-/root/.wine}"
export WINEDEBUG="${WINEDEBUG:--all}"
TARGET="$1"
if [ -z "$TARGET" ]; then
    echo "Usage: kalidroid-run-exe <file.exe|file.msi>" >&2
    exit 1
fi
if ! command -v wine >/dev/null 2>&1; then
    if command -v zenity >/dev/null 2>&1; then
        zenity --info --title="Kalidroid" --text="Wine is not installed yet." 2>/dev/null || true
    fi
    exit 1
fi
if [ ! -f "$WINEPREFIX/.kalidroid_wow64_reg" ] && find /usr/lib -name 'libwow64fex.dll' 2>/dev/null | grep -q .; then
    mkdir -p "$WINEPREFIX"
    wineboot -u >/dev/null 2>&1 || true
    wine reg add 'HKLM\Software\Microsoft\Wow64\x86' /ve /t REG_SZ /d 'libwow64fex.dll' /f >/dev/null 2>&1 || true
    wine reg add 'HKLM\Software\Microsoft\Wow64\amd64' /ve /t REG_SZ /d 'wowbox64.dll' /f >/dev/null 2>&1 || true
    touch "$WINEPREFIX/.kalidroid_wow64_reg" 2>/dev/null || true
fi
case "$TARGET" in
    *.msi|*.MSI)
        exec wine msiexec /i "$TARGET"
        ;;
    *)
        exec wine "$TARGET"
        ;;
esac
EOF
chmod 755 /usr/local/bin/kalidroid-run-exe

cat > /usr/local/bin/kalidroid-browser <<'EOF'
#!/bin/sh
export HOME="${HOME:-/root}"
export DISPLAY="${DISPLAY:-:1}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-root}"
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null || true
export MOZ_FAKE_NO_SANDBOX=1
export MOZ_DISABLE_CONTENT_SANDBOX=1
export MOZ_DISABLE_GMP_SANDBOX=1
export MOZ_DISABLE_RDD_SANDBOX=1
export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1
export MOZ_DISABLE_UTILITY_SANDBOX=1
if [ -x /usr/bin/firefox-esr ]; then
    exec /usr/bin/firefox-esr "$@"
elif [ -x /usr/bin/firefox ]; then
    exec /usr/bin/firefox "$@"
elif [ -x /usr/bin/chromium ]; then
    exec /usr/bin/chromium --no-sandbox --disable-dev-shm-usage --disable-gpu "$@"
else
    echo "No browser installed in Kalidroid" >&2
    exit 1
fi
EOF
chmod 755 /usr/local/bin/kalidroid-browser

configure_browser() {
    if [ -x /usr/bin/firefox-esr ]; then
        for bname in firefox-esr firefox; do
            cat > "/usr/local/bin/$bname" <<'EOF'
#!/bin/sh
exec /usr/local/bin/kalidroid-browser "$@"
EOF
            chmod 755 "/usr/local/bin/$bname"
        done
    fi
    for pref_dir in /usr/lib/firefox-esr/browser/defaults/preferences /usr/lib/firefox-esr/defaults/pref; do
        if [ -d "$pref_dir" ]; then
            cat > "$pref_dir/99-kalidroid.js" <<'EOF'
pref("security.sandbox.content.level", 0);
pref("security.sandbox.gmp.level", 0);
pref("security.sandbox.rdd.level", 0);
pref("security.sandbox.socket.level", 0);
pref("media.rdd-process.enabled", false);
pref("gfx.webrender.software", true);
EOF
        fi
    done
    if command -v update-alternatives >/dev/null 2>&1; then
        update-alternatives --install /usr/bin/x-www-browser x-www-browser /usr/local/bin/kalidroid-browser 250 >/dev/null 2>&1 || true
        update-alternatives --set x-www-browser /usr/local/bin/kalidroid-browser >/dev/null 2>&1 || true
    fi
    mkdir -p /root/.local/share/xfce4/helpers /root/.config/xfce4
    cat > /root/.local/share/xfce4/helpers/custom-WebBrowser.desktop <<'EOF'
[Desktop Entry]
NoDisplay=true
Version=1.0
Encoding=UTF-8
Type=X-XFCE-Helper
X-XFCE-Category=WebBrowser
X-XFCE-CommandsWithParameter=/usr/local/bin/kalidroid-browser "%s"
Icon=firefox-esr
Name=Firefox ESR
X-XFCE-Commands=/usr/local/bin/kalidroid-browser
EOF
    if [ -f /root/.config/xfce4/helpers.rc ]; then
        grep -v '^WebBrowser=' /root/.config/xfce4/helpers.rc > /root/.config/xfce4/helpers.rc.tmp || true
        mv /root/.config/xfce4/helpers.rc.tmp /root/.config/xfce4/helpers.rc
    fi
    printf 'WebBrowser=custom-WebBrowser\n' >> /root/.config/xfce4/helpers.rc
    cat > /root/.config/mimeapps.list <<'EOF'
[Default Applications]
text/html=firefox-esr.desktop
application/xhtml+xml=firefox-esr.desktop
x-scheme-handler/http=firefox-esr.desktop
x-scheme-handler/https=firefox-esr.desktop
x-scheme-handler/about=firefox-esr.desktop
x-scheme-handler/unknown=firefox-esr.desktop
application/vnd.debian.binary-package=gdebi.desktop
application/x-deb=gdebi.desktop
application/x-ms-dos-executable=kalidroid-exe.desktop
application/x-msdownload=kalidroid-exe.desktop
application/x-msi=kalidroid-exe.desktop
application/x-dosexec=kalidroid-exe.desktop
EOF
}

if [ "$INSTALL_DESKTOP" -eq 1 ]; then
    echo "[kalidroid-inner] Updating apt package index..."
    apt-get update -y
    echo "[kalidroid-inner] Installing XFCE4, TigerVNC, noVNC, Firefox ESR, and Fastfetch..."
    apt-get install -y -f -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
        kali-themes \
        kali-defaults-desktop \
        kali-menu \
        xfce4 \
        xfce4-terminal \
        xfce4-whiskermenu-plugin \
        xfce4-cpugraph-plugin \
        xfce4-genmon-plugin \
        xfce4-notifyd \
        dbus-x11 \
        tigervnc-standalone-server \
        tigervnc-common \
        novnc \
        websockify \
        x11-xserver-utils \
        firefox-esr \
        xdg-utils \
        libnotify-bin \
        gdebi \
        synaptic \
        file-roller \
        thunar-archive-plugin \
        zenity \
        libgl1-mesa-dri \
        mesa-utils \
        fastfetch \
        htop \
        git \
        curl \
        wget \
        tmux \
        zsh
    configure_browser
    echo "[kalidroid-inner] Desktop, Firefox ESR, and Fastfetch ready."
fi

if [ "$INSTALL_TOOLS" -eq 1 ]; then
    echo "[kalidroid-inner] Installing Kali default tools (kali-linux-default) and fastfetch..."
    if command -v debconf-set-selections >/dev/null 2>&1; then
        printf 'wireshark-common wireshark-common/install-setuid boolean false\n' | debconf-set-selections || true
        printf 'kismet-capture-common kismet-capture-common/install-users string\n' | debconf-set-selections || true
        printf 'macchanger macchanger/automatically_run boolean false\n' | debconf-set-selections || true
        printf 'sslh sslh/inetd_or_standalone select standalone\n' | debconf-set-selections || true
    fi
    apt-get update -y
    apt-get install -y -f -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
        kali-linux-default \
        wine \
        wine64 \
        fonts-wine \
        cabextract \
        box64 \
        fastfetch \
        firefox-esr \
        xdg-utils
    configure_browser
    mkdir -p /var/lib/kalidroid
    touch /var/lib/kalidroid/kali_default_v1.done
    echo "[kalidroid-inner] Kali tools installation complete."
fi
