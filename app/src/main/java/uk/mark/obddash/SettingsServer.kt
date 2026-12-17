package uk.mark.obddash

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * The companion's settings page, served by the car phone itself on port 8080.
 * Open it on the iPhone through Tailscale (from anywhere) or over the iPhone's hotspot.
 * Name, gender, voice, personality and swearing. Locked with a 4-digit PIN shown in the app.
 */
object SettingsServer {
    const val PORT = 8080
    private const val KEY_PIN = "settingsPin"
    @Volatile private var server: ServerSocket? = null
    private lateinit var prefs: SharedPreferences

    fun start(p: SharedPreferences) {
        prefs = p
        if (server != null) return
        thread(name = "settings-page", isDaemon = true) {
            try {
                val s = ServerSocket(PORT)
                server = s
                while (!s.isClosed) {
                    val c = try { s.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { try { handle(c) } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }
                }
            } catch (_: Exception) {
            } finally { server = null }
        }
    }

    fun stop() { try { server?.close() } catch (_: Exception) {}; server = null }

    fun pin(p: SharedPreferences): String {
        var pin = p.getString(KEY_PIN, "") ?: ""
        if (pin.length != 4) {
            pin = (1000 + java.security.SecureRandom().nextInt(9000)).toString()
            p.edit().putString(KEY_PIN, pin).apply()
        }
        return pin
    }

    /** Addresses to type into Safari: Tailscale (100.x) first, then Wi-Fi/hotspot. */
    fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .map { it.hostAddress ?: "" }
            .filter { it.isNotEmpty() }
            .sortedByDescending { it.startsWith("100.") }
            .map { "http://$it:$PORT" }
    } catch (_: Exception) { emptyList() }

    // ---------- HTTP ----------

