package uk.mark.obddash

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Watches WhatsApp notifications. When a voice message arrives it says who it's from,
 * then plays the voice note file. Notes play one after another, never on top of each other.
 */
class VoiceNoteService : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var worker: ExecutorService? = null
    private val played = LinkedHashSet<String>()
    private val prefs by lazy { getSharedPreferences("dash", Context.MODE_PRIVATE) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        worker = Executors.newSingleThreadExecutor()
        tts = TextToSpeech(this, this)
        try { registerReceiver(powerReceiver, IntentFilter(Intent.ACTION_POWER_CONNECTED)) } catch (_: Exception) {}
    }

    // ---------- auto-start with the car radio ----------
    // This service stays running in the background (Android keeps notification listeners alive),
    // so it's also where we notice the phone being plugged into the radio.

    private val main = Handler(Looper.getMainLooper())

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!prefs.getBoolean(KEY_AUTOSTART, true)) return
            // Give the radio's mirroring app a few seconds to start first. The mirroring app
            // sometimes pops its own screen up afterwards, which hides the dash behind the lock
            // screen (black on the radio), so bring the dash back to the front a few more times.
            main.removeCallbacksAndMessages(null)
            for (delay in longArrayOf(8_000, 16_000, 26_000, 40_000)) {
                main.postDelayed({ if (usbDataConnected()) launchDash() }, delay)
            }
        }
    }

    /** True when plugged into something with USB data (the radio or a laptop), not a plain charger. */
    private fun usbDataConnected(): Boolean {
        val state = registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        return state?.getBooleanExtra("connected", false) ?: false
    }

    private fun launchDash() {
        // Wake the screen first – a locked, sleeping phone just shows black on the radio otherwise.
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            val wake = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "c1dash:radio"
            )
            wake.acquire(20_000)
        } catch (_: Exception) {}
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.UK
            ttsReady = true
        }
    }

    override fun onListenerDisconnected() {
        shutdown()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        worker?.shutdownNow()
        worker = null
        tts?.shutdown()
        tts = null
        ttsReady = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP) return
        if (!prefs.getBoolean(KEY_ON, true)) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return

        val kw = voiceKeywordIndex(text)
        if (kw < 0) return

        // Titles look like "Stretch", "Delivery Drivers" or "Delivery Drivers: Stretch",
        // sometimes with " (3 messages)" on the end.
        val cleanTitle = title.replace(Regex("\\s*\\(\\d+ messages?\\)"), "").trim()
        val chat = cleanTitle.substringBefore(":").trim()
        val colon = text.indexOf(':')
        val sender = when {
            colon in 1 until kw -> text.substring(0, colon).trim()
            cleanTitle.contains(":") -> cleanTitle.substringAfter(":").trim()
            else -> chat
        }

        rememberChat(chat)
        if (chat in mutedChats(this)) return

        val postedAt = System.currentTimeMillis()
        worker?.execute { handle(chat, sender, postedAt) }
    }

    private fun voiceKeywordIndex(text: String): Int {
        val a = text.indexOf("🎤")
        if (a >= 0) return a
        return text.lowercase(Locale.UK).indexOf("voice message")
    }

    private fun rememberChat(chat: String) {
        val set = HashSet(prefs.getStringSet(KEY_CHATS, emptySet()) ?: emptySet())
        if (set.add(chat)) prefs.edit().putStringSet(KEY_CHATS, set).apply()
    }

    // ---------- playing ----------

    private fun handle(chat: String, sender: String, postedAt: Long) {
        // WhatsApp shows the notification before the file has downloaded, so wait for it.
        var file: File? = null
        val giveUp = System.currentTimeMillis() + 90_000
        while (file == null && System.currentTimeMillis() < giveUp) {
            file = newestUnplayed(postedAt - 10 * 60_000)
            if (file == null) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return }
            }
        }
        // Wait until it has finished writing (size stops changing).
        if (file != null) {
            var last = -1L
            for (i in 0 until 10) {
                val now = file.length()
                if (now == last) break
                last = now
                try { Thread.sleep(500) } catch (_: InterruptedException) { return }
            }
        }

        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        audio.requestAudioFocus(focus)
        // Turn the phone's media volume right up while the note plays, then put it back.
        val oldVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0) } catch (_: Exception) {}
        try {
            val who = if (sender == chat) sender else "$sender in $chat"
            if (file == null) {
                speak("Voice message from $who. It hasn't downloaded yet.")
                return
            }
            remember(file.absolutePath)
            speak("Voice message from $who")
            play(file, attrs)
        } finally {
            try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, oldVolume, 0) } catch (_: Exception) {}
            audio.abandonAudioFocusRequest(focus)
        }
    }

    private fun remember(path: String) {
        played.add(path)
        while (played.size > 100) played.remove(played.first())
    }

    private fun newestUnplayed(after: Long): File? =
        allVoiceFiles()
            .filter { it.lastModified() >= after && it.absolutePath !in played }
            .maxByOrNull { it.lastModified() }

    private fun speak(line: String) {
        val t = tts ?: return
        if (!ttsReady) return
        val done = CountDownLatch(1)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { done.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { done.countDown() }
        })
        t.speak(line, TextToSpeech.QUEUE_FLUSH, null, "vn")
        done.await(15, TimeUnit.SECONDS)
    }

    private fun play(file: File, attrs: AudioAttributes) {
        var enhancer: android.media.audiofx.LoudnessEnhancer? = null
        val done = CountDownLatch(1)
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(attrs)
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { done.countDown() }
            mp.setOnErrorListener { _, _, _ -> done.countDown(); true }
            mp.prepare()
            // Voice notes are often recorded quietly, so boost them on top of full volume.
            try {
                enhancer = android.media.audiofx.LoudnessEnhancer(mp.audioSessionId).apply {
                    setTargetGain(1200) // +12 dB
                    enabled = true
                }
            } catch (_: Exception) {}
            mp.start()
            val maxWait = (mp.duration.coerceAtLeast(0) + 5_000).toLong()
            done.await(maxWait, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Couldn't play this one – carry on with the next.
        } finally {
            try { enhancer?.release() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
    }

    companion object {
        const val KEY_ON = "voiceOn"
        const val KEY_CHATS = "voiceChats"
        const val KEY_MUTED = "voiceMuted"
        const val KEY_AUTOSTART = "autoStart"
        private val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")

        fun hasAccess(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
            return enabled.contains(ctx.packageName)
        }

        private val AUDIO_EXT = listOf(".opus", ".ogg", ".m4a", ".aac", ".mp3")

        /** Every WhatsApp audio file we can see. */
        @Suppress("DEPRECATION")
        fun allVoiceFiles(): List<File> {
            val root = Environment.getExternalStorageDirectory()
            return listOf("Android/media/com.whatsapp", "Android/media/com.whatsapp.w4b", "WhatsApp", "WhatsApp Business")
                .map { File(root, it) }
                .filter { it.isDirectory }
                .flatMap { dir ->
                    dir.walkTopDown().maxDepth(7)
                        .onEnter { !it.name.startsWith(".") && it.name != "WhatsApp Images" && it.name != "WhatsApp Video" }
                        .filter { f -> f.isFile && f.length() > 0 && AUDIO_EXT.any { f.name.lowercase(Locale.UK).endsWith(it) } }
                        .toList()
                }
        }

        /** Plain-English report of what the app can see, for the Voice settings check. */
        @Suppress("DEPRECATION")
        fun diagnose(ctx: Context): String {
            val root = Environment.getExternalStorageDirectory()
            val sb = StringBuilder()
            sb.append("Notification access: ").append(if (hasAccess(ctx)) "yes" else "NO").append('\n')
            for (p in listOf("Android/media/com.whatsapp", "WhatsApp")) {
                val d = File(root, p)
                val kids = d.list()
                sb.append("$p: ").append(
                    when {
                        !d.exists() -> "not there"
                        kids == null -> "there but CAN'T READ"
                        else -> "ok (${kids.size} items)"
                    }
                ).append('\n')
            }
            val files = try { allVoiceFiles() } catch (e: Exception) { emptyList() }
            sb.append("Voice/audio files found: ${files.size}\n")
            val newest = files.maxByOrNull { it.lastModified() }
            if (newest != null) {
                val mins = (System.currentTimeMillis() - newest.lastModified()) / 60_000
                sb.append("Newest: ${newest.name}, $mins min ago\nin ${newest.parent}")
            }
            return sb.toString()
        }

        fun mutedChats(ctx: Context): Set<String> =
            ctx.getSharedPreferences("dash", Context.MODE_PRIVATE)
                .getStringSet(KEY_MUTED, emptySet()) ?: emptySet()
    }
}
