package uk.mark.obddash

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * "Live" Rusty: a proper back-and-forth call through an ElevenLabs agent, like a phone call.
 * The agent (Rusty's personality + his voice) is set up on Mark's ElevenLabs account the first
 * time, and refreshed with the latest personality each time a call starts.
 *
 * It costs per minute while the call is open, so the call hangs up by itself after a stretch
 * where nobody's said anything.
 */
class LiveRusty(
    private val prefs: SharedPreferences,
    private val brain: Brain,
    private val voiceId: () -> String,
    private val events: Events,
) {
    interface Events {
        fun status(text: String?)
        fun heard(text: String)
        fun said(text: String)
        fun speaking(on: Boolean)
        fun ended(why: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile var active = false
        private set
    @Volatile private var socket: WebSocket? = null
    @Volatile private var call = 0
    @Volatile private var lastActivity = 0L
    @Volatile private var outRate = 16000
    @Volatile private var playEndAt = 0L
    @Volatile private var wasSpeaking = false
    private val outQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var track: AudioTrack? = null

    private fun key() = prefs.getString(Voice.KEY_ELEVEN, "")?.trim() ?: ""

    /** True while Rusty's voice is coming out (plus a short tail), so the mic sends silence then. */
    private fun agentSpeaking() = outQueue.isNotEmpty() || System.currentTimeMillis() < playEndAt + 400

    /** True when the Microphone setting is "car radio": uses the radio's hands-free mic and speakers.
     *  Otherwise it's the phone's own mic, with his voice played like music (car speakers). */
    @Volatile private var viaCar = false

    fun start(car: Boolean = false) {
        if (active) return
        viaCar = car
        if (key().isEmpty()) { events.ended("Live chat needs the ElevenLabs key – long-press me and add it"); return }
        active = true
        val mine = ++call
        lastActivity = System.currentTimeMillis()
        events.status("Ringing Rusty…")
        Thread({
            try {
                val agent = ensureAgent()
                if (mine != call) return@Thread
                val url = signedUrl(agent)
                if (mine != call) return@Thread
                if (viaCar) carLinkOn()
                if (mine != call) return@Thread
                connect(url, mine)
            } catch (e: LiveError) {
                post(mine) { finish(e.message) }
            } catch (e: Exception) {
                post(mine) { finish("Couldn't start the live chat – is the hotspot on? (${e.javaClass.simpleName})") }
            }
        }, "live-start").start()
    }

    fun stop(why: String? = null) {
        if (!active) return
        call++
        finish(why)
    }

    private fun finish(why: String?) {
        if (!active) return
        active = false
        call++
        try { socket?.close(1000, "bye") } catch (_: Exception) {}
        socket = null
        outQueue.clear()   // the player thread lets go of the speaker itself as it stops
        if (wasSpeaking) { wasSpeaking = false; events.speaking(false) }
        if (viaCar) { viaCar = false; Thread({ carLinkOff() }, "car-link-off").start() }
        events.ended(why)
    }

    // ---------- Car radio's hands-free link (hidden call) ----------

    @Volatile private var am: android.media.AudioManager? = null
    fun attach(ctx: android.content.Context) { am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager }

    /** Opens the radio's call link, like Emma. If the radio isn't there it just stays on the phone. */
    @Suppress("DEPRECATION")
    private fun carLinkOn() {
        val a = am ?: return
        try {
            a.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
            a.isSpeakerphoneOn = false
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                a.availableCommunicationDevices
                    .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?.let { a.setCommunicationDevice(it) }
            } else {
                a.startBluetoothSco()
                a.isBluetoothScoOn = true
            }
            Thread.sleep(1500)   // give the link time to come up before the mic opens
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun carLinkOff() {
        val a = am ?: return
        try {
            Thread.sleep(300)    // let the player and mic let go first
            if (android.os.Build.VERSION.SDK_INT >= 31) a.clearCommunicationDevice()
            else { a.isBluetoothScoOn = false; a.stopBluetoothSco() }
            a.mode = android.media.AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    private fun post(mine: Int, f: () -> Unit) { main.post { if (mine == call) f() } }

    private class LiveError(msg: String) : Exception(msg)

    // ---------- Setting up the agent on his ElevenLabs account ----------

    private fun livePrompt(): String = brain.systemPrompt() + """

This is a LIVE voice call (like a phone call), not messages:
- Keep replies short and snappy, and let him get a word in.
- Never write tags like <<earn:…>> – they'd be read out. If he tells you what he earned, react to it, but you can't log it on a call, so never say you have.
- Car and location updates arrive while you talk; use them, but don't read them out unless they matter."""

    private fun agentBody(): JSONObject = JSONObject()
        .put("name", "Rusty – C1 Dash")
        .put("conversation_config", JSONObject()
            .put("agent", JSONObject()
                .put("first_message", if (prefs.getBoolean(Brain.KEY_SWEARING, true)) "Go on then, what do you want?" else "Go on then, what's up?")
                .put("language", "en")
                .put("prompt", JSONObject()
                    .put("prompt", livePrompt())
                    .put("llm", LLM)))
            .put("tts", JSONObject().put("voice_id", voiceId())))

    private fun ensureAgent(): String {
        val id = prefs.getString(KEY_AGENT, "") ?: ""
        if (id.isNotEmpty()) {
            val (code, body) = request("PATCH", "https://api.elevenlabs.io/v1/convai/agents/$id", agentBody())
            if (code in 200..299) return id
            if (code != 404) throw LiveError(explain(code, body))
            // Deleted on the website: make a new one below.
        }
        val (code, body) = request("POST", "https://api.elevenlabs.io/v1/convai/agents/create", agentBody())
        if (code !in 200..299) throw LiveError(explain(code, body))
        val newId = JSONObject(body).optString("agent_id")
        if (newId.isEmpty()) throw LiveError("ElevenLabs didn't send an agent back")
        prefs.edit().putString(KEY_AGENT, newId).apply()
        return newId
    }

    private fun signedUrl(agent: String): String {
        val (code, body) = request("GET", "https://api.elevenlabs.io/v1/convai/conversation/get-signed-url?agent_id=$agent", null)
        if (code !in 200..299) throw LiveError(explain(code, body))
        return JSONObject(body).optString("signed_url").ifEmpty { throw LiveError("ElevenLabs didn't send a call link") }
    }

    private fun explain(code: Int, body: String): String {
        val msg = try {
            val d = JSONObject(body).opt("detail")
            if (d is JSONObject) d.optString("message", d.toString()) else d?.toString() ?: body
        } catch (_: Exception) { body }.take(140)
        return when {
            code == 401 && (msg.contains("permission", true) || msg.contains("scope", true)) ->
                "Your ElevenLabs key isn't allowed to run live chats. Make a new key on elevenlabs.io with ElevenLabs Agents (Conversational AI) set to Write, and paste it into my settings."
            code == 401 -> "ElevenLabs says the key is wrong or missing that permission: $msg"
            code == 402 || msg.contains("quota", true) || msg.contains("credits", true) ->
                "Out of ElevenLabs minutes or credit for live chat: $msg"
            else -> "ElevenLabs said no ($code): $msg"
        }
    }

    private fun request(method: String, url: String, json: JSONObject?): Pair<Int, String> {
        val b = Request.Builder().url(url).header("xi-api-key", key())
        val body = json?.toString()?.toRequestBody("application/json".toMediaType())
        when (method) {
            "PATCH" -> b.patch(body!!)
            "POST" -> b.post(body!!)
            else -> b.get()
        }
        http.newCall(b.build()).execute().use { r -> return r.code to (r.body?.string() ?: "") }
    }

    // ---------- The call itself ----------

    private fun connect(url: String, mine: Int) {
        val req = Request.Builder().url(url).build()
        socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (mine != call) { ws.close(1000, null); return }
                ws.send(JSONObject().put("type", "conversation_initiation_client_data").toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (mine != call) return
                val j = try { JSONObject(text) } catch (_: Exception) { return }
                when (j.optString("type")) {
                    "conversation_initiation_metadata" -> {
                        val meta = j.optJSONObject("conversation_initiation_metadata_event")
                        outRate = rateOf(meta?.optString("agent_output_audio_format") ?: "pcm_16000")
                        val inRate = rateOf(meta?.optString("user_input_audio_format") ?: "pcm_16000")
                        startPlayer(mine)
                        startMic(mine, inRate)
                        startUpdates(mine)
                        post(mine) { events.status("🔴 Live – just talk. Tap me to hang up") }
                    }
                    "audio" -> {
                        val b64 = j.optJSONObject("audio_event")?.optString("audio_base_64") ?: return
                        val pcm = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: Exception) { return }
                        outQueue.offer(pcm)
                        lastActivity = System.currentTimeMillis()
                    }
                    "interruption" -> {
                        // He talked over Rusty: stop what's still queued.
                        outQueue.clear()
                        track?.let { try { it.pause(); it.flush(); it.play() } catch (_: Exception) {} }
                        playEndAt = 0L
                    }
                    "ping" -> {
                        val id = j.optJSONObject("ping_event")?.opt("event_id")
                        ws.send(JSONObject().put("type", "pong").put("event_id", id).toString())
                    }
                    "user_transcript" -> {
                        val t = j.optJSONObject("user_transcription_event")?.optString("user_transcript")?.trim() ?: ""
                        if (t.isNotEmpty()) { lastActivity = System.currentTimeMillis(); post(mine) { events.heard(t) } }
                    }
                    "agent_response" -> {
                        val t = j.optJSONObject("agent_response_event")?.optString("agent_response")?.trim() ?: ""
                        if (t.isNotEmpty()) post(mine) { events.said(t) }
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                post(mine) { finish("Live chat dropped – signal? (${t.javaClass.simpleName})") }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                post(mine) {
                    finish(when {
                        code == 1000 -> "Call ended"
                        reason.contains("quota", true) || reason.contains("limit", true) -> "Out of ElevenLabs live minutes: $reason"
                        else -> "Call ended ($code${if (reason.isNotEmpty()) ": $reason" else ""})"
                    })
                }
            }
        })
        // Hang up when nobody's said anything for a while – it's charged per minute.
        val watchdog = object : Runnable {
            override fun run() {
                if (mine != call || !active) return
                if (System.currentTimeMillis() - lastActivity > HANG_UP_MS) { stop("Hung up – nobody talking (saves your minutes)"); return }
                if (VoiceNoteService.playingNote) { stop("Hung up for a voice note"); return }
                main.postDelayed(this, 2000)
            }
        }
        main.postDelayed(watchdog, 2000)
    }

    private fun rateOf(fmt: String): Int = fmt.substringAfter("pcm_", "16000").toIntOrNull() ?: 16000

    private fun startPlayer(mine: Int) {
        Thread({
            val min = AudioTrack.getMinBufferSize(outRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (viaCar) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(outRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(min, outRate))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            t.play()
            while (mine == call && active) {
                val speakingNow = agentSpeaking()
                if (speakingNow != wasSpeaking) { wasSpeaking = speakingNow; post(mine) { events.speaking(speakingNow) } }
                val chunk = try { outQueue.poll(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
                val now = System.currentTimeMillis()
                playEndAt = maxOf(now, playEndAt) + chunk.size * 1000L / (outRate * 2)
                try { t.write(chunk, 0, chunk.size) } catch (_: Exception) { break }
            }
            track = null
            try { t.pause(); t.flush(); t.stop() } catch (_: Exception) {}
            t.release()
        }, "live-out").start()
    }

    @SuppressLint("MissingPermission")
    private fun startMic(mine: Int, rate: Int) {
        Thread({
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate * 2))
            } catch (e: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                post(mine) { finish("Couldn't open the microphone – is mic permission on?") }
                return@Thread
            }
            val aec = try {
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable())
                    android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
                else null
            } catch (_: Exception) { null }
            val frame = ShortArray(rate / 10)        // 100 ms
            val bytes = ByteArray(frame.size * 2)
            val silence = ByteArray(frame.size * 2)
            rec.startRecording()
            while (mine == call && active) {
                val n = rec.read(frame, 0, frame.size)
                if (n <= 0) continue
                // While Rusty's talking out of the speaker, send silence so he doesn't hear
                // himself and answer his own voice.
                val out = if (agentSpeaking() || VoiceNoteService.playingNote) silence else {
                    for (i in 0 until n) { bytes[i * 2] = (frame[i].toInt() and 0xff).toByte(); bytes[i * 2 + 1] = (frame[i].toInt() shr 8).toByte() }
                    bytes
                }
                val ws = socket ?: break
                ws.send(JSONObject().put("user_audio_chunk", Base64.encodeToString(out, 0, n * 2, Base64.NO_WRAP)).toString())
            }
            try { rec.stop() } catch (_: Exception) {}
            try { aec?.release() } catch (_: Exception) {}
            rec.release()
        }, "live-in").start()
    }

    /** Keeps him up to date with the car and where they are, every half minute. */
    private fun startUpdates(mine: Int) {
        val r = object : Runnable {
            override fun run() {
                if (mine != call || !active) return
                val text = "Live car update (don't read out unless it matters):\n" + CarState.describe() + "\n" + Places.describe()
                try { socket?.send(JSONObject().put("type", "contextual_update").put("text", text).toString()) } catch (_: Exception) {}
                main.postDelayed(this, 30_000)
            }
        }
        main.postDelayed(r, 30_000)
    }

    companion object {
        const val KEY_LIVE = "companionLive"
        private const val KEY_AGENT = "liveAgentId"
        /** Quick Claude model ElevenLabs runs for the live chat. */
        private const val LLM = "claude-haiku-4-5"
        private const val HANG_UP_MS = 45_000L
    }
}
