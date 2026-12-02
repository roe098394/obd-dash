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
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * A glass cylinder of petrol that sloshes about. The level follows the fuel estimate, the
 * surface ripples all the time, and speeding up or braking tips the fuel back and forth.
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

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val path = Path()
    private val oval = RectF()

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

        val now = SystemClock.elapsedRealtime()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
        lastFrame = now
        tiltSpeed += (-tilt * 18f - tiltSpeed * 2.2f) * dt
        tilt = (tilt + tiltSpeed * dt).coerceIn(-1f, 1f)

        // Text at the top.
        text.color = Look.TEXT_LABEL
        text.textSize = h * 0.11f
        c.drawText("FUEL", w / 2, h * 0.15f, text)
        val m = miles
        val l = litres
        if (m != null && l != null) {
            text.color = if (low) GaugeView.RED else Color.WHITE
            text.textSize = h * 0.16f
            c.drawText(String.format(java.util.Locale.UK, "%d mi · %.1f L", m, l), w / 2, h * 0.33f, text)
        } else {
            text.color = Look.TEXT_LABEL
            text.textSize = h * 0.12f
            c.drawText("tap to set", w / 2, h * 0.32f, text)
        }

        // Cylinder geometry.
        val left = w * 0.14f
        val right = w * 0.86f
        val cw = right - left
        val eh = cw * 0.16f                    // height of the top/bottom ellipses
        val top = h * 0.42f + eh / 2
        val bottom = h * 0.9f - eh / 2

        // Back of the glass.
        p.shader = LinearGradient(left, 0f, right, 0f,
            intArrayOf(0x33FFFFFF, 0x0DFFFFFF, 0x22FFFFFF), null, Shader.TileMode.CLAMP)
        c.drawRect(left, top, right, bottom, p)
        oval.set(left, bottom - eh / 2, right, bottom + eh / 2)
        c.drawOval(oval, p)
        p.shader = null

        // Fuel.
        val f = fraction
        if (f != null) {
            val target = f.coerceIn(0f, 1f)
            shownLevel = if (shownLevel < 0) target else shownLevel + (target - shownLevel) * min(1f, dt * 3f)
            val surfaceY = bottom - (bottom - top) * shownLevel
            val t = now / 1000.0
            val amp = eh * 0.12f + abs(tiltSpeed) * eh * 0.08f
            val dark = if (low) 0xFFB82020.toInt() else 0xFFC86A00.toInt()
            val light = if (low) 0xFFFF7070.toInt() else 0xFFFFC24D.toInt()

            // Body of the liquid down to the bottom curve.
            p.shader = LinearGradient(left, 0f, right, 0f,
                intArrayOf(dark, light, dark), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            path.reset()
            path.moveTo(left, surfaceY)
            path.lineTo(left, bottom)
            oval.set(left, bottom - eh / 2, right, bottom + eh / 2)
            path.arcTo(oval, 180f, -180f)
            path.lineTo(right, surfaceY)
            path.close()
            c.drawPath(path, p)

            // Surface: an ellipse that tips and ripples.
            val steps = 36
            path.reset()
            for (i in 0..steps) {
                val ang = Math.PI * 2 * i / steps
                val x = (w / 2 + cos(ang) * cw / 2).toFloat()
                val across = (x - w / 2) / cw          // -0.5..0.5
                val wave = sin(t * 2.6 + i * 0.9).toFloat() * amp
                val y = (surfaceY + sin(ang) * eh / 2).toFloat() + wave + across * tilt * eh * 2.2f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            p.shader = LinearGradient(0f, surfaceY - eh / 2, 0f, surfaceY + eh / 2,
                light, dark, Shader.TileMode.CLAMP)
            c.drawPath(path, p)
            p.shader = null
            p.style = Paint.Style.STROKE
            p.strokeWidth = min(w, h) * 0.012f
            p.color = 0x88FFFFFF.toInt()
            c.drawPath(path, p)
            p.style = Paint.Style.FILL
        }

        // Front of the glass: chrome rims and edges, plus a shine strip.
        p.style = Paint.Style.STROKE
        p.strokeWidth = min(w, h) * 0.018f
        p.shader = LinearGradient(left, 0f, right, 0f,
            intArrayOf(0xFF8F98A3.toInt(), 0xFFE8EEF5.toInt(), 0xFF5D6570.toInt()), null, Shader.TileMode.CLAMP)
        oval.set(left, top - eh / 2, right, top + eh / 2)
        c.drawOval(oval, p)
        oval.set(left, bottom - eh / 2, right, bottom + eh / 2)
        c.drawArc(oval, 0f, 180f, false, p)
        c.drawLine(left, top, left, bottom, p)
        c.drawLine(right, top, right, bottom, p)
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(left + cw * 0.12f, 0f, left + cw * 0.24f, 0f,
            0x00FFFFFF, 0x55FFFFFF, Shader.TileMode.MIRROR)
        c.drawRect(left + cw * 0.12f, top, left + cw * 0.36f, bottom, p)
        p.shader = null

        // Keep animating while visible (ripples never fully stop, like a real tank on the move).
        postInvalidateDelayed(33)
    }

    private fun cos(a: Double) = kotlin.math.cos(a)
}
