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
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var kaliService: KaliForegroundService? = null
    private var bound = false
    private var desktopLoaded = false

    private lateinit var desktopWebView: WebView
    private lateinit var loadingOverlay: FrameLayout

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as KaliForegroundService.LocalBinder
            kaliService = binder.getService()
            bound = true
            kaliService?.startAll(computePhoneGeometry(), 96)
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
        setContentView(R.layout.activity_main)

        desktopWebView = findViewById(R.id.desktopWebView)
        loadingOverlay = findViewById(R.id.loadingOverlay)

        desktopWebView.setBackgroundColor(Color.BLACK)
        desktopWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        desktopWebView.webViewClient = WebViewClient()

        requestAllPermissionsIfNeeded()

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

    private fun requestAllPermissionsIfNeeded() {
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
}
