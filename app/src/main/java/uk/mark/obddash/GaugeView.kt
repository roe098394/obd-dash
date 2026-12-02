package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A round 270° dial with tick marks, numbers, a red zone and a needle that glides
 * smoothly between readings. The exact value is also shown as digits.
 *
 * @param minorStep gap between small ticks (in the gauge's units)
 * @param majorStep gap between numbered ticks
 * @param labelDivide numbers on the dial are divided by this (rev counter shows 1–7 for ×1000)
 */
class GaugeView(
    context: Context,
    private val label: String,
    private val unit: String,
    private val max: Float,
    private val redFrom: Float,
    private val minorStep: Float,
    private val majorStep: Float,
    private val labelDivide: Float = 1f,
) : View(context) {

    /** Latest reading. Set to null when there's no data. */
    var value: Float? = null
        set(v) {
            field = v
            if (v == null) shown = null else if (shown == null) shown = 0f
            postInvalidateOnAnimation()
        }

    // Where the needle is currently drawn; it chases `value` a bit each frame.
    private var shown: Float? = null

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        color = NEEDLE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val oval = RectF()

    private fun angleFor(v: Float): Double =
        Math.toRadians((135f + 270f * (v / max).coerceIn(0f, 1f)).toDouble())

    override fun onDraw(c: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f * 0.94f

        // Move the needle towards the real value (smooth, but quick enough for revs).
        val target = value
        var s = shown
        if (target != null && s != null) {
            s += (target - s) * 0.25f
            if (abs(target - s) < max * 0.002f) s = target
            shown = s
            if (s != target) postInvalidateOnAnimation()
        }

        // Dark face.
        arcPaint.style = Paint.Style.FILL
        arcPaint.color = FACE
        c.drawCircle(cx, cy, r, arcPaint)
        arcPaint.style = Paint.Style.STROKE

        // Red zone band round the outside.
        val bandW = size * 0.035f
        val bandR = r - bandW
        oval.set(cx - bandR, cy - bandR, cx + bandR, cy + bandR)
        arcPaint.strokeWidth = bandW
        arcPaint.strokeCap = Paint.Cap.BUTT
        val redStart = 135f + 270f * (redFrom / max)
        arcPaint.color = RED
        c.drawArc(oval, redStart, 405f - redStart, false, arcPaint)

        // Lit arc showing the current value.
        if (s != null && s > 0f) {
            arcPaint.color = if ((target ?: 0f) >= redFrom) RED else BLUE
            arcPaint.alpha = 140
            c.drawArc(oval, 135f, 270f * (s / max).coerceIn(0f, 1f), false, arcPaint)
            arcPaint.alpha = 255
        }

        // Ticks and numbers.
        val tickOuter = bandR - bandW * 0.8f
        var t = 0f
        while (t <= max + 0.01f) {
            val major = abs((t / majorStep) - (t / majorStep).roundToInt()) < 0.01f
            val a = angleFor(t)
            val len = if (major) size * 0.075f else size * 0.04f
            tickPaint.strokeWidth = if (major) size * 0.014f else size * 0.007f
            tickPaint.color = if (t >= redFrom) RED else if (major) Color.WHITE else GREY
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            c.drawLine(cx + ca * tickOuter, cy + sa * tickOuter,
                cx + ca * (tickOuter - len), cy + sa * (tickOuter - len), tickPaint)
            if (major) {
                val lr = tickOuter - len - size * 0.065f
                textPaint.textSize = size * 0.075f
                textPaint.color = if (t >= redFrom) RED else Color.WHITE
                val txt = (t / labelDivide).roundToInt().toString()
                c.drawText(txt, cx + ca * lr, cy + sa * lr + textPaint.textSize * 0.35f, textPaint)
            }
            t += minorStep
        }

        // Unit / scale label under the centre.
        textPaint.color = GREY
        textPaint.textSize = size * 0.06f
        c.drawText(unit, cx, cy - size * 0.13f, textPaint)

        // Digital readout in the lower gap.
        textPaint.color = if ((target ?: 0f) >= redFrom) RED else Color.WHITE
        textPaint.textSize = size * 0.14f
        c.drawText(target?.roundToInt()?.toString() ?: "--", cx, cy + r * 0.62f, textPaint)
        textPaint.color = GREY
        textPaint.textSize = size * 0.055f
        c.drawText(label, cx, cy + r * 0.80f, textPaint)

        // Needle.
        if (s != null) {
            val a = angleFor(s)
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            needlePaint.strokeWidth = size * 0.022f
            c.drawLine(cx - ca * size * 0.06f, cy - sa * size * 0.06f,
                cx + ca * (tickOuter - size * 0.02f), cy + sa * (tickOuter - size * 0.02f), needlePaint)
        }
        arcPaint.style = Paint.Style.FILL
        arcPaint.color = HUB
        c.drawCircle(cx, cy, size * 0.045f, arcPaint)
    }

    companion object {
        val FACE = 0xFF14181E.toInt()
        val HUB = 0xFF2A2F36.toInt()
        val BLUE = 0xFF35C4FF.toInt()
        val RED = 0xFFFF4D4D.toInt()
        val GREY = 0xFF9AA4B2.toInt()
        val NEEDLE = 0xFFFF7A1A.toInt()
    }
}
