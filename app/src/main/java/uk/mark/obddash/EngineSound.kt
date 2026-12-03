package uk.mark.obddash

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Turbo button: a deep, sporty turbo V8-style engine note made in code that follows the car's revs,
 * played through media audio (so it comes out of the Bluetooth speaker).
 *
 * The dongle only gives a few rev readings a second, so the sound glides between them
 * rather than jumping, which means it lags your foot very slightly.
 */
class EngineSound {
    /** Latest revs from the car (0 = engine off, sound fades out). */
    @Volatile var rpm = 0f
    /** Engine load 0..1: more load = louder and growlier. */
    @Volatile var load = 0f
    /** Overall loudness 0..1. Kept below full so sirens can still be heard. */
    @Volatile var volume = 1.0f

    @Volatile private var running = false
    @Volatile private var whoosh = false
    private var lastThrottle = 0

    val isOn: Boolean get() = running

    private companion object { const val LEAD_S = 0.25f }

    fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "engine-sound").apply { priority = Thread.MAX_PRIORITY; isDaemon = true; start() }
    }

    fun stop() {
        running = false
    }

    private var prevRpm = 0f
    private var prevAt = 0L

    /**
     * A fresh revs reading. The dongle is slow, so the sound runs slightly ahead along the way the
     * revs are heading, which cancels out most of the delay.
     */
    fun feedRpm(now: Int) {
        val t = System.nanoTime()
        val dt = (t - prevAt) / 1e9f
        val v = now.toFloat()
        rpm = if (prevAt != 0L && dt in 0.05f..1.0f) {
            val rate = (v - prevRpm) / dt                       // rpm per second
            (v + rate * LEAD_S).coerceIn(v - 1500f, v + 1500f).coerceIn(0f, 7500f)
        } else v
        prevRpm = v
        prevAt = t
    }

    /** Feed each reading in. Lifting off sharply at high revs gives a turbo "pssh". */
    fun update(rpmNow: Int?, loadPct: Int?, throttlePct: Int?) {
        // Revs normally arrive through feedRpm (quicker); this keeps it right if they don't.
        if (System.nanoTime() - prevAt > 1_500_000_000L) rpm = (rpmNow ?: 0).toFloat()
        load = ((loadPct ?: 0).coerceIn(0, 100)) / 100f
        val t = throttlePct ?: return
        if (lastThrottle - t >= 15 && (rpmNow ?: 0) > 2200) whoosh = true
        lastThrottle = t
    }

    private fun loop() {
        val rate = 44100
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(minBuf, rate / 25 * 2))  // ~40 ms: small, so little lag
                .build()
        } catch (e: Exception) { running = false; return }

        val chunk = ShortArray(1024)
        val rnd = java.util.Random()
        var phase = 0.0      // position within one cylinder firing
        var cyl = 0          // which of the 8 "cylinders" is firing (uneven V8 burble)
        var r = rpm.toDouble()
        var l = 0.0
        var vol = 0.0        // fades in/out so it never clicks
        var noiseLp = 0.0
        var outLp = 0.0
        var whooshEnv = 0.0
        var whooshLp = 0.0
        var crank = 0.0      // crankshaft position, for the deep half-speed rumble
        var spool = 0.0      // turbo spool 0..1, builds with load and revs
        var whistle = 0.0    // turbo whistle phase
        var exLow = 0.0      // exhaust "muffler" filter (resonant low-pass)
        var exBand = 0.0
        var bodyLp = 0.0
        // Uneven firing strengths give the cross-plane V8 "burble".
        val strength = doubleArrayOf(1.0, 0.72, 0.9, 0.65, 1.0, 0.78, 0.85, 0.6)
        val rpmGlide = 1.0 / (0.07 * rate)
        val loadGlide = 1.0 / (0.15 * rate)
        val volGlide = 1.0 / (0.4 * rate)

        try {
            track.play()
            while (running) {
                val tr = rpm.toDouble()
                val tl = load.toDouble()
                val targetVol = if (tr > 300) volume.toDouble() else 0.0
                if (whoosh) { whoosh = false; whooshEnv = 1.0 }
                for (i in chunk.indices) {
                    r += (tr - r) * rpmGlide
                    l += (tl - l) * loadGlide
                    vol += (targetVol - vol) * volGlide
                    // V8 four-stroke: 4 firings per revolution. 800 rpm ≈ 53 Hz, 6000 rpm = 400 Hz.
                    val f = max(r, 400.0) / 15.0
                    phase += f / rate
                    if (phase >= 1.0) { phase -= 1.0; cyl = (cyl + 1) % 8 }
                    crank += f / 4.0 / rate
                    if (crank >= 1.0) crank -= 1.0
                    // Softer, longer firing pulses: a big engine "thump" rather than a single's crack.
                    val pulse = exp(-phase * 4.0) * sin(2 * PI * phase * 1.5) * strength[cyl]
                    // Deep body: the firing note itself plus a half-speed rumble, the chest-thump
                    // a big car has and a motorbike doesn't.
                    val body = 0.55 * sin(2 * PI * phase) + 0.45 * sin(2 * PI * crank * 2.0) + 0.3 * sin(2 * PI * crank)
                    val n = rnd.nextGaussian()
                    noiseLp += (n - noiseLp) * 0.05
                    val roar = noiseLp * (0.06 + 0.25 * l)
                    // Gentler drive: heavy distortion is what made it buzz like a bike.
                    val drive = 1.1 + 1.2 * l
                    val raw = tanh((pulse * (0.5 + 0.4 * l) + body * (0.45 + 0.25 * l) + roar) * drive)
                    // Exhaust/muffler: resonant low-pass that opens up as revs rise, so it's
                    // a deep burble at idle and a fuller howl near the red line.
                    val fc = 180.0 + r * 0.22 + 400.0 * l
                    val k = 2.0 * sin(PI * fc / rate)
                    exLow += k * exBand
                    val hi = raw - exLow - 0.9 * exBand
                    exBand += k * hi
                    bodyLp += (raw - bodyLp) * 0.02
                    var s = exLow * 1.1 + bodyLp * 0.5
                    // Turbo spool: builds with load at higher revs and gives a rising whistle.
                    val spoolTarget = if (r > 1800) (l * ((r - 1800) / 3000.0).coerceIn(0.0, 1.0)) else 0.0
                    spool += (spoolTarget - spool) * (if (spoolTarget > spool) 1.0 / (0.8 * rate) else 1.0 / (0.3 * rate))
                    whistle += (1800.0 + 3200.0 * spool) / rate
                    if (whistle >= 1.0) whistle -= 1.0
                    s += sin(2 * PI * whistle) * spool * 0.06
                    outLp += (s - outLp) * 0.5
                    s = outLp * vol
                    if (whooshEnv > 0.001) {
                        whooshLp += (n - whooshLp) * 0.5
                        s += (n - whooshLp) * whooshEnv * 0.35 * vol
                        whooshEnv *= 1.0 - 1.0 / (0.12 * rate)
                    }
                    // Loudness boost for a small speaker: push it hard into a soft limiter so it's
                    // much louder overall without crackly clipping.
                    s = tanh(s * 2.4)
                    chunk[i] = (s * 32000).toInt().toShort()
                }
                track.write(chunk, 0, chunk.size)
            }
        } catch (_: Exception) {
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }
}
