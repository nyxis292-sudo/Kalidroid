package com.kalidroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var desktopLoaded = false
    private var observeJob: Job? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var skipBatteryPromptOnce = false

    private lateinit var desktopWebView: WebView
    private lateinit var loadingOverlay: View

    inner class AndroidBridge {
        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                desktopWebView.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                desktopWebView.postDelayed({
                    imm.showSoftInput(desktopWebView, 0)
                }, 30)
            }
        }

        @JavascriptInterface
        fun hideKeyboard() {
            runOnUiThread {
                desktopWebView.clearFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(desktopWebView.windowToken, 0)
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode == android.view.KeyEvent.KEYCODE_DEL) {
            desktopWebView.evaluateJavascript("window.onNativeBackspace && window.onNativeBackspace()", null)
        }
        return super.dispatchKeyEvent(event)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as KaliForegroundService.LocalBinder
            kaliService = binder.getService()
            bound = true
            kaliService?.startAll(computePhoneGeometry(), 56)
            observeState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            kaliService = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        setContentView(R.layout.activity_main)

        desktopWebView = findViewById(R.id.desktopWebView)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        lastWidth = resources.displayMetrics.widthPixels
        lastHeight = resources.displayMetrics.heightPixels

        configureWebView(desktopWebView)

        requestRequiredPermissions()
        AppUpdater.checkInBackground(this)

        val svcIntent = Intent(this, KaliForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
        desktopWebView.onResume()
        desktopWebView.resumeTimers()
        kaliService?.ensureAlive(computePhoneGeometry())
        if (skipBatteryPromptOnce) {
            skipBatteryPromptOnce = false
        } else {
            val prefs = getSharedPreferences("kalidroid_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("asked_home", false)) {
                requestBatteryExemptionIfNeeded(prefs)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        wv.setBackgroundColor(Color.BLACK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        wv.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    desktopLoaded = false
                    wv.postDelayed({
                        if (!isFinishing && !isDestroyed && !desktopLoaded && kaliService?.state?.value?.ready == true) {
                            desktopLoaded = true
                            desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
                        }
                    }, 500L)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                val parent = desktopWebView.parent as? ViewGroup ?: return true
                val lp = desktopWebView.layoutParams
                val idx = parent.indexOfChild(desktopWebView)
                parent.removeView(desktopWebView)
                runCatching { desktopWebView.destroy() }

                val fresh = WebView(this@MainActivity)
                fresh.id = R.id.desktopWebView
                configureWebView(fresh)
                parent.addView(fresh, idx.coerceAtLeast(0), lp)
                desktopWebView = fresh
                desktopLoaded = false
                if (kaliService?.state?.value?.ready == true) {
                    desktopLoaded = true
                    desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
                }
                return true
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyFullscreen()
        val dm = resources.displayMetrics
        if (dm.widthPixels != lastWidth || dm.heightPixels != lastHeight) {
            lastWidth = dm.widthPixels
            lastHeight = dm.heightPixels
            desktopWebView.postDelayed({
                desktopWebView.evaluateJavascript("window.triggerDesktopResize && window.triggerDesktopResize()", null)
            }, 180L)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyFullscreen()
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun applyFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun observeState() {
        val svc = kaliService ?: return
        observeJob?.cancel()
        observeJob = lifecycleScope.launch {
            svc.state.collectLatest { st ->
                if (st.ready) {
                    loadingOverlay.visibility = View.GONE
                    if (!desktopLoaded) {
                        desktopLoaded = true
                        desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
                    }
                } else {
                    loadingOverlay.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun computePhoneGeometry(): String {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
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

    private fun isDefaultHomeLauncher(): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved?.activityInfo?.packageName == packageName
    }

    @Suppress("DEPRECATION")
    private fun requestRequiredPermissions() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            val perms = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            val missing = perms.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
            }
        }
        val prefs = getSharedPreferences("kalidroid_prefs", Context.MODE_PRIVATE)
        if (!isDefaultHomeLauncher() && !prefs.getBoolean("asked_home", false)) {
            prefs.edit().putBoolean("asked_home", true).apply()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                    runCatching {
                        skipBatteryPromptOnce = true
                        startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 200)
                        return
                    }
                }
            }
            runCatching {
                skipBatteryPromptOnce = true
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
                return
            }
        }
        requestBatteryExemptionIfNeeded(prefs)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemptionIfNeeded(prefs: android.content.SharedPreferences) {
        if (prefs.getBoolean("asked_battery_opt", false)) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            prefs.edit().putBoolean("asked_battery_opt", true).apply()
            return
        }
        prefs.edit().putBoolean("asked_battery_opt", true).apply()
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