    private fun handle(c: Socket) {
        c.soTimeout = 15_000
        val inp = BufferedInputStream(c.getInputStream())
        val head = readLine(inp) ?: return
        val parts = head.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1].substringBefore("?")
        var len = 0
        var pinHeader = ""
        while (true) {
            val l = readLine(inp) ?: break
            if (l.isEmpty()) break
            val k = l.substringBefore(":").trim().lowercase()
            val v = l.substringAfter(":", "").trim()
            if (k == "content-length") len = v.toIntOrNull() ?: 0
            if (k == "x-pin") pinHeader = v
        }
        val body = if (len in 1..200_000) String(readN(inp, len), Charsets.UTF_8) else ""
        val out = c.getOutputStream()
        fun send(code: Int, type: String, data: String) {
            val bytes = data.toByteArray(Charsets.UTF_8)
            val msg = when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error" }
            out.write(("HTTP/1.1 $code $msg\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(bytes); out.flush()
        }
        if (method == "GET" && (path == "/" || path == "/index.html")) { send(200, "text/html", PAGE); return }
        if (!path.startsWith("/api/")) { send(404, "text/plain", "Not here"); return }
        if (pinHeader != pin(prefs)) { send(401, "application/json", """{"error":"Wrong PIN"}"""); return }
        when {
            path == "/api/settings" && method == "GET" -> send(200, "application/json", current().toString())
            path == "/api/settings" && method == "POST" -> {
                val j = try { JSONObject(body) } catch (_: Exception) { send(400, "application/json", """{"error":"Bad data"}"""); return }
                save(j)
                send(200, "application/json", current().toString())
            }
            path == "/api/voices" -> send(200, "application/json", voices().toString())
            else -> send(404, "application/json", """{"error":"Not here"}""")
        }
    }

    private fun readLine(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val ch = i.read()
            if (ch < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (ch == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            if (b.size() > 8000) return null
            b.write(ch)
        }
    }

    private fun readN(i: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n); var got = 0
        while (got < n) { val r = i.read(buf, got, n - got); if (r < 0) break; got += r }
        return buf.copyOf(got)
    }

    // ---------- Settings ----------

    private fun current(): JSONObject = JSONObject()
        .put("name", prefs.getString(Brain.KEY_NAME, "Rusty")?.ifEmpty { "Rusty" } ?: "Rusty")
        .put("gender", if (prefs.getString(Brain.KEY_GENDER, "male") == "female") "female" else "male")
        .put("personality", prefs.getString(Brain.KEY_PERSONALITY, "") ?: "")
        .put("swearing", prefs.getBoolean(Brain.KEY_SWEARING, true))
        .put("voiceId", prefs.getString(Voice.KEY_VOICE_ID, Voice.DEFAULT_VOICE)?.ifEmpty { Voice.DEFAULT_VOICE } ?: Voice.DEFAULT_VOICE)
        .put("voiceName", prefs.getString(Voice.KEY_VOICE_NAME, "") ?: "")
        .put("prompt", prefs.getString(Brain.KEY_PROMPT, "") ?: "")
        .put("defaultPrompt", Brain(prefs).defaultTemplate())
        .put("presets", JSONArray().apply {
            PRESETS.forEach { (n, t) -> put(JSONObject().put("name", n).put("text", t)) }
        })

    private fun save(j: JSONObject) {
        val e = prefs.edit()
        j.optString("name").trim().take(30).takeIf { it.isNotEmpty() }?.let { e.putString(Brain.KEY_NAME, it) }
        if (j.has("gender")) e.putString(Brain.KEY_GENDER, if (j.optString("gender") == "female") "female" else "male")
        if (j.has("personality")) e.putString(Brain.KEY_PERSONALITY, j.optString("personality").trim().take(4000))
        if (j.has("swearing")) e.putBoolean(Brain.KEY_SWEARING, j.optBoolean("swearing"))
        if (j.has("prompt")) e.putString(Brain.KEY_PROMPT, j.optString("prompt").trim().take(20000))
        val vid = j.optString("voiceId").trim()
        if (vid.isNotEmpty()) {
            e.putString(Voice.KEY_VOICE_ID, vid)
            e.putString(Voice.KEY_VOICE_NAME, j.optString("voiceName").trim().take(60))
        }
        e.apply()
    }

    private fun voices(): JSONObject {
        val k = prefs.getString(Voice.KEY_ELEVEN, "")?.trim() ?: ""
        if (k.isEmpty()) return JSONObject().put("error", "Add an ElevenLabs key in the app first")
        return try {
            val conn = (URL("https://api.elevenlabs.io/v1/voices").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 20_000
                setRequestProperty("xi-api-key", k)
            }
            val code = conn.responseCode
            val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) return JSONObject().put("error", "ElevenLabs said $code")
            val arr = JSONObject(txt).getJSONArray("voices")
            val list = JSONArray()
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                val l = v.optJSONObject("labels")
                list.put(JSONObject()
                    .put("id", v.getString("voice_id"))
                    .put("name", v.optString("name", "Voice"))
                    .put("gender", l?.optString("gender") ?: "")
                    .put("accent", l?.optString("accent") ?: "")
                    .put("age", l?.optString("age") ?: "")
                    .put("preview", v.optString("preview_url", "")))
            }
            JSONObject().put("voices", list)
        } catch (e: Exception) {
            JSONObject().put("error", "Couldn't reach ElevenLabs (${e.javaClass.simpleName})")
        }
    }

    /** Ready-made personalities. Empty text = the built-in one. */
    private val PRESETS = listOf(
        "Club comic (built-in)" to "",
        "Sarcastic mate" to "You're Mark's sarcastic best mate riding shotgun. Dry, deadpan and quick, you rip into him constantly but you've always got his back. Everything is a wind-up, delivered with a straight face.",
        "Friendly helper" to "You're warm, upbeat and encouraging. You chat like a friendly co-pilot, keep Mark's spirits up on long shifts, and give clear, practical help without any sarcasm.",
        "Grumpy old mechanic" to "You're a grumpy old mechanic who's seen it all and thinks modern cars are rubbish. You moan about everything, sigh a lot, and tell stories about how things were better in the old days, but your car advice is spot on.",
    )

    private val PAGE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Companion settings</title>
