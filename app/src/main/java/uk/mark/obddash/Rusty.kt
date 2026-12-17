package uk.mark.obddash

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import java.util.Calendar

/**
 * Rusty, the car AI companion, living on the dash (in the panel where the rev dial was).
 * Claude is the brain, ElevenLabs (or the phone) the voice and ears, and [RustyView] shows his
 * animated clips: idle, listening, talking.
 *
 * Tap him to talk; long-press for his settings. How he wakes up is a setting:
 *  - Tap to talk: tap, say your bit.
 *  - Wake word: always listening, but only answers when you say his name first.
 *  - Always listening: answers anything said (the mic is muted while he talks).
 */
class Rusty(private val act: Activity, private val prefs: SharedPreferences, private val view: RustyView) {

    private val brain = Brain(prefs)
    private val ears = Ears(act, prefs)
    private val voice = Voice(act, prefs)

    /** Set by the dash: true while its radio is playing, so Rusty keeps quiet. */
    var radioPlaying: () -> Boolean = { false }

    /** Radio just came on: stop hands-free listening so the music can't set him off. */
    fun radioChanged(on: Boolean) {
        if (on) {
            if (state == State.LISTENING && listeningHandsFree) { ears.stop(); setState(State.IDLE) }
        } else if (visible && state == State.IDLE && mode != MODE_TAP) startListening(handsFree = true)
    }

    /** Live chat mode: a proper back-and-forth call through ElevenLabs instead of tap/answer. */
    private fun liveOn() = prefs.getBoolean(LiveRusty.KEY_LIVE, false)
    private val live by lazy {
        LiveRusty(prefs, brain, { voice.voiceId() }, object : LiveRusty.Events {
            override fun status(text: String?) { view.status(text) }
            override fun heard(text: String) { view.status("“$text”") }
            override fun said(text: String) { view.say(text) }
            override fun speaking(on: Boolean) { view.play(if (on) RustyView.Clip.TALKING else RustyView.Clip.LISTENING) }
            override fun ended(why: String?) {
                view.play(RustyView.Clip.IDLE)
                view.setRing(null)
                view.status(why)
            }
        })
    }

    private val handler = Handler(Looper.getMainLooper())
    private var visible = false
    @Volatile private var state = State.IDLE
    /** Set as soon as a note finishes, cleared once Rusty's had his say (or decided not to). */
    @Volatile private var commentPending = false
    private var listeningHandsFree = false

    private enum class State { IDLE, LISTENING, THINKING, TALKING }

    private val mode: String get() = prefs.getString(KEY_MODE, MODE_TAP) ?: MODE_TAP

