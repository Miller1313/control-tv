package com.miller.controltv

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** A newer build published on GitHub Releases. */
data class UpdateInfo(val build: Int, val notes: String, val apkUrl: String)

/**
 * Checks GitHub Releases for a newer APK, downloads it and opens the Android installer.
 * The release tag is "build-N" and N is the app's versionCode, so they compare directly.
 */
class Updater(private val act: Activity) {

    companion object {
        private const val LATEST = "https://api.github.com/repos/Miller1313/control-tv/releases/latest"
    }

    @Suppress("DEPRECATION")
    val currentBuild: Int
        get() {
            val info = act.packageManager.getPackageInfo(act.packageName, 0)
            return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
        }

    /** Network call: run it off the main thread. Returns null when there is nothing newer. */
    fun check(): UpdateInfo? {
        val conn = URL(LATEST).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "ControlTV-app")
        try {
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val build = json.optString("tag_name").removePrefix("build-").toIntOrNull() ?: return null
            if (build <= currentBuild) return null
            val assets = json.optJSONArray("assets") ?: return null
            var url: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
            }
            if (url.isNullOrEmpty()) return null
            return UpdateInfo(build, json.optString("body").trim(), url)
        } finally {
            conn.disconnect()
        }
    }

    /** Network call: downloads the APK, reporting progress from 0 to 100. */
    fun download(info: UpdateInfo, progress: (Int) -> Unit): File {
        val dir = File(act.cacheDir, "updates")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "ControlTV-${info.build}.apk")
        var url = info.apkUrl
        var conn: HttpURLConnection
        var hops = 0
        // GitHub answers with a redirect to its file storage; follow it by hand to be safe.
        while (true) {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "ControlTV-app")
            val code = conn.responseCode
            if (code in 300..399 && hops < 5) {
                url = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                hops++
                continue
            }
            break
        }
        try {
            if (conn.responseCode != 200) throw IllegalStateException("Error ${conn.responseCode} al descargar")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != last) {
                                last = p
                                progress(p)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        return file
    }

    /** Android asks once for permission to install apps from this app. */
    fun canInstall(): Boolean = act.packageManager.canRequestPackageInstalls()

    fun openInstallPermission() {
        act.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName))
        )
    }

    fun install(file: File) {
        val uri = FileProvider.getUriForFile(act, act.packageName + ".files", file)
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(uri, "application/vnd.android.package-archive")
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
    }
}
