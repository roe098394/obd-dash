package uk.mark.obddash

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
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
 * Three ways, picked automatically:
 *  0. OpenAI Whisper, if an OpenAI key is set and it's picked in settings (ElevenLabs is the default).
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

    init { moveToPhoneMic(prefs) }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var busy = false
    /** Bumped on every listen/stop, so an old listen that's still winding down knows it's finished with. */
    @Volatile private var session = 0
    @Volatile private var micOpen = false
    private var recognizer: SpeechRecognizer? = null

    /** Whisper only if he's picked it (or there's no ElevenLabs key) – ElevenLabs heard him best. */
    val usingWhisper: Boolean get() = openaiKey().isNotEmpty() &&
        (prefs.getString(KEY_ENGINE, ENGINE_ELEVEN) == ENGINE_WHISPER || elevenKey().isEmpty())
    val hasWhisperKey: Boolean get() = openaiKey().isNotEmpty()
    val usingCloud: Boolean get() = usingWhisper || elevenKey().isNotEmpty()

    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var scoUp = false
    @Volatile private var carMicLive = false
    private var scoReceiver: BroadcastReceiver? = null

    /** True while it's listening through the car radio's Bluetooth mic. */
    val carMicActive: Boolean get() = carMicLive

    fun wantsCarMic(): Boolean = prefs.getString(KEY_MIC, MIC_PHONE) == MIC_CAR
    /** Phone mic without call mode, cleaned up by the phone's noise suppressor/echo canceller/auto volume. */
    fun wantsPlainMic(): Boolean = prefs.getString(KEY_MIC, MIC_PHONE) == MIC_PLAIN

    /** The three mic choices, in the order the setting cycles through them. */
    fun micName(): String = when (prefs.getString(KEY_MIC, MIC_PHONE)) {
        MIC_CAR -> "car radio (Bluetooth, opens a call)"
        MIC_PLAIN -> "phone – plain + noise suppressor"
        else -> "phone – call mode (boosted)"
    }

    /** Phone mic in "call mode": the phone boosts the voice and cuts road noise, like on a call. */
    @Volatile private var boostLive = false

    private fun boostOn() {
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION; boostLive = true } catch (_: Exception) {}
    }

    private fun boostOff() {
        if (boostLive) { boostLive = false; try { am.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {} }
    }

    /** What the last listen heard, e.g. "car mic, loudest 1834" – shown when it catches nothing. */
    @Volatile var lastReport = ""

    fun canHear(): Boolean = usingCloud || SpeechRecognizer.isRecognitionAvailable(context)

    private fun elevenKey() = prefs.getString(Voice.KEY_ELEVEN, "")?.trim() ?: ""
    private fun openaiKey() = prefs.getString(KEY_OPENAI, "")?.trim() ?: ""

    /** Which engine is doing the hearing, for the settings screen. */
    fun engineName(): String = when {
        usingWhisper -> "Whisper"
        elevenKey().isNotEmpty() -> "ElevenLabs"
        else -> "phone's own"
    }

    /**
     * Listens once. [waitMs] is how long to wait for him to start talking before giving up
     * (short for the talk button, long for always-listening).
     */
    /** Tap-to-talk: he taps Rusty again to send, like finishing a WhatsApp voice note. */
    fun finishNow() { sendNow = true }
    @Volatile private var sendNow = false

    fun listen(waitMs: Long, l: Listener, manual: Boolean = false) {
        if (busy) return
        sendNow = false
        val mine = ++session
        busy = true
        lastReport = ""
        // Switching the radio's mic on takes a second or two, so do it off the main thread.
        Thread({
            val car = try { carMicOn() } catch (_: Exception) { false }
            carMicLive = car
            if (!car && !wantsPlainMic()) boostOn()
            if (mine != session) { releaseCarMic(); return@Thread }
            main.post {
                if (mine != session) { releaseCarMic(); return@post }
                if (usingCloud) listenCloud(mine, waitMs, l, car, manual)
                else if (car) {
                    releaseCarMic()
                    busy = false
                    l.onDone(null, "To hear you through the car radio's mic I need the Whisper (OpenAI) or ElevenLabs key.")
                }
                else if (SpeechRecognizer.isRecognitionAvailable(context)) listenPhone(mine, l)
                else {
                    releaseCarMic()
                    busy = false
                    l.onDone(null, "This phone has no speech recogniser. Add a Whisper (OpenAI) key in the companion's settings so it can hear you.")
                }
            }
        }, "carmic").start()
    }

    fun stop() {
        session++
        recognizer?.let { try { it.cancel(); it.destroy() } catch (_: Exception) {} }
        recognizer = null
        releaseCarMic()
        busy = false
    }

    // ---------- Car radio's Bluetooth mic ----------

    private fun btMicConnected(): Boolean =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

    /**
     * Opens the radio's hands-free mic (the same link it uses for phone calls).
     * Blocks for up to 4 s, so never call it on the main thread. Returns true if it's live.
     */
    @Suppress("DEPRECATION")
    private fun carMicOn(): Boolean {
        if (!wantsCarMic()) return false
        if (Build.VERSION.SDK_INT >= 31) {
            val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: return false
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (am.setCommunicationDevice(dev)) { Thread.sleep(600); return true }
            am.mode = AudioManager.MODE_NORMAL
            return false
        }
        if (!btMicConnected() && !am.isBluetoothScoAvailableOffCall) return false
        if (scoReceiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val st = i?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
                    scoUp = st == AudioManager.SCO_AUDIO_STATE_CONNECTED
                }
            }
            context.applicationContext.registerReceiver(r, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            scoReceiver = r
            Thread.sleep(150)   // let the old "sticky" state arrive before we reset it
        }
        scoUp = false
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.startBluetoothSco()
        var waited = 0
        while (!scoUp && waited < 6000) { Thread.sleep(100); waited += 100 }
        if (!scoUp) { carMicOff(); return false }
        am.isBluetoothScoOn = true   // route the mic to the radio now the link is actually up
        Thread.sleep(500)            // the first moment after it connects is often silent
        return true
    }

    @Suppress("DEPRECATION")
    private fun carMicOff() {
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    /** Hands the radio's call link back once the companion has finished answering. */
    fun releaseMic() = releaseCarMic()

    /** Hands the radio's mic back (so music plays normally again). */
    private fun releaseCarMic() {
        if (carMicLive) { carMicLive = false; carMicOff() }
        boostOff()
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
                val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                finishPhone(release = words.isNullOrBlank())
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

    private fun finishPhone(release: Boolean = true) {
        recognizer?.let { try { it.destroy() } catch (_: Exception) {} }
        recognizer = null
        if (release) releaseCarMic()
        busy = false
    }

    // ---------- Own mic + ElevenLabs ----------

    @SuppressLint("MissingPermission")
    private fun listenCloud(mine: Int, waitMs: Long, l: Listener, car: Boolean, manual: Boolean = false) {
        busy = true
        Thread({
            var rec: AudioRecord? = null
            try {
                // Let an earlier listen let go of the mic first.
                var waited = 0
                while (micOpen && waited < 1500) { Thread.sleep(50); waited += 50 }
                if (mine != session) return@Thread
                micOpen = true
                // Car radios' hands-free mics are 8 kHz phone-call quality; asking for more
                // can give silence on some phones.
                val rate = if (car) 8000 else RATE
                fun open(src: Int): AudioRecord {
                    val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    return AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate * 2))
                }
                // Voice-call recording either way: on the phone mic it brings the phone's voice
                // boost and noise cutting, which helps a lot with the phone tucked behind the dash.
                val plain = !car && wantsPlainMic()
                var source = if (plain) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION
                rec = open(source)
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release(); rec = null; micOpen = false
                    releaseCarMic()
                    busy = false
                    main.post { l.onDone(null, "Couldn't open the microphone – is mic permission on?") }
                    return@Thread
                }
                // Plain mode: the same clean-up a call app uses, without switching into call mode.
                val effects = ArrayList<android.media.audiofx.AudioEffect>()
                if (plain) {
                    val id = rec.audioSessionId
                    try { if (android.media.audiofx.NoiseSuppressor.isAvailable()) android.media.audiofx.NoiseSuppressor.create(id)?.let { it.enabled = true; effects.add(it) } } catch (_: Exception) {}
                    try { if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) android.media.audiofx.AcousticEchoCanceler.create(id)?.let { it.enabled = true; effects.add(it) } } catch (_: Exception) {}
                    try { if (android.media.audiofx.AutomaticGainControl.isAvailable()) android.media.audiofx.AutomaticGainControl.create(id)?.let { it.enabled = true; effects.add(it) } } catch (_: Exception) {}
                }
                fun dropEffects() { effects.forEach { try { it.release() } catch (_: Exception) {} }; effects.clear() }
                rec.startRecording()
                main.post { l.onListening() }
                var silencedChecked = false

                val frame = ShortArray(rate / 50)          // 20 ms
                val pcm = ByteArrayOutputStream()
                val full = ByteArrayOutputStream()          // tap-to-talk: everything since the tap
                // Hands-free gives up after 8 s (road noise can sound like talking); tap-to-talk
                // runs until he taps again, up to 30 s.
                val maxTalkMs = if (manual) 30_000 else 8_000
                val endPauseMs = if (manual) 1500 else END_PAUSE_MS
                val preRoll = ArrayDeque<ShortArray>()      // keep the start of the first word
                var noise = 300.0                          // learned background level
                var talking = false
                var loudFrames = 0
                var quietMs = 0
                var talkMs = 0
                var voiceMs = 0          // time actually loud (his voice), not counting pauses
                var lastLoudEnd = 0      // bytes of audio up to the last loud bit
                var peak = 0.0
                var firstMs = 0
                var firstSum = 0.0
                var switched = false
                val started = System.currentTimeMillis()

                while (mine == session) {
                    val n = rec!!.read(frame, 0, frame.size)
                    if (n <= 0) continue
                    var sum = 0L
                    for (i in 0 until n) sum += abs(frame[i].toInt())
                    val level = sum.toDouble() / n
                    if (level > peak) peak = level
                    if (manual) writePcm(full, frame, n)
                    if (sendNow && manual) break
                    if (!silencedChecked && Build.VERSION.SDK_INT >= 29) {
                        silencedChecked = true
                        try {
                            if (rec!!.activeRecordingConfiguration?.isClientSilenced == true) {
                                try { rec!!.stop() } catch (_: Exception) {}
                                dropEffects(); rec!!.release(); rec = null; micOpen = false
                                releaseCarMic(); busy = false
                                main.post { l.onDone(null, "Another app has the mic (a Claude call?) – I can't hear you till it's done") }
                                return@Thread
                            }
                        } catch (_: Exception) {}
                    }
                    // Dead silence for the first 1.5 s on the car mic: some phones only pass the
                    // radio's mic to the plain MIC source, so try that once.
                    if (car && !switched && !talking) {
                        firstMs += 20; firstSum += level
                        if (firstMs >= 1500) {
                            switched = true
                            if (firstSum / (firstMs / 20) < 3.0) {
                                try { rec!!.stop() } catch (_: Exception) {}
                                rec!!.release()
                                source = MediaRecorder.AudioSource.MIC
                                rec = open(source)
                                if (rec.state != AudioRecord.STATE_INITIALIZED) break
                                rec.startRecording()
                                continue
                            }
                        }
                    }
                    // Once he's talking, a lower bar counts as still talking, so the quiet ends
                    // of words and short "um" pauses don't get mistaken for him finishing.
                    // Same bar the whole time (as when he heard best): a lower "still talking" bar
                    // let engine and road noise keep the recording going after he'd stopped.
                    val bar = maxOf(noise * 2.6, if (car) 180.0 else 250.0)
                    val loud = level > bar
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
                            voiceMs = 120
                            lastLoudEnd = pcm.size()
                        } else if (System.currentTimeMillis() - started > waitMs) {
                            break
                        }
                    } else {
                        writePcm(pcm, frame, n)
                        talkMs += 20
                        quietMs = if (loud) 0 else quietMs + 20
                        if (loud) { voiceMs += 20; lastLoudEnd = pcm.size() }
                        if (quietMs >= endPauseMs || talkMs >= maxTalkMs || (sendNow && manual)) break
                    }
                }
                try { rec!!.stop() } catch (_: Exception) {}
                dropEffects(); rec!!.release(); rec = null; micOpen = false
                if (!car) boostOff()   // done with the mic: let the radio play normally again
                lastReport = engineName() + ", " + (if (car) "car mic" else "phone mic") +
                    (if (switched && source == MediaRecorder.AudioSource.MIC) " (2nd try)" else "") +
                    ", loudest ${peak.toInt()}, background ${noise.toInt()}"
                // If he said something, keep the radio's call link open so the reply can go
                // back down it – the companion hands it back once it's finished talking.

                if (mine != session) return@Thread
                // Under half a second of actual voice is a bump, a click or the indicator: ignore it.
                val tapped = manual && sendNow && full.size() >= rate      // he tapped to send (0.5 s+ of audio)
                if (!tapped && (!talking || voiceMs < 500)) { releaseCarMic(); busy = false; main.post { l.onDone(null, null) }; return@Thread }

                // Only send his words: cut the quiet/road-noise tail after he stopped (keep 0.25 s).
                val all = if (tapped) full.toByteArray() else pcm.toByteArray()
                val keep = if (tapped) all.size else minOf(all.size, lastLoudEnd + rate / 4 * 2)
                val (text, err) = transcribe(wav(all.copyOf(keep), rate))
                if (mine != session) return@Thread
                if (text == null) releaseCarMic()
                busy = false
                main.post { if (mine == session) l.onDone(text, err) }
            } catch (e: Exception) {
                try { rec?.release() } catch (_: Exception) {}
                micOpen = false
                releaseCarMic()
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

    private fun wav(pcm: ByteArray, rate: Int): ByteArray {
        val out = ByteArrayOutputStream(pcm.size + 44)
        fun i32(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun i16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    /** Types out a WhatsApp voice note (or any audio file) – [done] runs on the main thread. */
    fun transcribeFile(file: java.io.File, done: (String?, String?) -> Unit) {
        if (!usingCloud) { done(null, "Needs the Whisper or ElevenLabs key"); return }
        Thread({
            val name = file.name.lowercase(java.util.Locale.UK)
            val mime = when {
                name.endsWith(".opus") || name.endsWith(".ogg") -> "audio/ogg"
                name.endsWith(".m4a") -> "audio/mp4"
                name.endsWith(".mp3") -> "audio/mpeg"
                name.endsWith(".aac") -> "audio/aac"
                else -> "application/octet-stream"
            }
            val sendName = if (name.endsWith(".opus")) file.name.dropLast(5) + ".ogg" else file.name
            val (text, err) = try { transcribe(file.readBytes(), sendName, mime) } catch (e: Exception) { null to "Couldn't read the voice note" }
            main.post { done(text, err) }
        }, "note-ears").start()
    }

    /** Sends the clip off to be typed out – Whisper if there's an OpenAI key, else ElevenLabs. */
    private fun transcribe(wav: ByteArray, fileName: String = "speech.wav", mime: String = "audio/wav"): Pair<String?, String?> {
        val (text, err) = if (usingWhisper) whisper(wav, fileName, mime) else eleven(wav, fileName, mime)
        return (if (text != null && isJunk(text)) null else text) to err
    }

    /** What speech-to-text makes up out of engine noise or silence: treat as nothing heard. */
    private fun isJunk(text: String): Boolean {
        val t = text.lowercase(java.util.Locale.UK).replace(Regex("[^a-z' ]"), " ").trim().replace(Regex("\\s+"), " ")
        // Another alphabet (it once "heard" Russian): noise it guessed at, not him.
        val letters = text.count { it.isLetter() }
        val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (letters > 0 && latin < letters * 0.8) return true
        if (t.isEmpty()) return true
        if (t in setOf("you", "thank you", "thanks", "thanks for watching", "thank you for watching", "bye", "bye bye",
                "um", "uh", "hmm", "mm", "ah", "oh", "music", "applause", "laughter", "silence", "the", "so", "okay", "ok")) return true
        if (text.trim().let { it.startsWith("(") && it.endsWith(")") || it.startsWith("[") && it.endsWith("]") }) return true
        return false
    }

    /** OpenAI Whisper. The prompt gives it the names and words he uses so it spells them right. */
    private fun whisper(audio: ByteArray, fileName: String, mime: String): Pair<String?, String?> {
        val first = whisperWith("gpt-4o-transcribe", audio, fileName, mime)
        // Older keys/projects may not have the newer model switched on: fall back to whisper-1.
        if (first.first == null && first.second?.startsWith("Whisper hearing error 4") == true &&
            first.second?.contains("401") != true) return whisperWith("whisper-1", audio, fileName, mime)
        return first
    }

    private fun whisperWith(model: String, audio: ByteArray, fileName: String, mime: String): Pair<String?, String?> {
        return try {
            val boundary = "----c1dash" + System.currentTimeMillis()
            val conn = (URL("https://api.openai.com/v1/audio/transcriptions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${openaiKey()}")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            val name = prefs.getString(Brain.KEY_NAME, "Rusty")?.trim()?.ifEmpty { "Rusty" } ?: "Rusty"
            val hint = "Mark talking to $name, the mechanic in his Citroën C1, while driving around Newcastle " +
                "doing Uber Eats and Just Eat drops. Words like MOT, OBD, fuel, postcode, Greggs, McDonald's, KFC."
            conn.outputStream.use { o ->
                fun field(n: String, v: String) {
                    o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n".toByteArray())
                }
                field("model", model)
                field("language", "en")
                field("response_format", "json")
                if (model == "whisper-1") field("temperature", "0")
                field("prompt", hint)
                o.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\nContent-Type: $mime\r\n\r\n".toByteArray())
                o.write(audio)
                o.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code == 401) return null to "Whisper says the OpenAI key is wrong"
            if (code == 429) return null to "Whisper: OpenAI account out of credit or too busy (429)"
            if (code !in 200..299) return null to "Whisper hearing error $code: ${body.take(100)}"
            val text = JSONObject(body).optString("text").trim()
            // Given silence or pure road noise, Whisper reads its hint text back
            // ("Mark talking to Rusty, the mechanic in his Citroën C1…"). That's nothing heard.
            if (echoesHint(text, hint)) { lastReport = "only road noise / no voice reached the mic"; return null to null }
            // Whisper sometimes "hears" these in near-silence; treat them as nothing.
            val junk = text.lowercase(java.util.Locale.UK).trim(' ', '.', '!')
            if (junk in setOf("you", "thank you", "thanks for watching", "bye", "")) null to null
            else text to null
        } catch (e: Exception) {
            null to "Couldn't reach Whisper – is the hotspot on? (${e.javaClass.simpleName})"
        }
    }

    /** True if what came back is mostly Whisper's own hint text rather than anything he said. */
    private fun echoesHint(text: String, hint: String): Boolean {
        fun words(x: String) = x.lowercase(java.util.Locale.UK).replace(Regex("[^a-z0-9' ]"), " ")
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        val t = words(text)
        if (t.size < 3) return false
        val h = words(hint).toSet()
        return t.count { it in h } >= t.size * 0.7
    }

    /** Sends the clip to ElevenLabs and gets the words back. */
    private fun eleven(wav: ByteArray, fileName: String, mime: String): Pair<String?, String?> {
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
                o.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\nContent-Type: $mime\r\n\r\n".toByteArray())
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
        private const val KEY_MIC_MOVED = "micMovedToPhone"

        /** Once only: if the mic was left on "car radio", put it on the phone's own mic. */
        fun moveToPhoneMic(prefs: SharedPreferences) {
            if (prefs.getBoolean(KEY_MIC_MOVED, false)) return
            val e = prefs.edit().putBoolean(KEY_MIC_MOVED, true)
            if (prefs.getString(KEY_MIC, MIC_PHONE) == MIC_CAR) e.putString(KEY_MIC, MIC_PHONE)
            e.apply()
        }

        private const val RATE = 16000
        const val KEY_MIC = "companionMic2"
        const val KEY_OPENAI = "openaiKey"
        const val KEY_ENGINE = "hearingEngine"
        const val ENGINE_ELEVEN = "eleven"
        const val ENGINE_WHISPER = "whisper"
        /** How long a pause means he's finished talking. */
        private const val END_PAUSE_MS = 900
        const val MIC_CAR = "car"
        const val MIC_PHONE = "phone"
        const val MIC_PLAIN = "plain"
    }
}