    private val tick = object : Runnable {
        override fun run() {
            showWarnings()
            handler.postDelayed(this, 2000)
        }
    }


    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_POWER_CONNECTED) {
                view.status(null)
                if (state == State.IDLE && mode != MODE_TAP) handler.postDelayed({ startListening(handsFree = true) }, 1500)
            } else {
                // Off charge: stop listening in the background to save battery.
                if (state == State.LISTENING && listeningHandsFree) { ears.stop(); setState(State.IDLE) }
                if (mode != MODE_TAP) view.status("Battery saver – tap me to talk")
            }
        }
    }

    init {
        view.setOnClickListener { talkPressed() }
        view.setOnLongClickListener { settings(); true }
        act.registerReceiver(powerReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
        setState(State.IDLE)
    }

    // ---------- Lifecycle (called by the dash) ----------

    /** Set while the Claude app has been rung, so Rusty doesn't grab the mic back. */
    private var quietForCall = false

    fun onResume() {
        visible = true
        quietForCall = false
        handler.removeCallbacks(tick)
        tick.run()
        VoiceNoteService.companion = noteHook
        if (!brain.hasKey) {
            view.status("Long-press me and add your Claude key")
        } else if (state == State.IDLE && mode != MODE_TAP) {
            handler.postDelayed({ startListening(handsFree = true) }, 600)
        }
    }

    fun onPause() {
        visible = false
        handler.removeCallbacks(tick)
        // Don't keep the mic open behind other apps.
        if (state == State.LISTENING) { ears.stop(); setState(State.IDLE) }
        if (live.active) live.stop("Hung up – dash went to the background")
    }

    /** Lets go of the mic straight away so the Claude app can have it. */
    fun stopForCall() {
        quietForCall = true   // no hands-free re-listening until the dash is back in front
        if (live.active) live.stop("Hung up for Claude")
        ears.stop()
        ears.releaseMic()
        if (state == State.LISTENING) setState(State.IDLE)
    }

    fun onDestroy() {
        if (VoiceNoteService.companion === noteHook) VoiceNoteService.companion = null
        try { act.unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        if (live.active) live.stop()
        ears.stop()
        voice.shutdown()
        handler.removeCallbacksAndMessages(null)
    }

    /** The dash forwards the mic permission answer here. */
    fun onMicPermission(granted: Boolean) {
        if (granted) startListening(mode != MODE_TAP) else view.status("I need the microphone to hear you")
    }

    // ---------- Warnings / night ----------

    private fun showWarnings() {
        if (state == State.IDLE || state == State.THINKING) {
            view.setRing(when (CarState.warnLevel) {
                2 -> EyesView.RED
                1 -> Look.AMBER
                else -> null
            })
        }
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        view.setNight(h >= 19 || h < 7)
    }

    // ---------- WhatsApp voice notes ----------

    private val noteHook: VoiceNoteService.Companion.CompanionHook = object : VoiceNoteService.Companion.CompanionHook {
        override fun noteStarting() {
            handler.post {
                when (state) {
                    State.LISTENING -> { ears.stop(); setState(State.IDLE) }
                    State.TALKING -> { voice.stop(); ears.releaseMic(); setState(State.IDLE) }
                    else -> {}
                }
                view.status("🎤 Voice note…")
            }
        }

        override fun notePlayed(file: java.io.File, who: String) {
            commentPending = true
            handler.post { reactToNote(file, who) }
        }

        override fun busy(): Boolean =
            commentPending || state == State.THINKING || state == State.TALKING || (live.active)
    }

    /** Types out the note that just played and has Rusty pass comment on it. */
    private fun reactToNote(file: java.io.File, who: String) {
        if (!visible || !brain.hasKey || !prefs.getBoolean(KEY_NOTE_COMMENTS, true) || radioPlaying()) { afterReply(); return }
        if (!ears.usingCloud) { afterReply(); return }   // needs Whisper or ElevenLabs to hear what was said
        if (state != State.IDLE) { commentPending = false; return }
        setState(State.THINKING)
        view.status("🎤 $who")
        ears.transcribeFile(file) { text, _ ->
            if (state != State.THINKING) { commentPending = false; return@transcribeFile }
            setState(State.IDLE)
            if (text.isNullOrBlank()) { afterReply(); return@transcribeFile }
            view.status("🎤 $who: “${text.take(60)}${if (text.length > 60) "…" else ""}”")
            think("(Not me talking: a WhatsApp voice note from $who just played out loud in the car. " +
                "It said: \"$text\". Give one short, sarcastic, cheeky comment on it, like you " +
                "couldn't help overhearing. Don't repeat it back word for word, and don't be nasty about the person.)")
        }
    }

    // ---------- Road alerts (from Places) ----------

    /**
     * Says a set line straight away – speed cameras and the like. [urgent] lines cut in even if
     * he's mid-chat; others are skipped when he's busy.
     */
    fun announce(text: String, urgent: Boolean = false) {
        if (!visible) return
        if (!urgent && radioPlaying()) return   // only safety stuff (cameras) talks over the radio
        when (state) {
            State.IDLE -> {}
            State.LISTENING -> if (urgent) { ears.stop(); ears.releaseMic() } else return
            State.TALKING -> if (urgent) { voice.stop(); ears.releaseMic() } else return
            State.THINKING -> if (!urgent) return
        }
        speak(text) { afterReply() }
    }

    // ---------- WhatsApp reply (the dash's REPLY button) ----------

    @Volatile var dictating = false; private set

    /**
     * Listens for a WhatsApp reply using Rusty's mic and speech engine, then hands back the words
     * (or null and an error). A second tap of REPLY calls [finishDictation] to send it straight away.
     */
    fun dictate(done: (String?, String?) -> Unit) {
        if (dictating) return
        if (live.active) live.stop("Hung up for a WhatsApp reply")
        ears.stop(); voice.stop(); ears.releaseMic()
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            done(null, "Allow the microphone, then tap REPLY again")
            return
        }
        if (!ears.canHear()) { done(null, "I can't hear without a Whisper or ElevenLabs key – long-press Rusty"); return }
        dictating = true
        listeningHandsFree = false
        setState(State.LISTENING)
        view.status("Say your reply… tap REPLY again to send")
        ears.listen(12_000L, object : Ears.Listener {
            override fun onListening() {}
            override fun onHeard() { view.status("…") }
            override fun onDone(text: String?, error: String?) {
                if (!dictating) return
                dictating = false
                ears.releaseMic()
                setState(State.IDLE)
                view.status(null)
                done(text?.trim()?.takeIf { it.isNotEmpty() }, error ?: if (text.isNullOrBlank()) "Didn't catch that" else null)
            }
        }, manual = true)
    }

    fun finishDictation() { if (dictating) ears.finishNow() }

    fun cancelDictation() {
        if (!dictating) return
        dictating = false
        ears.stop(); ears.releaseMic()
        setState(State.IDLE)
        view.status(null)
        afterReply()
    }

    /** Reads a line out in Rusty's voice (used to read back a WhatsApp reply). */
    fun sayLine(text: String, then: () -> Unit = {}) = sayLineWhenFree(text, then, System.currentTimeMillis() + 30_000)

    /** If he's busy talking (or a voice note's playing), wait his turn rather than skipping it. */
    private fun sayLineWhenFree(text: String, then: () -> Unit, giveUpAt: Long) {
        val busy = state != State.IDLE || VoiceNoteService.playingNote
        if (busy && System.currentTimeMillis() < giveUpAt) {
            handler.postDelayed({ sayLineWhenFree(text, then, giveUpAt) }, 500)
            return
        }
        if (busy) { then(); return }
        speak(text) { then() }
    }

    /** Back to normal (hands-free listening etc.) after a reply's been sent or cancelled. */
    fun doneWithReply() = afterReply()

    /** Free to say something unprompted (on screen and not mid-chat). */
    fun isFree() = visible && state == State.IDLE && !commentPending

    /** Has Claude pass one cheeky comment on what's happening on the road, if he's free. */
    fun quip(situation: String) {
        if (!visible || !brain.hasKey || state != State.IDLE || commentPending || radioPlaying()) return
        think("(Not me talking: $situation Give one short, cheeky comment about it, like a " +
            "passenger would. Don't ask me anything.)")
    }

    // ---------- Talking ----------

    /** Hidden: tap the phone temperature 3 times. Live call through the car radio's mic. */
    fun secretCall() {
        if (live.active) { live.stop("Hung up"); return }
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        ears.stop(); ears.releaseMic(); voice.stop(); setState(State.IDLE)
        view.play(RustyView.Clip.LISTENING)
        live.attach(act)
        live.start(car = true)
    }

    fun talkPressed() {
        if (liveOn()) {
            // Live mode: a tap rings Rusty, another tap hangs up.
            if (live.active) { live.stop("Hung up"); return }
            if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return
            }
            ears.stop(); ears.releaseMic(); voice.stop(); setState(State.IDLE)
            view.play(RustyView.Clip.LISTENING)
            live.start()
            return
        }
        when (state) {
            State.TALKING -> { voice.stop(); ears.releaseMic(); setState(State.IDLE); afterReply() }
            State.LISTENING -> {
                if (!listeningHandsFree) {
                    // Second tap: he's finished – send it now, like a WhatsApp voice note.
                    ears.finishNow()
                    view.status("Sending…")
                    return
                }
                ears.stop()
                setState(State.IDLE)
                if (listeningHandsFree) {
                    // Waiting in the background: a tap means "I'm talking to you now".
                    lastPress = System.currentTimeMillis()
                    startListening(handsFree = false)
                }
            }
            State.THINKING -> {}
            State.IDLE -> {
                // A tap counts as saying his name, so no wake word needed.
                lastPress = System.currentTimeMillis()
                ears.stop()
                startListening(handsFree = false)
            }
        }
    }

    private fun startListening(handsFree: Boolean) {
        if (liveOn()) return   // live mode does its own listening, only while a call is on
        if (handsFree && radioPlaying()) return   // radio on: only a tap gets him listening
        if (!visible || (handsFree && quietForCall) || state != State.IDLE) return
        quietForCall = false   // a tap to talk means he wants Rusty again
        // Battery saver: hands-free listening only while charging (car on) and not nearly flat.
        if (handsFree && !Power.handsFreeOk(act)) {
            view.status("Battery saver – tap me to talk")
            return
        }
        // A WhatsApp voice note is playing: wait for it.
        if (VoiceNoteService.playingNote) {
            if (mode != MODE_TAP) handler.postDelayed({ startListening(true) }, 2000)
            else view.status("Hang on, a voice note's playing")
            return
        }
        if (!brain.hasKey) { settings(); return }
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!ears.canHear()) {
            view.status("I can't hear without a Whisper or ElevenLabs key – long-press me")
            return
        }
        listeningHandsFree = handsFree
        setState(State.LISTENING)
        val wait = if (handsFree) 60_000L else 8_000L
        ears.listen(wait, object : Ears.Listener {
            override fun onListening() {
                if (!handsFree) view.status("Listening… tap me again to send")
            }
            override fun onHeard() { view.status("…") }
            override fun onDone(text: String?, error: String?) {
                if (state != State.LISTENING) return
                setState(State.IDLE)
                when {
                    error != null -> {
                        view.status(error)
                        // A real problem: pause hands-free for a bit rather than looping on it.
                        if (mode != MODE_TAP) handler.postDelayed({ startListening(true) }, 15_000)
                    }
                    text == null -> {
                        if (!handsFree) view.status("Didn't catch that" +
                            (if (ears.lastReport.isNotEmpty()) "  (${ears.lastReport})" else ""))
                        afterReply()
                    }
                    else -> heard(text)
                }
            }
        }, manual = !handsFree)
    }

    /** Words came in. In wake-word mode, only carry on if he said the name. */
    private fun heard(text: String) {
        var said = text
        if (mode == MODE_WAKE && state == State.IDLE && !wakeJustPressed()) {
            val name = brain.name()
            val idx = said.indexOf(name, ignoreCase = true)
            if (idx < 0) { ears.releaseMic(); afterReply(); return }          // not for us
            said = said.substring(idx + name.length).trimStart(',', '.', '!', '?', ' ')
            if (said.isEmpty()) {
                // Just the name: answer, then listen for the actual question.
                speak("Yeah?") { listenForFollowUp() }
                return
            }
        }
        lastPress = 0L
        view.status("“$said”  (${ears.engineName()})")
        think(said)
    }

    private var lastPress = 0L
    private fun wakeJustPressed() = System.currentTimeMillis() - lastPress < 20_000

    private fun listenForFollowUp() {
        lastPress = System.currentTimeMillis()   // next words don't need the name
        startListening(handsFree = false)
    }

    private fun think(said: String) {
        setState(State.THINKING)
        var first: String? = null
        var reply0 = -1
        val onFirst: (String) -> Unit = { f ->
            // The first sentence is in: start saying it while the rest is still coming.
            if (state == State.THINKING) {
                first = f
                setState(State.TALKING)
                view.say(f)
                voice.begin(throughCall = ears.carMicActive) {
                    ears.releaseMic()
                    setState(State.IDLE)
                    afterReply()
                }
                voice.add(f)
                reply0 = voice.replyId
            }
        }
        brain.ask(said, onFirst) { reply, error ->
            val f = first
            if (f != null) {
                if (voice.replyId != reply0) return@ask   // he cut Rusty off meanwhile
                // Already talking: add the rest (if anything) and let him finish.
                if (error == null && reply != null) {
                    view.say(reply)
                    val at = reply.indexOf(f)
                    if (at >= 0) voice.add(reply.substring(at + f.length))
                } else if (error != null) view.status(error)
                voice.end()
                return@ask
            }
            if (error != null) {
                setState(State.IDLE)
                view.status(error)
                speak("Sorry, I can't reach my brain right now.") { afterReply() }
                return@ask
            }
            if (reply.isNullOrBlank()) {
                // Claude sent nothing back twice – say so on screen instead of a pointless "Hmm."
                setState(State.IDLE)
                view.status("No answer from Claude (${brain.lastEmptyWhy})")
                afterReply()
                return@ask
            }
            speak(reply) { afterReply() }
        }
    }

    private fun speak(text: String, then: () -> Unit) {
        setState(State.TALKING)
        view.say(text)
        voice.say(text, throughCall = ears.carMicActive) {
            ears.releaseMic()
            setState(State.IDLE)
            then()
        }
    }

    /** After he's answered (or heard nothing), go back to listening if it's hands-free. */
    private fun afterReply() {
        commentPending = false
        if (!visible) return
        if (mode != MODE_TAP) handler.postDelayed({ startListening(handsFree = true) }, 400)
    }

    private fun setState(s: State) {
        state = s
        when (s) {
            State.IDLE -> { view.play(RustyView.Clip.IDLE); view.setRing(null); showWarnings() }
            State.LISTENING -> {
                // Background (hands-free) listening stays idle-looking; a tap gets the hand to the ear.
                view.play(if (listeningHandsFree) RustyView.Clip.IDLE else RustyView.Clip.LISTENING)
                view.setRing(Look.GREEN)
            }
            State.THINKING -> { view.play(RustyView.Clip.LISTENING); view.setRing(EyesView.PURPLE) }
            State.TALKING -> {
                view.play(RustyView.Clip.TALKING)
                view.setRing(if (CarState.warnLevel >= 2) EyesView.RED else EyesView.CYAN)
            }
        }
    }

    // ---------- Settings ----------

    fun settings() {
        val modeName = when (mode) { MODE_WAKE -> "Wake word (say \"${brain.name()}\")"; MODE_ALWAYS -> "Always listening"; else -> "Tap to talk" }
        AlertDialog.Builder(act)
            .setTitle("${brain.name()}'s settings")
            .setItems(arrayOf(
                "How to wake him: $modeName",
                "Claude key: " + if (brain.hasKey) "added ✓" else "NOT SET (tap to add)",
                "ElevenLabs key (nice voice + hearing): " + if (voice.usingPaid) "added ✓" else "not set – using the phone's voice",
                "Whisper key (OpenAI): " + if (ears.hasWhisperKey) "added ✓" else "not set",
                "Voice: " + if (voice.usingPaid) voice.voiceName() else "phone's own voice",
                "Hearing: ${ears.engineName()} (tap to swap ElevenLabs ⇄ Whisper)",
                "Microphone: " + ears.micName() + " (tap to change)",
                "Name: ${brain.name()}",
                "Comment on WhatsApp voice notes: " + if (prefs.getBoolean(KEY_NOTE_COMMENTS, true)) "ON" else "OFF",
                "Swearing: " + if (prefs.getBoolean(Brain.KEY_SWEARING, true)) "ON (tap for clean mode when kids are in)" else "OFF – clean mode",
                "Talking: " + if (liveOn()) "LIVE call (tap me to ring, tap to hang up) – tap for normal" else "normal – tap to switch to live call",
                "Settings page (change name, gender, voice, personality from your iPhone)",
                "Forget this chat",
            )) { _, i ->
                when (i) {
                    0 -> chooseMode()
                    1 -> keyDialog("Claude key", "From console.anthropic.com → API keys (starts sk-ant-)", Brain.KEY_CLAUDE)
                    2 -> keyDialog("ElevenLabs key", "From elevenlabs.io → Developers → API keys. Needs Text to Speech, Speech to Text and Voices (read) allowed.", Voice.KEY_ELEVEN)
                    3 -> keyDialog("Whisper key (OpenAI)", "From platform.openai.com → API keys (starts sk-). Needs a bit of credit on the account – about 0.6p a minute of talking. Then use “Hearing” to swap him onto Whisper.", Ears.KEY_OPENAI)
                    4 -> chooseVoice()
                    5 -> {
                        val whisper = !ears.usingWhisper
                        prefs.edit().putString(Ears.KEY_ENGINE, if (whisper) Ears.ENGINE_WHISPER else Ears.ENGINE_ELEVEN).apply()
                        view.status("Now hearing with ${ears.engineName()}")
                    }
                    6 -> {
                        // Cycle: phone boosted -> phone plain + noise suppressor -> car radio -> ...
                        val next = when (prefs.getString(Ears.KEY_MIC, Ears.MIC_PHONE)) {
                            Ears.MIC_PHONE -> Ears.MIC_PLAIN
                            Ears.MIC_PLAIN -> Ears.MIC_CAR
                            else -> Ears.MIC_PHONE
                        }
                        prefs.edit().putString(Ears.KEY_MIC, next).apply()
                        view.status("Microphone: " + ears.micName())
                    }
                    7 -> textDialog("Companion's name", "Also his wake word", Brain.KEY_NAME, brain.name())
                    8 -> {
                        val on = !prefs.getBoolean(KEY_NOTE_COMMENTS, true)
                        prefs.edit().putBoolean(KEY_NOTE_COMMENTS, on).apply()
                        view.say(if (on) "I'll have my say on your voice notes." else "Fine, I'll keep my opinions to myself.")
                    }
                    9 -> {
                        val on = !prefs.getBoolean(Brain.KEY_SWEARING, true)
                        prefs.edit().putBoolean(Brain.KEY_SWEARING, on).apply()
                        view.say(if (on) "Gloves off, then." else "Clean mode. I'll mind me language.")
                    }
                    10 -> {
                        val on = !liveOn()
                        if (!on && live.active) live.stop("Hung up")
                        prefs.edit().putBoolean(LiveRusty.KEY_LIVE, on).apply()
                        ears.stop(); setState(State.IDLE)
                        if (on) view.say("Live mode. Tap me to ring, tap again to hang up. I hang up myself after 45 seconds of quiet.")
                        else { view.say("Back to normal."); if (mode != MODE_TAP) startListening(handsFree = true) }
                    }
                    11 -> settingsPageInfo()
                    else -> { brain.forget(); view.say("Fresh start.") }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun settingsPageInfo() {
        val addr = SettingsServer.addresses()
        AlertDialog.Builder(act)
            .setTitle("Settings page")
            .setMessage("Open this in Safari on your iPhone:\n\n" +
                (if (addr.isEmpty()) "(no network – turn on the iPhone hotspot or Tailscale)" else addr.joinToString("\n")) +
                "\n\nPIN: " + SettingsServer.pin(prefs) +
                "\n\nThe 100.x one works anywhere through Tailscale. The others only work on the same Wi-Fi or hotspot.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun chooseMode() {
        val keys = arrayOf(MODE_TAP, MODE_WAKE, MODE_ALWAYS)
        val names = arrayOf("Tap to talk", "Wake word – say \"${brain.name()}\" first", "Always listening")
        AlertDialog.Builder(act)
            .setTitle("How should he wake up?")
            .setSingleChoiceItems(names, keys.indexOf(mode).coerceAtLeast(0)) { d, i ->
                prefs.edit().putString(KEY_MODE, keys[i]).apply()
                d.dismiss()
                ears.stop()
                setState(State.IDLE)
                if (keys[i] != MODE_TAP) startListening(handsFree = true)
            }
            .show()
    }

    private fun keyDialog(title: String, help: String, key: String) {
        val box = EditText(act).apply {
            hint = "Paste the key here"
            setSingleLine()
            setText(prefs.getString(key, ""))
        }
        AlertDialog.Builder(act)
            .setTitle(title)
            .setMessage("$help\n\nIt's kept on this phone only.")
            .setView(wrap(box))
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString(key, box.text.toString().trim()).apply()
                view.status("Saved")
                setState(State.IDLE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun textDialog(title: String, help: String, key: String, now: String) {
        val box = EditText(act).apply { setSingleLine(); setText(now) }
        AlertDialog.Builder(act)
            .setTitle(title)
            .setMessage(help)
            .setView(wrap(box))
            .setPositiveButton("Save") { _, _ ->
                val v = box.text.toString().trim()
                if (v.isNotEmpty()) prefs.edit().putString(key, v).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseVoice() {
        if (!voice.usingPaid) {
            AlertDialog.Builder(act)
                .setMessage("Add an ElevenLabs key first. Until then he uses the phone's own voice.")
                .setPositiveButton("OK", null).show()
            return
        }
        view.status("Getting your voices…")
        voice.listVoices { list, err ->
            if (list == null) { view.status(err ?: "Couldn't get voices"); return@listVoices }
            view.status(null)
            val labels = list.map { if (it.about.isEmpty()) it.name else "${it.name}  (${it.about})" }.toTypedArray()
            AlertDialog.Builder(act)
                .setTitle("Pick a voice (he'll say hello)")
                .setItems(labels) { _, i ->
                    prefs.edit().putString(Voice.KEY_VOICE_ID, list[i].id).putString(Voice.KEY_VOICE_NAME, list[i].name).apply()
                    speak("Alright Mark, this is how I sound now.") { setState(State.IDLE) }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.resources.displayMetrics).toInt()

    private fun wrap(v: View): View = LinearLayout(act).apply {
        setPadding(dp(20f), dp(8f), dp(20f), 0)
        addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    companion object {
        const val KEY_MODE = "companionMode"
        const val KEY_NOTE_COMMENTS = "companionNoteComments"
        const val MODE_TAP = "tap"
        const val MODE_WAKE = "wake"
        const val MODE_ALWAYS = "always"
        const val REQ_MIC = 7
    }
}
