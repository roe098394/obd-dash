package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/**
 * The companion's face: two big glowing rounded-square eyes that blink, glance about,
 * and change with what it's doing.
 *
 *  - IDLE: calm cyan, slow blinks, the odd look around
 *  - LISTENING: green, wide open
 *  - THINKING: purple, looking up and to the side
 *  - TALKING: cyan, bouncing gently in time
 *  - Warnings tint the eyes amber or red whatever it's doing.
 */
class EyesView(context: Context) : View(context) {

    enum class Mood { IDLE, LISTENING, THINKING, TALKING, SLEEPING }

    var mood = Mood.IDLE
        set(v) { field = v; invalidate() }

    /** 0 = fine, 1 = amber, 2 = red (from CarState.warnLevel). */
    var warn = 0
        set(v) { field = v; invalidate() }

    private val eye = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    private var nextBlink = SystemClock.uptimeMillis() + 2500
    private var blinkStart = 0L
    private var lookX = 0f
    private var lookY = 0f
    private var targetX = 0f
    private var targetY = 0f
    private var nextLook = SystemClock.uptimeMillis() + 3000

    private fun colour(): Int = when {
        warn >= 2 -> RED
        warn == 1 && mood != Mood.LISTENING -> AMBER
        mood == Mood.LISTENING -> GREEN
        mood == Mood.THINKING -> PURPLE
        else -> CYAN
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        // Where to look.
        when (mood) {
            Mood.THINKING -> { targetX = 0.45f; targetY = -0.45f }
            Mood.LISTENING, Mood.TALKING -> { targetX = 0f; targetY = 0f }
            else -> if (now > nextLook) {
                val roll = Math.random()
                targetX = if (roll < 0.5) 0f else ((Math.random() * 2 - 1) * 0.6).toFloat()
                targetY = if (roll < 0.5) 0f else ((Math.random() * 2 - 1) * 0.3).toFloat()
                nextLook = now + 1500 + (Math.random() * 4000).toLong()
            }
        }
        lookX += (targetX - lookX) * 0.15f
        lookY += (targetY - lookY) * 0.15f

        // Blinks.
        if (mood != Mood.SLEEPING && now > nextBlink && blinkStart == 0L) blinkStart = now
        var open = 1f
        if (blinkStart != 0L) {
            val t = (now - blinkStart) / 160f
            open = if (t < 1f) abs(1f - t * 2f).coerceAtLeast(0.06f) else 1f
            if (t >= 1f) {
                blinkStart = 0L
                nextBlink = now + 2000 + (Math.random() * 4000).toLong()
            }
        }
        if (mood == Mood.SLEEPING) open = 0.08f
        if (mood == Mood.LISTENING) open = (open * 1.08f)

        // Talking: a gentle bounce.
        val bounce = if (mood == Mood.TALKING) (sin(now / 90.0) * 0.06).toFloat() else 0f

        val eyeW = (w * 0.24f).coerceAtMost(h * 0.62f)
        val eyeH = eyeW * 1.15f
        val gap = eyeW * 0.55f
        val cy = h * 0.5f + lookY * eyeH * 0.25f
        val shiftX = lookX * eyeW * 0.35f
        val col = colour()

        for (side in listOf(-1, 1)) {
            val cx = w / 2f + side * (gap / 2f + eyeW / 2f) + shiftX
            val ew = eyeW * (1f + bounce * 0.5f)
            val eh = eyeH * open * (1f - bounce)
            // Soft glow behind.
            glow.shader = RadialGradient(cx, cy, eyeW * 1.1f,
                (col and 0x00FFFFFF) or 0x55000000, col and 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, eyeW * 1.1f, glow)
            r.set(cx - ew / 2f, cy - eh / 2f, cx + ew / 2f, cy + eh / 2f)
            eye.color = col
            val rad = (ew.coerceAtMost(eh)) * 0.32f
            canvas.drawRoundRect(r, rad, rad, eye)
            // Little highlight so they look alive.
            if (open > 0.4f) {
                eye.color = 0x66FFFFFF
                canvas.drawCircle(cx - ew * 0.2f, cy - eh * 0.22f, ew * 0.09f, eye)
            }
        }
        postInvalidateOnAnimation()
    }

    companion object {
        val CYAN = 0xFF35C4FF.toInt()
        val GREEN = 0xFF4CD964.toInt()
        val PURPLE = 0xFFB07CFF.toInt()
        val AMBER = 0xFFFFB020.toInt()
        val RED = 0xFFFF3B3B.toInt()
    }
}
