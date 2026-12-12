package com.kalidroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.StatFs
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var currentTabId = R.id.nav_terminal
    private var terminalLoaded = false

    private lateinit var setupOverlay: LinearLayout
    private lateinit var setupStatusText: TextView
    private lateinit var setupProgressBar: ProgressBar
    private lateinit var btnRetrySetup: Button

    private lateinit var tabTerminal: LinearLayout
    private lateinit var tabDesktop: LinearLayout
    private lateinit var tabSystem: ScrollView

    private lateinit var terminalWebView: WebView
    private lateinit var desktopWebView: WebView
    private lateinit var desktopStatusLabel: TextView
    private lateinit var btnDesktopAction: Button
    private lateinit var btnDesktopReload: Button
    private lateinit var desktopInstallBanner: LinearLayout
    private lateinit var btnInstallDesktop: Button
    private lateinit var systemInfoText: TextView
    private lateinit var bottomNav: BottomNavigationView

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as KaliForegroundService.LocalBinder
            kaliService = binder.getService()
            bound = true
            observeServiceState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            kaliService = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        setupOverlay = findViewById(R.id.setupOverlay)
        setupStatusText = findViewById(R.id.setupStatusText)
        setupProgressBar = findViewById(R.id.setupProgressBar)
        btnRetrySetup = findViewById(R.id.btnRetrySetup)

        tabTerminal = findViewById(R.id.tabTerminal)
        tabDesktop = findViewById(R.id.tabDesktop)
        tabSystem = findViewById(R.id.tabSystem)

        terminalWebView = findViewById(R.id.terminalWebView)
        desktopWebView = findViewById(R.id.desktopWebView)
        desktopStatusLabel = findViewById(R.id.desktopStatusLabel)
        btnDesktopAction = findViewById(R.id.btnDesktopAction)
        btnDesktopReload = findViewById(R.id.btnDesktopReload)
        desktopInstallBanner = findViewById(R.id.desktopInstallBanner)
        btnInstallDesktop = findViewById(R.id.btnInstallDesktop)
        systemInfoText = findViewById(R.id.systemInfoText)
        bottomNav = findViewById(R.id.bottomNav)

        configureWebView(terminalWebView)
        configureWebView(desktopWebView)
        buildExtraKeysBar()
        setupListeners()
        requestStorageIfNeeded()

        val svcIntent = Intent(this, KaliForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        webView.webViewClient = WebViewClient()
    }

    private fun buildExtraKeysBar() {
        val row = findViewById<LinearLayout>(R.id.extraKeysRow)
        val keys = listOf(
            "ESC" to "\u001b",
            "TAB" to "\t",
            "^C" to "\u0003",
            "^D" to "\u0004",
            "^Z" to "\u001a",
            "^L" to "\u000c",
            "↑" to "\u001b[A",
            "↓" to "\u001b[B",
            "←" to "\u001b[D",
            "→" to "\u001b[C",
            "|" to "|",
            "/" to "/",
            "-" to "-",
            "~" to "~"
        )
        for ((label, seq) in keys) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.parseColor("#E2E8F0"))
                setBackgroundColor(Color.parseColor("#1E293B"))
                isAllCaps = false
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = 6
                    topMargin = 4
                    bottomMargin = 4
                }
                layoutParams = lp
                setPadding(20, 0, 20, 0)
                minimumWidth = 0
                minWidth = 0
                setOnClickListener {
                    kaliService?.sendTerminalCommand(seq)
                }
            }
            row.addView(btn)
        }
    }

    private fun setupListeners() {
        bottomNav.setOnItemSelectedListener { item ->
            currentTabId = item.itemId
            showTab(currentTabId)
            true
        }

        btnRetrySetup.setOnClickListener {
            kaliService?.resetRootfs()
        }

        btnInstallDesktop.setOnClickListener {
            kaliService?.sendTerminalCommand(
                "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends xfce4 xfce4-terminal dbus-x11 tigervnc-standalone-server tigervnc-common novnc websockify x11-xserver-utils && echo '=== DESKTOP READY ==='\n"
            )
            bottomNav.selectedItemId = R.id.nav_terminal
            Toast.makeText(this, "Đang cài đặt XFCE + noVNC trong Terminal...", Toast.LENGTH_LONG).show()
        }

        btnDesktopAction.setOnClickListener {
            val svc = kaliService ?: return@setOnClickListener
            if (svc.isVncAlive()) {
                svc.stopDesktop()
                desktopWebView.loadUrl("about:blank")
            } else {
                desktopStatusLabel.text = "Đang khởi động XFCE + noVNC..."
                btnDesktopAction.isEnabled = false
                svc.startDesktop { ok, msg ->
                    runOnUiThread {
                        btnDesktopAction.isEnabled = true
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        if (ok) {
                            desktopWebView.loadUrl("http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=scale")
                        }
                    }
                }
            }
        }

        btnDesktopReload.setOnClickListener {
            kaliService?.refreshCapabilities()
            if (kaliService?.isVncAlive() == true) {
                desktopWebView.loadUrl("http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=scale")
            }
        }

        findViewById<Button>(R.id.btnInstallCoreTools).setOnClickListener {
            runInTerminalAndSwitch("apt-get update && apt-get install -y nmap python3 python3-pip git curl wget net-tools\n")
        }

        findViewById<Button>(R.id.btnInstallTop10).setOnClickListener {
            runInTerminalAndSwitch("apt-get update && apt-get install -y kali-tools-top10\n")
        }

        findViewById<Button>(R.id.btnUpdateKali).setOnClickListener {
            runInTerminalAndSwitch("apt-get update && apt-get upgrade -y\n")
        }

        findViewById<Button>(R.id.btnResetShell).setOnClickListener {
            kaliService?.restartShell()
            bottomNav.selectedItemId = R.id.nav_terminal
        }

        findViewById<Button>(R.id.btnResetRootfs).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Khởi tạo lại Kali Rootfs?")
                .setMessage("Toàn bộ dữ liệu và gói đã cài bên trong Kali sẽ bị xóa và giải nén lại từ đầu.")
                .setPositiveButton("Đồng ý") { _, _ ->
                    terminalLoaded = false
                    kaliService?.resetRootfs()
                }
                .setNegativeButton("Hủy", null)
                .show()
        }
    }

    private fun runInTerminalAndSwitch(command: String) {
        kaliService?.sendTerminalCommand(command)
        bottomNav.selectedItemId = R.id.nav_terminal
    }

    private fun observeServiceState() {
        val svc = kaliService ?: return
        lifecycleScope.launch {
            svc.state.collectLatest { st ->
                if (!st.ready) {
                    setupOverlay.visibility = View.VISIBLE
                    bottomNav.visibility = View.GONE
                    tabTerminal.visibility = View.GONE
                    tabDesktop.visibility = View.GONE
                    tabSystem.visibility = View.GONE
                    setupStatusText.text = st.statusText
                    setupProgressBar.progress = st.progress
                    btnRetrySetup.visibility = if (st.error != null) View.VISIBLE else View.GONE
                } else {
                    setupOverlay.visibility = View.GONE
                    bottomNav.visibility = View.VISIBLE
                    if (!terminalLoaded) {
                        terminalLoaded = true
                        terminalWebView.loadUrl("file:///android_asset/terminal/index.html")
                    }
                    showTab(currentTabId)

                    desktopInstallBanner.visibility = if (st.desktopInstalled) View.GONE else View.VISIBLE
                    btnDesktopAction.visibility = if (st.desktopInstalled) View.VISIBLE else View.GONE
                    if (st.vncRunning) {
                        desktopStatusLabel.text = "XFCE Desktop: Đang chạy (127.0.0.1:6080)"
                        btnDesktopAction.text = "Tắt Desktop"
                    } else {
                        desktopStatusLabel.text = "XFCE Desktop: Đang tắt"
                        btnDesktopAction.text = "Bật Desktop"
                    }
                    updateSystemInfo(st)
                }
            }
        }
    }

    private fun showTab(tabId: Int) {
        if (kaliService?.state?.value?.ready != true) return
        tabTerminal.visibility = if (tabId == R.id.nav_terminal) View.VISIBLE else View.GONE
        tabDesktop.visibility = if (tabId == R.id.nav_desktop) View.VISIBLE else View.GONE
        tabSystem.visibility = if (tabId == R.id.nav_system) View.VISIBLE else View.GONE

        if (tabId == R.id.nav_desktop) {
            kaliService?.refreshCapabilities()
        } else if (tabId == R.id.nav_system) {
            kaliService?.state?.value?.let { updateSystemInfo(it) }
        }
    }

    private fun updateSystemInfo(st: KaliServiceState) {
        val env = kaliService?.kaliEnv ?: return
        val stat = StatFs(filesDir.absolutePath)
        val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
        val osRelease = runCatching {
            java.io.File(env.rootDir, "etc/os-release").readLines()
                .firstOrNull { it.startsWith("PRETTY_NAME=") }
                ?.substringAfter("=")?.trim('"')
        }.getOrNull() ?: "Kali GNU/Linux Rolling (ARM64)"

        systemInfoText.text = buildString {
            appendLine("Hệ điều hành : $osRelease")
            appendLine("Kiến trúc    : aarch64 (proot non-root)")
            appendLine("Rootfs       : ${env.rootDir.absolutePath}")
            appendLine("Dung lượng   : ${"%.1f".format(freeGb)} GB trống / ${"%.1f".format(totalGb)} GB")
            appendLine("WebSocket PTY: ws://127.0.0.1:7681")
            appendLine("Desktop VNC  : ${if (st.vncRunning) "Đang chạy (:5901 / :6080)" else "Đang tắt"}")
            appendLine("XFCE/noVNC   : ${if (st.desktopInstalled) "Đã cài đặt" else "Chưa cài đặt"}")
        }
    }

    private fun requestStorageIfNeeded() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            val perms = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            val missing = perms.any {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing) {
                ActivityCompat.requestPermissions(this, perms, 100)
            }
        }
    }
}
