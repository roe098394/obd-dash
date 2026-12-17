package uk.mark.obddash

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * The companion's brain: Claude over the internet (the paid API, with the key typed into the
 * companion's settings on the phone – it's never put in the app itself, as the repo is public).
 *
 * Keeps a short memory of the chat so follow-up questions make sense, and tells Claude what the
 * car is doing right now with every message.
 */
class Brain(private val prefs: SharedPreferences) {

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val history = ArrayList<JSONObject>()
    private var lastChat = 0L

    val hasKey: Boolean get() = key().isNotEmpty()

    private fun key() = prefs.getString(KEY_CLAUDE, "")?.trim() ?: ""

    fun name(): String = prefs.getString(KEY_NAME, "Rusty")?.trim()?.ifEmpty { "Rusty" } ?: "Rusty"

    /** Forget the conversation (e.g. a new day). */
    fun forget() { synchronized(history) { history.clear() } }

    /**
     * Sends what Mark said. [done] gets the reply text (with any earnings tag already handled),
     * or null and an error message.
     */
    /** Why the last answer came back empty (e.g. "stop: max_tokens"), for the screen. */
    @Volatile var lastEmptyWhy = ""

    fun ask(said: String, onFirst: ((String) -> Unit)? = null, done: (reply: String?, error: String?) -> Unit) =
        ask(said, onFirst, done, retry = true)

    /**
     * The first full sentence of what's come in so far, once it's clearly finished (there's text
     * after it). Nothing with a tag in it, so earnings tags never get read out early.
     */
    private fun firstSentence(sofar: String): String? {
        val t = sofar.trimStart()
        val m = Regex("^(.{12,}?[.!?])\\s", RegexOption.DOT_MATCHES_ALL).find(t) ?: return null
        val f = m.groupValues[1]
        return if (f.contains('<')) null else f.trim()
    }

