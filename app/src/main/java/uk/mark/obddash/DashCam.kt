package uk.mark.obddash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Dash cam: records the P30's back camera in the background while the car is on.
 *
 *  - 1080p, ~3-minute clips into DashCam/loop; oldest deleted past [LOOP_LIMIT_BYTES] (or when the phone gets full).
 *  - A hard knock / braking, or the Save clip button, moves the clip before + the clip being recorded into DashCam/saved,
 *    where they're never looped over.
 *  - Each clip gets a .srt beside it with the time, speed and position every second (VLC shows it as subtitles).
 *  - Starts when the phone is charging (car on), stops 20 s after the power goes (rides out cranking).
 *  - No sound recorded: the mic is Rusty's.
 *
 * Files: Android/data/uk.mark.obddash/files/DashCam on the profile it runs in.
 */
object DashCam {
    const val KEY_ON = "dashcamOn"
    const val LOOP_LIMIT_BYTES = 20L * 1024 * 1024 * 1024
    /** Keep at least this much free on the phone, whatever the loop size. */
    const val MIN_FREE_BYTES = 3L * 1024 * 1024 * 1024
    const val BITRATE = 8_000_000
    const val CLIP_SECONDS = 180
    /** Knock / braking that saves the clip, in g, on top of gravity. */
    const val CRASH_G = 2.0f
    /** …and it has to last this many readings in a row (~60 ms): a real knock, not the phone being put down. */
    const val CRASH_SAMPLES = 3
    /** After power comes on, how long to wait for proof it's the car (movement, GPS speed or the dongle). */
    const val CONFIRM_MS = 5 * 60_000L
    /** Battery too hot: pause at HOT_C, carry on once back down to COOL_C. */
    const val HOT_C = 45f
    const val COOL_C = 40f

    interface Listener {
        fun onDashCamStatus()
        fun onClipSaved(why: String)
        fun onPreview(bmp: Bitmap)
    }

    @Volatile var recording = false
        internal set
    @Volatile var status = "Off"
        internal set
    @Volatile var gpsMph: Int? = null
        internal set
    /** The dash cam page is open: send preview frames. */
    @Volatile var previewWanted = false
    @Volatile var listener: Listener? = null

    const val KEY_FLIP = "dashcamFlip"
    /** Picture turned the other way up (set in Setup, for if the auto-rotate gets it upside down). */
    fun flipped(ctx: Context) =
        ctx.getSharedPreferences("dash", Context.MODE_PRIVATE).getBoolean(KEY_FLIP, false)
    /** Start a new clip (e.g. after flipping the picture, which only applies from the next clip). */
    fun restart(ctx: Context) = send(ctx, DashCamService.ACTION_RESTART)

    fun isOn(ctx: Context) =
        ctx.getSharedPreferences("dash", Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    fun hasCamera(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun dir(ctx: Context, sub: String): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "DashCam/$sub").apply { mkdirs() }

    fun loopFiles(ctx: Context) = dir(ctx, "loop").listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedBy { it.name }
    fun savedFiles(ctx: Context) = dir(ctx, "saved").listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedBy { it.name }
    fun loopBytes(ctx: Context) = dir(ctx, "loop").listFiles().orEmpty().sumOf { it.length() }

    fun start(ctx: Context) {
        if (!isOn(ctx) || !hasCamera(ctx)) return
        send(ctx, null)
    }

    fun stop(ctx: Context) {
        // The service finishes the clip being recorded before it goes.
        try { ctx.stopService(Intent(ctx, DashCamService::class.java)) } catch (_: Exception) {}
    }

    fun saveClip(ctx: Context) = send(ctx, DashCamService.ACTION_SAVE)
    /** Let something else use the camera for a bit (the Scan button). */
    fun pause(ctx: Context) = send(ctx, DashCamService.ACTION_PAUSE)
    fun resume(ctx: Context) = send(ctx, DashCamService.ACTION_RESUME)

    private fun send(ctx: Context, action: String?) {
        if (!isOn(ctx) || !hasCamera(ctx)) return
        val i = Intent(ctx, DashCamService::class.java)
        if (action != null) i.action = action
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (_: Exception) {}
    }
}

class DashCamService : Service(), SensorEventListener {

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var previewReader: ImageReader? = null
    /** Draws the camera + data strip into the recorder (null = recording straight, no strip). */
    @Volatile private var gl: OverlayGl? = null
    private var opening = false
    private var paused = false

