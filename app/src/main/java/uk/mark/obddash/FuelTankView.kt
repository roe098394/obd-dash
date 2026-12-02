package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * A little fuel tank with petrol that sloshes about. The level follows the fuel estimate,
 * gentle waves ripple on top all the time, and speeding up or braking tips the fuel back
 * and forth like the real thing.
 */
class FuelTankView(context: Context) : View(context) {

    /** 0..1 how full the tank is, or null if fuel hasn't been set yet. */
    var fraction: Float? = null
        set(v) { field = v; invalidate() }

    var miles: Int? = null
    var litres: Float? = null
    var low = false

    // Tilt of the fuel surface (-1..1) and how fast it's swinging – a simple spring.
    private var tilt = 0f
    private var tiltSpeed = 0f
    private var shownLevel = -1f
    private var lastFrame = 0L
    private var lastSpeed: Int? = null
    private var lastSpeedAt = 0L

    private val tankPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF9AA4B2.toInt()
    }
    private val fuelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val foamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x99FFFFFF.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bgPaint = Paint().apply { color = 0xFF1A1F26.toInt() }
    private val path = Path()
    private val tank = RectF()

    /** Feed speed readings in; changes in speed push the fuel around. */
    fun onSpeed(kmh: Int?) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastSpeed
        if (kmh != null && prev != null) {
            val secs = ((now - lastSpeedAt) / 1000f).coerceAtLeast(0.2f)
            val accel = (kmh - prev) / secs              // km/h per second
            // Speeding up throws the fuel to the back (left), braking to the front (right).
            tiltSpeed -= (accel / 8f).coerceIn(-1.5f, 1.5f)
        }
        lastSpeed = kmh
        lastSpeedAt = now
        postInvalidateOnAnimation()
    }

    /** A little splash, e.g. when fuel is added. */
    fun splash() {
        tiltSpeed += 2.5f
        postInvalidateOnAnimation()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        c.drawRect(0f, 0f, w, h, bgPaint)

        val now = SystemClock.elapsedRealtime()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
        lastFrame = now

        // Spring: pulls the tilt back to level, with damping so it settles.
        tiltSpeed += (-tilt * 18f - tiltSpeed * 2.2f) * dt
        tilt = (tilt + tiltSpeed * dt).coerceIn(-1f, 1f)

        // Tank outline, leaving room for text at the top.
        val pad = min(w, h) * 0.08f
        val textArea = h * 0.34f
        tank.set(pad, textArea, w - pad, h - pad)
        val radius = tank.height() * 0.18f
        tankPaint.strokeWidth = min(w, h) * 0.025f

        val f = fraction
        if (f != null) {
            // Ease the drawn level towards the real one so changes glide.
            val target = f.coerceIn(0f, 1f)
            shownLevel = if (shownLevel < 0) target else shownLevel + (target - shownLevel) * min(1f, dt * 3f)

            val inner = RectF(tank.left + tankPaint.strokeWidth, tank.top + tankPaint.strokeWidth,
                tank.right - tankPaint.strokeWidth, tank.bottom - tankPaint.strokeWidth)
            val surfaceY = inner.bottom - inner.height() * shownLevel
            val t = now / 1000.0
            val amp = inner.height() * 0.035f + abs(tiltSpeed) * inner.height() * 0.02f

            path.reset()
            path.moveTo(inner.left, inner.bottom)
            val steps = 32
            for (i in 0..steps) {
                val x = inner.left + inner.width() * i / steps
                val across = (i.toFloat() / steps) - 0.5f            // -0.5..0.5
                val wave = sin(t * 2.6 + i * 0.45).toFloat() * amp +
                    sin(t * 1.7 - i * 0.3).toFloat() * amp * 0.5f
                val tiltDrop = across * tilt * inner.height() * 0.5f
                val y = (surfaceY + wave + tiltDrop).coerceIn(inner.top, inner.bottom)
                path.lineTo(x, y)
            }
            path.lineTo(inner.right, inner.bottom)
            path.close()

            val top = if (low) 0xFFFF7070.toInt() else 0xFFFFC24D.toInt()
            val bottom = if (low) 0xFFB82020.toInt() else 0xFFE07B00.toInt()
            fuelPaint.shader = LinearGradient(0f, surfaceY, 0f, inner.bottom, top, bottom, Shader.TileMode.CLAMP)

            c.save()
            val clip = Path().apply { addRoundRect(inner, radius * 0.8f, radius * 0.8f, Path.Direction.CW) }
            c.clipPath(clip)
            c.drawPath(path, fuelPaint)
            // Shine along the surface.
            foamPaint.strokeWidth = min(w, h) * 0.012f
            val shine = Path()
            for (i in 0..steps) {
                val x = inner.left + inner.width() * i / steps
                val across = (i.toFloat() / steps) - 0.5f
                val wave = sin(t * 2.6 + i * 0.45).toFloat() * amp +
                    sin(t * 1.7 - i * 0.3).toFloat() * amp * 0.5f
                val y = (surfaceY + wave + across * tilt * inner.height() * 0.5f).coerceIn(inner.top, inner.bottom)
                if (i == 0) shine.moveTo(x, y) else shine.lineTo(x, y)
            }
            c.drawPath(shine, foamPaint)
            c.restore()
        }

        c.drawRoundRect(tank, radius, radius, tankPaint)

        // Text: label, then miles and litres.
        textPaint.color = 0xFF9AA4B2.toInt()
        textPaint.textSize = h * 0.085f
        c.drawText("FUEL", w / 2, h * 0.11f, textPaint)
        val m = miles
        val l = litres
        if (m != null && l != null) {
            textPaint.color = if (low) 0xFFFF4D4D.toInt() else Color.WHITE
            textPaint.textSize = h * 0.15f
            c.drawText(String.format(java.util.Locale.UK, "%d mi · %.1f L", m, l), w / 2, h * 0.27f, textPaint)
        } else {
            textPaint.color = 0xFF9AA4B2.toInt()
            textPaint.textSize = h * 0.11f
            c.drawText("tap to set", w / 2, h * 0.26f, textPaint)
        }

        // Keep animating while visible (ripples never fully stop, like a real tank on the move).
        postInvalidateDelayed(33)
    }
}
