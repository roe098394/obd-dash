package uk.mark.obddash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.SharedPreferences
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Talks to a Bluetooth ELM327 dongle on a background thread and keeps reconnecting
 * until stop() is called. All callbacks arrive on the main thread.
 */
class ObdConnection(
    private val adapter: BluetoothAdapter,
    private val address: String,
    private val listener: Listener,
    /** True when the phone is on charge (i.e. probably plugged into the car). */
    private val isPlugged: () -> Boolean = { true },
) {
    interface Listener {
        fun onStatus(text: String, connected: Boolean)
        fun onReading(r: Reading)
        fun onCodes(codes: List<String>)
        fun onCleared(ok: Boolean)
        /** Fault codes read automatically once the car first answers on each connection. */
        fun onAutoCodes(codes: List<String>)
    }

    data class Reading(
        var speedKmh: Int? = null,
        var rpm: Int? = null,
        var coolantC: Int? = null,
        var intakeC: Int? = null,
        var loadPct: Int? = null,
        var throttlePct: Int? = null,
        var volts: Float? = null,
    )

    @Volatile private var running = false
    @Volatile private var wantCodes = false
    @Volatile private var wantClear = false
    /** Set while Turbo is on: revs go straight to the engine sound, read twice as often. */
    @Volatile var fastRevs: ((Int) -> Unit)? = null
    /** Minimum time per reading cycle; the battery saver stretches it. */
    @Volatile var cycleMs = 500L
    private var socket: BluetoothSocket? = null
    private var thread: Thread? = null
    private lateinit var inp: InputStream
    private lateinit var out: OutputStream
    private var isCan = false
    private var silentReplies = 0
    private var noDataCycles = 0
    private var autoChecked = false
    private var supported: Set<Int>? = null
    private val main = Handler(Looper.getMainLooper())

    /** When this connection was started, and when the dongle last said anything back. */
    val startedAt = SystemClock.elapsedRealtime()
    @Volatile var lastReplyAt = 0L
        private set

    fun start() {
        if (running) return
        current?.let { if (it !== this) it.stop() }
        current = this
        running = true
        thread = Thread({ loop() }, "obd").also { it.start() }
    }

    fun stop() {
        running = false
        closeSocket()
        thread?.interrupt()
    }

    /** Set by kick() to cut a wait short and try connecting straight away. */
    @Volatile private var woken = false

    /**
     * Try connecting right now instead of waiting out the current pause. Called when the phone
     * goes on charge (car started) and when Android sees the dongle connect.
     */
    fun kick() { woken = true }

    /** Sleeps for [ms] in small steps so stop() and kick() are quick. Returns false if stopped. */
    private fun nap(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (running && !woken && System.currentTimeMillis() < end) {
            try { Thread.sleep(250) } catch (_: InterruptedException) { return false }
        }
        woken = false
        return running
    }

    fun requestCodes() { wantCodes = true }
    fun requestClear() { wantClear = true }

    private fun post(f: () -> Unit) { main.post(f) }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        var failures = 0
        while (running) {
            // Not on charge = not in a running car. Don't keep the Bluetooth radio busy
            // hunting for a dongle that isn't there; just check again in a bit.
            if (!isPlugged()) {
                post { listener.onStatus("Not plugged in – dongle search paused", false) }
                failures = 0
                if (!nap(15_000)) break
                continue
            }
            // Key's only just gone to "on": the starter is about to cut the power and reboot the
            // dongle, which would kill any connection we made now. Wait for the engine to start
            // (power drops and comes back), or the backup time to run out – or the car to be
            // obviously moving, in which case the engine's clearly running.
            val holdLeft = holdUntil - SystemClock.elapsedRealtime()
            if (holdLeft > 0 && (DashCam.gpsMph ?: 0) < 5) {
                post { listener.onStatus("Waiting for the engine to start…", false) }
                if (!nap(minOf(holdLeft, 500L))) break
                continue
            }
            try {
                post { listener.onStatus("Connecting to dongle…", false) }
                val dev = adapter.getRemoteDevice(address)

                val s = connectSocket(dev)
                silentReplies = 0
                autoChecked = false
                inp = s.inputStream
                out = s.outputStream

                failures = 0
                initElm()
                pollLoop()
            } catch (e: Exception) {
                if (!running) break
                val msg = e.message ?: e.javaClass.simpleName
                closeSocket()
                failures++
                // Plugged in = in the car, so keep retrying quickly and never back right off.
                // It used to ease off to 20s gaps after a run of failures, which felt like it had
                // given up and meant connecting by hand. Now it's never more than 4s between tries.
                val wait = if (failures < 15) 2_000L else 4_000L
                post { listener.onStatus("Not connected – retrying in ${wait / 1000}s ($msg)", false) }
                if (!nap(wait)) break
            }
        }
        closeSocket()
    }

    /**
     * Cheap ELM327 clones are fussy: try the normal secure socket, then insecure,
     * then the raw channel-1 trick. Whichever answers first wins.
     */
    @SuppressLint("MissingPermission")
    private fun connectSocket(dev: android.bluetooth.BluetoothDevice): BluetoothSocket {
        // A Bluetooth scan running (ours or the phone's) makes connecting very slow, so stop it.
        try { if (adapter.isDiscovering) adapter.cancelDiscovery() } catch (_: Exception) {}
        val all: List<() -> BluetoothSocket> = listOf(
            { dev.createRfcommSocketToServiceRecord(SPP) },
            { dev.createInsecureRfcommSocketToServiceRecord(SPP) },
            {
                val m = dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(dev, 1) as BluetoothSocket
            },
        )
        // Try whichever way worked last time first, instead of failing through the others.
        val first = goodMethod.coerceIn(0, all.size - 1)
        val order = listOf(first) + all.indices.filter { it != first }
        var lastError: Exception? = null
        for (i in order) {
            val make = all[i]
            if (!running) break
            var sock: BluetoothSocket? = null
            try {
                sock = make()
                socket = sock
                // Android's connect() can hang for ages (worse with a Bluetooth speaker playing),
                // so give each try 8 s and then pull the plug on it and move on.
                val stuck = sock
                val guard = Runnable { try { stuck.close() } catch (_: Exception) {} }
                main.postDelayed(guard, 8_000)
                try { sock.connect() } finally { main.removeCallbacks(guard) }
                if (goodMethod != i) { goodMethod = i; saveGood() }
                return sock
            } catch (e: Exception) {
                lastError = e
                try { sock?.close() } catch (_: Exception) {}
                try { Thread.sleep(300) } catch (_: InterruptedException) {}
            }
        }
        throw lastError ?: IOException("couldn't connect")
    }

    private fun initElm() {
        // The dongle has usually just rebooted with the crank anyway, so a full ATZ reset (about
        // 6 s) is wasted time. A warm start does the same job almost instantly. Some clones ignore
        // it, so if it gets no answer, fall back to the full reset.
        if (cmd("ATWS", 2000).isEmpty()) {
            cmd("ATZ", 5000)
            Thread.sleep(800)
        }
        cmd("ATE0")
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) cmd(c)
        findProtocol()
    }

    /**
     * Finds the protocol the car answers on. Tries the one that last worked first, then the
     * older K-line ones a 2007 C1 uses, then auto. Returns true when the car answered.
     */
    private fun findProtocol(): Boolean {
        // If we know the car's protocol, give it three goes first: straight after starting, the
        // engine computer can be slow to answer, and wandering off through the other protocols
        // (several seconds each) is what made connecting hit and miss.
        val known = goodProtocol
        val order = (if (known != null) listOf(known, known, known) else emptyList()) +
            listOf("5", "4", "3", "0", "6").filter { it != known }
        for ((n, p) in order.withIndex()) {
            if (n > 0 && p == known) Thread.sleep(1000)
            if (!running) return false
            post { listener.onStatus("Talking to the car (trying protocol $p)…", true) }
            cmd("ATPC")
            cmd("ATSP$p")
            cmd("ATST FF") // give a slow ECU the longest time to answer
            val reply = clean(cmd("0100", 15000))
            if (reply.contains("4100")) {
                if (goodProtocol != p) { goodProtocol = p; saveGood() }
                val dp = clean(cmd("ATDPN")).removePrefix("A")
                isCan = dp.isNotEmpty() && dp[0] in "6789"
                cmd("ATST 64") // back to a normal, quicker timeout
                post { listener.onStatus("Connected", true) }
                return true
            }
        }
        post { listener.onStatus("Dongle connected – car not answering (engine off?)", true) }
        return false
    }

    private fun pollLoop() {
        val r = Reading()
        var cycle = 0
        while (running) {
            val cycleStart = System.currentTimeMillis()
            if (wantClear) {
                wantClear = false
                val resp = clean(cmd("04", 8000))
                val ok = resp.contains("44")
                post { listener.onCleared(ok) }
            }
            if (wantCodes) {
                wantCodes = false
                val codes = readCodes()
                post { listener.onCodes(codes) }
            }

            r.speedKmh = pid(0x0D)?.let { it[0] }
            r.rpm = readRpm()
            val fast = fastRevs != null
            // Load is used for the fuel estimate, so read it often.
            if (cycle % 2 == 1) r.loadPct = pid(0x04)?.let { it[0] * 100 / 255 }
            // Turbo on: a second revs reading mid-cycle so the sound keeps up with your foot.
            if (fast) readRpm()?.let { r.rpm = it }
            if (cycle % 5 == 0) r.coolantC = pid(0x05)?.let { it[0] - 40 }
            if (cycle % 5 == 0 || (fast && cycle % 2 == 0)) r.throttlePct = pid(0x11)?.let { it[0] * 100 / 255 }
            // Once per connection, as soon as the car is answering, check for fault codes.
            if (!autoChecked && r.rpm != null) {
                autoChecked = true
                val codes = readCodes()
                post { listener.onAutoCodes(codes) }
            }
            if (cycle % (if (fast) 6 else 2) == 0) {
                r.volts = Regex("(\\d{1,2}\\.\\d)V").find(clean(cmd("ATRV")))?.groupValues?.get(1)?.toFloatOrNull()
            }
            // Car stopped answering (ECU dropped the session): find the protocol again.
            if (r.rpm == null && r.speedKmh == null) {
                if (++noDataCycles >= 5) {
                    noDataCycles = 0
                    if (!findProtocol()) {
                        // Engine probably off – try again in a bit without hammering it.
                        for (i in 0 until 20) { if (!running) break; Thread.sleep(500) }
                    }
                }
            } else {
                noDataCycles = 0
            }

            val copy = r.copy()
            post { listener.onReading(copy) }
            cycle++
            // Battery: the dial's gone, so there's no need to hammer the dongle flat out. About
            // two readings a second is plenty; with Turbo on, go as fast as it answers.
            if (!fast) {
                val rest = cycleMs - (System.currentTimeMillis() - cycleStart)
                if (rest > 0) try { Thread.sleep(rest) } catch (_: InterruptedException) {}
            }
        }
    }

    /** Sends a command and returns everything up to the '>' prompt, or "" on timeout. */
    private fun cmd(c: String, timeoutMs: Long = 4000): String {
        while (inp.available() > 0) inp.read()
        out.write((c + "\r").toByteArray())
        out.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (inp.available() > 0) {
                val ch = inp.read()
                if (ch < 0) throw IOException("dongle closed")
                if (ch == '>'.code) {
                    silentReplies = 0
                    lastReplyAt = SystemClock.elapsedRealtime()
                    addLog(c, sb.toString())
                    return sb.toString()
                }
                sb.append(ch.toChar())
            } else {
                Thread.sleep(10)
            }
        }
        // Dongle went quiet (out of range, unplugged, asleep): force a fresh reconnect.
        addLog(c, "(no reply)")
        if (++silentReplies >= 6) throw IOException("dongle stopped answering")
        return ""
    }

    private fun clean(s: String): String =
        s.uppercase().replace("SEARCHING...", "").replace(" ", "").trim()

    private fun readRpm(): Int? {
        val v = pid(0x0C)?.let { if (it.size >= 2) (it[0] * 256 + it[1]) / 4 else null }
        if (v != null) fastRevs?.invoke(v)
        return v
    }

    private fun pid(p: Int): IntArray? {
        val hexPid = "%02X".format(p)
        val resp = clean(cmd("01$hexPid"))
        val key = "41$hexPid"
        for (line in resp.split('\r', '\n')) {
            val i = line.indexOf(key)
            if (i >= 0) {
                val bytes = line.substring(i + 4).chunked(2)
                    .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
                if (bytes.isNotEmpty()) return bytes.toIntArray()
            }
        }
        return null
    }

    private fun parseSupported(resp: String): Set<Int>? {
        val line = clean(resp).split('\r', '\n').firstOrNull { it.contains("4100") } ?: return null
        val hex = line.substring(line.indexOf("4100") + 4)
        if (hex.length < 8) return null
        val mask = hex.substring(0, 8).toLongOrNull(16) ?: return null
        val set = mutableSetOf<Int>()
        for (n in 1..32) if ((mask shr (32 - n)) and 1L == 1L) set.add(n)
        return set
    }

    private fun readCodes(): List<String> {
        val raw = cmd("03", 8000).uppercase().replace("SEARCHING...", "")
        val codes = mutableListOf<String>()
        for (l0 in raw.split('\r', '\n')) {
            var l = l0.replace(" ", "").trim()
            if (l.isEmpty()) continue
            if (l.length > 2 && l[1] == ':') l = l.substring(2) // CAN multi-frame "0:" "1:" prefixes
            val idx = l.indexOf("43")
            if (idx < 0) continue
            var data = l.substring(idx + 2)
            if (isCan && data.length >= 2) data = data.substring(2) // CAN puts a code count first
            data.chunked(4)
                .filter { it.length == 4 && it != "0000" }
                .mapNotNull { decodeDtc(it) }
                .forEach { codes.add(it) }
        }
        return codes.distinct()
    }

    private fun decodeDtc(h: String): String? {
        val v = h.toIntOrNull(16) ?: return null
        val system = "PCBU"[(v shr 14) and 3]
        return system + ((v shr 12) and 3).toString() + "%03X".format(v and 0xFFF)
    }

    companion object {
        @Volatile private var current: ObdConnection? = null
        /** The protocol the car last answered on, tried first next time. */
        @Volatile private var goodProtocol: String? = null
        /** Which socket type (0 secure, 1 insecure, 2 channel 1) connected last, tried first next time. */
        @Volatile private var goodMethod: Int = 0
        private var prefs: SharedPreferences? = null

        /** Don't connect before this (elapsedRealtime): we're waiting for the engine to start. */
        @Volatile private var holdUntil = 0L

        /** Key turned to "on": hold off connecting until the crank is over, or [ms] at most. */
        fun waitForCrank(ms: Long) { holdUntil = SystemClock.elapsedRealtime() + ms }

        /** Power's come back after the crank – engine's running, connect straight away. */
        fun crankDone() {
            holdUntil = 0L
            current?.kick()
        }

        /**
         * Remember which protocol and socket type worked, across app restarts. Before, these were
         * forgotten every time the app was closed, so each start went through the slow K-line
         * protocols one by one (up to 15 s each) before finding the car.
         */
        fun init(p: SharedPreferences) {
            if (prefs != null) return
            prefs = p
            goodProtocol = p.getString("obdProtocol", null)
            goodMethod = p.getInt("obdSocket", 0)
        }

        private fun saveGood() {
            prefs?.edit()?.putString("obdProtocol", goodProtocol)?.putInt("obdSocket", goodMethod)?.apply()
        }
        private val logLines = ArrayDeque<String>()

        private fun addLog(cmd: String, reply: String) {
            val r = reply.replace("\r", " | ").replace("\n", " ").trim()
            synchronized(logLines) {
                logLines.addLast("$cmd  →  $r")
                while (logLines.size > 40) logLines.removeFirst()
            }
        }

        /** The last 40 commands and what the dongle said back, newest at the bottom. */
        fun log(): String = synchronized(logLines) {
            if (logLines.isEmpty()) "Nothing yet – not connected." else logLines.joinToString("\n")
        }
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
