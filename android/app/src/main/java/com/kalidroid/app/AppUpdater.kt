package com.kalidroid.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object AppUpdater {
    private const val RELEASE_API = "https://api.github.com/repos/nyxis292-sudo/Kalidroid/releases/latest"

    @Volatile
    private var checkedThisLaunch = false

    fun checkInBackground(activity: Activity) {
        if (checkedThisLaunch) return
        checkedThisLaunch = true

        thread(isDaemon = true, name = "kalidroid-updater") {
            runCatching {
                val conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "Kalidroid-App")
                }
                if (conn.responseCode != 200) return@thread
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val title = json.optString("name", "")
                val remoteCode = Regex("vc:(\\d+)").find(title)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@thread
                if (remoteCode <= BuildConfig.VERSION_CODE) return@thread

                val assets = json.optJSONArray("assets") ?: return@thread
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) {
                        apkUrl = a.optString("browser_download_url")
                        break
                    }
                }
                if (apkUrl.isNullOrBlank()) return@thread

                val outFile = File(activity.cacheDir, "Kalidroid-update.apk")
                val dl = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 60000
                    instanceFollowRedirects = true
                }
                if (dl.responseCode != 200) return@thread
                dl.inputStream.use { inp ->
                    FileOutputStream(outFile).use { out ->
                        inp.copyTo(out, 65536)
                    }
                }

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    promptInstall(activity, outFile)
                }
            }
        }
    }

    private fun promptInstall(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
            return
        }
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { activity.startActivity(intent) }
    }
}
