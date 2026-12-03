package uk.mark.obddash

import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Radio button: streams one chosen internet radio station over the hotspot, through media
 * audio (the Bluetooth speaker). Stations are found by name from the free radio-browser.info
 * directory, so any UK station (Metro Radio, Capital North East, BBC Newcastle...) can be picked.
 */
class Radio(private val prefs: SharedPreferences) {
    data class Station(val name: String, val url: String)

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    var playing = false
        private set
    /** True once sound is actually coming out (not just tuning in). */
    var sounding = false
        private set

    val station: Station?
        get() {
            val n = prefs.getString(KEY_NAME, null) ?: return null
            val u = prefs.getString(KEY_URL, null) ?: return null
            return Station(n, u)
        }

    fun choose(s: Station) {
        prefs.edit().putString(KEY_NAME, s.name).putString(KEY_URL, s.url).apply()
    }

    /** Starts the chosen station; [status] gets short messages for the dash's status line. */
    fun play(status: (String) -> Unit) {
        val s = station ?: return
        stop()
        val mp = MediaPlayer()
        player = mp
        playing = true
        try {
            mp.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            mp.setDataSource(s.url)
            mp.setOnPreparedListener {
                if (player === it) {
                    it.setVolume(1f, 1f)
                    it.start()
                    sounding = true
                    status("Playing ${s.name}")
                }
            }
            mp.setOnErrorListener { p, what, extra ->
                if (player === p) { stop(); status("Radio: couldn't play ${s.name} ($what/$extra). Try another station.") }
                true
            }
            status("Tuning in to ${s.name}…")
            mp.prepareAsync()
            // Never sit "on" in silence: give up if the stream hasn't started in 15 s.
            main.postDelayed({
                if (player === mp && !sounding) {
                    stop()
                    status("Radio: ${s.name} didn't start. Check the hotspot, or hold Radio to pick another station.")
                }
            }, 15_000)
        } catch (e: Exception) {
            stop()
            status("Radio: couldn't play ${s.name}")
        }
    }

    fun stop() {
        playing = false
        sounding = false
        player?.let { try { it.reset(); it.release() } catch (_: Exception) {} }
        player = null
    }

    /** Looks stations up by name in the background (UK first). */
    fun search(name: String, done: (List<Station>?, String?) -> Unit) {
        Thread {
            try {
                val q = URLEncoder.encode(name.trim(), "UTF-8")
                val list = ArrayList<Station>()
                val seen = HashSet<String>()
                for (path in listOf(
                    "/json/stations/search?name=$q&countrycode=GB&hidebroken=true&order=clickcount&reverse=true&limit=25",
                    "/json/stations/search?name=$q&hidebroken=true&order=clickcount&reverse=true&limit=15",
                )) {
                    val arr = fetch(path)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val n = o.optString("name").trim()
                        val u = o.optString("url_resolved").ifEmpty { o.optString("url") }.trim()
                        if (n.isEmpty() || u.isEmpty() || !seen.add(n.lowercase())) continue
                        list.add(Station(n, u))
                    }
                    if (list.size >= 8) break
                }
                main.post { done(list, null) }
            } catch (e: Exception) {
                main.post { done(null, e.message ?: e.javaClass.simpleName) }
            }
        }.start()
    }

    /** The directory runs on several mirror servers; try each until one answers. */
    private fun fetch(path: String): JSONArray {
        var last: Exception? = null
        for (host in SERVERS) {
            try {
                val c = URL("https://$host$path").openConnection() as HttpURLConnection
                c.connectTimeout = 8_000
                c.readTimeout = 15_000
                c.setRequestProperty("User-Agent", "C1-Dash")
                try { return JSONArray(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() }
            } catch (e: Exception) { last = e }
        }
        throw last ?: Exception("no station directory reachable")
    }

    companion object {
        const val KEY_NAME = "radioName"
        const val KEY_URL = "radioUrl"
        private val SERVERS = listOf(
            "de1.api.radio-browser.info", "fi1.api.radio-browser.info",
            "nl1.api.radio-browser.info", "all.api.radio-browser.info",
        )
    }
}
