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
 * Turbo button: a sporty V8-style engine note made in code that follows the car's revs,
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

    fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "engine-sound").apply { priority = Thread.MAX_PRIORITY; isDaemon = true; start() }
    }

    fun stop() {
        running = false
    }

    /** Feed each reading in. Lifting off sharply at high revs gives a turbo "pssh". */
    fun update(rpmNow: Int?, loadPct: Int?, throttlePct: Int?) {
        rpm = (rpmNow ?: 0).toFloat()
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
                .setBufferSizeInBytes(max(minBuf, rate / 8 * 2))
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
        // Uneven firing strengths give the cross-plane V8 "burble".
        val strength = doubleArrayOf(1.0, 0.72, 0.9, 0.65, 1.0, 0.78, 0.85, 0.6)
        val rpmGlide = 1.0 / (0.25 * rate)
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
                    // Each firing is a sharp pulse that dies away: rich in harmonics, sounds like exhaust.
                    val pulse = exp(-phase * 7.0) * sin(2 * PI * phase * 2.5) * strength[cyl]
                    val n = rnd.nextGaussian()
                    noiseLp += (n - noiseLp) * 0.08
                    val roar = noiseLp * (0.08 + 0.3 * l)
                    val drive = 1.6 + 2.5 * l
                    var s = tanh((pulse * (0.6 + 0.5 * l) + roar) * drive)
                    // Soften the top end a bit so it rumbles rather than buzzes.
                    outLp += (s - outLp) * 0.35
                    s = outLp * vol
                    if (whooshEnv > 0.001) {
                        whooshLp += (n - whooshLp) * 0.5
                        s += (n - whooshLp) * whooshEnv * 0.35 * vol
                        whooshEnv *= 1.0 - 1.0 / (0.12 * rate)
                    }
                    // Loudness boost for a small speaker: push it hard into a soft limiter so it's
                    // much louder overall without crackly clipping.
                    s = tanh(s * 3.0)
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
