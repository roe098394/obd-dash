package uk.mark.obddash

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Radio button: streams one chosen internet radio station over the hotspot, through media
 * audio (the Bluetooth speaker). Stations are found by name from the free radio-browser.info
 * directory, so any UK station (Metro Radio, Capital North East, BBC Newcastle...) can be picked.
 */
class Radio(private val context: Context, private val prefs: SharedPreferences) {
    data class Station(val name: String, val url: String)

    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    var playing = false
        private set
    /** True once sound is actually coming out (not just tuning in). */
    var sounding = false
        private set

    /** The station the Radio button plays: whichever preset was picked last. */
    val station: Station?
        get() {
            val n = prefs.getString(KEY_NAME, null) ?: return null
            val u = prefs.getString(KEY_URL, null) ?: return null
            return Station(n, u)
        }

    fun choose(s: Station) {
        prefs.edit().putString(KEY_NAME, s.name).putString(KEY_URL, s.url).apply()
    }

    /** Preset slots (PRESETS of them); empty slots are null. The first-ever station becomes preset 1. */
    fun presets(): MutableList<Station?> {
        val list = MutableList<Station?>(PRESETS) { null }
        val raw = prefs.getString(KEY_PRESETS, null)
        if (raw == null) {
            list[0] = station
            return list
        }
        try {
            val arr = JSONArray(raw)
            for (i in 0 until minOf(arr.length(), PRESETS)) {
                val o = arr.optJSONObject(i) ?: continue
                list[i] = Station(o.getString("name"), o.getString("url"))
            }
        } catch (_: Exception) {}
        return list
    }

    fun setPreset(slot: Int, s: Station?) {
        val list = presets()
        list[slot] = s
        val arr = JSONArray()
        for (st in list) arr.put(if (st == null) org.json.JSONObject.NULL
            else org.json.JSONObject().put("name", st.name).put("url", st.url))
        prefs.edit().putString(KEY_PRESETS, arr.toString()).apply()
    }

    /** Starts the chosen station; [status] gets short messages for the dash's status line. */
    fun play(status: (String) -> Unit) {
        val s = station ?: return
        stop()
        try {
            // ExoPlayer copes with far more stations than MediaPlayer: AAC, HLS (.m3u8),
            // playlists, and http -> https redirects, which many UK streams use.
            val http = DefaultHttpDataSource.Factory()
                .setUserAgent(UA)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
            val mp = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(http))
                .build()
            player = mp
            playing = true
            mp.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            mp.volume = 1f
            mp.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (player === mp && state == Player.STATE_READY && !sounding) {
                        sounding = true
                        status("Playing ${s.name}")
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (player === mp) { stop(); status("Radio: couldn't play ${s.name} (${error.errorCodeName}). Hold Radio to pick another station.") }
                }
            })
            mp.setMediaItem(MediaItem.fromUri(s.url))
            mp.playWhenReady = true
            mp.prepare()
            status("Tuning in to ${s.name}…")
            // Never sit "on" in silence: give up if the stream hasn't started in 25 s.
            main.postDelayed({
                if (player === mp && !sounding) {
                    stop()
                    status("Radio: ${s.name} didn't start. Hold Radio to pick another station.")
                }
            }, 25_000)
        } catch (e: Exception) {
            stop()
            status("Radio: couldn't play ${s.name}")
        }
    }

    fun stop() {
        playing = false
        sounding = false
        player?.let { try { it.stop(); it.release() } catch (_: Exception) {} }
        player = null
    }

    /** Looks stations up by name in the background (UK first). */
    fun search(name: String, done: (List<Station>?, String?) -> Unit) {
        Thread {
            try {
                val q = URLEncoder.encode(name.trim(), "UTF-8")
                val found = ArrayList<Station>()
                val seen = HashSet<String>()
                for (path in listOf(
                    "/json/stations/search?name=$q&countrycode=GB&hidebroken=true&lastcheckok=1&order=clickcount&reverse=true&limit=30",
                    "/json/stations/search?name=$q&hidebroken=true&lastcheckok=1&order=clickcount&reverse=true&limit=20",
                )) {
                    val arr = fetch(path)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val n = o.optString("name").trim()
                        val u = o.optString("url_resolved").ifEmpty { o.optString("url") }.trim()
                        if (n.isEmpty() || u.isEmpty() || !seen.add(n.lowercase())) continue
                        found.add(Station(n, u))
                    }
                    if (found.size >= 12) break
                }
                // Only offer stations that actually answer from this phone right now.
                val pool = Executors.newFixedThreadPool(8)
                val checks = found.map { st -> pool.submit<Boolean> { works(st.url) } }
                val list = found.filterIndexed { i, _ ->
                    try { checks[i].get(12, TimeUnit.SECONDS) } catch (_: Exception) { false }
                }
                pool.shutdownNow()
                main.post { done(list, null) }
            } catch (e: Exception) {
                main.post { done(null, e.message ?: e.javaClass.simpleName) }
            }
        }.start()
    }

    /** Opens the stream briefly: true if it answers with audio (or an audio playlist). */
    private fun works(start: String): Boolean {
        var url = start
        repeat(5) {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 6_000
                c.readTimeout = 6_000
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Icy-MetaData", "0")
                val code = c.responseCode
                if (code in 300..399) {
                    url = URL(URL(url), c.getHeaderField("Location") ?: return false).toString()
                    return@repeat
                }
                if (code != 200) return false
                val type = (c.contentType ?: "").lowercase()
                val ok = type.startsWith("audio/") || type.contains("mpegurl") || type.contains("ogg") ||
                    type.contains("aac") || type.contains("octet-stream") || url.lowercase().contains(".m3u8")
                if (!ok) return false
                val buf = ByteArray(2048)
                return c.inputStream.read(buf) > 0
            } catch (_: Exception) {
                return false
            } finally {
                c.disconnect()
            }
        }
        return false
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
        const val KEY_PRESETS = "radioPresets"
        const val PRESETS = 6
        private const val UA = "C1-Dash/1.0 (Android)"
        private val SERVERS = listOf(
            "de1.api.radio-browser.info", "fi1.api.radio-browser.info",
            "nl1.api.radio-browser.info", "all.api.radio-browser.info",
        )
    }
}
