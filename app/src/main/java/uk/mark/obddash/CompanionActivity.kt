package uk.mark.obddash

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The car AI companion screen: big animated eyes, a strip with fuel miles left and today's
 * today's earnings, and a big Talk button. Claude is the brain.
 *
 * How it wakes up is a setting:
 *  - Tap to talk: press the button, say your bit.
 *  - Wake word: always listening, but only answers when you say its name first.
 *  - Always listening: answers anything said (the mic is muted while it talks).
 */
class CompanionActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("dash", Context.MODE_PRIVATE) }
    private lateinit var brain: Brain
    private lateinit var ears: Ears
    private lateinit var voice: Voice

    private lateinit var eyes: EyesView
    private lateinit var fuelText: TextView
    private lateinit var earnText: TextView
    private lateinit var clockText: TextView
    private lateinit var saidText: TextView
    private lateinit var replyText: TextView
    private lateinit var talkButton: Button
    private lateinit var iphoneButton: Button
    private lateinit var talkBevel: BevelDrawable

    private val handler = Handler(Looper.getMainLooper())
    private var visible = false
    @Volatile private var state = State.IDLE
    /** Set as soon as a note finishes, cleared once Rusty's had his say (or decided not to). */
    @Volatile private var commentPending = false
    private var listeningHandsFree = false

    private enum class State { IDLE, LISTENING, THINKING, TALKING }

    private val tick = object : Runnable {
        override fun run() {
            showStrip()
            handler.postDelayed(this, 2000)
        }
    }

    private val mode: String get() = prefs.getString(KEY_MODE, MODE_TAP) ?: MODE_TAP

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
        brain = Brain(prefs)
        ears = Ears(this, prefs)
        voice = Voice(this, prefs)
        buildUi()
        registerReceiver(powerReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
    }

    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_POWER_CONNECTED) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                saidText.text = ""
                if (state == State.IDLE && mode != MODE_TAP) handler.postDelayed({ startListening(handsFree = true) }, 1500)
            } else {
                // Off charge: let the screen sleep and stop listening in the background.
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (state == State.LISTENING && listeningHandsFree) { ears.stop(); setState(State.IDLE) }
                saidText.text = "Battery saver – tap Talk"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (Power.charging(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        visible = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        hideSystemBars()
        handler.removeCallbacks(tick)
        tick.run()
        VoiceNoteService.companion = noteHook
        updateIphoneButton()
        if (!brain.hasKey) {
            replyText.text = "Tap the ⚙ (top right) and add your Claude key to wake me up."
        } else if (state == State.IDLE && mode != MODE_TAP) {
            handler.postDelayed({ startListening(handsFree = true) }, 600)
        }
    }

    override fun onPause() {
        visible = false
        handler.removeCallbacks(tick)
        // Don't keep the mic open behind other apps.
        if (state == State.LISTENING) { ears.stop(); setState(State.IDLE) }
        super.onPause()
    }

    override fun onDestroy() {
        if (VoiceNoteService.companion === noteHook) VoiceNoteService.companion = null
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        ears.stop()
        voice.shutdown()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // ---------- Radio Bluetooth: car phone or iPhone ----------

    private fun updateIphoneButton() {
        if (!::iphoneButton.isInitialized) return
        val given = RadioLink.givenAway(prefs)
        iphoneButton.text = if (given) "📱 iPhone" else "📱 Car"
        (iphoneButton.background as? BevelDrawable)?.indicator = if (given) Look.AMBER else null
    }

    private fun iphonePressed() {
        replyText.text = if (RadioLink.givenAway(prefs)) "Taking the radio back…" else "Handing the radio to the iPhone…"
        RadioLink.toggle(this, prefs) { msg ->
            replyText.text = msg
            updateIphoneButton()
        }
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
                saidText.text = "🎤 Voice note…"
            }
        }

        override fun notePlayed(file: java.io.File, who: String) {
            commentPending = true
            handler.post { reactToNote(file, who) }
        }

        override fun busy(): Boolean =
            commentPending || state == State.THINKING || state == State.TALKING
    }

    /** Types out the note that just played and has Rusty pass comment on it. */
    private fun reactToNote(file: java.io.File, who: String) {
        if (!visible || !brain.hasKey || !prefs.getBoolean(KEY_NOTE_COMMENTS, true)) { afterReply(); return }
        if (!ears.usingCloud) { afterReply(); return }   // needs ElevenLabs to hear what was said
        if (state != State.IDLE) { commentPending = false; return }
        setState(State.THINKING)
        saidText.text = "🎤 $who"
        ears.transcribeFile(file) { text, _ ->
            if (state != State.THINKING) { commentPending = false; return@transcribeFile }
            setState(State.IDLE)
            if (text.isNullOrBlank()) { afterReply(); return@transcribeFile }
            saidText.text = "🎤 $who: “${text.take(70)}${if (text.length > 70) "…" else ""}”"
            think("(Not me talking: a WhatsApp voice note from $who just played out loud in the car. " +
                "It said: \"$text\". Give one short, sarcastic, cheeky comment on it, like you " +
                "couldn't help overhearing. Don't repeat it back word for word, and don't be nasty about the person.)")
        }
    }

    // ---------- Talking ----------

    private fun talkPressed() {
        when (state) {
            State.TALKING -> { voice.stop(); ears.releaseMic(); setState(State.IDLE); afterReply() }
            State.LISTENING -> {
                ears.stop()
                setState(State.IDLE)
                if (listeningHandsFree) {
                    // Waiting in the background: a press means "I'm talking to you now".
                    lastPress = System.currentTimeMillis()
                    startListening(handsFree = false)
                }
            }
            State.THINKING -> {}
            State.IDLE -> {
                // A button press counts as saying its name, so no wake word needed.
                lastPress = System.currentTimeMillis()
                ears.stop()
                startListening(handsFree = false)
            }
        }
    }

    private fun startListening(handsFree: Boolean) {
        if (!visible || state != State.IDLE) return
        // Battery saver: hands-free listening only while the phone's charging (car on) and not
        // nearly flat. Tap to talk still works.
        if (handsFree && !Power.handsFreeOk(this)) {
            saidText.text = "Battery saver – tap Talk (hands-free comes back when it's charging)"
            return
        }
        // A WhatsApp voice note is playing: wait for it, or the phone's "call mode" mic would
        // send the note to the earpiece instead of the car speakers.
        if (VoiceNoteService.playingNote) {
            if (mode != MODE_TAP) handler.postDelayed({ startListening(true) }, 2000)
            else saidText.text = "Hang on, a voice note's playing"
            return
        }
        if (!brain.hasKey) { settings(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!ears.canHear()) {
            replyText.text = "I can't hear on this phone without an ElevenLabs key. Add one in ⚙."
            return
        }
        setState(State.LISTENING)
        listeningHandsFree = handsFree
        val wait = if (handsFree) 60_000L else 8_000L
        ears.listen(wait, object : Ears.Listener {
            override fun onListening() {
                if (!handsFree) saidText.text = when {
                    ears.carMicActive -> "Listening on the car mic…"
                    ears.wantsCarMic() -> "Listening on the phone mic (car mic not connected)…"
                    else -> "Listening…"
                }
            }
            override fun onHeard() { saidText.text = "…" }
            override fun onDone(text: String?, error: String?) {
                if (state != State.LISTENING) return
                setState(State.IDLE)
                when {
                    error != null -> {
                        saidText.text = ""
                        replyText.text = error
                        // A real problem: pause hands-free for a bit rather than looping on it.
                        if (mode != MODE_TAP) handler.postDelayed({ startListening(true) }, 15_000)
                    }
                    text == null -> {
                        if (!handsFree) saidText.text = "Didn't catch that" +
                            (if (ears.lastReport.isNotEmpty()) "  (${ears.lastReport})" else "")
                        afterReply()
                    }
                    else -> heard(text)
                }
            }
        })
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
                saidText.text = name
                speak("Yeah?") { listenForFollowUp() }
                return
            }
        }
        lastPress = 0L
        saidText.text = "“$said”"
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
        replyText.text = ""
        brain.ask(said) { reply, error ->
            showStrip()
            if (error != null) {
                setState(State.IDLE)
                replyText.text = error
                speak("Sorry, I can't reach my brain right now.") { afterReply() }
                return@ask
            }
            val words = reply?.ifEmpty { null } ?: "Hmm."
            replyText.text = words
            speak(words) { afterReply() }
        }
    }

    private fun speak(text: String, then: () -> Unit) {
        setState(State.TALKING)
        voice.say(text, throughCall = ears.carMicActive) {
            ears.releaseMic()
            setState(State.IDLE)
            then()
        }
    }

    /** After it's answered (or heard nothing), go back to listening if it's hands-free. */
    private fun afterReply() {
        commentPending = false
        if (!visible) return
        if (mode != MODE_TAP) handler.postDelayed({ startListening(handsFree = true) }, 400)
    }

    private fun setState(s: State) {
        state = s
        eyes.mood = when (s) {
            State.IDLE -> EyesView.Mood.IDLE
            State.LISTENING -> EyesView.Mood.LISTENING
            State.THINKING -> EyesView.Mood.THINKING
            State.TALKING -> EyesView.Mood.TALKING
        }
        talkButton.text = when (s) {
            State.IDLE -> "🎤  Talk"
            State.LISTENING -> "Listening…  (tap to stop)"
            State.THINKING -> "Thinking…"
            State.TALKING -> "Talking…  (tap to stop)"
        }
        talkBevel.indicator = when (s) {
            State.LISTENING -> Look.GREEN
            State.THINKING -> EyesView.PURPLE
            State.TALKING -> EyesView.CYAN
            State.IDLE -> if (mode == MODE_TAP) Look.OFF else Look.AMBER
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startListening(mode != MODE_TAP)
            else replyText.text = "I need the microphone to hear you."
        }
    }

    // ---------- Strip ----------

    private fun showStrip() {
        clockText.text = SimpleDateFormat("HH:mm", Locale.UK).format(Date())
        val miles = CarState.milesLeft
        val since = CarState.milesSinceLight
        fuelText.text = when {
            since != null -> "⛽ Light on · ${since.toInt()} mi since"
            miles != null -> "⛽ ${miles.toInt()} mi left"
            else -> "⛽ -- mi"
        }
        val earned = Earnings.today(prefs)
        earnText.text = String.format(Locale.UK, "£%.2f today", earned)
        val w = CarState.warnLevel
        eyes.warn = w
        fuelText.setTextColor(when {
            since != null || (miles != null && miles < 10) -> EyesView.RED
            miles != null && miles < 25 -> Look.AMBER
            else -> Color.WHITE
        })
    }

    private fun earningsDialog() {
        val box = EditText(this).apply {
            hint = "£ for that job, e.g. 4.50"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        AlertDialog.Builder(this)
            .setTitle(String.format(Locale.UK, "Today: £%.2f", Earnings.today(prefs)))
            .setView(wrap(box))
            .setPositiveButton("Add") { _, _ ->
                box.text.toString().toDoubleOrNull()?.let { Earnings.add(prefs, it) }
                showStrip()
            }
            .setNeutralButton("Set today's total") { _, _ ->
                box.text.toString().toDoubleOrNull()?.let { Earnings.set(prefs, it) }
                showStrip()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Settings ----------

    private fun settings() {
        val modeName = when (mode) { MODE_WAKE -> "Wake word (say \"${brain.name()}\")"; MODE_ALWAYS -> "Always listening"; else -> "Tap to talk" }
        AlertDialog.Builder(this)
            .setTitle("Companion settings")
            .setItems(arrayOf(
                "How to wake it: $modeName",
                "Claude key: " + if (brain.hasKey) "added ✓" else "NOT SET (tap to add)",
                "ElevenLabs key (nice voice + hearing): " + if (voice.usingPaid) "added ✓" else "not set – using the phone's voice",
                "Voice: " + if (voice.usingPaid) voice.voiceName() else "phone's own voice",
                "Microphone: " + if (ears.wantsCarMic()) "car radio (Bluetooth, opens a call)" else "phone (boosted)",
                "Name: ${brain.name()}",
                "Comment on WhatsApp voice notes: " + if (prefs.getBoolean(KEY_NOTE_COMMENTS, true)) "ON" else "OFF",
                "Swearing: " + if (prefs.getBoolean(Brain.KEY_SWEARING, true)) "ON (tap for clean mode when kids are in)" else "OFF – clean mode",
                "Forget this chat",
            )) { _, i ->
                when (i) {
                    0 -> chooseMode()
                    1 -> keyDialog("Claude key", "From console.anthropic.com → API keys (starts sk-ant-)", Brain.KEY_CLAUDE)
                    2 -> keyDialog("ElevenLabs key", "From elevenlabs.io → Developers → API keys. Needs Text to Speech, Speech to Text and Voices (read) allowed.", Voice.KEY_ELEVEN)
                    3 -> chooseVoice()
                    4 -> {
                        val car = !ears.wantsCarMic()
                        prefs.edit().putString(Ears.KEY_MIC, if (car) Ears.MIC_CAR else Ears.MIC_PHONE).apply()
                        replyText.text = if (car) "I'll listen through the car radio's mic." else "I'll listen through the phone's mic, boosted like a call."
                    }
                    5 -> textDialog("Companion's name", "Also its wake word", Brain.KEY_NAME, brain.name())
                    7 -> {
                        val on = !prefs.getBoolean(Brain.KEY_SWEARING, true)
                        prefs.edit().putBoolean(Brain.KEY_SWEARING, on).apply()
                        replyText.text = if (on) "Gloves off, then." else "Clean mode. I'll mind me language."
                    }
                    6 -> {
                        val on = !prefs.getBoolean(KEY_NOTE_COMMENTS, true)
                        prefs.edit().putBoolean(KEY_NOTE_COMMENTS, on).apply()
                        replyText.text = if (on) "I'll have my say on your voice notes." else "Fine, I'll keep my opinions to myself."
                    }
                    else -> { brain.forget(); replyText.text = "Fresh start." }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun chooseMode() {
        val keys = arrayOf(MODE_TAP, MODE_WAKE, MODE_ALWAYS)
        val names = arrayOf("Tap to talk", "Wake word – say \"${brain.name()}\" first", "Always listening")
        AlertDialog.Builder(this)
            .setTitle("How should it wake up?")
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
        val box = EditText(this).apply {
            hint = "Paste the key here"
            setSingleLine()
            setText(prefs.getString(key, ""))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("$help\n\nIt's kept on this phone only.")
            .setView(wrap(box))
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString(key, box.text.toString().trim()).apply()
                replyText.text = "Saved."
                setState(State.IDLE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun textDialog(title: String, help: String, key: String, now: String) {
        val box = EditText(this).apply { setSingleLine(); setText(now) }
        AlertDialog.Builder(this)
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
            AlertDialog.Builder(this)
                .setMessage("Add an ElevenLabs key first. Until then it uses the phone's own voice.")
                .setPositiveButton("OK", null).show()
            return
        }
        replyText.text = "Getting your voices…"
        voice.listVoices { list, err ->
            if (list == null) { replyText.text = err ?: "Couldn't get voices"; return@listVoices }
            replyText.text = ""
            val labels = list.map { if (it.about.isEmpty()) it.name else "${it.name}  (${it.about})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Pick a voice (it'll say hello)")
                .setItems(labels) { _, i ->
                    prefs.edit().putString(Voice.KEY_VOICE_ID, list[i].id).putString(Voice.KEY_VOICE_NAME, list[i].name).apply()
                    speak("Alright Mark, this is how I sound now.") { setState(State.IDLE) }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    // ---------- Layout ----------

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun wrap(v: View): View = LinearLayout(this).apply {
        setPadding(dp(20f), dp(8f), dp(20f), 0)
        addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun stripText(size: Float): TextView = TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        setShadowLayer(4f, 0f, 2f, 0xCC000000.toInt())
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = CarbonDrawable(resources.displayMetrics.density)
            setPadding(dp(10f), dp(6f), dp(10f), dp(8f))
        }

        // Top strip: back to dash | fuel | earnings | clock | settings.
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = BevelDrawable(resources.displayMetrics.density)
            setPadding(dp(6f), 0, dp(6f), 0)
        }
        val back = smallButton("◀ Dash") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        strip.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        fuelText = stripText(22f)
        strip.addView(fuelText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.2f))
        earnText = stripText(22f).apply { setOnClickListener { earningsDialog() } }
        strip.addView(earnText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.2f))
        clockText = stripText(22f)
        strip.addView(clockText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.6f))
        iphoneButton = smallButton("") { iphonePressed() }
        strip.addView(iphoneButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        strip.addView(smallButton("💡") { startActivity(Intent(this, LightActivity::class.java)) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        strip.addView(smallButton("⚙") { settings() },
            LinearLayout.LayoutParams(dp(56f), LinearLayout.LayoutParams.MATCH_PARENT))
        root.addView(strip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54f)))

        // Eyes fill the middle, with what was said / the reply over the bottom of them.
        val middle = FrameLayout(this)
        eyes = EyesView(this).apply { setOnClickListener { talkPressed() } }
        middle.addView(eyes, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        saidText = TextView(this).apply {
            setTextColor(Look.TEXT_LABEL); textSize = 16f; gravity = Gravity.CENTER; maxLines = 1
        }
        replyText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; maxLines = 2
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        words.addView(saidText)
        words.addView(replyText)
        middle.addView(words, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(20f), 0, dp(20f), dp(4f)) })
        root.addView(middle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Big talk button.
        talkBevel = BevelDrawable(resources.displayMetrics.density, Look.OFF)
        talkButton = Button(this).apply {
            textSize = 26f
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = talkBevel
            stateListAnimator = null
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> talkBevel.pressed = true
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> talkBevel.pressed = false
                }
                false
            }
            setOnClickListener { talkPressed() }
        }
        root.addView(talkButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76f)).apply {
            setMargins(dp(40f), dp(4f), dp(40f), 0)
        })

        setContentView(root)
        setState(State.IDLE)
        showStrip()
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button {
        val bevel = BevelDrawable(resources.displayMetrics.density)
        return Button(this).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = bevel
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10f), 0, dp(10f), 0)
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
                }
                false
            }
            setOnClickListener { onClick() }
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    companion object {
        const val KEY_MODE = "companionMode"
        const val KEY_NOTE_COMMENTS = "companionNoteComments"
        const val MODE_TAP = "tap"
        const val MODE_WAKE = "wake"
        const val MODE_ALWAYS = "always"
        private const val REQ_MIC = 7
    }
}
