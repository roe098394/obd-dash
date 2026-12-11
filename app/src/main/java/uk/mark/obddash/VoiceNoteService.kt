package uk.mark.obddash

import android.app.Notification
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.widget.Toast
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
 * Watches WhatsApp notifications. When a voice message arrives it plays a radio chirp,
 * then plays the voice note file. Notes play one after another, never on top of each other.
 */
class VoiceNoteService : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var worker: ExecutorService? = null
    private val played = LinkedHashSet<String>()
    private val seenMessages = LinkedHashSet<String>()
    @Volatile private var lastPlayedAt = 0L
    private val prefs by lazy { getSharedPreferences("dash", Context.MODE_PRIVATE) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        running = true
        instance = this
        worker = Executors.newSingleThreadExecutor()
        played.addAll(prefs.getStringSet(KEY_PLAYED, emptySet()) ?: emptySet())
        tts = TextToSpeech(this, this)
        startWatcher()
        startMusicGuard()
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
            // Wake the phone and open the mirroring app first: when the phone's asleep as the
            // radio powers up, the mirroring app doesn't start by itself and the radio stays black.
            main.postDelayed({ if (usbDataConnected()) { wakeScreen(); launchMirroring() } }, 2_000)
            for (delay in longArrayOf(10_000, 18_000, 28_000, 42_000)) {
                main.postDelayed({ if (usbDataConnected()) launchDash() }, delay)
            }
        }
    }

    /** True when plugged into something with USB data (the radio or a laptop), not a plain charger. */
    private fun usbDataConnected(): Boolean {
        val state = registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        return state?.getBooleanExtra("connected", false) ?: false
    }

    private fun launchMirroring() {
        try {
            val i = packageManager.getLaunchIntentForPackage(MIRRORING_APP) ?: return
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    private fun launchDash() {
        wakeScreen()
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (_: Exception) {}
    }

    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            val wake = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "c1dash:radio"
            )
            wake.acquire(20_000)
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.UK
            ttsReady = true
        }
    }

    override fun onListenerDisconnected() {
        running = false
        shutdown()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        stopMusicGuard()
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        worker?.shutdownNow()
        worker = null
        watcher?.shutdownNow()
        watcher = null
        tts?.shutdown()
        tts = null
        ttsReady = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP) return
        val n = sbn.notification
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        // WhatsApp puts the message text in different places depending on the phone and
        // whether it's a linked device, so gather all of them.
        val parts = mutableListOf<String>()
        ex.getCharSequence(Notification.EXTRA_TEXT)?.let { parts.add(it.toString()) }
        ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.let { parts.add(it.toString()) }
        ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull()?.let { parts.add(it.toString()) }
        var msgTime = 0L
        @Suppress("DEPRECATION")
        ex.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull()?.let { m ->
            (m as? android.os.Bundle)?.let { bundle ->
                msgTime = bundle.getLong("time", 0L)
                val sender = bundle.getCharSequence("sender")?.toString()
                val txt = bundle.getCharSequence("text")?.toString() ?: ""
                parts.add(if (sender != null) "$sender: $txt" else txt)
            }
        }
        val text = parts.firstOrNull { voiceKeywordIndex(it) >= 0 } ?: parts.firstOrNull() ?: ""
        val summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0
        lastNotice = "${timeNow()}  \"$title\" – \"${text.take(60)}\"" + if (summary) " (summary)" else ""

        // Titles look like "Stretch", "Delivery Drivers" or "Delivery Drivers: Stretch",
        // sometimes with " (3 messages)" on the end.
        val cleanTitle = title.replace(Regex("\\s*\\(\\d+ messages?\\)"), "").trim()
        val chat = cleanTitle.substringBefore(":").trim().ifEmpty { "WhatsApp" }
        val kw = voiceKeywordIndex(text)
        val colon = text.indexOf(':')
        val sender = when {
            kw >= 0 && colon in 1 until kw -> text.substring(0, colon).trim()
            cleanTitle.contains(":") -> cleanTitle.substringAfter(":").trim()
            else -> chat
        }

        // Remember who messaged last, for the folder watcher below.
        lastWaChat = chat
        lastWaSender = sender
        lastWaTime = System.currentTimeMillis()
        if (!summary) {
            lastWhatsAppTime = lastWaTime
            lastWhatsAppFrom = if (sender == chat) sender else "$sender in $chat"
            // Keep WhatsApp's own "Reply" button from this notification, for the dash's REPLY button.
            // Only group chats: REPLY always answers the group, never a one-to-one message.
            groupTarget(sbn)?.let { lastGroup = it }
        }

        if (!prefs.getBoolean(KEY_ON, true)) return
        if (summary || kw < 0) return
        rememberChat(chat)
        if (chat in mutedChats(this)) {
            lastResult = "${timeNow()}  skipped – $chat is on the skip list"
            return
        }
        // WhatsApp re-posts the same notification (e.g. when another message lands in the group),
        // so only act once per voice message.
        if (msgTime > 0 && !seenMessages.add("$chat|$msgTime")) return
        while (seenMessages.size > 200) seenMessages.remove(seenMessages.first())
        val postedAt = System.currentTimeMillis()
        queue { handle(chat, sender, postedAt) }
    }

    /** Runs a note job on the worker, counting it so the dash radio knows notes are still to come. */
    private fun queue(job: () -> Unit) {
        val w = worker ?: return
        notesWaiting.incrementAndGet()
        try {
            w.execute { try { job() } finally { notesWaiting.decrementAndGet() } }
        } catch (_: Exception) { notesWaiting.decrementAndGet() }
    }

    // ---------- music guard ----------
    // Something on the car phone kept starting the same song (most likely the car radio sending
    // "play" when the audio switches back after Rusty listens, which wakes the last music app).
    // This sees any other app's music start, pauses it straight away, and says which app it was.

    private var sessions: MediaSessionManager? = null
    private val watchedPlayers = HashMap<String, Pair<MediaController, MediaController.Callback>>()
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> watchPlayers(list) }

    private fun startMusicGuard() {
        try {
            val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val me = ComponentName(this, VoiceNoteService::class.java)
            m.addOnActiveSessionsChangedListener(sessionsChanged, me, main)
            sessions = m
            watchPlayers(m.getActiveSessions(me))
        } catch (_: Exception) {}
    }

    private fun stopMusicGuard() {
        try { sessions?.removeOnActiveSessionsChangedListener(sessionsChanged) } catch (_: Exception) {}
        watchedPlayers.values.forEach { (c, cb) -> try { c.unregisterCallback(cb) } catch (_: Exception) {} }
        watchedPlayers.clear()
        sessions = null
    }

    private fun watchPlayers(list: List<MediaController>?) {
        list ?: return
        for (c in list) {
            val pkg = c.packageName ?: continue
            // Never pause Claude: its voice mode shows up as a 'player' and was being stopped.
            if (pkg == packageName || pkg == MIRRORING_APP || pkg == CLAUDE_APP) continue
            val key = "$pkg|${c.sessionToken.hashCode()}"
            if (watchedPlayers.containsKey(key)) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (state?.state == PlaybackState.STATE_PLAYING) stopOtherMusic(c)
                }
                override fun onSessionDestroyed() { watchedPlayers.remove(key) }
            }
            try { c.registerCallback(cb, main); watchedPlayers[key] = c to cb } catch (_: Exception) {}
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) stopOtherMusic(c)
        }
    }

    private fun stopOtherMusic(c: MediaController) {
        if (!prefs.getBoolean(KEY_BLOCK_MUSIC, true)) return
        try { c.transportControls.pause() } catch (_: Exception) {}
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(c.packageName, 0)).toString()
        } catch (_: Exception) { c.packageName }
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        lastBlockedMusic = "${timeNow()}  $app" + if (title.isNotEmpty()) " – $title" else ""
        main.post {
            try { Toast.makeText(this, "Stopped music from $app" + if (title.isNotEmpty()) ": $title" else "", Toast.LENGTH_LONG).show() } catch (_: Exception) {}
        }
    }

    // ---------- folder watcher ----------
    // Backup in case a notification is worded in a way we don't recognise: every few seconds,
    // look for a brand-new voice note file. Only plays it if WhatsApp posted a notification in
    // the last 3 minutes, so notes you send yourself aren't read back to you.

    private var watcher: java.util.concurrent.ScheduledExecutorService? = null
    @Volatile private var newestSeen = 0L
    @Volatile private var lastWaTime = 0L
    @Volatile private var lastWaChat = ""
    @Volatile private var lastWaSender = ""

    private fun startWatcher() {
        newestSeen = try { allVoiceFiles().maxOfOrNull { it.lastModified() } ?: 0L } catch (e: Exception) { 0L }
        watcher = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ checkFolder() }, 5, 4, TimeUnit.SECONDS)
        }
    }

    private fun checkFolder() {
        try {
            if (!prefs.getBoolean(KEY_ON, true)) return
            val newest = allVoiceFiles().maxByOrNull { it.lastModified() } ?: return
            if (newest.lastModified() <= newestSeen) return
            newestSeen = newest.lastModified()
            if (newest.absolutePath.contains("/Sent", ignoreCase = true)) return
            if (System.currentTimeMillis() - lastWaTime > 3 * 60_000) return
            val chat = lastWaChat
            val sender = lastWaSender
            if (chat in mutedChats(this)) return
            val path = newest.absolutePath
            queue {
                if (path !in played) playFile(File(path), chat, sender)
            }
        } catch (_: Exception) {}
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

    /**
     * Notes only play in the car: while the phone isn't charging (car off, Mark not there) they
     * wait here in order, then all play once he's back and the radio has had time to connect.
     * Returns false if the service is shutting down.
     */
    private fun waitForCar(): Boolean {
        if (Power.charging(this)) return true
        lastResult = "${timeNow()}  not charging – holding voice notes till the car's on"
        while (!Power.charging(this)) {
            try { Thread.sleep(3000) } catch (_: InterruptedException) { return false }
        }
        // Give the radio and its mirroring a moment to come up before the first note.
        try { Thread.sleep(20_000) } catch (_: InterruptedException) { return false }
        return true
    }

    private fun handle(chat: String, sender: String, postedAt: Long) {
        if (!waitForCar()) return
        // WhatsApp shows the notification before the file has downloaded, so wait for it.
        var file: File? = null
        val giveUp = System.currentTimeMillis() + 90_000
        while (file == null && System.currentTimeMillis() < giveUp) {
            file = newestUnplayed(postedAt - 10 * 60_000)
            if (file == null) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return }
            }
        }
        if (file == null) {
            // If a note has just played, this was a repeat of the same notification: stay quiet.
            if (lastPlayedAt > postedAt - 3 * 60_000) {
                lastResult = "${timeNow()}  repeat notification – note already played"
                return
            }
            lastResult = "${timeNow()}  gave up – no new voice note file appeared"
            speakNow("Voice message from ${if (sender == chat) sender else "$sender in $chat"}. It hasn't downloaded yet.")
            return
        }
        if (file.absolutePath in played) return
        playFile(file, chat, sender)
    }

    private fun speakNow(line: String) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val old = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0) } catch (_: Exception) {}
        speak(line)
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, old, 0) } catch (_: Exception) {}
    }

    private fun playFile(file: File, chat: String, sender: String) {
        remember(file.absolutePath)   // first, so the folder watcher doesn't queue it twice
        if (!waitForCar()) return
        // From here on the dash radio stays paused, through Rusty's comment afterwards too.
        noteActive = true
        try { playFileNow(file, chat, sender) } finally { noteActive = false }
    }

    private fun playFileNow(file: File, chat: String, sender: String) {
        // Wait until it has finished writing (size stops changing).
        var last = -1L
        for (i in 0 until 10) {
            val now = file.length()
            if (now == last) break
            last = now
            try { Thread.sleep(500) } catch (_: InterruptedException) { return }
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
        val who = if (sender == chat) sender else "$sender in $chat"
        val rusty = companion
        // If Rusty's still having his say about the last note (or talking to Mark), let him
        // finish before the next one starts, so they don't talk over each other.
        if (rusty != null) {
            val giveUp = System.currentTimeMillis() + 45_000
            while (rusty.busy() && System.currentTimeMillis() < giveUp) {
                try { Thread.sleep(300) } catch (_: InterruptedException) { break }
            }
        }
        try {
            // If Rusty's screen is up, make him stop listening/talking first – while he's
            // listening the phone is in "call mode", which would send the note to the earpiece.
            playingNote = true
            if (rusty != null) { rusty.noteStarting(); try { Thread.sleep(500) } catch (_: InterruptedException) {} }
            try { audio.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
            radioChirp()
            play(file, attrs)
            lastResult = "${timeNow()}  played ${file.name} from $who"
        } finally {
            playingNote = false
            try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, oldVolume, 0) } catch (_: Exception) {}
            audio.abandonAudioFocusRequest(focus)
        }
        rusty?.notePlayed(file, who)
    }

    private fun remember(path: String) {
        lastPlayedAt = System.currentTimeMillis()
        played.add(path)
        while (played.size > 100) played.remove(played.first())
        // Keep the list across restarts, so a note never plays twice if Huawei restarts the service.
        prefs.edit().putStringSet(KEY_PLAYED, HashSet(played)).apply()
    }

    private fun newestUnplayed(after: Long): File? =
        allVoiceFiles()
            .filter { it.lastModified() >= after && it.absolutePath !in played }
            .maxByOrNull { it.lastModified() }

    /** A police-radio style chirp: a burst of static, then two quick rising beeps. */
    private fun radioChirp() {
        val rate = 44100
        val samples = ArrayList<Short>()
        val rnd = java.util.Random()
        fun add(ms: Int, gen: (Int, Int) -> Double) {
            val n = rate * ms / 1000
            for (i in 0 until n) {
                // Soft edges so it doesn't click.
                val edge = minOf(1.0, i / (rate * 0.004), (n - i) / (rate * 0.004))
                samples.add((gen(i, n) * edge * 0.55 * Short.MAX_VALUE).toInt().toShort())
            }
        }
        add(90) { _, _ -> rnd.nextGaussian() * 0.35 }                                   // static crackle
        add(25) { _, _ -> 0.0 }
        add(85) { i, _ -> Math.sin(2 * Math.PI * 1250 * i / rate) }                     // beep
        add(20) { _, _ -> 0.0 }
        add(110) { i, _ -> Math.sin(2 * Math.PI * 1650 * i / rate) }                    // higher beep
        add(70) { _, _ -> rnd.nextGaussian() * 0.25 }                                   // squelch tail
        add(150) { _, _ -> 0.0 }
        val data = ShortArray(samples.size) { samples[it] }
        try {
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(data.size * 2)
                .build()
            track.write(data, 0, data.size)
            track.play()
            Thread.sleep(data.size * 1000L / rate + 100)
            track.release()
        } catch (_: Exception) {}
    }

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
        private const val KEY_PLAYED = "voicePlayedFiles"
        const val KEY_CHATS = "voiceChats"
        const val KEY_MUTED = "voiceMuted"
        const val KEY_AUTOSTART = "autoStart"
        private const val MIRRORING_APP = "com.sagetech.mirroringapp"
        private const val CLAUDE_APP = "com.anthropic.claude"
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
                        // Only real voice notes – not songs or audio files people send in chats
                        // (those live in "WhatsApp Audio" and kept getting played as if they were notes).
                        .filter { f -> f.absolutePath.contains("Voice Notes", ignoreCase = true) }
                        .toList()
                }
        }

        /** Plain-English report of what the app can see, for the Voice settings check. */
        @Suppress("DEPRECATION")
        fun diagnose(ctx: Context): String {
            val root = Environment.getExternalStorageDirectory()
            val sb = StringBuilder()
            sb.append("Notification access: ").append(if (hasAccess(ctx)) "yes" else "NO").append('\n')
            sb.append("Listening right now: ").append(if (running) "yes" else "NO – Huawei may have stopped it").append('\n')
            sb.append("Last WhatsApp notification: ").append(lastNotice).append('\n')
            sb.append("Last voice note: ").append(lastResult).append('\n')
            sb.append("Music stopped from other apps: ").append(lastBlockedMusic).append('\n')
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

        /**
         * True from just before a note plays until Rusty has been told it's over, so the dash
         * radio can pause first (it waits a moment before playing, which gives it time).
         */
        @Volatile var noteActive = false
        /** Voice-note jobs queued or waiting (for the download, or for the car to be on). */
        val notesWaiting = java.util.concurrent.atomic.AtomicInteger(0)

        /** True while a voice note is playing, so Rusty doesn't start listening over it. */
        @Volatile var playingNote = false

        /** Rusty's screen, while it's open – told when a note starts and when it's finished. */
        @Volatile var companion: CompanionHook? = null

        interface CompanionHook {
            /** Called on a background thread just before a note plays. */
            fun noteStarting()
            /** Called on a background thread after a note has played. */
            fun notePlayed(file: File, who: String)
            /** True while Rusty is thinking about or speaking a reply – the next note waits. */
            fun busy(): Boolean
        }

        @Volatile var lastBlockedMusic = "none"
        const val KEY_BLOCK_MUSIC = "blockOtherMusic"
        @Volatile var lastNotice = "none since the app started"
        @Volatile var lastResult = "nothing yet"
        @Volatile var running = false
        /** When the last WhatsApp message came in, and who from, for the photo pop-up on the dash. */
        @Volatile var lastWhatsAppTime = 0L
        @Volatile var lastWhatsAppFrom = ""

        private val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp")

        /** Pictures people have sent on WhatsApp (not your own sent ones, not statuses or stickers). */
        @Suppress("DEPRECATION")
        fun allReceivedImages(): List<File> {
            val root = Environment.getExternalStorageDirectory()
            return listOf(
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images",
                "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images",
                "WhatsApp/Media/WhatsApp Images",
                "WhatsApp Business/Media/WhatsApp Business Images",
            ).map { File(root, it) }
                // Chats with "Media visibility" turned off (often groups) save into a "Private"
                // subfolder instead, so look in there too. "Sent" stays out on purpose.
                .flatMap { listOf(it, File(it, "Private")) }
                .filter { it.isDirectory }
                .flatMap { dir ->
                    (dir.listFiles() ?: emptyArray()).filter { f ->
                        f.isFile && f.length() > 0 && IMAGE_EXT.any { f.name.lowercase(Locale.UK).endsWith(it) }
                    }
                }
        }

        // ---------- replying from the dash ----------
        @Volatile private var lastGroup: ReplyTarget? = null
        private var instance: VoiceNoteService? = null

        /** The group-chat reply button on this notification, if it's a WhatsApp group message. */
        private fun groupTarget(sbn: StatusBarNotification): ReplyTarget? {
            if (sbn.packageName !in WHATSAPP) return null
            val n = sbn.notification
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
            val ex = n.extras
            val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val convo = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            // WhatsApp marks group chats, and their titles look like "Group: Sender".
            val isGroup = ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) ||
                !convo.isNullOrBlank() || title.contains(":")
            if (!isGroup) return null
            val action = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true } ?: return null
            val name = (convo ?: title.substringBefore(":"))
                .replace(Regex("\\s*\\(\\d+ messages?\\)"), "").trim().ifEmpty { "the group" }
            return ReplyTarget(action, name, sbn.key, sbn.postTime)
        }

        /**
         * The group chat to reply to: the newest WhatsApp group message still in the pull-down.
         * Null if there isn't one (e.g. the group's been read, so WhatsApp cleared it).
         */
        fun replyTarget(): ReplyTarget? {
            val active = try { instance?.activeNotifications } catch (_: Exception) { null }
            if (active == null) return lastGroup
            return active.mapNotNull { groupTarget(it) }.maxByOrNull { it.time }
                ?: lastGroup?.takeIf { g -> active.any { it.key == g.key } }
        }

        /** Sends [text] to the group through WhatsApp's own notification Reply button. */
        fun sendReply(ctx: Context, target: ReplyTarget, text: String): Boolean {
            val inputs = target.action.remoteInputs ?: return false
            return try {
                val intent = android.content.Intent()
                val results = android.os.Bundle()
                for (r in inputs) results.putCharSequence(r.resultKey, text)
                android.app.RemoteInput.addResultsToIntent(inputs, intent, results)
                target.action.actionIntent.send(ctx, 0, intent)
                true
            } catch (_: Exception) { false }
        }

        private val VIDEO_EXT = listOf(".mp4", ".3gp", ".mkv", ".webm", ".mov")

        /** Videos people have sent on WhatsApp (same rules as the pictures, Private folder included). */
        @Suppress("DEPRECATION")
        fun allReceivedVideos(): List<File> {
            val root = Environment.getExternalStorageDirectory()
            return listOf(
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video",
                "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Video",
                "WhatsApp/Media/WhatsApp Video",
                "WhatsApp Business/Media/WhatsApp Business Video",
            ).map { File(root, it) }
                .flatMap { listOf(it, File(it, "Private")) }
                .filter { it.isDirectory }
                .flatMap { dir ->
                    (dir.listFiles() ?: emptyArray()).filter { f ->
                        f.isFile && f.length() > 0 && VIDEO_EXT.any { f.name.lowercase(Locale.UK).endsWith(it) }
                    }
                }
        }

        private fun timeNow(): String = java.text.SimpleDateFormat("HH:mm:ss", Locale.UK).format(java.util.Date())

        fun mutedChats(ctx: Context): Set<String> =
            ctx.getSharedPreferences("dash", Context.MODE_PRIVATE)
                .getStringSet(KEY_MUTED, emptySet()) ?: emptySet()
    }
}

/** A WhatsApp group chat the dash's REPLY button can answer. */
class ReplyTarget(val action: Notification.Action, val chat: String, val key: String, val time: Long)
