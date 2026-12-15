package uk.mark.obddash

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.OrientationEventListener
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Address scanner: point the car phone's back camera at the delivery address on the iPhone,
 * and it reads the text (offline, ML Kit) until it finds a UK postcode – or a "12 Something Road"
 * line seen twice – then hands back what to put into Google Maps.
 *
 * The car phone has no working screen of its own, so there's no preview: it all works by sound.
 * Everything here calls back on the main thread.
 */
class AddressScanner(
    private val ctx: Context,
    private val listener: Listener
) {
    interface Listener {
        /** [query] goes to Google Maps, [spoken] is read out so he knows it got it right. */
        fun onAddress(query: String, spoken: String, postcodeOnly: Boolean)
        /** Every second or so while it's still looking; [seesText] = it can see writing, just no address yet. */
        fun onLooking(seesText: Boolean)
        fun onGaveUp(why: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val recogniser = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var sensorDeg = 90
    /** How the phone is being held (0/90/180/270), or -1 when it's flat and Android can't tell. */
    @Volatile private var deviceDeg = -1
    private var orientation: OrientationEventListener? = null

    @Volatile private var busy = false
    @Volatile private var running = false
    private var frame = 0
    /** The rotation that last showed a decent amount of text – stick with what works. */
    @Volatile private var goodRotation = -1
    private var startedAt = 0L
    @Volatile private var sawText = false
    /** Street line without a postcode: only trusted once it's read the same twice. */
    private var streetCandidate: String? = null

    val isRunning get() = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        active = true
        startedAt = SystemClock.elapsedRealtime()
        frame = 0
        goodRotation = -1
        streetCandidate = null
        gotPostcode = null
        houseSeen.clear()
        thread = HandlerThread("address-scan").also { it.start() }
        bg = Handler(thread!!.looper)
        orientation = object : OrientationEventListener(ctx) {
            override fun onOrientationChanged(deg: Int) {
                deviceDeg = if (deg == OrientationEventListener.ORIENTATION_UNKNOWN) -1 else ((deg + 45) / 90 % 4) * 90
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
        main.post(lookingTick)

        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = try {
            cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
        } catch (_: Exception) { null }
        if (id == null) { fail("Couldn't find the camera"); return }
        val chars = try { cm.getCameraCharacteristics(id) } catch (_: Exception) { fail("Couldn't open the camera"); return }
        sensorDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        // About 2 megapixels: sharp enough for small writing on a phone screen, quick enough to read often.
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val size = sizes.filter { it.width * it.height <= 2_100_000 }
            .maxByOrNull { it.width * it.height + if (it.width * 3 == it.height * 4) 500_000 else 0 }
            ?: sizes.minByOrNull { it.width * it.height }
        if (size == null) { fail("Camera won't give a picture"); return }

        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        reader = r
        r.setOnImageAvailableListener({ rd -> onFrame(rd) }, bg)

        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (!running) { cam.close(); return }
                    camera = cam
                    startSession(cam, r)
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); if (running) fail("Camera got taken away") }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); if (running) fail("Camera error $error") }
            }, bg)
        } catch (e: SecurityException) {
            fail("No camera permission")
        } catch (e: Exception) {
            fail("Couldn't open the camera")
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(cam: CameraDevice, r: ImageReader) {
        try {
            cam.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) { s.close(); return }
                    session = s
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(r.surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        s.setRepeatingRequest(req.build(), null, bg)
                    } catch (_: Exception) { fail("Camera wouldn't start") }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { fail("Camera wouldn't start") }
            }, bg)
        } catch (_: Exception) { fail("Camera wouldn't start") }
    }

    private fun onFrame(rd: ImageReader) {
        val img = try { rd.acquireLatestImage() } catch (_: Exception) { null } ?: return
        if (busy || !running) { img.close(); return }
        busy = true
        frame++
        val rot = pickRotation()
        val input = try { InputImage.fromMediaImage(img, rot) } catch (_: Exception) { img.close(); busy = false; return }
        recogniser.process(input)
            .addOnSuccessListener { text ->
                val lines = text.textBlocks.flatMap { b -> b.lines.map { it.text.trim() } }.filter { it.isNotEmpty() }
                val chars = lines.sumOf { it.length }
                if (chars >= 12) { sawText = true; goodRotation = rot }
                else if (goodRotation == rot && chars < 4) goodRotation = -1
                if (running) checkLines(lines)
            }
            .addOnCompleteListener {
                img.close()
                busy = false
            }
    }

    /** Which way up the picture is. Held upright/sideways we know; flat on a lap we try all four. */
    private fun pickRotation(): Int {
        val good = goodRotation
        if (good >= 0 && frame % 5 != 0) return good
        val dev = deviceDeg
        if (dev >= 0 && frame % 3 != 0) return (sensorDeg + dev) % 360
        return (frame % 4) * 90
    }

    /** Postcode we've got, waiting a few seconds more for the house number + street to be read too. */
    private var gotPostcode: String? = null
    private var gotPostcodeAt = 0L
    /** House/street lines seen while scanning, with how many times each was read. */
    private val houseSeen = LinkedHashMap<String, Int>()

    /** A "12 Something Road" or "Flat 3, 12 Something" line – not a time, price or distance. */
    private fun houseLine(line: String): String? {
        val t = line.replace(POSTCODE_LOOSE, " ").trim(' ', ',', '.', '-')
        if (t.length !in 4..80) return null
        if (STREET.containsMatchIn(t)) return t
        if (!HOUSE_START.containsMatchIn(t)) return null
        if (NOT_HOUSE.containsMatchIn(t)) return null
        // Needs a proper word after the number (a street name), not just "12" or "12 min".
        return t.takeIf { Regex("""\d{1,4}[A-Za-z]?,?\s+[A-Za-z']{3,}""").containsMatchIn(it) }
    }

    private fun bestHouse(): String? {
        // Prefer a line with a street word (Road, Gardens…), then whichever was read most often.
        return houseSeen.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { STREET.containsMatchIn(it.key) }
            .thenByDescending { it.value }).firstOrNull()?.key
    }

    private fun checkLines(lines: List<String>) {
        for (l in lines) houseLine(l)?.let { h -> houseSeen[h] = (houseSeen[h] ?: 0) + 1 }
        val now = SystemClock.elapsedRealtime()
        // 1) A postcode: don't stop at that – keep reading for the house number and street.
        if (gotPostcode == null) {
            for (line in lines) {
                val pc = findPostcode(line) ?: continue
                gotPostcode = pc
                gotPostcodeAt = now
                break
            }
        }
        val pc = gotPostcode
        if (pc != null) {
            val house = bestHouse()
            val sure = house != null && ((houseSeen[house] ?: 0) >= 2 || STREET.containsMatchIn(house))
            // Got both (or waited long enough for the street): done.
            if (sure || now - gotPostcodeAt > POSTCODE_WAIT_MS) {
                val query = if (house != null) "$house, $pc" else pc
                val spoken = (if (house != null) "$house, " else "") + sayPostcode(pc)
                finish { listener.onAddress(query, spoken, house == null) }
            }
            return
        }
        // 2) No postcode showing (Uber often leaves it off): a street line read three times the same.
        val street = houseSeen.entries.filter { STREET.containsMatchIn(it.key) && it.value >= 3 }.maxByOrNull { it.value }?.key
        if (street != null) finish { listener.onAddress(street, street, false) }
    }

    private val lookingTick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            if (now - startedAt > TIMEOUT_MS) { fail("Couldn't read an address"); return }
            listener.onLooking(sawText)
            sawText = false
            main.postDelayed(this, 1_500)
        }
    }

    private fun fail(why: String) = finish { listener.onGaveUp(why) }

    private fun finish(then: () -> Unit) {
        main.post {
            if (!running) return@post
            stop()
            then()
        }
    }

    /** Stops quietly (no callback). */
    fun stop() {
        running = false
        active = false
        main.removeCallbacks(lookingTick)
        orientation?.disable(); orientation = null
        val b = bg
        val s = session; val c = camera; val r = reader
        session = null; camera = null; reader = null
        val close = Runnable {
            try { s?.close() } catch (_: Exception) {}
            try { c?.close() } catch (_: Exception) {}
            try { r?.close() } catch (_: Exception) {}
        }
        if (b != null) b.post(close) else close.run()
        thread?.quitSafely(); thread = null; bg = null
    }

    /** For when the dash closes for good. */
    fun close() {
        stop()
        try { recogniser.close() } catch (_: Exception) {}
    }

    companion object {
        /** True while a scan is running, so unplugging the phone doesn't switch its screen off mid-scan. */
        @Volatile var active = false
            private set

        const val TIMEOUT_MS = 180_000L
        /** After the postcode, how long to keep looking for the house number + street. */
        const val POSTCODE_WAIT_MS = 8_000L
        /** Lines that start with a number but aren't addresses: times, distances, prices, counts. */
        private val NOT_HOUSE = Regex("""^\d{1,4}\s*(min|mins|minutes|mi|miles|km|items?|orders?|x|am|pm|%|:)|^\d{1,2}:\d{2}""", RegexOption.IGNORE_CASE)

        // Postcode as OCR sees it: allows O/I/S where a digit should be, fixed up afterwards.
        private val POSTCODE_LOOSE = Regex("""\b([A-Z]{1,2}[0-9OIS][A-Z0-9]?)\s?([0-9OIS][A-Z0-9]{2})\b""", RegexOption.IGNORE_CASE)
        private val POSTCODE_STRICT = Regex("""^[A-Z]{1,2}[0-9][A-Z0-9]? [0-9][ABD-HJLNP-UW-Z]{2}$""")
        private val HOUSE_START = Regex("""^(flat|apartment|apt|unit)?\s*\d{1,4}[A-Za-z]?\b""", RegexOption.IGNORE_CASE)
        private val STREET = Regex(
            """^((flat|apartment|apt|unit)\s*\w+,?\s*)?\d{1,4}[A-Za-z]?,?\s+[A-Za-z'][A-Za-z' .-]{1,40}\s(road|rd|street|st|avenue|ave|close|cl|gardens|gdns|drive|dr|lane|ln|way|court|ct|crescent|cres|terrace|terr|place|pl|grove|gr|view|walk|park|square|sq|rise|mews|green|row|hill|vale|chase|mount|gate|parade|bank|villas|cottages|estate|field|fields|wynd|lea|dene|garth|meadows|croft|end|hall|road east|road west)\b""",
            RegexOption.IGNORE_CASE
        )

        private fun digit(c: Char) = when (c) { 'O' -> '0'; 'I', 'L' -> '1'; 'S' -> '5'; 'B' -> '8'; 'Z' -> '2'; else -> c }
        private fun letter(c: Char) = when (c) { '0' -> 'O'; '1' -> 'I'; '5' -> 'S'; '8' -> 'B'; '2' -> 'Z'; else -> c }

        /** Finds a real-looking UK postcode in a line of OCR text, tidied to "NE63 9TB", or null. */
        fun findPostcode(line: String): String? {
            for (m in POSTCODE_LOOSE.findAll(line.uppercase())) {
                val out = m.groupValues[1]
                val inw = m.groupValues[2]
                // Outward: 1–2 letters then a digit. Fix the digit if OCR read it as a letter.
                val letters = out.takeWhile { it.isLetter() }.let { if (it.length > 2) it.take(2) else it }
                val outFixed = if (letters.isEmpty()) continue
                    else letters + out.drop(letters.length).let { r -> if (r.isEmpty()) r else digit(r[0]) + r.drop(1) }
                val inFixed = "" + digit(inw[0]) + letter(inw[1]) + letter(inw[2])
                val pc = "$outFixed $inFixed"
                if (POSTCODE_STRICT.matches(pc)) return pc
            }
            return null
        }

        /** "NE63 9TB" -> "N E 63, 9 T B" so the voice reads it like a person would. */
        fun sayPostcode(pc: String): String {
            val (o, i) = pc.split(' ').let { it[0] to it.getOrElse(1) { "" } }
            fun spell(s: String) = Regex("""[A-Z]|\d+""").findAll(s).joinToString(" ") { it.value }
            return spell(o) + ", " + i.map { it }.joinToString(" ")
        }
    }
}
