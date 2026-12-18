package com.kalidroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

data class DesktopState(
    val ready: Boolean = false
)

class KaliForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): KaliForegroundService = this@KaliForegroundService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var kaliEnv: KaliEnv
        private set

    private var vncProcess: Process? = null
    private var vncProxy: VncWebSocketProxy? = null
    private val desktopLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var bootRunning = false

    @Volatile
    private var toolsInstallRunning = false

    @Volatile
    private var lastGeometry = "720x1560"

    @Volatile
    private var lastDpi = 56

    private var watchdogJob: kotlinx.coroutines.Job? = null
    private var toolsInstallJob: kotlinx.coroutines.Job? = null

    private val _state = MutableStateFlow(DesktopState(ready = false))
    val state: StateFlow<DesktopState> = _state

    override fun onCreate() {
        super.onCreate()
        kaliEnv = KaliEnv(applicationContext)
        acquireLocks()
        startForegroundCompat("Kalidroid")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopDesktopInternal()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null && !bootRunning && !isVncAlive() && kaliEnv.isInstalled() && kaliEnv.hasDesktopPackages()) {
            startAll(lastGeometry, lastDpi)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        watchdogJob?.cancel()
        toolsInstallJob?.cancel()
        stopDesktopInternal()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kalidroid:service")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "kalidroid:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    @Synchronized
    fun startAll(geometry: String, dpi: Int = 56) {
        lastGeometry = geometry
        lastDpi = dpi
        if (isVncAlive()) {
            _state.value = DesktopState(ready = true)
            startWatchdog()
            return
        }
        if (bootRunning) return
        bootRunning = true
        _state.value = DesktopState(ready = false)

        scope.launch {
            try {
                if (!kaliEnv.isInstalled()) {
                    kaliEnv.extractEmbeddedRootfs { _, _ -> }
                } else {
                    kaliEnv.configureGuestDefaults()
                    kaliEnv.verifyProot()
                }

                if (!kaliEnv.hasDesktopPackages()) {
                    updateNotification("Đang cài đặt Desktop, Firefox, App Store & Fastfetch...")
                    val installCmd = """
                        export DEBIAN_FRONTEND=noninteractive
                        mkdir -p /var/lib/kalidroid
                        rm -f /var/lib/dpkg/lock* /var/cache/apt/archives/lock /var/lib/apt/lists/lock
                        dpkg --force-confdef --force-confold --configure -a || true
                        apt-get update -y -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30
                        apt-get install -y -f -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
                            kali-themes kali-defaults-desktop kali-menu xfce4 xfce4-terminal \
                            xfce4-whiskermenu-plugin xfce4-cpugraph-plugin xfce4-genmon-plugin \
                            xfce4-notifyd dbus-x11 tigervnc-standalone-server tigervnc-common \
                            novnc websockify x11-xserver-utils \
                            firefox-esr xdg-utils libnotify-bin \
                            gdebi synaptic file-roller thunar-archive-plugin zenity \
                            libgl1-mesa-dri mesa-utils \
                            fastfetch htop git curl wget nano vim tmux zsh zsh-autosuggestions zsh-syntax-highlighting \
                            net-tools iputils-ping dnsutils unzip p7zip-full python3 python3-pip \
                            tree jq lsof procps ca-certificates
                        touch /var/lib/kalidroid/base_tools_v3.done
                    """.trimIndent()
                    val (rc, out) = runGuestSync(installCmd, File(kaliEnv.logDir, "install_desktop.log"))
                    kaliEnv.configureGuestDefaults()
                    if (rc != 0 || !kaliEnv.hasDesktopPackages()) {
                        val tail = out.lines().takeLast(8).joinToString("\n")
                        throw IllegalStateException("Cài Desktop thất bại (exit=$rc):\n$tail")
                    }
                }

                startDesktopInternal(geometry, dpi)
                if (!isVncAlive() || !isVncPortListening(1500)) {
                    val vncLog = runCatching { File(kaliEnv.logDir, "vnc.log").readText().lines().takeLast(8).joinToString("\n") }.getOrDefault("")
                    throw IllegalStateException("VNC không chạy được:\n$vncLog".trim())
                }
                _state.value = DesktopState(ready = true)
                updateNotification("Kalidroid")
                startWatchdog()
                startToolsInstallIfNeeded()
            } catch (t: Throwable) {
                runCatching {
                    kaliEnv.ensureRuntimeDirs()
                    File(kaliEnv.logDir, "boot_error.log").writeText(t.stackTraceToString())
                }
                _state.value = DesktopState(ready = false)
            } finally {
                bootRunning = false
            }
        }
    }

    fun ensureAlive(geometry: String) {
        lastGeometry = geometry
        if (isVncAlive()) {
            _state.value = DesktopState(ready = true)
            return
        }
        if (!bootRunning && kaliEnv.isInstalled() && kaliEnv.hasDesktopPackages()) {
            startAll(geometry, lastDpi)
        }
    }

    private fun startToolsInstallIfNeeded() {
        if (toolsInstallRunning || (kaliEnv.hasDesktopApps() && kaliEnv.hasKaliDefaultTools() && kaliEnv.hasKaliEverything())) return
        toolsInstallRunning = true
        toolsInstallJob?.cancel()
        toolsInstallJob = scope.launch {
            try {
                if (!kaliEnv.hasDesktopApps()) {
                    updateNotification("Đang cài Kali Desktop XFCE, Wine, Box64 & Discord...")
                    val appsCmd = """
                        set -o pipefail
                        export DEBIAN_FRONTEND=noninteractive
                        mkdir -p /var/lib/kalidroid /var/log /etc/initramfs-tools
                        printf 'update_initramfs=no\nbackup_initramfs=no\n' > /etc/initramfs-tools/update-initramfs.conf
                        {
                            rm -f /var/lib/dpkg/lock* /var/cache/apt/archives/lock /var/lib/apt/lists/lock
                            if command -v debconf-set-selections >/dev/null 2>&1; then
                                printf 'lightdm shared/default-x-display-manager select lightdm\n' | debconf-set-selections || true
                            fi
                            dpkg --force-confdef --force-confold --configure -a || true
                            apt-get update -y -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30
                            apt-get install -y -f -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
                                kali-desktop-xfce wine wine64 fonts-wine cabextract box64

                            # Install Hangover WoW64 DLLs so Wine 11 ARM64 can run x86/x86_64 Windows .exe apps
                            WINE_DLL_DIR="${'$'}(find /usr/lib -type d -name 'aarch64-windows' 2>/dev/null | head -n 1)"
                            if [ -n "${'$'}WINE_DLL_DIR" ]; then
                                DLL_URL="${'$'}(python3 -c '
import json, urllib.request
try:
    data = json.loads(urllib.request.urlopen("https://api.github.com/repos/AndreRH/hangover/releases/latest", timeout=15).read())
    for a in data.get("assets", []):
        if a.get("name", "").endswith("_dlls.tar"):
            print(a["browser_download_url"])
            break
except Exception:
    pass
' 2>/dev/null)"
                                [ -n "${'$'}DLL_URL" ] || DLL_URL="https://github.com/AndreRH/hangover/releases/download/hangover-11.16/hangover_11.16_dlls.tar"
                                if curl -fsSL --connect-timeout 15 --max-time 300 "${'$'}DLL_URL" -o /tmp/hangover_dlls.tar; then
                                    tar -xf /tmp/hangover_dlls.tar -C "${'$'}WINE_DLL_DIR" libarm64ecfex.dll libwow64fex.dll wowbox64.dll 2>/dev/null || true
                                    rm -f /tmp/hangover_dlls.tar
                                fi
                            fi

                            # Install Vesktop (native ARM64 Discord client)
                            VESKTOP_URL="${'$'}(python3 -c '
import json, urllib.request
try:
    data = json.loads(urllib.request.urlopen("https://api.github.com/repos/Vencord/Vesktop/releases/latest", timeout=15).read())
    for a in data.get("assets", []):
        if a.get("name", "").endswith("_arm64.deb"):
            print(a["browser_download_url"])
            break
except Exception:
    pass
' 2>/dev/null)"
                            if [ -n "${'$'}VESKTOP_URL" ] && curl -fsSL --connect-timeout 15 --max-time 300 "${'$'}VESKTOP_URL" -o /tmp/vesktop.deb; then
                                apt-get install -y -f -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" /tmp/vesktop.deb || true
                                rm -f /tmp/vesktop.deb
                            fi

                            apt-get clean
                            touch /var/lib/kalidroid/desktop_apps_v2.done
                        } 2>&1 | tee /var/log/kalidroid-apps.log
                    """.trimIndent()
                    val (rcApps, _) = runGuestSync(appsCmd, File(kaliEnv.logDir, "install_apps.log"))
                    if (rcApps == 0 && kaliEnv.hasDesktopApps()) {
                        runCatching {
                            runGuestSync("DISPLAY=:1 notify-send 'Kalidroid' 'Đã cài xong Kali Desktop XFCE, Wine, Box64 & Discord!' >/dev/null 2>&1 || true")
                        }
                    }
                }

                if (!kaliEnv.hasKaliDefaultTools()) {
                    updateNotification("Đang cài đặt kali-linux-default...")
                    val defaultCmd = """
                        set -o pipefail
                        export DEBIAN_FRONTEND=noninteractive
                        mkdir -p /var/lib/kalidroid /var/log /etc/initramfs-tools
                        printf 'update_initramfs=no\nbackup_initramfs=no\n' > /etc/initramfs-tools/update-initramfs.conf
                        {
                            rm -f /var/lib/dpkg/lock* /var/cache/apt/archives/lock /var/lib/apt/lists/lock
                            if command -v debconf-set-selections >/dev/null 2>&1; then
                                printf 'wireshark-common wireshark-common/install-setuid boolean false\n' | debconf-set-selections || true
                                printf 'kismet-capture-common kismet-capture-common/install-users string\n' | debconf-set-selections || true
                                printf 'macchanger macchanger/automatically_run boolean false\n' | debconf-set-selections || true
                                printf 'sslh sslh/inetd_or_standalone select standalone\n' | debconf-set-selections || true
                            fi
                            dpkg --force-confdef --force-confold --configure -a || true
                            apt-get update -y -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30
                            apt-get install -y -f -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
                                kali-linux-default
                            apt-get clean
                            touch /var/lib/kalidroid/kali_default_v1.done
                        } 2>&1 | tee /var/log/kalidroid-tools.log
                    """.trimIndent()
                    runGuestSync(defaultCmd, File(kaliEnv.logDir, "install_tools.log"))
                }

                if (!kaliEnv.hasKaliEverything()) {
                    updateNotification("Đang cài toàn bộ công cụ Kali (kali-linux-everything)...")
                    val everythingCmd = """
                        set -o pipefail
                        export DEBIAN_FRONTEND=noninteractive
                        mkdir -p /var/lib/kalidroid /var/log /etc/initramfs-tools
                        printf 'update_initramfs=no\nbackup_initramfs=no\n' > /etc/initramfs-tools/update-initramfs.conf
                        {
                            rm -f /var/lib/dpkg/lock* /var/cache/apt/archives/lock /var/lib/apt/lists/lock
                            if command -v debconf-set-selections >/dev/null 2>&1; then
                                printf 'wireshark-common wireshark-common/install-setuid boolean false\n' | debconf-set-selections || true
                                printf 'kismet-capture-common kismet-capture-common/install-users string\n' | debconf-set-selections || true
                                printf 'macchanger macchanger/automatically_run boolean false\n' | debconf-set-selections || true
                                printf 'sslh sslh/inetd_or_standalone select standalone\n' | debconf-set-selections || true
                                printf 'lightdm shared/default-x-display-manager select lightdm\n' | debconf-set-selections || true
                            fi
                            dpkg --force-confdef --force-confold --configure -a || true
                            apt-get update -y -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30
                            apt-get install -y -f -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
                                kali-linux-large
                            apt-get clean
                            apt-get install -y -f -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" \
                                kali-linux-everything
                            apt-get clean
                            touch /var/lib/kalidroid/kali_everything_v1.done
                        } 2>&1 | tee -a /var/log/kalidroid-tools.log
                    """.trimIndent()
                    val (rcAll, _) = runGuestSync(everythingCmd, File(kaliEnv.logDir, "install_everything.log"))
                    if (rcAll == 0 && kaliEnv.hasKaliEverything()) {
                        updateNotification("Kalidroid — Đã cài đủ toàn bộ Kali Linux")
                        runCatching {
                            runGuestSync("DISPLAY=:1 notify-send 'Kalidroid' 'Đã cài đặt xong toàn bộ tính năng & công cụ Kali Linux (kali-linux-everything)!' >/dev/null 2>&1 || true")
                        }
                    } else {
                        updateNotification("Kalidroid — Cài kali-linux-everything bị gián đoạn, sẽ thử lại")
                    }
                } else if (kaliEnv.hasDesktopApps() && kaliEnv.hasKaliDefaultTools()) {
                    updateNotification("Kalidroid")
                }
            } catch (_: Throwable) {
                updateNotification("Kalidroid")
            } finally {
                toolsInstallRunning = false
            }
        }
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            var probeTick = 0
            var portFailCount = 0
            while (true) {
                kotlinx.coroutines.delay(5000)
                if (bootRunning || !kaliEnv.hasDesktopPackages()) {
                    portFailCount = 0
                    continue
                }
                val procAlive = vncProcess?.isAlive == true
                val proxyAlive = vncProxy?.isRunning() == true
                when {
                    !procAlive -> {
                        portFailCount = 0
                        runCatching {
                            startDesktopInternal(lastGeometry, lastDpi)
                            if (isVncAlive()) {
                                _state.value = DesktopState(ready = true)
                            }
                        }
                    }
                    !proxyAlive -> {
                        portFailCount = 0
                        runCatching {
                            restartProxyOnly()
                            if (isVncAlive()) {
                                _state.value = DesktopState(ready = true)
                            }
                        }
                    }
                    else -> {
                        probeTick++
                        if (probeTick >= 6 || portFailCount > 0) {
                            probeTick = 0
                            if (isVncPortListening(1500)) {
                                portFailCount = 0
                            } else {
                                portFailCount++
                                if (portFailCount >= 3) {
                                    portFailCount = 0
                                    runCatching {
                                        startDesktopInternal(lastGeometry, lastDpi)
                                        if (isVncAlive()) {
                                            _state.value = DesktopState(ready = true)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun isVncAlive(): Boolean {
        return vncProcess?.isAlive == true && vncProxy?.isRunning() == true
    }

    private fun isVncPortListening(timeoutMs: Int = 1500): Boolean {
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 5901), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun restartProxyOnly() {
        synchronized(desktopLock) {
            if (vncProcess?.isAlive != true || vncProxy?.isRunning() == true) return
            runCatching { vncProxy?.stop() }
            vncProxy = VncWebSocketProxy(
                webRoot = File(kaliEnv.rootDir, "usr/share/novnc"),
                listenPort = 6080,
                vncHost = "127.0.0.1",
                vncPort = 5901
            ).apply { start() }
        }
    }

    private fun startDesktopInternal(geometry: String, dpi: Int) {
        synchronized(desktopLock) {
            stopDesktopInternal()
            kaliEnv.configureGuestDefaults()

            val prepScript = """
            set -e
            mkdir -p /root/.config/tigervnc /root/.config/xfce4/xfconf/xfce-perchannel-xml /root/.config/autostart
            for s in xfce4-screensaver.desktop xfce4-power-manager.desktop light-locker.desktop \
                     nm-applet.desktop xiccd.desktop polkit-mate-authentication-agent-1.desktop \
                     at-spi-dbus-bus.desktop blueman.desktop pulseaudio.desktop \
                     pipewire.desktop pipewire-pulse.desktop wireplumber.desktop \
                     gnome-keyring-pkcs11.desktop gnome-keyring-secrets.desktop gnome-keyring-ssh.desktop \
                     print-applet.desktop update-notifier.desktop; do
                printf '[Desktop Entry]\nHidden=true\n' > "/root/.config/autostart/${'$'}s"
            done
            rm -rf /root/.vnc
            ln -sfn .config/tigervnc /root/.vnc
            if [ -d /etc/skel/.config/xfce4 ] && [ ! -f /root/.config/xfce4/.kalidroid_kali_theme ]; then
                rm -rf /root/.config/xfce4
                cp -a /etc/skel/.config/xfce4 /root/.config/xfce4
                mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml
                touch /root/.config/xfce4/.kalidroid_kali_theme
            fi
            if [ ! -f /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml ] && [ -f /etc/xdg/xfce4/panel/default.xml ]; then
                cp /etc/xdg/xfce4/panel/default.xml /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml
            fi
            if command -v python3 >/dev/null 2>&1 && [ -f /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml ]; then
                python3 - <<'PY'
import glob, os, xml.etree.ElementTree as ET
panel_xml = "/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml"
builtins = {"separator","showdesktop","directorymenu","launcher","pager","tasklist","systray","clock","actions","windowmenu"}
installed = set(builtins)
for p in glob.glob("/usr/share/xfce4/panel/plugins/*.desktop"):
    installed.add(os.path.basename(p)[:-8])
for p in glob.glob("/usr/lib/*/xfce4/panel/plugins/*.so"):
    n = os.path.basename(p)
    if n.startswith("lib"): n = n[3:]
    if n.endswith(".so"): n = n[:-3]
    installed.add(n)
try:
    tree = ET.parse(panel_xml)
    root = tree.getroot()
    plugins_prop = None
    for prop in root.findall("property"):
        if prop.attrib.get("name") == "plugins":
            plugins_prop = prop
            break
    missing_ids = set()
    if plugins_prop is not None:
        for prop in list(plugins_prop.findall("property")):
            pname = prop.attrib.get("name", "")
            if pname.startswith("plugin-"):
                pval = prop.attrib.get("value", "")
                if pval and pval not in installed:
                    try:
                        missing_ids.add(str(int(pname.split("-", 1)[1])))
                    except Exception:
                        pass
                    plugins_prop.remove(prop)
    if missing_ids:
        for panels in root.findall(".//property[@name='plugin-ids']"):
            for v in list(panels.findall("value")):
                if v.attrib.get("value") in missing_ids:
                    panels.remove(v)
        tree.write(panel_xml, encoding="utf-8", xml_declaration=True)
except Exception:
    pass
PY
            fi
            cat > /root/.config/tigervnc/xstartup <<'XEOF'
#!/bin/sh
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
export XDG_RUNTIME_DIR=/tmp/runtime-root
mkdir -p ${'$'}XDG_RUNTIME_DIR
chmod 700 ${'$'}XDG_RUNTIME_DIR
export MOZ_FAKE_NO_SANDBOX=1
export MOZ_DISABLE_CONTENT_SANDBOX=1
export MOZ_DISABLE_GMP_SANDBOX=1
export MOZ_DISABLE_RDD_SANDBOX=1
export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1
export MOZ_DISABLE_UTILITY_SANDBOX=1
export ELECTRON_DISABLE_SANDBOX=1
export WINEPREFIX=/root/.wine
export WINEDEBUG=-all
if command -v dbus-launch >/dev/null 2>&1; then
    eval ${'$'}(dbus-launch --sh-syntax)
fi
xset s off -dpms s noblank >/dev/null 2>&1 || true
(sleep 5 && DISPLAY=:1 xset s off -dpms s noblank >/dev/null 2>&1 || true) &
exec startxfce4
XEOF
            chmod +x /root/.config/tigervnc/xstartup

            # Configure Firefox ESR for Android proot & register as XFCE default WebBrowser
            for pref_dir in /usr/lib/firefox-esr/browser/defaults/preferences /usr/lib/firefox-esr/defaults/pref; do
                if [ -d "${'$'}pref_dir" ]; then
                    cat > "${'$'}pref_dir/99-kalidroid.js" <<'FEOF'
pref("security.sandbox.content.level", 0);
pref("security.sandbox.gmp.level", 0);
pref("security.sandbox.rdd.level", 0);
pref("security.sandbox.socket.level", 0);
pref("media.rdd-process.enabled", false);
pref("gfx.webrender.software", true);
FEOF
                fi
            done
            if command -v update-alternatives >/dev/null 2>&1 && [ -x /usr/local/bin/kalidroid-browser ]; then
                update-alternatives --install /usr/bin/x-www-browser x-www-browser /usr/local/bin/kalidroid-browser 250 >/dev/null 2>&1 || true
                update-alternatives --set x-www-browser /usr/local/bin/kalidroid-browser >/dev/null 2>&1 || true
            fi
            mkdir -p /root/.local/share/xfce4/helpers /root/.config/xfce4
            cat > /root/.local/share/xfce4/helpers/custom-WebBrowser.desktop <<'BEOF'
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
BEOF
            if [ -f /root/.config/xfce4/helpers.rc ]; then
                grep -v '^WebBrowser=' /root/.config/xfce4/helpers.rc > /root/.config/xfce4/helpers.rc.tmp || true
                mv /root/.config/xfce4/helpers.rc.tmp /root/.config/xfce4/helpers.rc
            fi
            printf 'WebBrowser=custom-WebBrowser\n' >> /root/.config/xfce4/helpers.rc
            cat > /root/.config/mimeapps.list <<'MEOF'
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
MEOF
            mkdir -p /root/.local/share/applications
            cat > /root/.local/share/applications/synaptic.desktop <<'SEOF'
[Desktop Entry]
Name=Synaptic Package Manager
GenericName=Package Manager
Comment=Install, remove and upgrade software packages
Exec=/usr/local/bin/synaptic-pkexec
Icon=synaptic
Terminal=false
Type=Application
Categories=PackageManager;GTK;System;Settings;
SEOF
            cat > /root/.local/share/applications/gdebi.desktop <<'GEOF'
[Desktop Entry]
Name=GDebi Package Installer
GenericName=Package Installer
Comment=Install and view software packages (.deb)
Exec=/usr/bin/gdebi-gtk %f
Icon=gdebi
Terminal=false
Type=Application
Categories=System;
MimeType=application/vnd.debian.binary-package;application/x-deb;
GEOF
            cat > /root/.local/share/applications/kalidroid-exe.desktop <<'EEOF'
[Desktop Entry]
Name=Run Windows App (Wine)
Comment=Execute .exe or .msi files with Wine
Exec=/usr/local/bin/kalidroid-run-exe %f
Icon=wine
Terminal=false
Type=Application
NoDisplay=true
MimeType=application/x-ms-dos-executable;application/x-msdownload;application/x-msi;application/x-dosexec;
EEOF
            if [ -x /usr/bin/vesktop ] || [ -x /opt/Vesktop/vesktop ]; then
                rm -f /root/.local/share/applications/discord-web.desktop
                cat > /root/.local/share/applications/vesktop.desktop <<'VEOF'
[Desktop Entry]
Name=Discord (Vesktop)
Comment=Discord client for Linux ARM64
Exec=/usr/local/bin/vesktop %U
Icon=vesktop
Terminal=false
Type=Application
Categories=Network;InstantMessaging;Chat;
VEOF
            else
                cat > /root/.local/share/applications/discord-web.desktop <<'DEOF'
[Desktop Entry]
Name=Discord (Web)
Comment=Open Discord in Firefox ESR
Exec=/usr/local/bin/kalidroid-browser https://discord.com/app
Icon=web-browser
Terminal=false
Type=Application
Categories=Network;InstantMessaging;Chat;
DEOF
            fi
            if command -v update-desktop-database >/dev/null 2>&1; then
                update-desktop-database /root/.local/share/applications >/dev/null 2>&1 || true
            fi
            if [ -f /etc/skel/.zshrc ] && [ ! -f /root/.zshrc ]; then
                cp /etc/skel/.zshrc /root/.zshrc
            fi
            if [ -x /usr/bin/zsh ]; then
                chsh -s /usr/bin/zsh root >/dev/null 2>&1 || true
            fi
            if [ -d /usr/share/novnc ]; then
                cat > /usr/share/novnc/kalidroid.html <<'HEOF'
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<title>Kalidroid</title>
<style>
  html, body, #screen, #screen > div { margin: 0; padding: 0; width: 100%; height: 100%; background: #000000 !important; overflow: hidden; touch-action: none; }
  #kbd { position: fixed; left: -9999px; top: 0; opacity: 0; width: 1px; height: 1px; pointer-events: none; }
</style>
</head>
<body>
<input id="kbd" type="text" disabled tabindex="-1" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
<div id="screen"></div>
<script type="module">
  import RFB from './core/rfb.js';
  const screen = document.getElementById('screen');
  const kbd = document.getElementById('kbd');
  let rfb = null;
  let curX = 200;
  let curY = 200;

  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }

  function canvasRect() {
    const c = rfb && rfb._canvas;
    return c ? c.getBoundingClientRect() : screen.getBoundingClientRect();
  }

  function moveCursor(nx, ny) {
    if (!rfb || !rfb._canvas) return;
    const r = canvasRect();
    curX = clamp(nx, 0, Math.max(1, r.width - 1));
    curY = clamp(ny, 0, Math.max(1, r.height - 1));
    rfb._handleMouseMove(curX, curY);
    if (rfb._cursor) {
      rfb._cursor.move(r.left + curX, r.top + curY);
    }
  }

  function sendButton(mask) {
    if (!rfb || !rfb._canvas) return;
    rfb._handleMouseButton(curX, curY, mask);
  }

  function isTextCursor() {
    const img = rfb && rfb._cursorImage;
    if (!img || !img.rgbaPixels || !img.w || !img.h) return false;
    let minX = img.w, maxX = -1, minY = img.h, maxY = -1;
    const px = img.rgbaPixels;
    for (let y = 0; y < img.h; y++) {
      for (let x = 0; x < img.w; x++) {
        if (px[(y * img.w + x) * 4 + 3] > 32) {
          if (x < minX) minX = x;
          if (x > maxX) maxX = x;
          if (y < minY) minY = y;
          if (y > maxY) maxY = y;
        }
      }
    }
    if (maxX < minX) return false;
    const bw = maxX - minX + 1;
    const bh = maxY - minY + 1;
    const hoty = img.hoty || 0;
    return bw <= 16 && bh >= 12 && hoty >= minY + 4 && hoty <= maxY - 4;
  }

  const SENTINEL = ' ';
  let kbdOpen = false;
  let kbdOpenedAt = 0;
  let maxViewportH = window.innerHeight || 0;
  let viewportShrunk = false;
  let lastBackspaceAt = 0;

  function resetSentinel() {
    if (kbd.disabled) return;
    if (kbd.value !== SENTINEL) kbd.value = SENTINEL;
    try { kbd.setSelectionRange(1, 1); } catch (_) {}
  }

  function sendVncBackspace() {
    const now = Date.now();
    if (now - lastBackspaceAt < 35) return;
    lastBackspaceAt = now;
    if (rfb) rfb.sendKey(0xff08);
  }

  window.onNativeBackspace = () => {
    setTimeout(() => {
      if (Date.now() - lastBackspaceAt >= 45) {
        lastBackspaceAt = Date.now();
        if (rfb) rfb.sendKey(0xff08);
      }
    }, 25);
  };

  function openKeyboard() {
    kbdOpen = true;
    kbdOpenedAt = Date.now();
    viewportShrunk = false;
    maxViewportH = Math.max(maxViewportH, window.innerHeight || 0);
    kbd.disabled = false;
    kbd.focus({ preventScroll: true });
    resetSentinel();
    if (window.AndroidBridge && window.AndroidBridge.showKeyboard) {
      window.AndroidBridge.showKeyboard();
    }
  }

  function closeKeyboard() {
    if (document.activeElement === kbd) {
      kbd.blur();
    }
    kbd.value = '';
    kbd.disabled = true;
    kbdOpen = false;
    viewportShrunk = false;
    if (window.AndroidBridge && window.AndroidBridge.hideKeyboard) {
      window.AndroidBridge.hideKeyboard();
    }
  }

  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', () => {
      const h = window.visualViewport.height;
      if (h > maxViewportH) maxViewportH = h;
      if (!kbdOpen) return;
      if (h < maxViewportH - 100) {
        viewportShrunk = true;
      } else if (viewportShrunk && Date.now() - kbdOpenedAt > 500 && h >= maxViewportH - 40) {
        closeKeyboard();
      }
    });
  }

  function checkAndOpenKeyboard() {
    if (isTextCursor()) {
      openKeyboard();
    } else {
      closeKeyboard();
    }
  }

  // Relative touchpad + tap=right-click + hold=left-click/drag
  let downX = 0, downY = 0, lastX = 0, lastY = 0;
  let moved = false, holdingLeft = false, holdTimer = null;
  let twoFingerLastY = 0, scrollAcc = 0;

  screen.addEventListener('touchstart', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    ev.stopImmediatePropagation();
    if (kbdOpen && !isTextCursor()) {
      closeKeyboard();
    }
    if (!rfb) return;
    if (ev.touches.length === 2) {
      clearTimeout(holdTimer);
      holdTimer = null;
      if (holdingLeft) { sendButton(0); holdingLeft = false; }
      twoFingerLastY = (ev.touches[0].clientY + ev.touches[1].clientY) / 2;
      scrollAcc = 0;
      moved = true;
      return;
    }
    if (ev.touches.length !== 1) return;
    const t = ev.touches[0];
    downX = lastX = t.clientX;
    downY = lastY = t.clientY;
    moved = false;
    holdingLeft = false;
    clearTimeout(holdTimer);
    holdTimer = setTimeout(() => {
      if (!moved) {
        holdingLeft = true;
        sendButton(1);
      }
    }, 260);
  }, { capture: true, passive: false });

  screen.addEventListener('touchmove', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    ev.stopImmediatePropagation();
    if (!rfb) return;
    if (ev.touches.length === 2) {
      const midY = (ev.touches[0].clientY + ev.touches[1].clientY) / 2;
      scrollAcc += midY - twoFingerLastY;
      twoFingerLastY = midY;
      if (Math.abs(scrollAcc) >= 24) {
        const bit = scrollAcc < 0 ? 16 : 8;
        sendButton(bit);
        sendButton(0);
        scrollAcc = 0;
      }
      return;
    }
    if (ev.touches.length !== 1) return;
    const t = ev.touches[0];
    const dx = t.clientX - lastX;
    const dy = t.clientY - lastY;
    lastX = t.clientX;
    lastY = t.clientY;
    if (!moved && Math.hypot(t.clientX - downX, t.clientY - downY) > 8) {
      moved = true;
      clearTimeout(holdTimer);
      holdTimer = null;
    }
    moveCursor(curX + dx * 1.4, curY + dy * 1.4);
  }, { capture: true, passive: false });

  screen.addEventListener('touchend', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    ev.stopImmediatePropagation();
    clearTimeout(holdTimer);
    holdTimer = null;
    if (!rfb) return;
    if (ev.touches.length > 0) return;
    if (holdingLeft) {
      sendButton(0);
      holdingLeft = false;
      setTimeout(checkAndOpenKeyboard, 140);
      setTimeout(checkAndOpenKeyboard, 320);
    } else if (!moved) {
      sendButton(4);
      setTimeout(() => sendButton(0), 40);
      if (!isTextCursor()) closeKeyboard();
    } else if (kbdOpen && !isTextCursor()) {
      closeKeyboard();
    }
  }, { capture: true, passive: false });

  screen.addEventListener('touchcancel', (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    clearTimeout(holdTimer);
    holdTimer = null;
    if (holdingLeft) {
      sendButton(0);
      holdingLeft = false;
    }
  }, { capture: true, passive: false });

  function charToKeysym(ch) {
    const cp = ch.codePointAt(0);
    if (cp >= 0x20 && cp <= 0x7e) return cp;
    return 0x01000000 | cp;
  }

  kbd.addEventListener('beforeinput', (ev) => {
    if (!rfb) return;
    if (ev.inputType === 'deleteContentBackward' || ev.inputType === 'deleteWordBackward' || ev.inputType === 'deleteSoftLineBackward') {
      ev.preventDefault();
      sendVncBackspace();
      resetSentinel();
    }
  });

  kbd.addEventListener('input', () => {
    if (!rfb) return;
    const val = kbd.value;
    if (val.length === 0) {
      sendVncBackspace();
      resetSentinel();
      return;
    }
    const text = val.startsWith(SENTINEL)
      ? val.slice(SENTINEL.length)
      : (val.endsWith(SENTINEL) && val.length > SENTINEL.length ? val.slice(0, -SENTINEL.length) : val);
    for (const ch of text) {
      rfb.sendKey(charToKeysym(ch));
    }
    resetSentinel();
  });

  kbd.addEventListener('keydown', (ev) => {
    if (!rfb) return;
    if (ev.key === 'Backspace' || ev.keyCode === 8) {
      ev.preventDefault();
      sendVncBackspace();
      resetSentinel();
      return;
    }
    const map = {
      Tab: 0xff09, Enter: 0xff0d, Escape: 0xff1b,
      Delete: 0xffff, Home: 0xff50, Left: 0xff51, ArrowLeft: 0xff51,
      Up: 0xff52, ArrowUp: 0xff52, Right: 0xff53, ArrowRight: 0xff53,
      Down: 0xff54, ArrowDown: 0xff54, End: 0xff57
    };
    if (map[ev.key]) {
      ev.preventDefault();
      rfb.sendKey(map[ev.key]);
    }
  });

  let reconnectTimer = null;
  function scheduleReconnect(delay) {
    if (reconnectTimer) return;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      connect();
    }, delay);
  }

  function connect() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (rfb) {
      const prev = rfb;
      rfb = null;
      try { prev.disconnect(); } catch (_) {}
    }
    try {
      const wsUrl = 'ws://' + window.location.hostname + ':' + (window.location.port || '6080') + '/websockify';
      const client = new RFB(screen, wsUrl);
      rfb = client;
      client.scaleViewport = true;
      client.resizeSession = true;
      client.showDotCursor = true;
      client.addEventListener('connect', () => {
        if (rfb !== client) return;
        const r = canvasRect();
        moveCursor(r.width / 2, r.height / 2);
      });
      client.addEventListener('disconnect', () => {
        if (rfb !== client) return;
        rfb = null;
        scheduleReconnect(350);
      });
    } catch (_) {
      rfb = null;
      scheduleReconnect(600);
    }
  }
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible' && !rfb) {
      scheduleReconnect(100);
    }
  });
  window.addEventListener('pageshow', () => {
    if (!rfb) scheduleReconnect(100);
  });
  window.triggerDesktopResize = () => {
    window.dispatchEvent(new Event('resize'));
  };
  connect();
</script>
</body>
</html>
HEOF
            fi
            vncserver -kill :1 >/dev/null 2>&1 || true
            rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /root/.config/tigervnc/*:1.pid || true
        """.trimIndent()

        runGuestSync(prepScript)

        vncProxy = VncWebSocketProxy(
            webRoot = File(kaliEnv.rootDir, "usr/share/novnc"),
            listenPort = 6080,
            vncHost = "127.0.0.1",
            vncPort = 5901
        ).apply { start() }

        val launchCmd = """
            rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /root/.config/tigervnc/*:1.pid
            Xtigervnc :1 -geometry $geometry -dpi $dpi -depth 24 -localhost -SecurityTypes None -AlwaysShared -rfbport 5901 &
            VNC_PID=${'$'}!
            i=0
            while [ ! -S /tmp/.X11-unix/X1 ] && [ "${'$'}i" -lt 20 ]; do
                kill -0 "${'$'}VNC_PID" 2>/dev/null || break
                sleep 0.5
                i=${'$'}((i + 1))
            done
            export DISPLAY=:1
            xset s off -dpms s noblank >/dev/null 2>&1 || true
            /bin/sh /root/.config/tigervnc/xstartup &
            wait ${'$'}VNC_PID
        """.trimIndent()

        vncProcess = startGuestBackground(
            listOf("/bin/bash", "-c", launchCmd),
            File(kaliEnv.logDir, "vnc.log")
        )

        var portWait = 0
        while (portWait < 40) {
            if (isVncPortListening(500)) break
            if (vncProcess?.isAlive != true) break
            Thread.sleep(500)
            portWait++
        }
        }
    }

    private fun stopDesktopInternal() {
        synchronized(desktopLock) {
            runCatching { vncProxy?.stop() }
            vncProxy = null
            runCatching { vncProcess?.destroyForcibly() }
            vncProcess = null
            runCatching {
                runGuestSync("pkill -9 -f '[X]tigervnc :1' >/dev/null 2>&1 || true; rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /root/.config/tigervnc/*:1.pid || true")
            }
        }
    }

    private fun runGuestSync(bashCommand: String, logFile: File? = null): Pair<Int, String> {
        val args = kaliEnv.buildProotShellArgs(listOf("/bin/bash", "-c", bashCommand))
        val pb = ProcessBuilder(*args)
        applyHostEnv(pb)
        pb.redirectErrorStream(true)
        val p = pb.start()
        runCatching { p.outputStream.close() }
        val tailLines = ArrayDeque<String>(64)
        logFile?.parentFile?.mkdirs()
        val logWriter = logFile?.let { runCatching { it.bufferedWriter() }.getOrNull() }
        try {
            p.inputStream.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (logWriter != null) {
                        runCatching {
                            logWriter.write(line)
                            logWriter.newLine()
                        }
                    }
                    if (tailLines.size >= 64) {
                        tailLines.removeFirst()
                    }
                    tailLines.addLast(line)
                    line = reader.readLine()
                }
            }
        } finally {
            runCatching { logWriter?.flush() }
            runCatching { logWriter?.close() }
        }
        val rc = p.waitFor()
        return rc to tailLines.joinToString("\n")
    }

    private fun startGuestBackground(guestCmd: List<String>, logFile: File): Process {
        val args = kaliEnv.buildProotShellArgs(guestCmd)
        val pb = ProcessBuilder(*args)
        applyHostEnv(pb)
        pb.redirectErrorStream(true)
        pb.redirectOutput(logFile)
        return pb.start()
    }

    private fun applyHostEnv(pb: ProcessBuilder) {
        val env = pb.environment()
        env.clear()
        for (entry in kaliEnv.hostEnv()) {
            val idx = entry.indexOf('=')
            if (idx > 0) env[entry.substring(0, idx)] = entry.substring(idx + 1)
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun startForegroundCompat(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kalidroid",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        startForeground(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, KaliForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Kalidroid")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "kalidroid_service"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.kalidroid.app.STOP"
    }
}
