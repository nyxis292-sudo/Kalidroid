package com.kalidroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

data class KaliServiceState(
    val ready: Boolean = false,
    val extracting: Boolean = false,
    val progress: Int = 0,
    val statusText: String = "Đang khởi tạo...",
    val error: String? = null,
    val vncRunning: Boolean = false,
    val desktopInstalled: Boolean = false
)

class KaliForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): KaliForegroundService = this@KaliForegroundService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var kaliEnv: KaliEnv
        private set

    private var wsServer: PtyWebSocketServer? = null
    private var vncProcess: Process? = null
    private var novncProcess: Process? = null

    private val _state = MutableStateFlow(KaliServiceState())
    val state: StateFlow<KaliServiceState> = _state

    override fun onCreate() {
        super.onCreate()
        kaliEnv = KaliEnv(applicationContext)
        startForegroundCompat("Đang khởi tạo Kali Linux...")
        initializeKali()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            stopDesktop()
            wsServer?.shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopDesktop()
        wsServer?.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun initializeKali() {
        scope.launch {
            try {
                if (!kaliEnv.isInstalled()) {
                    _state.value = KaliServiceState(
                        ready = false,
                        extracting = true,
                        progress = 1,
                        statusText = "Đang giải nén Kali Linux ARM64 lần đầu..."
                    )
                    kaliEnv.extractEmbeddedRootfs { pct, msg ->
                        _state.value = _state.value.copy(
                            extracting = true,
                            progress = pct,
                            statusText = msg
                        )
                        updateNotification(msg)
                    }
                } else {
                    kaliEnv.configureGuestDefaults()
                    kaliEnv.verifyProot()
                }

                startPtyServer()
                _state.value = KaliServiceState(
                    ready = true,
                    extracting = false,
                    progress = 100,
                    statusText = "Kali Linux đã sẵn sàng",
                    vncRunning = isVncAlive(),
                    desktopInstalled = kaliEnv.hasDesktopPackages()
                )
                updateNotification("Kali Linux đang chạy nền")
            } catch (t: Throwable) {
                _state.value = KaliServiceState(
                    ready = false,
                    extracting = false,
                    error = t.message ?: t.javaClass.simpleName,
                    statusText = "Lỗi khởi tạo: ${t.message}"
                )
            }
        }
    }

    @Synchronized
    private fun startPtyServer() {
        if (wsServer == null) {
            wsServer = PtyWebSocketServer(kaliEnv, 7681).apply { start() }
        }
        wsServer?.ensureShellRunning()
    }

    fun sendTerminalCommand(cmd: String) {
        wsServer?.sendInput(cmd)
    }

    fun restartShell() {
        scope.launch {
            wsServer?.restartShell()
        }
    }

    fun refreshCapabilities() {
        _state.value = _state.value.copy(
            desktopInstalled = kaliEnv.hasDesktopPackages(),
            vncRunning = isVncAlive()
        )
    }

    fun isVncAlive(): Boolean {
        val vncOk = vncProcess?.isAlive == true
        val novncOk = novncProcess?.isAlive == true
        return vncOk && novncOk
    }

    fun startDesktop(
        geometry: String = "720x1560",
        dpi: Int = 96,
        autoResize: Boolean = true,
        onReady: (Boolean, String) -> Unit
    ) {
        scope.launch {
            try {
                stopDesktopInternal()
                kaliEnv.configureGuestDefaults()

                val prepScript = """
                    set -e
                    mkdir -p /root/.config/tigervnc /root/.config/xfce4/xfconf/xfce-perchannel-xml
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
if command -v dbus-launch >/dev/null 2>&1; then
    eval ${'$'}(dbus-launch --sh-syntax)
fi
exec startxfce4
XEOF
                    chmod +x /root/.config/tigervnc/xstartup
                    if [ -d /usr/share/novnc ]; then
                        cat > /usr/share/novnc/kalidroid.html <<'HEOF'
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<title>Kalidroid Desktop</title>
<style>
  html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000000; overflow: hidden; }
  #screen { width: 100%; height: 100%; background: #000000; }
  #msg { position: fixed; top: 8px; left: 50%; transform: translateX(-50%); background: rgba(0,0,0,0.85); color: #e2e8f0; padding: 6px 12px; border-radius: 8px; font: 12px sans-serif; z-index: 10; }
  #kbd { position: fixed; left: -9999px; top: 0; opacity: 0; width: 1px; height: 1px; }
</style>
</head>
<body>
<div id="msg">Đang kết nối...</div>
<input id="kbd" type="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
<div id="screen"></div>
<script type="module">
  import RFB from './core/rfb.js';
  const msg = document.getElementById('msg');
  const screen = document.getElementById('screen');
  const kbd = document.getElementById('kbd');
  let rfb = null;
  function connect() {
    try {
      const wsUrl = 'ws://' + window.location.hostname + ':' + (window.location.port || '6080') + '/websockify';
      rfb = new RFB(screen, wsUrl);
      rfb.scaleViewport = true;
      rfb.resizeSession = ${if (autoResize) "true" else "false"};
      rfb.showDotCursor = true;
      rfb.addEventListener('connect', () => { msg.style.display = 'none'; });
      rfb.addEventListener('disconnect', () => {
        msg.style.display = 'block';
        msg.textContent = 'Đang kết nối lại...';
        setTimeout(connect, 1500);
      });
    } catch (e) {
      msg.style.display = 'block';
      msg.textContent = 'Lỗi: ' + (e && e.message ? e.message : e);
    }
  }
  function charToKeysym(ch) {
    const cp = ch.codePointAt(0);
    if (cp >= 0x20 && cp <= 0x7e) return cp;
    return 0x01000000 | cp;
  }
  kbd.addEventListener('input', () => {
    if (!rfb || !kbd.value) return;
    for (const ch of kbd.value) {
      rfb.sendKey(charToKeysym(ch));
    }
    kbd.value = '';
  });
  kbd.addEventListener('keydown', (ev) => {
    if (!rfb) return;
    const map = {
      Backspace: 0xff08, Tab: 0xff09, Enter: 0xff0d, Escape: 0xff1b,
      Delete: 0xffff, Home: 0xff50, Left: 0xff51, ArrowLeft: 0xff51,
      Up: 0xff52, ArrowUp: 0xff52, Right: 0xff53, ArrowRight: 0xff53,
      Down: 0xff54, ArrowDown: 0xff54, End: 0xff57
    };
    if (map[ev.key]) {
      ev.preventDefault();
      rfb.sendKey(map[ev.key]);
    }
  });
  window.focusVnc = () => { kbd.focus(); if (rfb) rfb.focus(); };
  window.setVncViewOnly = (v) => { if (rfb) rfb.viewOnly = !!v; };
  window.sendVncCtrlAltDel = () => { if (rfb) rfb.sendCtrlAltDel(); };
  window.sendVncSuper = () => { if (rfb) rfb.sendKey(0xffeb); };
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

                vncProcess = startGuestBackground(
                    listOf("/bin/bash", "-c", "vncserver :1 -geometry $geometry -dpi $dpi -depth 24 -localhost yes -SecurityTypes None -fg"),
                    File(kaliEnv.logDir, "vnc.log")
                )

                var waited = 0
                while (waited < 24) {
                    val hasPid = File(kaliEnv.rootDir, "root/.config/tigervnc")
                        .listFiles()?.any { it.name.endsWith(":1.pid") } == true
                    if (hasPid) break
                    Thread.sleep(500)
                    waited++
                }

                novncProcess = startGuestBackground(
                    listOf("websockify", "--web=/usr/share/novnc", "6080", "127.0.0.1:5901"),
                    File(kaliEnv.logDir, "novnc.log")
                )
                Thread.sleep(800)

                val alive = isVncAlive()
                _state.value = _state.value.copy(
                    vncRunning = alive,
                    desktopInstalled = kaliEnv.hasDesktopPackages()
                )
                if (alive) {
                    updateNotification("Kali Terminal + XFCE Desktop đang chạy")
                    onReady(true, "Desktop đã sẵn sàng")
                } else {
                    onReady(false, "Không khởi động được Desktop")
                }
            } catch (t: Throwable) {
                onReady(false, t.message ?: "Lỗi khởi động Desktop")
            }
        }
    }

    fun stopDesktop() {
        scope.launch {
            stopDesktopInternal()
            _state.value = _state.value.copy(vncRunning = false)
            updateNotification("Kali Linux đang chạy nền")
        }
    }

    private fun stopDesktopInternal() {
        runCatching { novncProcess?.destroyForcibly() }
        novncProcess = null
        runCatching {
            runGuestSync("vncserver -kill :1 >/dev/null 2>&1 || true; rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /root/.config/tigervnc/*:1.pid || true")
        }
        runCatching { vncProcess?.destroyForcibly() }
        vncProcess = null
    }

    fun resetRootfs() {
        scope.launch {
            stopDesktopInternal()
            wsServer?.shutdown()
            wsServer = null
            kaliEnv.rootDir.deleteRecursively()
            initializeKali()
        }
    }

    private fun runGuestSync(bashCommand: String): Int {
        val args = kaliEnv.buildProotShellArgs(listOf("/bin/bash", "-c", bashCommand))
        val pb = ProcessBuilder(*args)
        applyHostEnv(pb)
        pb.redirectErrorStream(true)
        val p = pb.start()
        p.inputStream.bufferedReader().readText()
        return p.waitFor()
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

    private fun startForegroundCompat(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kalidroid Background Service",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        startForeground(NOTIF_ID, buildNotification(text))
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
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
            Intent(this, KaliForegroundService::class.java).apply { action = ACTION_STOP_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Kalidroid — Kali Linux ARM64")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_kali_terminal)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Dừng", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "kalidroid_service"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP_ALL = "com.kalidroid.app.STOP_ALL"
    }
}
