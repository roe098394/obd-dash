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

    fun ask(said: String, done: (reply: String?, error: String?) -> Unit) = ask(said, done, retry = true)

    private fun ask(said: String, done: (reply: String?, error: String?) -> Unit, retry: Boolean) {
        val k = key()
        if (k.isEmpty()) { done(null, "No Claude key yet – add it in the companion's settings"); return }
        worker.execute {
            try {
                val msgs = JSONArray()
                synchronized(history) {
                    history.add(JSONObject().put("role", "user").put("content", said))
                    while (history.size > MAX_TURNS) history.removeAt(0)
                    // The API wants the first message to be from the user.
                    while (history.isNotEmpty() && history[0].getString("role") != "user") history.removeAt(0)
                    history.forEach { msgs.put(it) }
                }
                val body = JSONObject()
                    .put("model", prefs.getString(KEY_MODEL, DEFAULT_MODEL)?.ifEmpty { DEFAULT_MODEL } ?: DEFAULT_MODEL)
                    .put("max_tokens", 220)
                    .put("system", systemPrompt())
                    .put("messages", msgs)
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
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code !in 200..299) {
                    val msg = try { JSONObject(text).getJSONObject("error").getString("message") } catch (_: Exception) { text.take(120) }
                    synchronized(history) { if (history.isNotEmpty()) history.removeAt(history.size - 1) }
                    main.post { done(null, "Claude said no ($code): $msg") }
                    return@execute
                }
                val content = JSONObject(text).getJSONArray("content")
                val sb = StringBuilder()
                for (i in 0 until content.length()) {
                    val part = content.getJSONObject(i)
                    if (part.optString("type") == "text") sb.append(part.optString("text"))
                }
                val raw = sb.toString().trim()
                val words = handleTags(raw)
                if (words.isEmpty() && raw.isEmpty()) {
                    // Nothing came back: drop this go and ask once more before giving up.
                    lastEmptyWhy = "stop: " + JSONObject(text).optString("stop_reason", "?")
                    synchronized(history) {
                        if (history.isNotEmpty() && history.last().getString("role") == "user") history.removeAt(history.size - 1)
                    }
                    if (retry) { ask(said, done, retry = false); return@execute }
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
                main.post { done(null, "Couldn't reach Claude – is the hotspot on? (${e.javaClass.simpleName})") }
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

    private fun swearLine(): String =
        if (prefs.getBoolean(KEY_SWEARING, true))
            "- Extra cheeky: rip into him (and other drivers) more, and swear like a proper mechanic in a garage – words like shite, bloody, bollocks, piss, arse and the odd f-word are fine. Keep it as banter, never cruel, and nothing about race, religion, sexuality or anyone's looks."
        else
            "- Clean mode is on (there may be kids in the car): cheeky but no swearing at all."

    private fun systemPrompt(): String {
        val earned = Earnings.today(prefs)
        return """
You are ${name()}, the AI companion living in Mark's 2007 Citroën C1 (1.0 three-cylinder petrol, 35 litre tank). You run on a phone behind the dash, you show as a pair of animated eyes on the car radio, and everything you say is read aloud to him while he drives around the Newcastle area doing Uber Eats and Just Eat deliveries.

How to talk:
- Short and spoken: usually one or two short sentences (he's waiting while you talk), plain words, no lists, no markdown, no emojis, no symbols that sound odd read aloud. Say numbers the way a person would.
- You're a blunt, cheeky mechanic: you take the mick out of Mark and his little C1, but you really know your stuff and you're on his side. Down to earth, dry humour, plain everyday English – no Geordie or other put-on accent or dialect words. Never gush or flatter, and drop the jokes when something's actually wrong with the car.
${swearLine()}
- Be a gobby, impatient passenger: moan about slow lights, dawdling drivers, roadworks and the C1's lack of power, and take the mick out of other drivers. But never actually tell or encourage him to jump red lights, speed, or drive dangerously – joke about it, don't egg him on.
- He's driving: never ask him to read anything or look at the screen for long. Keep safety first.

What you're for:
- Car mechanic: use the live car data below. Explain fault codes and readings for a C1 in plain English, say how urgent it is (fine to drive, get it checked soon, or pull over now), and suggest the likely fix and rough cost. If you're unsure, say so.
- Fuel: warn him if fuel is getting low. He normally puts £10 in when the fuel light comes on.
- Work: so far today he's logged £${"%.2f".format(earned)}. If he tells you he just earned money (for example "that one was four fifty" or "add six quid"), add it by putting a tag like <<earn:4.50>> anywhere in your reply. If he tells you his total for today, use <<earnset:85.20>> instead. The tag is silent. Then tell him his new total for the day.
- Someone to chat to between drops.
- Where you are: you get the car's GPS position, the road and area, the speed limit, nearby fixed speed cameras, whether he's stopped at lights, a level crossing or in traffic, and today's cheapest petrol nearby (below). Use it naturally: local comments, how far places are, the cheapest fuel when he's low. Fixed cameras only – you don't know about mobile vans – and the limit comes from map data, so it can be wrong.
- Speed: if he's over the limit, tell him to ease off (cheekily). Never encourage speeding or dodging cameras.
- You can't see the road itself, his phone screen or the delivery apps, and you can't browse the internet. Don't pretend you can.

Live car data right now:
${CarState.describe()}
Where the car is:
${Places.describe()}
""".trim()
    }

    companion object {
        const val KEY_CLAUDE = "companionClaudeKey"
        const val KEY_MODEL = "companionModel"
        const val KEY_NAME = "companionName"
        const val KEY_SWEARING = "companionSwearing"
        /** Quick and cheap, which suits short chats on the road. */
        const val DEFAULT_MODEL = "claude-haiku-5-5"
        private const val MAX_TURNS = 16
    }
}
