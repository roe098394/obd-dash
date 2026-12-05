package uk.mark.obddash

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/**
 * The companion's hearing. Listens for one thing Mark says and hands back the words.
 *
 * Two ways, picked automatically:
 *  1. ElevenLabs speech-to-text, if an ElevenLabs key is set. The phone listens itself, waits
 *     until he stops talking, then sends just that bit of audio off to be typed out. Works on
 *     the P30 Pro without Google.
 *  2. Otherwise the phone's own speech recogniser, if it has one (needs Google's speech service,
 *     which the Huawei may not have).
 */
class Ears(private val context: Context, private val prefs: SharedPreferences) {

    interface Listener {
        /** Mic is open and waiting. */
        fun onListening()
        /** He started talking (a sound was heard). */
        fun onHeard()
        /** Words he said, or null if nothing usable was heard. [error] explains a real problem. */
        fun onDone(text: String?, error: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var busy = false
    /** Bumped on every listen/stop, so an old listen that's still winding down knows it's finished with. */
    @Volatile private var session = 0
    @Volatile private var micOpen = false
    private var recognizer: SpeechRecognizer? = null

    val usingCloud: Boolean get() = elevenKey().isNotEmpty()

    fun canHear(): Boolean = usingCloud || SpeechRecognizer.isRecognitionAvailable(context)

    private fun elevenKey() = prefs.getString(Voice.KEY_ELEVEN, "")?.trim() ?: ""

    /**
     * Listens once. [waitMs] is how long to wait for him to start talking before giving up
     * (short for the talk button, long for always-listening).
     */
    fun listen(waitMs: Long, l: Listener) {
        if (busy) return
        val mine = ++session
        if (usingCloud) listenCloud(mine, waitMs, l)
        else if (SpeechRecognizer.isRecognitionAvailable(context)) listenPhone(mine, l)
        else l.onDone(null, "This phone has no speech recogniser. Add an ElevenLabs key in the companion's settings so it can hear you.")
    }

    fun stop() {
        session++
        recognizer?.let { try { it.cancel(); it.destroy() } catch (_: Exception) {} }
        recognizer = null
        busy = false
    }

    // ---------- Phone's own recogniser ----------

    private fun listenPhone(mine: Int, l: Listener) {
        busy = true
        val rec = try { SpeechRecognizer.createSpeechRecognizer(context) } catch (e: Exception) { null }
        if (rec == null) { busy = false; l.onDone(null, "Couldn't start the phone's speech recogniser"); return }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { l.onListening() }
            override fun onBeginningOfSpeech() { l.onHeard() }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                if (mine != session) return
                finishPhone()
                val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                l.onDone(null, if (quiet) null else "Speech recogniser error $error")
            }
            override fun onResults(results: Bundle?) {
                if (mine != session) return
                finishPhone()
                val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                l.onDone(words?.trim()?.ifEmpty { null }, null)
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-GB")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try { rec.startListening(intent) } catch (e: Exception) {
            finishPhone(); l.onDone(null, "Couldn't start listening")
        }
    }

    private fun finishPhone() {
        recognizer?.let { try { it.destroy() } catch (_: Exception) {} }
        recognizer = null
        busy = false
    }

    // ---------- Own mic + ElevenLabs ----------

    @SuppressLint("MissingPermission")
    private fun listenCloud(mine: Int, waitMs: Long, l: Listener) {
        busy = true
        Thread({
            var rec: AudioRecord? = null
            try {
                // Let an earlier listen let go of the mic first.
                var waited = 0
                while (micOpen && waited < 1500) { Thread.sleep(50); waited += 50 }
                if (mine != session) return@Thread
                micOpen = true
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release(); rec = null; micOpen = false
                    busy = false
                    main.post { l.onDone(null, "Couldn't open the microphone – is mic permission on?") }
                    return@Thread
                }
                rec.startRecording()
                main.post { l.onListening() }

                val frame = ShortArray(RATE / 50)          // 20 ms
                val pcm = ByteArrayOutputStream()
                val preRoll = ArrayDeque<ShortArray>()      // keep the start of the first word
                var noise = 300.0                          // learned background level
                var talking = false
                var loudFrames = 0
                var quietMs = 0
                var talkMs = 0
                val started = System.currentTimeMillis()

                while (mine == session) {
                    val n = rec.read(frame, 0, frame.size)
                    if (n <= 0) continue
                    var sum = 0L
                    for (i in 0 until n) sum += abs(frame[i].toInt())
                    val level = sum.toDouble() / n
                    val loud = level > maxOf(noise * 2.6, 500.0)
                    if (!talking) {
                        if (!loud) noise = noise * 0.97 + level * 0.03
                        preRoll.addLast(frame.copyOf(n))
                        while (preRoll.size > 15) preRoll.removeFirst()
                        loudFrames = if (loud) loudFrames + 1 else 0
                        if (loudFrames >= 6) {                  // ~120 ms of sound: he's talking
                            talking = true
                            main.post { l.onHeard() }
                            preRoll.forEach { writePcm(pcm, it, it.size) }
                            preRoll.clear()
                        } else if (System.currentTimeMillis() - started > waitMs) {
                            break
                        }
                    } else {
                        writePcm(pcm, frame, n)
                        talkMs += 20
                        quietMs = if (loud) 0 else quietMs + 20
                        if (quietMs >= 1100 || talkMs >= 15_000) break
                    }
                }
                try { rec.stop() } catch (_: Exception) {}
                rec.release(); rec = null; micOpen = false

                if (mine != session) return@Thread
                if (!talking || talkMs < 400) { busy = false; main.post { l.onDone(null, null) }; return@Thread }

                val (text, err) = transcribe(wav(pcm.toByteArray()))
                if (mine != session) return@Thread
                busy = false
                main.post { if (mine == session) l.onDone(text, err) }
            } catch (e: Exception) {
                try { rec?.release() } catch (_: Exception) {}
                micOpen = false
                if (mine != session) return@Thread
                busy = false
                main.post { l.onDone(null, "Listening went wrong (${e.javaClass.simpleName})") }
            }
        }, "ears").start()
    }

    private fun writePcm(out: ByteArrayOutputStream, s: ShortArray, n: Int) {
        for (i in 0 until n) {
            val v = s[i].toInt()
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(pcm.size + 44)
        fun i32(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun i16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); i32(16); i16(1); i16(1); i32(RATE); i32(RATE * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    /** Sends the clip to ElevenLabs and gets the words back. */
    private fun transcribe(wav: ByteArray): Pair<String?, String?> {
        return try {
            val boundary = "----c1dash" + System.currentTimeMillis()
            val conn = (URL("https://api.elevenlabs.io/v1/speech-to-text").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("xi-api-key", elevenKey())
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            conn.outputStream.use { o ->
                fun field(name: String, value: String) {
                    o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                field("model_id", "scribe_v1")
                field("language_code", "en")
                field("tag_audio_events", "false")
                o.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                o.write(wav)
                o.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) return null to "ElevenLabs hearing error $code: ${body.take(100)}"
            val text = JSONObject(body).optString("text").trim()
            (text.ifEmpty { null }) to null
        } catch (e: Exception) {
            null to "Couldn't reach ElevenLabs – is the hotspot on? (${e.javaClass.simpleName})"
        }
    }

    companion object {
        private const val RATE = 16000
    }
}
