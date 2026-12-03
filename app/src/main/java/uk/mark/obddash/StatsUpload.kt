package uk.mark.obddash

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends the day's car numbers (miles, drive/idle time, fuel used) to GitHub, on the
 * "stats" branch of the app's own repo, as days/YYYY-MM-DD.json. A scheduled job copies
 * them onto the Daily stats web page. Pushing to "stats" never starts an app build
 * (builds only run for main).
 *
 * Needs a GitHub key (fine-grained token with Contents read & write on obd-dash),
 * typed in once under Setup.
 */
object StatsUpload {
    const val KEY_TOKEN = "ghStatsToken"
    const val KEY_RESULT = "ghStatsResult"
    private const val REPO = "roe098394/obd-dash"
    private const val BRANCH = "stats"
    private const val API = "https://api.github.com/repos/$REPO"

    @Volatile private var busy = false
    private val main = Handler(Looper.getMainLooper())

    fun hasToken(prefs: SharedPreferences) = !prefs.getString(KEY_TOKEN, "").isNullOrBlank()

    /** Sends in the background; [done] gets a short result line on the main thread. */
    fun send(prefs: SharedPreferences, date: String, data: JSONObject, done: (Boolean, String) -> Unit = { _, _ -> }) {
        val token = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        if (token.isEmpty() || busy) return
        busy = true
        Thread {
            var ok = false
            val msg = try {
                put(token, "days/$date.json", data.toString(2))
                ok = true
                "Sent " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.UK).format(java.util.Date())
            } catch (e: Exception) {
                "Failed: " + (e.message ?: e.javaClass.simpleName)
            }
            busy = false
            prefs.edit().putString(KEY_RESULT, msg).apply()
            main.post { done(ok, msg) }
        }.start()
    }

    private fun put(token: String, path: String, text: String) {
        val body = JSONObject()
            .put("message", "Car stats $path")
            .put("branch", BRANCH)
            .put("content", Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP))
        fileSha(token, path)?.let { body.put("sha", it) }
        var (code, resp) = call(token, "PUT", "$API/contents/$path", body)
        if (code == 404 || code == 422) {
            // First ever send: make the "stats" branch from main, then try again.
            if (makeBranch(token)) {
                val again = call(token, "PUT", "$API/contents/$path", body.apply { remove("sha") })
                code = again.first; resp = again.second
            }
        }
        if (code !in 200..299) throw Exception("GitHub said $code " + shortError(resp))
    }

    private fun fileSha(token: String, path: String): String? {
        val (code, resp) = call(token, "GET", "$API/contents/$path?ref=$BRANCH", null)
        if (code == 401 || code == 403) throw Exception("key not accepted ($code)")
        return if (code == 200) JSONObject(resp).optString("sha").ifEmpty { null } else null
    }

    private fun makeBranch(token: String): Boolean {
        val (have, _) = call(token, "GET", "$API/git/ref/heads/$BRANCH", null)
        if (have == 200) return false
        val (code, resp) = call(token, "GET", "$API/git/ref/heads/main", null)
        if (code != 200) return false
        val sha = JSONObject(resp).getJSONObject("object").getString("sha")
        val (made, _) = call(token, "POST", "$API/git/refs",
            JSONObject().put("ref", "refs/heads/$BRANCH").put("sha", sha))
        return made in 200..299
    }

    private fun shortError(resp: String): String =
        try { JSONObject(resp).optString("message").take(80) } catch (_: Exception) { resp.take(80) }

    private fun call(token: String, method: String, url: String, body: JSONObject?): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "C1-Dash")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally {
            c.disconnect()
        }
    }
}