    private var curFile: File? = null
    private var nextFile: File? = null
    private var lastDone: File? = null
    private var lockCurrent = false
    private var segStart = 0L
    private var srt: FileWriter? = null
    private var srtIndex = 0

    private var sensorDeg = 90
    private var gx = 0f; private var gy = 9.8f; private var gz = 0f
    private var lastCrash = 0L
    private var jolts = 0
    private var lastPreview = 0L
    private var lastLoc: Location? = null
    private var watching = false
    private val tone by lazy { try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (_: Exception) { null } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (DashCam.recording) "Dash cam recording" else "Dash cam waiting for the car")
        if (thread == null) {
            thread = HandlerThread("dashcam").also { it.start() }
            bg = Handler(thread!!.looper)
        }
        if (!watching) {
            registerReceiver(power, IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            })
            val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, bg) }
            startGps()
            main.post(tick)
            watching = true
        }
        when (intent?.action) {
            ACTION_SAVE -> bg?.post { saveNow("Clip saved") }
            ACTION_PAUSE -> { paused = true; bg?.post { stopRecording() } }
            ACTION_RESUME -> { paused = false; bg?.post { evaluate() } }
            ACTION_RESTART -> bg?.post { if (DashCam.recording) { stopRecording(); retryAt = 0L }; evaluate() }
            else -> bg?.post { evaluate() }
        }
        return START_STICKY
    }

    // ---------- power: car on/off ----------

    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val now = SystemClock.elapsedRealtime()
            if (i.action == Intent.ACTION_POWER_CONNECTED) {
                // Only a fresh start if it was really off (not the blip while the engine cranks).
                if (unpluggedAt == 0L || now - unpluggedAt > POWER_GRACE_MS) { powerOnAt = now; carConfirmed = false }
                unpluggedAt = 0L
            } else {
                unpluggedAt = now
            }
            bg?.post { evaluate() }
        }
    }

    // ---------- when to record ----------
    // Starts the moment power comes on (so nothing's missed), and keeps going once something shows it's
    // really the car: the phone feels it moving, the GPS sees speed, or the dongle connects. Plugged into
    // the laptop or a charger with none of that for 5 minutes, it stops – and starts again if it moves.

    private var powerOnAt = 0L
    private var unpluggedAt = 0L
    private var carConfirmed = false
    private var hot = false
    private var retryAt = 0L
    private var tempC = 0f
    private var sumSq = 0.0
    private var samples = 0
    private val shake = ArrayDeque<Float>()

    private fun powered(): Boolean =
        Power.charging(this) || (unpluggedAt != 0L && SystemClock.elapsedRealtime() - unpluggedAt < POWER_GRACE_MS)

    /** The phone's been shaking like it's in a moving car for a few of the last 10 seconds. */
    private fun moving() = shake.count { it > 0.03f } >= 4

    private fun evaluate() {
        val now = SystemClock.elapsedRealtime()
        // One second's worth of road vibration.
        if (samples > 0) {
            shake.addLast(sqrt(sumSq / samples).toFloat())
            while (shake.size > 10) shake.removeFirst()
            sumSq = 0.0; samples = 0
        }
        val on = powered()
        if (!on) { carConfirmed = false; powerOnAt = 0L }
        else if (powerOnAt == 0L) powerOnAt = now
        if (on && !carConfirmed && (moving() || (DashCam.gpsMph ?: 0) >= 5 || CarState.connected)) carConfirmed = true

        // Heat cut-out (battery temperature).
        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        tempC = (bat?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        if (!hot && tempC >= DashCam.HOT_C) hot = true
        else if (hot && tempC <= DashCam.COOL_C) hot = false

        val inCar = carConfirmed || (powerOnAt != 0L && now - powerOnAt < DashCam.CONFIRM_MS)
        val want = on && inCar && !paused && !hot && !AddressScanner.active
        // (After a failed start, wait 10 s before trying the camera again.)
        if (want && camera == null && !opening && now >= retryAt) { retryAt = now + 10_000; startRecording() }
        else if (!want && (DashCam.recording || camera != null)) stopRecording()

        if (!want) {
            val s = when {
                paused || AddressScanner.active -> "Paused – Scan is using the camera"
                !on -> "Waiting for the car"
                hot -> "Paused – too hot (${tempC.roundToInt()}°C)"
                !inCar -> "Waiting – not moving, not in the car?"
                else -> DashCam.status
            }
            if (s != DashCam.status) setStatus(s)
        }
    }

    // ---------- recording ----------

    private fun clipName(): String =
        SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.UK).format(Date()) + ".mp4"

    private fun newFile(): File {
        var f = File(DashCam.dir(this, "loop"), clipName())
        var n = 1
        while (f.exists()) f = File(DashCam.dir(this, "loop"), clipName().removeSuffix(".mp4") + "_${n++}.mp4")
        return f
    }

    /** Which way up the phone is (0/90/180/270), from gravity. */
    private fun deviceDeg(): Int {
        if (sqrt(gx * gx + gy * gy) < 3f) return 90   // lying flat: guess landscape
        // Same maths as Android's OrientationEventListener (0 = upright, 90 = turned clockwise…).
        var o = 90 - Math.toDegrees(atan2(gy.toDouble(), -gx.toDouble())).roundToInt()
        while (o >= 360) o -= 360
        while (o < 0) o += 360
        return ((o + 45) / 90 % 4) * 90
    }

    private fun rotation() = (sensorDeg + deviceDeg() + if (DashCam.flipped(this)) 180 else 0) % 360

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (camera != null || opening || paused) return
        if (!DashCam.hasCamera(this)) { setStatus("No camera permission"); return }
        if (AddressScanner.active) return
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = try {
            cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
        } catch (_: Exception) { null } ?: run { setStatus("No camera found"); return }
        val chars = cm.getCameraCharacteristics(id)
        sensorDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val vids = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        val size = vids.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: vids.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width }
            ?: Size(1280, 720)
        cleanUp()
        if (!freeSpaceOk()) { setStatus("Phone full – clear some clips"); return }
        val outs = setupOutputs(size) ?: run { setStatus("Recorder wouldn't start"); return }
        val rec = outs.first
        val camSurface = outs.second
        recorder = rec
        val pr = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        pr.setOnImageAvailableListener({ r -> onPreviewFrame(r) }, bg)
        previewReader = pr
        opening = true
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    opening = false
                    camera = cam
                    startSession(cam, rec, camSurface, pr)
                }
                override fun onDisconnected(cam: CameraDevice) {
                    opening = false; cam.close(); camera = null
                    setStatus("Camera taken by another app")
                    releaseRecorder()
                }
                override fun onError(cam: CameraDevice, error: Int) {
                    opening = false; cam.close(); camera = null
                    setStatus("Camera error $error")
                    releaseRecorder()
                    // try again in a bit
                    bg?.postDelayed({ evaluate() }, 10_000)
                }
            }, bg)
        } catch (e: Exception) {
            opening = false
            setStatus("Couldn't open the camera")
            releaseRecorder()
        }
    }

    /**
     * The recorder, plus the surface the camera should draw into. Normally that's [OverlayGl], which turns
     * the picture upright and burns the data strip in; if this phone's GL won't do it, the camera records
     * straight into the recorder (no strip, rotation flag instead).
     */
    private fun setupOutputs(size: Size): Pair<MediaRecorder, android.view.Surface>? {
        val rot = rotation()
        val ow = if (rot % 180 == 0) size.width else size.height
        val oh = if (rot % 180 == 0) size.height else size.width
        try {
            val r = prepareRecorder(ow, oh, 0)
            try {
                val g = OverlayGl(r.surface, ow, oh, size.width, size.height, rot)
                g.start()
                gl = g
                return r to g.cameraSurface
            } catch (e: Throwable) {
                try { r.reset(); r.release() } catch (_: Exception) {}
                curFile?.delete()
            }
        } catch (_: Exception) { curFile?.delete() }
        gl = null
        return try {
            val r = prepareRecorder(size.width, size.height, rot)
            r to r.surface
        } catch (_: Exception) { null }
    }

    private fun prepareRecorder(w: Int, h: Int, hint: Int): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setVideoSize(w, h)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(DashCam.BITRATE)
        rec.setOrientationHint(hint)
        // Clips are cut by size (= about CLIP_SECONDS), which lets the recorder carry straight on into the next file.
        rec.setMaxFileSize(DashCam.BITRATE / 8L * DashCam.CLIP_SECONDS)
        val f = newFile()
        curFile = f
        rec.setOutputFile(f)
        rec.setOnInfoListener { r, what, _ ->
            when (what) {
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                    try { val n = newFile(); r.setNextOutputFile(n); nextFile = n } catch (_: Exception) {}
                }
                MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> bg?.post { segmentChanged() }
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> bg?.post { stopRecording(); startRecording() }
            }
        }
        rec.setOnErrorListener { _, _, _ -> bg?.post { stopRecording(); bg?.postDelayed({ evaluate() }, 3_000) } }
        rec.prepare()
        return rec
    }

    private fun startSession(cam: CameraDevice, rec: MediaRecorder, camSurface: android.view.Surface, pr: ImageReader) {
        try {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(camSurface, pr.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(camSurface)
                            addTarget(pr.surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                        }
                        s.setRepeatingRequest(req.build(), null, bg)
                        rec.start()
                        gl?.encoding = true
                        segStart = SystemClock.elapsedRealtime()
                        openSrt()
                        DashCam.recording = true
                        setStatus("Recording")
                        goForeground("Dash cam recording")
                    } catch (e: Exception) {
                        setStatus("Couldn't start recording")
                        stopRecording()
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    setStatus("Camera wouldn't set up")
                    stopRecording()
                }
            }, bg)
        } catch (e: Exception) {
            setStatus("Camera wouldn't set up")
            stopRecording()
        }
    }

    /** The recorder has moved on to the next file: the last one is finished. */
    private fun segmentChanged() {
        val done = curFile
        closeSrt()
        curFile = nextFile
        nextFile = null
        segStart = SystemClock.elapsedRealtime()
        openSrt()
        if (done != null) {
            lastDone = done
            if (lockCurrent) { moveToSaved(done); lockCurrent = false }
        }
        cleanUp()
    }

    private fun stopRecording() {
        val wasRecording = DashCam.recording
        DashCam.recording = false
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        val f = curFile
        var ok = false
        gl?.encoding = false
        try { if (wasRecording) { recorder?.stop(); ok = true } } catch (_: Exception) {}
        releaseRecorder()
        try { camera?.close() } catch (_: Exception) {}
        camera = null
        try { previewReader?.close() } catch (_: Exception) {}
        previewReader = null
        closeSrt()
        if (f != null) {
            if (!ok || f.length() < 1024) { f.delete(); srtFor(f).delete() }
            else { lastDone = f; if (lockCurrent) moveToSaved(f) }
        }
        lockCurrent = false
        curFile = null
        nextFile?.let { if (it.length() == 0L) it.delete() }
        nextFile = null
        if (wasRecording) setStatus(if (paused) "Paused" else "Stopped – car off")
        goForeground("Dash cam waiting for the car")
    }

    private fun releaseRecorder() {
        try { gl?.release() } catch (_: Exception) {}
        gl = null
        try { recorder?.reset() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
    }

    // ---------- saving clips ----------

    private fun saveNow(why: String) {
        lastDone?.let { if (it.exists() && it.parentFile?.name == "loop") moveToSaved(it) }
        if (DashCam.recording) {
            lockCurrent = true
            // Don't wait up to 3 minutes for this clip to end: record 20 s more (what happens next),
            // then finish it so it lands in Saved straight away, and carry on in a new clip.
            bg?.removeCallbacks(finishLocked)
            bg?.postDelayed(finishLocked, 20_000)
        }
        // Save clip button: a beep. A bump: no sound, just the vibration (done by the dash).
        if (!why.startsWith("Bump")) try { tone?.startTone(ToneGenerator.TONE_PROP_ACK, 400) } catch (_: Exception) {}
        main.post { DashCam.listener?.onClipSaved(if (DashCam.recording) "$why – ready in Clips in 20 seconds" else why) }
    }

    private val finishLocked = Runnable {
        if (lockCurrent && DashCam.recording) {
            stopRecording()
            evaluate()
        }
    }

    private fun moveToSaved(f: File) {
        val dest = File(DashCam.dir(this, "saved"), f.name)
        if (f.renameTo(dest)) {
            val s = srtFor(f)
            if (s.exists()) s.renameTo(srtFor(dest))
            if (lastDone == f) lastDone = dest
        }
    }

    private fun srtFor(f: File) = File(f.parentFile, f.name.removeSuffix(".mp4") + ".srt")

    /** Loop over the oldest clips: keep the loop under its limit and the phone from filling up. */
    private fun cleanUp() {
        val loop = DashCam.loopFiles(this).filter { it != curFile && it != nextFile }.toMutableList()
        var total = DashCam.loopBytes(this)
        while (loop.isNotEmpty() && (total > DashCam.LOOP_LIMIT_BYTES || !freeSpaceOk())) {
            val f = loop.removeAt(0)
            total -= f.length()
            f.delete()
            srtFor(f).delete()
        }
    }

    private fun freeSpaceOk(): Boolean {
        val d = getExternalFilesDir(null) ?: filesDir
        return d.usableSpace > DashCam.MIN_FREE_BYTES
    }

    // ---------- speed / position subtitles ----------

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, gps, thread?.looper ?: Looper.getMainLooper())
        } catch (_: Exception) {}
    }

    private val gps = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            lastLoc = loc
            DashCam.gpsMph = if (loc.hasSpeed()) (loc.speed * 2.23694f).roundToInt() else null
        }
        @Deprecated("old API") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun openSrt() {
        val f = curFile ?: return
        try { srt = FileWriter(srtFor(f)); srtIndex = 0 } catch (_: Exception) { srt = null }
    }

    private fun closeSrt() {
        try { srt?.close() } catch (_: Exception) {}
        srt = null
    }

    private fun stamp(ms: Long): String {
        val h = ms / 3_600_000; val m = ms / 60_000 % 60; val s = ms / 1000 % 60; val r = ms % 1000
        return String.format(Locale.UK, "%02d:%02d:%02d,%03d", h, m, s, r)
    }

    private val tick = object : Runnable {
        override fun run() {
            bg?.post {
                if (DashCam.recording) { writeSrt(); gl?.let { g -> try { g.setOverlay(dataStrip(g.outW, g.outH)) } catch (_: Exception) {} } }
                evaluate()
            }
            main.postDelayed(this, 1_000)
        }
    }

    /** The line burned into the bottom of the video. */
    private fun dataLine(): String {
        val time = SimpleDateFormat("dd/MM/yyyy  HH:mm:ss", Locale.UK).format(Date())
        val mph = Places.mphNow() ?: DashCam.gpsMph
        val l = lastLoc
        return buildString {
            append(time)
            if (mph != null) append("    $mph mph")
            Places.limitMph?.let { append(" ($it limit)") }
            if (CarState.connected) {
                CarState.rpm?.let { append("    $it rpm") }
                CarState.coolantC?.let { append("    ${it}\u00B0C") }
            }
            if (l != null && SystemClock.elapsedRealtime() - l.elapsedRealtimeNanos / 1_000_000 < 10_000)
                append(String.format(Locale.UK, "    %.5f, %.5f", l.latitude, l.longitude))
            append("    C1")
        }
    }

    private val stripPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        setShadowLayer(3f, 0f, 0f, android.graphics.Color.BLACK)
    }

    private fun dataStrip(w: Int, h: Int): Bitmap {
        val sh = (minOf(w, h) / 18).coerceAtLeast(32)
        val b = Bitmap.createBitmap(w, sh, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        c.drawColor(0x99000000.toInt())
        val text = dataLine()
        var size = sh * 0.6f
        stripPaint.textSize = size
        while (stripPaint.measureText(text) > w - sh && size > 10f) { size -= 1f; stripPaint.textSize = size }
        val y = sh / 2f - (stripPaint.ascent() + stripPaint.descent()) / 2f
        c.drawText(text, sh / 2f, y, stripPaint)
        return b
    }

    private fun writeSrt() {
        val w = srt ?: return
        val t = SystemClock.elapsedRealtime() - segStart
        val l = lastLoc
        val time = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.UK).format(Date())
        val mph = Places.mphNow() ?: DashCam.gpsMph
        val line = buildString {
            append(time)
            if (mph != null) append("   $mph mph")
            if (l != null && SystemClock.elapsedRealtime() - l.elapsedRealtimeNanos / 1_000_000 < 10_000)
                append(String.format(Locale.UK, "   %.5f, %.5f", l.latitude, l.longitude))
        }
        try {
            w.write("${++srtIndex}\n${stamp(t)} --> ${stamp(t + 1000)}\n$line\n\n")
            w.flush()
        } catch (_: Exception) {}
    }

    // ---------- crash detection ----------

    override fun onSensorChanged(e: SensorEvent) {
        // Low-pass for gravity; what's left over is the car's own jolt.
        gx = 0.9f * gx + 0.1f * e.values[0]
        gy = 0.9f * gy + 0.1f * e.values[1]
        gz = 0.9f * gz + 0.1f * e.values[2]
        val lx = e.values[0] - gx; val ly = e.values[1] - gy; val lz = e.values[2] - gz
        val g = sqrt(lx * lx + ly * ly + lz * lz) / SensorManager.GRAVITY_EARTH
        sumSq += (g * g).toDouble(); samples++
        val now = SystemClock.elapsedRealtime()
        // Putting the phone down or knocking it gives one sharp spike; a real bump keeps pushing for a moment.
        jolts = if (g > DashCam.CRASH_G) jolts + 1 else 0
        if (jolts >= DashCam.CRASH_SAMPLES && DashCam.recording && now - lastCrash > 30_000) {
            lastCrash = now
            saveNow("Bump detected – clip saved")
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- live view for the dash cam page ----------

    private fun onPreviewFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (!DashCam.previewWanted || now - lastPreview < 250 || DashCam.listener == null) return
            lastPreview = now
            val w = img.width; val h = img.height
            val nv21 = ByteArray(w * h * 3 / 2)
            val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
            val yb = y.buffer; var pos = 0
            for (row in 0 until h) {
                yb.position(row * y.rowStride)
                yb.get(nv21, pos, w)
                pos += w
            }
            val ub = u.buffer; val vb = v.buffer
            for (row in 0 until h / 2) {
                for (col in 0 until w / 2) {
                    nv21[pos++] = vb.get(row * v.rowStride + col * v.pixelStride)
                    nv21[pos++] = ub.get(row * u.rowStride + col * u.pixelStride)
                }
            }
            val out = ByteArrayOutputStream()
            YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 70, out)
            var bmp = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size()) ?: return
            val rot = rotation()
            if (rot != 0) {
                val m = android.graphics.Matrix().apply { postRotate(rot.toFloat()) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            main.post { DashCam.listener?.onPreview(bmp) }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    // ---------- bits ----------

    private fun setStatus(s: String) {
        DashCam.status = s
        main.post { DashCam.listener?.onDashCamStatus() }
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Dash cam", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setContentTitle("C1 Dash cam").setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(open).setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTE_ID, n)
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        val b = bg
        if (b != null) {
            // Finish the clip properly so it isn't left broken, then shut the thread.
            b.post { stopRecording() }
            b.post { try { tone?.release() } catch (_: Exception) {}; DashCam.status = "Off" }
            b.post { thread?.quitSafely() }
        }
        if (watching) {
            try { unregisterReceiver(power) } catch (_: Exception) {}
            try { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this) } catch (_: Exception) {}
            try { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(gps) } catch (_: Exception) {}
            watching = false
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_SAVE = "uk.mark.obddash.dashcam.SAVE"
        const val ACTION_PAUSE = "uk.mark.obddash.dashcam.PAUSE"
        const val ACTION_RESUME = "uk.mark.obddash.dashcam.RESUME"
        const val ACTION_RESTART = "uk.mark.obddash.dashcam.RESTART"
        private const val CHANNEL = "dashcam"
        private const val NOTE_ID = 8
        /** Power gone for less than this = the engine cranking, not the car switched off. */
        private const val POWER_GRACE_MS = 20_000L
    }
}