<style>
:root{color-scheme:dark}
body{margin:0;font:17px -apple-system,system-ui,sans-serif;background:#111;color:#eee}
main{max-width:560px;margin:0 auto;padding:16px 16px 100px}
h1{font-size:24px;margin:8px 0 16px}
label{display:block;font-weight:600;margin:18px 0 6px}
input[type=text],input[type=password],textarea,select{width:100%;box-sizing:border-box;padding:12px;font:inherit;border-radius:10px;border:1px solid #444;background:#1c1c1c;color:#eee}
textarea{min-height:180px;resize:vertical}
.seg{display:flex;gap:8px}.seg button{flex:1}
button{padding:12px 14px;font:inherit;font-weight:600;border:0;border-radius:10px;background:#333;color:#eee}
button.on{background:#e8a33d;color:#111}
.chips{display:flex;flex-wrap:wrap;gap:8px;margin-top:8px}.chips button{font-size:14px;padding:8px 10px}
.voice{display:flex;align-items:center;gap:8px;padding:10px;border-radius:10px;background:#1c1c1c;margin-top:6px}
.voice.sel{outline:2px solid #e8a33d}.voice span{flex:1}.voice small{color:#999;display:block}
.bar{position:fixed;left:0;right:0;bottom:0;padding:12px 16px;background:#111;border-top:1px solid #333}
.bar button{width:100%;max-width:560px;display:block;margin:0 auto;background:#e8a33d;color:#111;font-size:19px}
.hint{color:#999;font-size:14px;margin-top:6px}
#msg{margin-top:10px;color:#e8a33d}
.hide{display:none}
</style></head><body><main>
<div id="login">
<h1>Companion settings</h1>
<label for="pin">PIN (shown in the app: companion's settings → Settings page)</label>
<input id="pin" type="password" inputmode="numeric" maxlength="4">
<p><button onclick="login()">Open</button></p><div id="lmsg" class="hint"></div>
</div>
<div id="app" class="hide">
<h1 id="title">Companion settings</h1>
<label for="name">Name (also the wake word)</label>
<input id="name" type="text" maxlength="30">
<label>Gender</label>
<div class="seg"><button id="g-male" onclick="setG('male')">Male</button><button id="g-female" onclick="setG('female')">Female</button></div>
<label>Swearing</label>
<div class="seg"><button id="s-on" onclick="setS(true)">On</button><button id="s-off" onclick="setS(false)">Off (clean)</button></div>
<label for="pers">Personality</label>
<div class="chips" id="presets"></div>
<textarea id="pers" placeholder="Empty = the built-in club comic. Or describe who they are, how they talk and what they joke about."></textarea>
<div class="hint">Write it like you're describing a character to an actor.</div>
<label>Advanced: the whole instructions</label>
<div class="hint" id="advstate"></div>
<button onclick="toggleAdv()" id="advbtn">Show</button>
<div id="adv" class="hide">
<div class="hint">Everything the companion is told. Edit or delete any line. Keep {name} {earned} {car} {where} where you want the name, today's earnings, live car data and location dropped in. While this is changed, the Personality and Gender above are ignored (Swearing Off still forces clean mode). Driving safety, nothing sexual and no hateful jokes are always added underneath.</div>
<textarea id="prompt" style="min-height:420px;font-size:14px"></textarea>
<p><button onclick="resetAdv()">Reset to default</button></p>
</div>
<label>Voice</label>
<button onclick="loadVoices()">Show voices</button>
<div id="vmsg" class="hint"></div>
<div id="voices"></div>
<div id="msg"></div>
</div></main>
<div class="bar hide" id="bar"><button onclick="save()">Save</button></div>
<script>
let pin=localStorage.getItem('pin')||'',st={},vs=[];
const ${'$'}=id=>document.getElementById(id);
async function api(p,o={}){o.headers=Object.assign({'X-Pin':pin,'Content-Type':'application/json'},o.headers||{});
 const r=await fetch(p,o);if(r.status==401){show(false);${'$'}('lmsg').textContent='Wrong PIN';throw 0}return r.json()}
function show(a){${'$'}('login').classList.toggle('hide',a);${'$'}('app').classList.toggle('hide',!a);${'$'}('bar').classList.toggle('hide',!a)}
async function login(){pin=${'$'}('pin').value.trim();localStorage.setItem('pin',pin);await load()}
async function load(){st=await api('/api/settings');show(true);
 ${'$'}('name').value=st.name;${'$'}('pers').value=st.personality;setG(st.gender);setS(st.swearing);
 ${'$'}('title').textContent=st.name+"'s settings";fillAdv();
 ${'$'}('presets').innerHTML='';st.presets.forEach(p=>{const b=document.createElement('button');b.textContent=p.name;
  b.onclick=()=>{${'$'}('pers').value=p.text};${'$'}('presets').appendChild(b)})}
function fillAdv(){${'$'}('prompt').value=st.prompt||st.defaultPrompt;
 ${'$'}('advstate').textContent=st.prompt?'In use: your own instructions':'Using the default (built from the settings above)'}
function toggleAdv(){const h=${'$'}('adv').classList.toggle('hide');${'$'}('advbtn').textContent=h?'Show':'Hide'}
function resetAdv(){st.prompt='';${'$'}('prompt').value=st.defaultPrompt}
function advValue(){const v=${'$'}('prompt').value.trim();return v==st.defaultPrompt.trim()?'':v}
function setG(g){st.gender=g;${'$'}('g-male').classList.toggle('on',g=='male');${'$'}('g-female').classList.toggle('on',g=='female');drawVoices()}
function setS(s){st.swearing=s;${'$'}('s-on').classList.toggle('on',s);${'$'}('s-off').classList.toggle('on',!s)}
async function loadVoices(){${'$'}('vmsg').textContent='Getting voices…';const r=await api('/api/voices');
 if(r.error){${'$'}('vmsg').textContent=r.error;return}vs=r.voices;${'$'}('vmsg').textContent='';drawVoices()}
function drawVoices(){const box=${'$'}('voices');if(!vs.length)return;box.innerHTML='';
 const list=vs.filter(v=>!v.gender||v.gender==st.gender||v.id==st.voiceId);
 if(!list.length){box.textContent='No '+st.gender+' voices on your account';return}
 list.forEach(v=>{const d=document.createElement('div');d.className='voice'+(v.id==st.voiceId?' sel':'');
  const s=document.createElement('span');s.textContent=v.name;const sm=document.createElement('small');
  sm.textContent=[v.accent,v.gender,v.age].filter(x=>x).join(', ');s.appendChild(sm);d.appendChild(s);
  if(v.preview){const p=document.createElement('button');p.textContent='▶';p.onclick=e=>{e.stopPropagation();new Audio(v.preview).play()};d.appendChild(p)}
  const u=document.createElement('button');u.textContent=v.id==st.voiceId?'Picked':'Use';
  u.onclick=()=>{st.voiceId=v.id;st.voiceName=v.name;drawVoices()};d.appendChild(u);box.appendChild(d)})}
async function save(){${'$'}('msg').textContent='Saving…';
 st=Object.assign(st,await api('/api/settings',{method:'POST',body:JSON.stringify({name:${'$'}('name').value,gender:st.gender,
  swearing:st.swearing,personality:${'$'}('pers').value,prompt:advValue(),voiceId:st.voiceId,voiceName:st.voiceName})}));
 ${'$'}('title').textContent=st.name+"'s settings";fillAdv();${'$'}('msg').textContent='Saved ✓ Live calls pick it up next time you ring.'}
if(pin)load().catch(()=>{});
</script></body></html>"""
}
