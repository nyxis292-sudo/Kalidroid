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
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var showDesktopMode = false
    private var terminalLoaded = false
    private var desktopStarting = false

    private lateinit var setupOverlay: LinearLayout
    private lateinit var setupStatusText: TextView
    private lateinit var setupProgressBar: ProgressBar
    private lateinit var btnRetrySetup: Button

    private lateinit var topBar: LinearLayout
    private lateinit var btnModeTerminal: Button
    private lateinit var btnModeDesktop: Button
    private lateinit var btnTopAction: Button

    private lateinit var tabTerminal: LinearLayout
    private lateinit var tabDesktop: FrameLayout
    private lateinit var terminalWebView: WebView
    private lateinit var desktopWebView: WebView
    private lateinit var desktopInstallBanner: LinearLayout
    private lateinit var desktopBannerText: TextView
    private lateinit var btnInstallDesktop: Button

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

        topBar = findViewById(R.id.topBar)
        btnModeTerminal = findViewById(R.id.btnModeTerminal)
        btnModeDesktop = findViewById(R.id.btnModeDesktop)
        btnTopAction = findViewById(R.id.btnTopAction)

        tabTerminal = findViewById(R.id.tabTerminal)
        tabDesktop = findViewById(R.id.tabDesktop)
        terminalWebView = findViewById(R.id.terminalWebView)
        desktopWebView = findViewById(R.id.desktopWebView)
        desktopInstallBanner = findViewById(R.id.desktopInstallBanner)
        desktopBannerText = findViewById(R.id.desktopBannerText)
        btnInstallDesktop = findViewById(R.id.btnInstallDesktop)

        configureWebView(terminalWebView)
        configureWebView(desktopWebView)
        terminalWebView.setBackgroundColor(Color.BLACK)
        desktopWebView.setBackgroundColor(Color.BLACK)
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
            "↑" to "\u001b[A",
            "↓" to "\u001b[B",
            "←" to "\u001b[D",
            "→" to "\u001b[C",
            "/" to "/",
            "-" to "-",
            "|" to "|"
        )
        for ((label, seq) in keys) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.parseColor("#E2E8F0"))
                setBackgroundColor(Color.parseColor("#0D0D0D"))
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = 6
                    topMargin = 3
                    bottomMargin = 3
                }
                setPadding(18, 0, 18, 0)
                minimumWidth = 0
                minWidth = 0
                setOnClickListener { kaliService?.sendTerminalCommand(seq) }
            }
            row.addView(btn)
        }
    }

    private fun setupListeners() {
        btnRetrySetup.setOnClickListener { kaliService?.resetRootfs() }

        btnModeTerminal.setOnClickListener {
            showDesktopMode = false
            updateModeUi()
        }

        btnModeDesktop.setOnClickListener {
            showDesktopMode = true
            kaliService?.refreshCapabilities()
            updateModeUi()
            ensureDesktopStartedIfInstalled()
        }

        btnTopAction.setOnClickListener {
            val svc = kaliService ?: return@setOnClickListener
            if (!showDesktopMode) {
                svc.restartShell()
            } else if (svc.isVncAlive()) {
                svc.stopDesktop()
                desktopWebView.loadUrl("about:blank")
                showDesktopMode = false
                updateModeUi()
            } else {
                ensureDesktopStartedIfInstalled()
            }
        }

        btnInstallDesktop.setOnClickListener {
            kaliService?.sendTerminalCommand(
                "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y kali-themes kali-defaults-desktop kali-menu xfce4 xfce4-terminal xfce4-whiskermenu-plugin dbus-x11 tigervnc-standalone-server tigervnc-common novnc websockify x11-xserver-utils && rm -rf /root/.config/xfce4 && ([ -d /etc/skel/.config/xfce4 ] && cp -a /etc/skel/.config/xfce4 /root/.config/xfce4 && touch /root/.config/xfce4/.kalidroid_kali_theme || true) && echo '=== KALI DESKTOP READY ==='\n"
            )
            showDesktopMode = false
            updateModeUi()
            Toast.makeText(this, "Đang cài Kali Desktop trong Terminal...", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensureDesktopStartedIfInstalled() {
        val svc = kaliService ?: return
        val st = svc.state.value
        if (!st.desktopInstalled) return
        if (svc.isVncAlive()) {
            if (desktopWebView.url?.contains("kalidroid.html") != true) {
                desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
            }
            return
        }
        if (desktopStarting) return
        desktopStarting = true
        btnTopAction.text = "Đang bật..."
        svc.startDesktop { ok, msg ->
            runOnUiThread {
                desktopStarting = false
                updateModeUi()
                if (ok) {
                    desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
                } else {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun observeServiceState() {
        val svc = kaliService ?: return
        lifecycleScope.launch {
            svc.state.collectLatest { st ->
                if (!st.ready) {
                    setupOverlay.visibility = View.VISIBLE
                    topBar.visibility = View.GONE
                    tabTerminal.visibility = View.GONE
                    tabDesktop.visibility = View.GONE
                    val hasError = st.error != null
                    setupProgressBar.visibility = if (hasError) View.GONE else View.VISIBLE
                    setupStatusText.visibility = if (hasError) View.VISIBLE else View.GONE
                    btnRetrySetup.visibility = if (hasError) View.VISIBLE else View.GONE
                    if (hasError) {
                        setupStatusText.text = st.statusText
                    }
                } else {
                    setupOverlay.visibility = View.GONE
                    topBar.visibility = View.VISIBLE
                    if (!terminalLoaded) {
                        terminalLoaded = true
                        terminalWebView.loadUrl("file:///android_asset/terminal/index.html")
                    }
                    updateModeUi()
                }
            }
        }
    }

    private fun updateModeUi() {
        val st = kaliService?.state?.value ?: return
        if (!st.ready) return

        tabTerminal.visibility = if (showDesktopMode) View.GONE else View.VISIBLE
        tabDesktop.visibility = if (showDesktopMode) View.VISIBLE else View.GONE

        btnModeTerminal.setTextColor(Color.parseColor(if (!showDesktopMode) "#38BDF8" else "#94A3B8"))
        btnModeDesktop.setTextColor(Color.parseColor(if (showDesktopMode) "#38BDF8" else "#94A3B8"))

        if (!showDesktopMode) {
            btnTopAction.text = "Reset"
            btnTopAction.visibility = View.VISIBLE
        } else {
            desktopInstallBanner.visibility = if (st.desktopInstalled) View.GONE else View.VISIBLE
            btnTopAction.visibility = if (st.desktopInstalled) View.VISIBLE else View.GONE
            btnTopAction.text = when {
                desktopStarting -> "Đang bật..."
                st.vncRunning -> "Tắt Desktop"
                else -> "Bật"
            }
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
