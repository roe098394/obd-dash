package uk.mark.obddash

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * The companion's voice. With an ElevenLabs key it uses a natural paid voice (picked in the
 * companion's settings); without one, or if there's no signal, it falls back to the phone's own
 * voice. Plays as media, so it comes out of the Bluetooth speaker like the radio.
 */
class Voice(private val context: Context, private val prefs: SharedPreferences) {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var pendingDone: (() -> Unit)? = null
    @Volatile private var generation = 0
    /** Changes whenever a new reply starts or speech is stopped. */
    val replyId: Int get() = generation

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { finish() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { finish() } }
        })
    }

    private fun elevenKey() = prefs.getString(KEY_ELEVEN, "")?.trim() ?: ""
    fun voiceId(): String = prefs.getString(KEY_VOICE_ID, DEFAULT_VOICE)?.ifEmpty { DEFAULT_VOICE } ?: DEFAULT_VOICE
    fun voiceName(): String = prefs.getString(KEY_VOICE_NAME, DEFAULT_VOICE_NAME) ?: DEFAULT_VOICE_NAME
    val usingPaid: Boolean get() = elevenKey().isNotEmpty()

    /** True while speaking down the radio's call link instead of as media. */
    private var viaCall = false

    /**
     * Says [text]; [done] runs once it's finished (or failed), on the main thread.
     * [throughCall]: the radio's hands-free call link is open (it was listening on the car mic),
     * so speak down that – the radio mutes media while it's in call mode.
     */
    fun say(text: String, throughCall: Boolean = false, done: () -> Unit) {
        begin(throughCall, done)
        if (text.isBlank()) { end(); return }
        // First sentence on its own so he starts talking sooner; the rest is fetched meanwhile.
        splitFirst(text).forEach { add(it) }
        end()
    }

    // ---------- Speaking in pieces (the reply streams in a sentence at a time) ----------

    private val fetcher = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val qParts = ArrayList<String>()
    private val qFiles = ArrayList<File?>()
    private val qReady = ArrayList<Boolean>()
    private var qNext = 0
    private var qClosed = false
    private var qWaiting = false
    private var qPhoneFrom = -1   // a paid clip failed: the phone's voice says the rest from here

    /** Starts a new reply; [done] runs once all of it has been said. Main thread only. */
    fun begin(throughCall: Boolean = false, done: () -> Unit) {
        stop()
        viaCall = throughCall
        pendingDone = done
        ++generation
        qParts.clear(); qFiles.clear(); qReady.clear()
        qNext = 0; qClosed = false; qWaiting = true; qPhoneFrom = -1
    }

    /** Adds the next bit of the reply; with a paid voice it's fetched straight away. */
    fun add(text: String) {
        val t = text.trim()
        if (t.isEmpty() || qClosed) return
        val i = qParts.size
        qParts.add(t); qFiles.add(null); qReady.add(false)
        if (!usingPaid || qPhoneFrom >= 0) return
        val gen = generation
        fetcher.execute {
            if (gen != generation) return@execute
            val f = fetchPaid(t, i % 4)
            main.post {
                if (gen != generation || i >= qReady.size) return@post
                qFiles[i] = f
                qReady[i] = true
                if (qWaiting) playNext(gen)
            }
        }
    }

    /** No more is coming for this reply. */
    fun end() {
        if (qClosed) return
        qClosed = true
        if (!usingPaid) {
            val all = qParts.joinToString(" ")
            if (all.isBlank()) finish() else phoneSay(all)
            return
        }
        if (qWaiting) playNext(generation)
    }

    private fun playNext(gen: Int) {
        if (gen != generation) return
        if (qPhoneFrom >= 0) {
            qWaiting = true
            if (qClosed) { qWaiting = false; phoneSay(qParts.drop(qPhoneFrom).joinToString(" ")) }
            return
        }
        val i = qNext
        if (i >= qParts.size) {
            qWaiting = true
            if (qClosed) { qWaiting = false; finish() }
            return
        }
        if (!qReady[i]) { qWaiting = true; return }
        qWaiting = false
        val f = qFiles[i]
        if (f == null) { qPhoneFrom = i; playNext(gen); return }
        qNext = i + 1
        play(f) { playNext(gen) }
    }

    /** First sentence, then the rest (if there is any worth splitting off). */
    private fun splitFirst(text: String): List<String> {
        val m = Regex("^(.{12,}?[.!?])\\s+(.+)$", RegexOption.DOT_MATCHES_ALL).find(text.trim())
            ?: return listOf(text)
        return listOf(m.groupValues[1], m.groupValues[2])
    }

    fun stop() {
        generation++
        try { tts?.stop() } catch (_: Exception) {}
        player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        player = null
        pendingDone = null
    }

    fun shutdown() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private fun finish() {
        val d = pendingDone
        pendingDone = null
        d?.invoke()
    }

    private fun phoneSay(text: String) {
        if (!ttsReady) { finish(); return }
        val params = Bundle()
        if (viaCall) params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "companion")
    }

    private fun play(f: File, then: () -> Unit = { finish() }) {
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(if (viaCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { it.release(); if (player === it) player = null; then() }
            mp.setOnErrorListener { _, _, _ -> then(); true }
            player?.let { try { it.release() } catch (_: Exception) {} }
            mp.prepare()
            mp.start()
            player = mp
        } catch (e: Exception) {
            then()
        }
    }

    /**
     * Short lines (camera warnings, "Yeah?", set phrases) are kept once they've been paid for, so
     * the same line in the same voice never costs ElevenLabs credits twice.
     */
    private fun savedLine(text: String): File {
        val dir = File(context.filesDir, "said_lines").apply { mkdirs() }
        val id = (voiceId() + "|" + text.trim().lowercase()).hashCode().toUInt().toString(16)
        return File(dir, "$id.mp3")
    }

    private fun fetchPaid(text: String, part: Int = 0): File? {
        val keep = text.length <= SAVE_MAX_CHARS
        if (keep) {
            val f = savedLine(text)
            if (f.length() > 0) return f
        }
        val got = fetchPaidNow(text, part) ?: return null
        if (keep) try {
            val f = savedLine(text)
            got.copyTo(f, overwrite = true)
            // Keep the store small: drop the oldest once there are plenty.
            val all = f.parentFile?.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
            if (all.size > SAVE_MAX_FILES) all.take(all.size - SAVE_MAX_FILES).forEach { it.delete() }
        } catch (_: Exception) {}
        return got
    }

    /**
     * How many ElevenLabs credits are left this month, as text for the settings menu,
     * or an error. Needs the key to be allowed to read the user's account.
     */
    fun creditsLeft(done: (String) -> Unit) {
        val k = elevenKey()
        if (k.isEmpty()) { done("No ElevenLabs key added"); return }
        Thread({
            val text = try {
                val conn = (URL("https://api.elevenlabs.io/v1/user/subscription").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 20_000
                    setRequestProperty("xi-api-key", k)
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code !in 200..299) {
                    if (code == 401) "ElevenLabs won't say – the key needs “User: Read” allowed (make a new key on elevenlabs.io with that ticked)"
                    else "ElevenLabs said $code"
                } else {
                    val j = JSONObject(body)
                    val used = j.optLong("character_count")
                    val limit = j.optLong("character_limit")
                    val left = (limit - used).coerceAtLeast(0)
                    val pct = if (limit > 0) (used * 100 / limit) else 0
                    val reset = j.optLong("next_character_count_reset_unix", 0L)
                    val resetText = if (reset > 0) "\nResets " + java.text.SimpleDateFormat("d MMMM", java.util.Locale.UK).format(java.util.Date(reset * 1000)) else ""
                    "%,d of %,d credits left (%d%% used)".format(left, limit, pct) + resetText
                }
            } catch (e: Exception) {
                "Couldn't reach ElevenLabs (${e.javaClass.simpleName})"
            }
            main.post { done(text) }
        }, "credits").start()
    }

    /** Asks ElevenLabs to read the text out; returns the MP3 file or null on any problem. */
    private fun fetchPaidNow(text: String, part: Int = 0): File? = try {
        val conn = (URL("https://api.elevenlabs.io/v1/text-to-speech/${voiceId()}?output_format=mp3_22050_32")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("xi-api-key", elevenKey())
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "audio/mpeg")
        }
        val body = JSONObject().put("text", text).put("model_id", "eleven_flash_v2_5")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode in 200..299) {
            val f = File(context.cacheDir, "companion_say_$part.mp3")
            conn.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
            conn.disconnect()
            f
        } else { conn.disconnect(); null }
    } catch (e: Exception) { null }

    data class VoiceChoice(val id: String, val name: String, val about: String)

    /** The voices on his ElevenLabs account (including their ready-made ones), for the picker. */
    fun listVoices(done: (List<VoiceChoice>?, String?) -> Unit) {
        val k = elevenKey()
        if (k.isEmpty()) { done(null, "Add an ElevenLabs key first"); return }
        Thread({
            try {
                val conn = (URL("https://api.elevenlabs.io/v1/voices").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 20_000
                    setRequestProperty("xi-api-key", k)
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code !in 200..299) { main.post { done(null, "ElevenLabs said $code") }; return@Thread }
                val arr = JSONObject(body).getJSONArray("voices")
                val list = ArrayList<VoiceChoice>()
                for (i in 0 until arr.length()) {
                    val v = arr.getJSONObject(i)
                    val labels = v.optJSONObject("labels")
                    val about = listOfNotNull(
                        labels?.optString("accent")?.takeIf { it.isNotEmpty() },
                        labels?.optString("gender")?.takeIf { it.isNotEmpty() },
                        labels?.optString("age")?.takeIf { it.isNotEmpty() },
                    ).joinToString(", ")
                    list.add(VoiceChoice(v.getString("voice_id"), v.optString("name", "Voice"), about))
                }
                // British voices first.
                list.sortByDescending { it.about.contains("british", ignoreCase = true) }
                main.post { done(list, null) }
            } catch (e: Exception) {
                main.post { done(null, "Couldn't reach ElevenLabs (${e.javaClass.simpleName})") }
            }
        }, "voices").start()
    }

    companion object {
        private const val SAVE_MAX_CHARS = 120
        private const val SAVE_MAX_FILES = 300
        const val KEY_ELEVEN = "companionElevenKey"
        const val KEY_VOICE_ID = "companionVoiceId"
        const val KEY_VOICE_NAME = "companionVoiceName"
        /** ElevenLabs' ready-made "George": a warm British man's voice. */
        const val DEFAULT_VOICE = "JBFqnCBsd6RMkjVDRZzb"
        const val DEFAULT_VOICE_NAME = "George (British)"
    }
}
