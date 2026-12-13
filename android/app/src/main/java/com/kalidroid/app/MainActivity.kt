package com.kalidroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var showDesktopMode = false
    private var terminalLoaded = false
    private var desktopStarting = false
    private var desktopInstallTriggered = false
    private var viewOnlyMode = false
    private var hintedOnce = false

    private lateinit var prefs: SharedPreferences
    private lateinit var rootContainer: FrameLayout
    private lateinit var setupOverlay: LinearLayout
    private lateinit var setupStatusText: TextView
    private lateinit var setupProgressBar: ProgressBar
    private lateinit var btnRetrySetup: Button

    private lateinit var tabTerminal: LinearLayout
    private lateinit var tabDesktop: FrameLayout
    private lateinit var terminalWebView: WebView
    private lateinit var desktopWebView: WebView
    private lateinit var desktopInstallBanner: LinearLayout
    private lateinit var btnInstallDesktop: Button
    private lateinit var fabSwitch: ImageButton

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

        prefs = getSharedPreferences("kalidroid_prefs", Context.MODE_PRIVATE)
        rootContainer = findViewById(R.id.rootContainer)
        setupOverlay = findViewById(R.id.setupOverlay)
        setupStatusText = findViewById(R.id.setupStatusText)
        setupProgressBar = findViewById(R.id.setupProgressBar)
        btnRetrySetup = findViewById(R.id.btnRetrySetup)

        tabTerminal = findViewById(R.id.tabTerminal)
        tabDesktop = findViewById(R.id.tabDesktop)
        terminalWebView = findViewById(R.id.terminalWebView)
        desktopWebView = findViewById(R.id.desktopWebView)
        desktopInstallBanner = findViewById(R.id.desktopInstallBanner)
        btnInstallDesktop = findViewById(R.id.btnInstallDesktop)
        fabSwitch = findViewById(R.id.fabSwitch)

        configureWebView(terminalWebView)
        configureWebView(desktopWebView)
        terminalWebView.setBackgroundColor(Color.BLACK)
        desktopWebView.setBackgroundColor(Color.BLACK)

        buildExtraKeysBar()
        setupFloatingButton()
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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (kaliService?.state?.value?.ready == true) {
            showQuickSettingsDialog()
            return
        }
        super.onBackPressed()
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
                setTextColor(Color.parseColor("#CBD5E1"))
                setBackgroundColor(Color.TRANSPARENT)
                background = null
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = 4
                }
                setPadding(16, 0, 16, 0)
                minimumWidth = 0
                minWidth = 0
                setOnClickListener { kaliService?.sendTerminalCommand(seq) }
            }
            row.addView(btn)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingButton() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val handler = Handler(Looper.getMainLooper())
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                showQuickSettingsDialog()
            }
        }

        fabSwitch.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = v.x
                    startY = v.y
                    moved = false
                    longPressed = false
                    handler.postDelayed(longPressRunnable, 420L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        val maxX = (rootContainer.width - v.width).coerceAtLeast(0).toFloat()
                        val maxY = (rootContainer.height - v.height).coerceAtLeast(0).toFloat()
                        v.x = (startX + dx).coerceIn(0f, maxX)
                        v.y = (startY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) {
                        toggleMode()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun setupListeners() {
        btnRetrySetup.setOnClickListener { kaliService?.resetRootfs() }

        btnInstallDesktop.setOnClickListener {
            if (!desktopInstallTriggered) {
                desktopInstallTriggered = true
                btnInstallDesktop.isEnabled = false
                btnInstallDesktop.text = "Đang cài trong Terminal..."
                kaliService?.sendTerminalCommand(
                    "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y kali-themes kali-defaults-desktop kali-menu xfce4 xfce4-terminal xfce4-whiskermenu-plugin xfce4-cpugraph-plugin xfce4-genmon-plugin xfce4-notifyd dbus-x11 tigervnc-standalone-server tigervnc-common novnc websockify x11-xserver-utils && rm -rf /root/.config/xfce4 && ([ -d /etc/skel/.config/xfce4 ] && cp -a /etc/skel/.config/xfce4 /root/.config/xfce4 && touch /root/.config/xfce4/.kalidroid_kali_theme || true) && echo '=== KALI DESKTOP READY ==='\n"
                )
            }
            showDesktopMode = false
            updateModeUi()
            Toast.makeText(this, "Đang cài Kali Desktop trong Terminal...", Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleMode() {
        showDesktopMode = !showDesktopMode
        if (showDesktopMode) {
            kaliService?.refreshCapabilities()
            updateModeUi()
            ensureDesktopStartedIfInstalled(forceRestart = false)
            if (!hintedOnce) {
                hintedOnce = true
                Toast.makeText(this, "Giữ nút nổi hoặc bấm Back để mở Keyboard & cài đặt VNC", Toast.LENGTH_SHORT).show()
            }
        } else {
            updateModeUi()
        }
    }

    private fun computePhoneGeometry(): String {
        val dm = resources.displayMetrics
        val w = if (tabDesktop.width > 100) tabDesktop.width else dm.widthPixels
        val h = if (tabDesktop.height > 100) tabDesktop.height else dm.heightPixels
        val maxSide = maxOf(w, h)
        return if (maxSide > 1600) {
            val scale = 1600f / maxSide
            val sw = ((w * scale) / 2f).roundToInt() * 2
            val sh = ((h * scale) / 2f).roundToInt() * 2
            "${sw.coerceAtLeast(360)}x${sh.coerceAtLeast(360)}"
        } else {
            "${w}x${h}"
        }
    }

    private fun currentDesktopConfig(): Triple<String, Int, Boolean> {
        val resMode = prefs.getString("vnc_res_mode", "auto") ?: "auto"
        val dpi = prefs.getInt("vnc_dpi", 96)
        return if (resMode == "auto") {
            Triple(computePhoneGeometry(), dpi, true)
        } else {
            Triple(resMode, dpi, false)
        }
    }

    private fun ensureDesktopStartedIfInstalled(forceRestart: Boolean) {
        val svc = kaliService ?: return
        val st = svc.state.value
        if (!st.desktopInstalled) return
        if (!forceRestart && svc.isVncAlive()) {
            if (desktopWebView.url?.contains("kalidroid.html") != true) {
                desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
            }
            return
        }
        if (desktopStarting) return
        desktopStarting = true
        val (geometry, dpi, autoResize) = currentDesktopConfig()
        Toast.makeText(this, "Đang bật Desktop ($geometry, ${dpi}dpi)...", Toast.LENGTH_SHORT).show()
        svc.startDesktop(geometry = geometry, dpi = dpi, autoResize = autoResize) { ok, msg ->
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

    private fun showSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (showDesktopMode) {
            desktopWebView.requestFocus()
            desktopWebView.evaluateJavascript("window.focusVnc && window.focusVnc()", null)
            imm.showSoftInput(desktopWebView, InputMethodManager.SHOW_FORCED)
        } else {
            terminalWebView.requestFocus()
            imm.showSoftInput(terminalWebView, InputMethodManager.SHOW_FORCED)
        }
    }

    private fun showQuickSettingsDialog() {
        val resLabel = prefs.getString("vnc_res_mode", "auto").let {
            if (it == "auto") "Theo điện thoại (Auto)" else it
        }
        val dpi = prefs.getInt("vnc_dpi", 96)
        val items = arrayOf(
            "Bật bàn phím (Keyboard)",
            "Kích thước màn hình: $resLabel",
            "Chỉnh DPI: $dpi",
            if (viewOnlyMode) "Chế độ chạm: Chỉ xem (Đang bật)" else "Chế độ chạm: Điều khiển chuột",
            "Gửi phím Menu Kali (Super)",
            "Gửi Ctrl + Alt + Del",
            if (showDesktopMode) "Chuyển sang Terminal" else "Chuyển sang Desktop",
            "Áp dụng & Khởi động lại Desktop",
            "Tắt Desktop VNC",
            "Reset Terminal Shell",
            "Cấp toàn bộ quyền & bỏ tối ưu pin"
        )
        AlertDialog.Builder(this)
            .setTitle("Kalidroid VNC & Tùy chỉnh")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSoftKeyboard()
                    1 -> showResolutionPicker()
                    2 -> showDpiPicker()
                    3 -> {
                        viewOnlyMode = !viewOnlyMode
                        desktopWebView.evaluateJavascript("window.setVncViewOnly && window.setVncViewOnly($viewOnlyMode)", null)
                    }
                    4 -> desktopWebView.evaluateJavascript("window.sendVncSuper && window.sendVncSuper()", null)
                    5 -> desktopWebView.evaluateJavascript("window.sendVncCtrlAltDel && window.sendVncCtrlAltDel()", null)
                    6 -> toggleMode()
                    7 -> {
                        showDesktopMode = true
                        updateModeUi()
                        ensureDesktopStartedIfInstalled(forceRestart = true)
                    }
                    8 -> {
                        kaliService?.stopDesktop()
                        desktopWebView.loadUrl("about:blank")
                        showDesktopMode = false
                        updateModeUi()
                    }
                    9 -> {
                        kaliService?.restartShell()
                        showDesktopMode = false
                        updateModeUi()
                    }
                    10 -> requestSpecialPermissions()
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showResolutionPicker() {
        val options = arrayOf(
            "Theo kích thước điện thoại (Auto)",
            "720x1280",
            "1080x1920",
            "1280x720 (Ngang)",
            "1920x1080 (Full HD Ngang)",
            "Tự nhập kích thước..."
        )
        val values = arrayOf("auto", "720x1280", "1080x1920", "1280x720", "1920x1080", "custom")
        AlertDialog.Builder(this)
            .setTitle("Kích thước màn hình Desktop")
            .setItems(options) { _, idx ->
                val v = values[idx]
                if (v == "custom") {
                    val input = EditText(this).apply {
                        hint = "Ví dụ: 1080x2200"
                        setText(computePhoneGeometry())
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Nhập WidthxHeight")
                        .setView(input)
                        .setPositiveButton("Áp dụng") { _, _ ->
                            val raw = input.text.toString().trim()
                            if (Regex("^\\d{3,4}x\\d{3,4}$").matches(raw)) {
                                prefs.edit().putString("vnc_res_mode", raw).apply()
                                if (showDesktopMode) ensureDesktopStartedIfInstalled(forceRestart = true)
                            } else {
                                Toast.makeText(this, "Sai định dạng (ví dụ 1080x2200)", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Hủy", null)
                        .show()
                } else {
                    prefs.edit().putString("vnc_res_mode", v).apply()
                    if (showDesktopMode) ensureDesktopStartedIfInstalled(forceRestart = true)
                }
            }
            .show()
    }

    private fun showDpiPicker() {
        val options = arrayOf("72 (Nhỏ nhất)", "84 (Nhỏ)", "96 (Mặc định)", "110 (Vừa)", "120", "144 (Lớn)", "Tự nhập DPI...")
        val values = intArrayOf(72, 84, 96, 110, 120, 144, -1)
        AlertDialog.Builder(this)
            .setTitle("Chỉnh DPI Desktop")
            .setItems(options) { _, idx ->
                val v = values[idx]
                if (v < 0) {
                    val input = EditText(this).apply {
                        inputType = InputType.TYPE_CLASS_NUMBER
                        setText(prefs.getInt("vnc_dpi", 96).toString())
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Nhập DPI (60 - 240)")
                        .setView(input)
                        .setPositiveButton("Áp dụng") { _, _ ->
                            val d = input.text.toString().toIntOrNull()?.coerceIn(60, 240)
                            if (d != null) {
                                prefs.edit().putInt("vnc_dpi", d).apply()
                                if (showDesktopMode) ensureDesktopStartedIfInstalled(forceRestart = true)
                            }
                        }
                        .setNegativeButton("Hủy", null)
                        .show()
                } else {
                    prefs.edit().putInt("vnc_dpi", v).apply()
                    if (showDesktopMode) ensureDesktopStartedIfInstalled(forceRestart = true)
                }
            }
            .show()
    }

    private fun observeServiceState() {
        val svc = kaliService ?: return
        lifecycleScope.launch {
            svc.state.collectLatest { st ->
                if (!st.ready) {
                    setupOverlay.visibility = View.VISIBLE
                    fabSwitch.visibility = View.GONE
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
                    fabSwitch.visibility = View.VISIBLE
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

        if (showDesktopMode) {
            desktopInstallBanner.visibility = if (st.desktopInstalled) View.GONE else View.VISIBLE
            fabSwitch.setImageResource(R.drawable.ic_kali_terminal)
        } else {
            fabSwitch.setImageResource(android.R.drawable.ic_menu_gallery)
        }
    }

    private fun requestStorageIfNeeded() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.READ_MEDIA_IMAGES)
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
            perms.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    private fun requestSpecialPermissions() {
        requestStorageIfNeeded()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
    }
}
