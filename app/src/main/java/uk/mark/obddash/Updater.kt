package uk.mark.obddash

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub for a newer build of the app and installs it.
 * Each GitHub build is published as release "build-N", and N is also the app's versionCode.
 */
class Updater(private val activity: Activity) {

    data class Release(val number: Int, val apkUrl: String)

    private val main = Handler(Looper.getMainLooper())

    fun installedBuild(): Long {
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    /** Calls back with a newer release, or null if up to date, or an error message. */
    fun check(onResult: (Release?, String?) -> Unit) {
        Thread {
            try {
                val latest = fetchLatest()
                val newer = if (latest.number > installedBuild()) latest else null
                main.post { onResult(newer, null) }
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                main.post { onResult(null, msg) }
            }
        }.start()
    }

    private fun fetchLatest(): Release {
        val conn = URL(API).openConnection() as HttpURLConnection
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            if (conn.responseCode != 200) throw IOException("GitHub replied ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val tag = json.getString("tag_name")
            val number = tag.substringAfter("build-").toIntOrNull()
                ?: throw IOException("unexpected release name $tag")
            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) {
                    return Release(number, a.getString("browser_download_url"))
                }
            }
            throw IOException("no APK in release $tag")
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads the APK and hands it to Android's installer (the user taps Install to confirm). */
    fun downloadAndInstall(rel: Release, onError: (String) -> Unit) {
        Thread {
            try {
                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    val conn = openFollowingRedirects(rel.apkUrl)
                    try {
                        session.openWrite("c1-dash.apk", 0, -1).use { out ->
                            conn.inputStream.use { it.copyTo(out) }
                            session.fsync(out)
                        }
                    } finally {
                        conn.disconnect()
                    }
                    val intent = Intent(ACTION_INSTALL).setPackage(activity.packageName)
                    var flags = PendingIntent.FLAG_UPDATE_CURRENT
                    if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                    val pending = PendingIntent.getBroadcast(activity, sessionId, intent, flags)
                    session.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                main.post { onError(msg) }
            }
        }.start()
    }

    // GitHub sends APK downloads through a redirect to another host, so follow it by hand.
    private fun openFollowingRedirects(start: String): HttpURLConnection {
        var url = start
        repeat(5) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            val code = conn.responseCode
            if (code in 300..399) {
                url = conn.getHeaderField("Location") ?: throw IOException("bad redirect")
                conn.disconnect()
            } else if (code == 200) {
                return conn
            } else {
                conn.disconnect()
                throw IOException("download failed ($code)")
            }
        }
        throw IOException("too many redirects")
    }

    companion object {
        const val ACTION_INSTALL = "uk.mark.obddash.INSTALL_STATUS"
        private const val API = "https://api.github.com/repos/roe098394/obd-dash/releases/latest"
    }
}
