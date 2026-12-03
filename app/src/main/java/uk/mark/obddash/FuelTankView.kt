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
 * A red jerry can of green petrol that sloshes about. The level follows the fuel estimate, the
 * surface ripples all the time, and speeding up or braking tips the fuel back and forth.
 */
class FuelTankView(context: Context) : View(context) {

    /** 0..1 how full the tank is, or null if fuel hasn't been set yet. */
    var fraction: Float? = null
        set(v) { field = v; invalidate() }

    var miles: Int? = null
    var litres: Float? = null
    var low = false
    /** Miles since the fuel light came on, or null when not counting. */
    var sinceLight: Float? = null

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
    private val body = Path()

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

        // Can on the left, big readout on the right.
        val m = miles
        val l = litres
        val areaT = h * 0.12f
        val areaB = h * 0.9f
        val canH = areaB - areaT
        val canW = min(w * 0.42f, canH * 0.85f)
        val canL = w * 0.06f
        val canR = canL + canW
        val handleH = canH * 0.2f
        val bodyT = areaT + handleH
        val corner = canW * 0.12f
        val stroke = min(w, h) * 0.04f
        body.reset()
        body.addRoundRect(RectF(canL, bodyT, canR, areaB), corner, corner, Path.Direction.CW)

        // Solid dark inside, so the fuel stands out clearly in bright sun.
        p.style = Paint.Style.FILL
        p.color = 0xFF0A0C10.toInt()
        c.drawPath(body, p)

        // Fuel, clipped to the can.
        val f = fraction
        if (f != null) {
            val target = f.coerceIn(0f, 1f)
            shownLevel = if (shownLevel < 0) target else shownLevel + (target - shownLevel) * min(1f, dt * 3f)
            val inT = bodyT + stroke
            val inB = areaB - stroke
            val surfaceY = inB - (inB - inT) * shownLevel
            val t = now / 1000.0
            val amp = canH * 0.025f + abs(tiltSpeed) * canH * 0.02f
            // Solid, bright colours (no fade to dark) so the level is easy to read in daylight.
            val light = if (low) 0xFFFFD400.toInt() else 0xFF5CFF6E.toInt()
            val dark = if (low) 0xFFFF9F00.toInt() else 0xFF22D63F.toInt()

            val steps = 28
            path.reset()
            path.moveTo(canL, areaB)
            for (i in 0..steps) {
                val x = canL + canW * i / steps
                val across = (i.toFloat() / steps) - 0.5f
                val wave = sin(t * 2.6 + i * 0.5).toFloat() * amp + sin(t * 1.7 - i * 0.3).toFloat() * amp * 0.5f
                path.lineTo(x, surfaceY + wave + across * tilt * canH * 0.45f)
            }
            path.lineTo(canR, areaB)
            path.close()
            c.save()
            c.clipPath(body)
            p.shader = LinearGradient(0f, surfaceY, 0f, inB, light, dark, Shader.TileMode.CLAMP)
            c.drawPath(path, p)
            p.shader = null
            // Bright white line along the fuel surface.
            p.style = Paint.Style.STROKE
            p.strokeWidth = stroke * 0.6f
            p.color = Color.WHITE
            path.reset()
            for (i in 0..steps) {
                val x = canL + canW * i / steps
                val across = (i.toFloat() / steps) - 0.5f
                val wave = sin(t * 2.6 + i * 0.5).toFloat() * amp + sin(t * 1.7 - i * 0.3).toFloat() * amp * 0.5f
                val y = surfaceY + wave + across * tilt * canH * 0.45f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            c.drawPath(path, p)
            p.style = Paint.Style.FILL
            c.restore()
        }

        // Bold, solid red can outline.
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = stroke
        p.color = 0xFFFF2A1A.toInt()
        c.drawPath(body, p)

        // Handle: a rounded loop on the top-left.
        val hl = canL + canW * 0.12f
        val hr = canL + canW * 0.6f
        c.drawRoundRect(hl, areaT + stroke / 2, hr, bodyT + stroke, handleH * 0.5f, handleH * 0.5f, p)
        p.shader = null

        // Spout and cap on the top-right.
        p.style = Paint.Style.FILL
        p.color = 0xFFD7261E.toInt()
        val sl = canL + canW * 0.7f
        val sr = canL + canW * 0.88f
        path.reset()
        path.moveTo(sl, bodyT + stroke / 2)
        path.lineTo(sl + (sr - sl) * 0.2f, areaT + handleH * 0.25f)
        path.lineTo(sr, areaT + handleH * 0.25f)
        path.lineTo(sr, bodyT + stroke / 2)
        path.close()
        c.drawPath(path, p)
        p.color = 0xFF2A2F36.toInt()
        c.drawRoundRect(sl + (sr - sl) * 0.12f, areaT, sr + stroke * 0.3f, areaT + handleH * 0.35f, stroke, stroke, p)

        // Readout.
        val tx = canR + (w - canR) / 2
        text.setShadowLayer(h * 0.03f, 0f, 0f, 0xCC000000.toInt())
        val since = sinceLight
        val room = (w - canR) * 0.92f
        if (m != null && l != null && since != null) {
            // Fuel light is on: miles driven since then becomes the big number, in amber.
            val num = if (since < 10f) String.format(java.util.Locale.UK, "%.1f", since)
                      else String.format(java.util.Locale.UK, "%.0f", since)
            text.color = 0xFFFFB020.toInt()
            text.textSize = h * 0.34f
            val nw = text.measureText(num)
            if (nw > room) text.textSize *= room / nw
            c.drawText(num, tx, h * 0.48f, text)
            text.color = Look.TEXT_LABEL
            text.textSize = h * 0.13f
            val lab = "since light"
            val lw = text.measureText(lab)
            if (lw > room) text.textSize *= room / lw
            c.drawText(lab, tx, h * 0.64f, text)
            text.color = if (low) GaugeView.RED else Color.WHITE
            text.textSize = h * 0.15f
            val rs = "$m mi left"
            val rw = text.measureText(rs)
            if (rw > room) text.textSize *= room / rw
            c.drawText(rs, tx, h * 0.86f, text)
        } else if (m != null && l != null) {
            text.color = if (low) GaugeView.RED else Color.WHITE
            text.textSize = h * 0.34f
            c.drawText("$m", tx, h * 0.48f, text)
            text.textSize = h * 0.13f
            text.color = Look.TEXT_LABEL
            c.drawText("miles", tx, h * 0.64f, text)
            text.color = if (low) GaugeView.RED else Color.WHITE
            text.textSize = h * 0.15f
            c.drawText(String.format(java.util.Locale.UK, "%.1f L", l), tx, h * 0.86f, text)
        } else {
            text.color = Look.TEXT_LABEL
            text.textSize = h * 0.14f
            c.drawText("tap", tx, h * 0.45f, text)
            c.drawText("to set", tx, h * 0.62f, text)
        }
        text.clearShadowLayer()

        // Keep animating while visible (ripples never fully stop, like a real tank on the move).
        postInvalidateDelayed(33)
    }

    private fun cos(a: Double) = kotlin.math.cos(a)
}
