package uk.mark.obddash

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Ender-3 at home: reads Moonraker (what Fluidd runs on) over Tailscale, so the dash can show
 * how far through the print it is from anywhere.
 *
 * Address is the Pi's Tailscale IP (100.x.x.x), set in Setup. Port 7125 is Moonraker's own; if the
 * address has a port in it, that's used instead. Moonraker must trust Tailscale addresses
 * (100.64.0.0/10 under [authorization] trusted_clients) or it answers 401.
 */
object Printer {
    const val KEY_ADDR = "printerAddr"

    data class Status(
        val state: String,        // printing, paused, complete, error, cancelled, standby
        val progress: Float,      // 0..1
        val secondsLeft: Long?,   // null until there's enough to guess from
        val file: String,
    )

    @Volatile var last: Status? = null
        private set
    @Volatile var lastError: String = "Not checked yet"
        private set

    private val main = Handler(Looper.getMainLooper())

    fun address(p: SharedPreferences): String = p.getString(KEY_ADDR, "") ?: ""
    fun isSetUp(p: SharedPreferences) = address(p).isNotBlank()

    private fun base(addr: String): String {
        var a = addr.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (!a.contains(':')) a += ":7125"
        return "http://$a"
    }

    /** Asks the printer once, in the background; [done] runs on the main thread (null = couldn't reach it). */
    fun check(p: SharedPreferences, done: (Status?) -> Unit) {
        val addr = address(p)
        if (addr.isBlank()) { done(null); return }
        Thread {
            val s = try {
                val c = URL(base(addr) + "/printer/objects/query?print_stats&display_status&virtual_sdcard")
                    .openConnection() as HttpURLConnection
                c.connectTimeout = 5_000
                c.readTimeout = 5_000
                val code = c.responseCode
                if (code == 401 || code == 403) {
                    lastError = "Printer said no (401) – add 100.64.0.0/10 to trusted_clients in moonraker.conf"
                    null
                } else if (code != 200) {
                    lastError = "Printer answered $code"
                    null
                } else {
                    val st = JSONObject(c.inputStream.bufferedReader().readText())
                        .getJSONObject("result").getJSONObject("status")
                    val ps = st.optJSONObject("print_stats") ?: JSONObject()
                    val ds = st.optJSONObject("display_status")
                    val sd = st.optJSONObject("virtual_sdcard")
                    // display_status follows M73 from the slicer if it sends it; the file position otherwise.
                    var prog = ds?.optDouble("progress", 0.0) ?: 0.0
                    if (prog <= 0.0) prog = sd?.optDouble("progress", 0.0) ?: 0.0
                    val dur = ps.optDouble("print_duration", 0.0)
                    val left = if (prog > 0.02 && dur > 60) ((dur / prog) - dur).toLong().coerceAtLeast(0) else null
                    lastError = ""
                    Status(ps.optString("state", "standby"), prog.toFloat().coerceIn(0f, 1f), left, ps.optString("filename", ""))
                }
            } catch (e: Exception) {
                lastError = "Can't reach the printer – is Tailscale on on this phone, and the Pi on?"
                null
            }
            if (s != null) last = s
            main.post { done(s) }
        }.start()
    }

    /** "1h 12m" / "8m" */
    fun timeText(sec: Long): String {
        val m = (sec + 59) / 60
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
    }
}
