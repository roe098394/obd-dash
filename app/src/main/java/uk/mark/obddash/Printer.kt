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
        /** Started but nothing extruded yet (heating, levelling). */
        val warmingUp: Boolean = false,
    )

    /** Where the real moves start/end in each file (after the slicer's header and thumbnails). */
    private val byteRange = HashMap<String, Pair<Long, Long>>()

    private fun get(url: String): JSONObject? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 5_000
        return if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null
    }

    /** gcode_start_byte / gcode_end_byte from Moonraker's file info, cached per file. */
    private fun rangeFor(base: String, file: String): Pair<Long, Long>? {
        if (file.isBlank()) return null
        byteRange[file]?.let { return it }
        return try {
            val m = get(base + "/server/files/metadata?filename=" + java.net.URLEncoder.encode(file, "UTF-8"))
                ?.optJSONObject("result") ?: return null
            val a = m.optLong("gcode_start_byte", -1); val b = m.optLong("gcode_end_byte", -1)
            if (a >= 0 && b > a) (a to b).also { byteRange[file] = it } else null
        } catch (_: Exception) { null }
    }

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
                val c = URL(base(addr) + "/printer/objects/query?print_stats&virtual_sdcard")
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
                    val sd = st.optJSONObject("virtual_sdcard")
                    val file = ps.optString("filename", "")
                    // Same as Fluidd: how far through the actual moves, not counting the slicer's header and
                    // thumbnails at the top of the file (that's why it used to say 2% before it had started).
                    val pos = sd?.optLong("file_position", 0) ?: 0
                    val range = rangeFor(base(addr), file)
                    var prog = if (range != null)
                        ((pos - range.first).toDouble() / (range.second - range.first)).coerceIn(0.0, 1.0)
                    else sd?.optDouble("progress", 0.0) ?: 0.0
                    val state = ps.optString("state", "standby")
                    val warming = state == "printing" && ps.optDouble("filament_used", 0.0) <= 0.0
                    if (warming) prog = 0.0
                    if (state == "complete") prog = 1.0
                    val dur = ps.optDouble("print_duration", 0.0)
                    val left = if (!warming && prog > 0.02 && dur > 60) ((dur / prog) - dur).toLong().coerceAtLeast(0) else null
                    lastError = ""
                    Status(state, prog.toFloat(), left, file, warming)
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
