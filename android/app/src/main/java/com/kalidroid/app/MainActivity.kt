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
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var desktopLoaded = false

    private lateinit var desktopWebView: WebView
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var loadingStatusText: TextView
    private lateinit var loadingErrorText: TextView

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
        applyFullscreen()
        setContentView(R.layout.activity_main)

        desktopWebView = findViewById(R.id.desktopWebView)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        loadingSpinner = findViewById(R.id.loadingSpinner)
        loadingStatusText = findViewById(R.id.loadingStatusText)
        loadingErrorText = findViewById(R.id.loadingErrorText)

        desktopWebView.setBackgroundColor(Color.BLACK)
        desktopWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        desktopWebView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        desktopWebView.webViewClient = WebViewClient()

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
        kaliService?.ensureAlive(computePhoneGeometry())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyFullscreen()
        desktopWebView.postDelayed({
            desktopWebView.evaluateJavascript("window.triggerDesktopResize && window.triggerDesktopResize()", null)
        }, 180L)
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
        lifecycleScope.launch {
            svc.state.collectLatest { st ->
                if (st.ready) {
                    loadingOverlay.visibility = View.GONE
                    if (!desktopLoaded) {
                        desktopLoaded = true
                        desktopWebView.loadUrl("http://localhost:6080/kalidroid.html")
                    }
                } else {
                    loadingOverlay.visibility = View.VISIBLE
                    if (st.error != null) {
                        loadingSpinner.visibility = View.GONE
                        loadingStatusText.visibility = View.GONE
                        loadingErrorText.visibility = View.VISIBLE
                        loadingErrorText.text = st.error
                    } else {
                        loadingSpinner.visibility = View.VISIBLE
                        loadingErrorText.visibility = View.GONE
                        if (!st.status.isNullOrBlank()) {
                            loadingStatusText.visibility = View.VISIBLE
                            loadingStatusText.text = st.status
                        } else {
                            loadingStatusText.visibility = View.GONE
                        }
                    }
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
                        startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 200)
                        return
                    }
                }
            }
            runCatching {
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
            }
        }
    }
}
