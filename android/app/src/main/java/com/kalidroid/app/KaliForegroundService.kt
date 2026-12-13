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
    private var novncProcess: Process? = null

    @Volatile
    private var startedOnce = false

    private val _state = MutableStateFlow(DesktopState(ready = false))
    val state: StateFlow<DesktopState> = _state

    override fun onCreate() {
        super.onCreate()
        kaliEnv = KaliEnv(applicationContext)
        startForegroundCompat("Kalidroid")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopDesktopInternal()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopDesktopInternal()
        scope.cancel()
        super.onDestroy()
    }

    @Synchronized
    fun startAll(geometry: String, dpi: Int = 96) {
        if (startedOnce && isVncAlive()) {
            _state.value = DesktopState(ready = true)
            return
        }
        startedOnce = true

        scope.launch {
            try {
                if (!kaliEnv.isInstalled()) {
                    kaliEnv.extractEmbeddedRootfs { _, _ -> }
                } else {
                    kaliEnv.configureGuestDefaults()
                    kaliEnv.verifyProot()
                }

                if (!kaliEnv.hasDesktopPackages()) {
                    val installCmd = """
                        export DEBIAN_FRONTEND=noninteractive
                        rm -f /var/lib/dpkg/lock* /var/cache/apt/archives/lock
                        dpkg --configure -a || true
                        apt-get update -y
                        apt-get install -y kali-themes kali-defaults-desktop kali-menu xfce4 xfce4-terminal xfce4-whiskermenu-plugin xfce4-cpugraph-plugin xfce4-genmon-plugin xfce4-notifyd dbus-x11 tigervnc-standalone-server tigervnc-common novnc websockify x11-xserver-utils
                    """.trimIndent()
                    val rc = runGuestSync(installCmd)
                    if (rc != 0) {
                        File(kaliEnv.logDir, "install_desktop.log").writeText("apt install failed rc=$rc\n")
                    }
                }

                startDesktopInternal(geometry, dpi)
                _state.value = DesktopState(ready = isVncAlive())
            } catch (t: Throwable) {
                runCatching {
                    kaliEnv.ensureRuntimeDirs()
                    File(kaliEnv.logDir, "boot_error.log").writeText(t.stackTraceToString())
                }
                _state.value = DesktopState(ready = false)
            }
        }
    }

    fun isVncAlive(): Boolean {
        return vncProcess?.isAlive == true && novncProcess?.isAlive == true
    }

    private fun startDesktopInternal(geometry: String, dpi: Int) {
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
<title>Kalidroid</title>
<style>
  html, body, #screen { margin: 0; padding: 0; width: 100%; height: 100%; background: #000000; overflow: hidden; }
</style>
</head>
<body>
<div id="screen"></div>
<script type="module">
  import RFB from './core/rfb.js';
  const screen = document.getElementById('screen');
  let rfb = null;
  function connect() {
    try {
      const wsUrl = 'ws://' + window.location.hostname + ':' + (window.location.port || '6080') + '/websockify';
      rfb = new RFB(screen, wsUrl);
      rfb.scaleViewport = true;
      rfb.resizeSession = true;
      rfb.showDotCursor = true;
      rfb.addEventListener('disconnect', () => setTimeout(connect, 1200));
    } catch (_) {
      setTimeout(connect, 1200);
    }
  }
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