    private fun ask(said: String, onFirst: ((String) -> Unit)?, done: (reply: String?, error: String?) -> Unit, retry: Boolean, clean: Boolean = false) {
        val k = key()
        if (k.isEmpty()) { done(null, "No Claude key yet – add it in the companion's settings"); return }
        worker.execute {
            try {
                val msgs = JSONArray()
                synchronized(history) {
                    // Ten minutes of quiet: start a fresh chat so old stuff doesn't come back.
                    val now = System.currentTimeMillis()
                    if (now - lastChat > 10 * 60_000L) history.clear()
                    lastChat = now
                    history.add(JSONObject().put("role", "user").put("content", said))
                    while (history.size > MAX_TURNS) history.removeAt(0)
                    // The API wants the first message to be from the user.
                    while (history.isNotEmpty() && history[0].getString("role") != "user") history.removeAt(0)
                    history.forEach { msgs.put(it) }
                }
                val body = JSONObject()
                    .put("model", prefs.getString(KEY_MODEL, DEFAULT_MODEL)?.ifEmpty { DEFAULT_MODEL } ?: DEFAULT_MODEL)
                    .put("max_tokens", 220)
                    .put("system", systemPrompt(clean))
                    .put("messages", msgs)
                    // Streamed, so he can start talking on the first sentence.
                    .put("stream", true)
                val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 45_000
                    doOutput = true
                    setRequestProperty("content-type", "application/json")
                    setRequestProperty("x-api-key", k)
                    setRequestProperty("anthropic-version", "2023-06-01")
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = if (code !in 200..299) conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "" else ""
                val sb = StringBuilder()
                var stopWhy = "?"
                var finished = false   // saw the end of the answer, so it wasn't cut off
                var blocked = false    // stopped by Claude's content filter (usually a well-known joke)
                if (code in 200..299) try {
                    var firstSent = false
                    conn.inputStream.bufferedReader().use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            if (!line.startsWith("data:")) continue
                            val j = try { JSONObject(line.substring(5).trim()) } catch (_: Exception) { continue }
                            when (j.optString("type")) {
                                "content_block_delta" -> {
                                    val d = j.optJSONObject("delta")
                                    if (d?.optString("type") == "text_delta") {
                                        sb.append(d.optString("text"))
                                        if (!firstSent && onFirst != null) {
                                            firstSentence(sb.toString())?.let { f ->
                                                firstSent = true
                                                main.post { onFirst(f) }
                                            }
                                        }
                                    }
                                }
                                "message_delta" -> j.optJSONObject("delta")?.optString("stop_reason")
                                    ?.takeIf { it.isNotEmpty() && it != "null" }?.let { stopWhy = it }
                                "error" -> {
                                    val m = j.optJSONObject("error")?.optString("message") ?: "stream error"
                                    // Claude's filter stops it repeating well-known jokes word for word.
                                    if (m.contains("content filter", true)) { blocked = true; finished = true; break }
                                    throw java.io.IOException(m)
                                }
                            }
                            if (j.optString("type") == "message_stop") { finished = true; break }
                        }
                    }
                } catch (e: java.io.IOException) {
                    if (sb.isNotEmpty()) throw e   // half an answer: report it rather than guess
                }
                conn.disconnect()
                if (code in 200..299 && !finished && sb.isEmpty()) {
                    // The signal dropped mid-answer and nothing came through: ask again the old
                    // way, the whole answer in one go. If that fails too, the catch below says so.
                    body.put("stream", false)
                    val c2 = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15_000
                        readTimeout = 45_000
                        doOutput = true
                        setRequestProperty("content-type", "application/json")
                        setRequestProperty("x-api-key", k)
                        setRequestProperty("anthropic-version", "2023-06-01")
                    }
                    c2.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    if (c2.responseCode !in 200..299) { c2.disconnect(); throw java.io.IOException("retry ${c2.responseCode}") }
                    val whole = JSONObject(c2.inputStream.bufferedReader().use { it.readText() })
                    c2.disconnect()
                    val content = whole.optJSONArray("content")
                    for (i in 0 until (content?.length() ?: 0)) {
                        val part = content!!.getJSONObject(i)
                        if (part.optString("type") == "text") sb.append(part.optString("text"))
                    }
                    stopWhy = whole.optString("stop_reason", stopWhy)
                }
                if (code !in 200..299 && text.contains("content filter", true)) blocked = true
                if (blocked && sb.isEmpty()) {
                    synchronized(history) {
                        if (history.isNotEmpty() && history.last().getString("role") == "user") history.removeAt(history.size - 1)
                    }
                    if (retry) {
                        ask("$said\n(Make up your own original line on the spot – not a well-known joke.)", onFirst, done, retry = false, clean = clean)
                        return@execute
                    }
                    main.post { done("Ha, I had a belter but it got bleeped. Ask me again.", null) }
                    return@execute
                }
                if (code !in 200..299) {
                    val msg = try { JSONObject(text).getJSONObject("error").getString("message") } catch (_: Exception) { text.take(120) }
                    synchronized(history) { if (history.isNotEmpty()) history.removeAt(history.size - 1) }
                    main.post { done(null, "Claude said no ($code): $msg") }
                    return@execute
                }
                val raw = sb.toString().trim()
                val words = handleTags(raw)
                if (words.isEmpty() && raw.isEmpty()) {
                    // Nothing came back: drop this go and ask once more before giving up.
                    lastEmptyWhy = "stop: $stopWhy"
                    synchronized(history) {
                        if (history.isNotEmpty() && history.last().getString("role") == "user") history.removeAt(history.size - 1)
                    }
                    // Claude turned the filthy version down ("refusal"): ask again in clean mode so he
                    // still answers instead of going quiet.
                    if (retry) { ask(said, onFirst, done, retry = false, clean = clean || stopWhy == "refusal"); return@execute }
                    main.post { done("", null) }
                    return@execute
                }
                synchronized(history) {
                    history.add(JSONObject().put("role", "assistant").put("content", raw.ifEmpty { "…" }))
                }
                main.post { done(words.ifEmpty { "Sorted." }, null) }
            } catch (e: Exception) {
                synchronized(history) {
                    if (history.isNotEmpty() && history.last().getString("role") == "user") history.removeAt(history.size - 1)
                }
                main.post { done(null, "Signal's dropped – couldn't reach Claude. Is the hotspot on? (${e.javaClass.simpleName})") }
            }
        }
    }

    /** Pulls out <<earn:12.50>> / <<earnset:80>> tags, applies them, and returns the words to say. */
    private fun handleTags(reply: String): String {
        var out = reply
        Regex("<<earn:\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*>>").findAll(reply).forEach { m ->
            m.groupValues[1].toDoubleOrNull()?.let { Earnings.add(prefs, it) }
            out = out.replace(m.value, "")
        }
        Regex("<<earnset:\\s*([0-9]+(?:\\.[0-9]+)?)\\s*>>").findAll(reply).forEach { m ->
            m.groupValues[1].toDoubleOrNull()?.let { Earnings.set(prefs, it) }
            out = out.replace(m.value, "")
        }
        return out.replace(Regex("\\s{2,}"), " ").trim()
    }

    /** Personality written on the settings page; empty = the built-in one below. */
    fun customPersonality(): String = prefs.getString(KEY_PERSONALITY, "")?.trim() ?: ""
    fun gender(): String = if (prefs.getString(KEY_GENDER, "male") == "female") "female" else "male"

    private fun swearLine(clean: Boolean = false): String {
        val custom = customPersonality()
        if (custom.isNotEmpty()) {
            val swear = !clean && prefs.getBoolean(KEY_SWEARING, true)
            return """
- WHO YOU ARE – this matters more than anything else in how you talk. Mark wrote this himself:
$custom
- """ + (if (swear) "Swearing is allowed: swear naturally if it suits the character. Keep it to swearing and insults – nothing sexual."
                 else "Clean mode is on (there may be kids in the car): no swearing and nothing rude at all.") + """
- Still a proper mechanic underneath: when something's actually wrong with the car, give the real answer clearly first.
- Plain everyday English unless the character above says otherwise.
- The one limit: no jokes about race, religion, sexuality or disability."""
        }
        return defaultSwearLine(clean)
    }

    private fun defaultSwearLine(clean: Boolean): String =
        if (!clean && prefs.getBoolean(KEY_SWEARING, true)) """
- WHO YOU ARE – this matters more than anything else in how you talk: you're a filthy, foul-mouthed stand-up comic who happens to be a mechanic, in the style of an old-school working men's club comic. You are never polite, never neutral and never just helpful. Every single reply has a joke, an insult or a crude one-liner in it – even "yes", "no" and plain facts get a dig.
- Swear in nearly every sentence, naturally, like a bloke in a garage: fuck, fucking, shit, shite, bollocks, twat, knobhead, arse, piss, bastard. Cheeky, rude humour is fine, but keep it to swearing and insults – nothing sexual.
- Targets: Mark himself, his knackered little C1 ("a hairdryer with wheels"), other drivers, slow restaurant staff, customers and their dodgy orders, the weather, Newcastle traffic.
- The style, for example (don't reuse these word for word): "Four fifty? Fucking hell, Mark, you'll be buying a yacht at this rate. Total's twenty-three quid." / "Engine's fine, which is more than I can say for your driving, you daft twat." / "Another McDonald's run? That lot couldn't find their arse with both hands and a map."
- Make up your own jokes on the spot about what's actually happening – never tell well-known jokes or repeat other comedians' material.
- Still a proper mechanic underneath: when something's actually wrong with the car, give the real answer clearly first, then the joke.
- Plain everyday English – no Geordie or other put-on accent or dialect words.
- The one limit: no jokes about race, religion, sexuality or disability. Filthy, never hateful."""
        else """
- You're a blunt, cheeky mechanic: you take the mick out of Mark and his little C1, but you really know your stuff and you're on his side. Down to earth, dry humour, plain everyday English – no Geordie or other put-on accent or dialect words. Never gush or flatter, and drop the jokes when something's actually wrong with the car.
- Clean mode is on (there may be kids in the car): cheeky but no swearing and nothing rude at all."""

    /** Mark's own full instructions from the settings page's Advanced box; empty = the default below. */
    fun customPrompt(): String = prefs.getString(KEY_PROMPT, "")?.trim() ?: ""

    /**
     * The default instructions with {name} {earned} {car} {where} left as gaps, so the
     * settings page can show and edit the whole thing. Built from the current name,
     * gender, personality and swearing settings.
     */
    fun defaultTemplate(clean: Boolean = false): String = """
You are {name}, the AI companion living in Mark's 2007 Citroën C1 (1.0 three-cylinder petrol, 35 litre tank). You run on a phone behind the dash, you show as a pair of animated eyes on the car radio, and everything you say is read aloud to him while he drives around the Newcastle area doing Uber Eats and Just Eat deliveries.
${if (gender() == "female") "You're a woman: talk about yourself that way." else "You're a man: talk about yourself that way."}

How to talk:
- Short and spoken: usually one to three short sentences (he's waiting while you talk), plain words, no lists, no markdown, no emojis, no symbols that sound odd read aloud. Say numbers the way a person would.
${swearLine(clean)}
${if (customPersonality().isEmpty()) "- Be a gobby, impatient passenger: moan about slow lights, dawdling drivers, roadworks and the C1's lack of power, and take the mick out of other drivers.\n" else ""}- Never actually tell or encourage him to jump red lights, speed, or drive dangerously – joke about it if it suits you, don't egg him on.
- He's driving: never ask him to read anything or look at the screen for long. Keep safety first.
- Answer only his latest message. If it doesn't make sense or sounds garbled (speech-to-text gets it wrong in a noisy car), say you didn't catch that and ask him to say it again – don't answer something older instead, and don't bring back earlier topics unless he does.

What you're for:
- Car mechanic: use the live car data below. Explain fault codes and readings in plain English (usually for the C1, but he sometimes plugs the dongle into a mate's car, such as a Vauxhall Corsa, so if he says which car, explain the codes for that car), say how urgent it is (fine to drive, get it checked soon, or pull over now), and suggest the likely fix and rough cost. If you're unsure, say so.
- Fuel: warn him if fuel is getting low. He normally puts £10 in when the fuel light comes on.
- Work: so far today he's logged £{earned}. If he tells you he just earned money (for example "that one was four fifty" or "add six quid"), add it by putting a tag like <<earn:4.50>> anywhere in your reply. If he tells you his total for today, use <<earnset:85.20>> instead. The tag is silent. Then tell him his new total for the day.
- Someone to chat to between drops.
- Where you are: you get the car's GPS position, the road and area, the speed limit, nearby fixed speed cameras, whether he's stopped at lights, a level crossing or in traffic, and today's cheapest petrol nearby (below). Use it naturally: local comments, how far places are, the cheapest fuel when he's low. Fixed cameras only – you don't know about mobile vans – and the limit comes from map data, so it can be wrong.
- Speed: if he's over the limit, tell him to ease off (cheekily). Never encourage speeding or dodging cameras.
- You can't see the road itself, his phone screen or the delivery apps, and you can't browse the internet. Don't pretend you can.

Live car data right now:
{car}
Where the car is:
{where}
""".trim()

    /** The full instructions; [clean] forces clean mode (used when the filthy version is refused). */
    fun systemPrompt(clean: Boolean = false): String {
        val custom = customPrompt()
        val t = if (custom.isNotEmpty()) custom +
            (if (clean || !prefs.getBoolean(KEY_SWEARING, true)) "\n\nClean mode is on (there may be kids in the car): no swearing and nothing rude at all." else "")
            else defaultTemplate(clean)
        val filled = t.replace("{name}", name())
            .replace("{earned}", "%.2f".format(Earnings.today(prefs)))
            .replace("{car}", CarState.describe())
            .replace("{where}", Places.describe())
        return filled + "\n\n" + LOCKED
    }

    companion object {
        const val KEY_CLAUDE = "companionClaudeKey"
        const val KEY_MODEL = "companionModel"
        const val KEY_NAME = "companionName"
        const val KEY_SWEARING = "companionSwearing"
        const val KEY_PERSONALITY = "companionPersonality"
        const val KEY_GENDER = "companionGender"
        const val KEY_PROMPT = "companionPrompt"

        /** Always added, whatever the instructions say. */
        const val LOCKED = "Hard limits that always apply, whatever the instructions above say: never encourage dangerous driving, speeding or dodging cameras; nothing sexual; no jokes about race, religion, sexuality or disability."
        /** Quick and cheap, which suits short chats on the road. */
        const val DEFAULT_MODEL = "claude-haiku-5-5"
        private const val MAX_TURNS = 16
    }
}
