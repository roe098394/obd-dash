package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The main rev counter: glowing blue face, chrome bezel, white ticks and a glowing needle that
 * glides between readings, with the exact value in big digits in the middle.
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

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        val r = size / 2f * 0.9f

        // Needle smoothing.
        val target = value
        var s = shown
        if (target != null && s != null) {
            s += (target - s) * 0.25f
            if (abs(target - s) < max * 0.002f) s = target
            shown = s
            if (s != target) postInvalidateOnAnimation()
        }
        val hot = (target ?: 0f) >= redFrom

        // Outer glow.
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(cx, cy, r * 1.12f,
            intArrayOf(0x0035C4FF, 0x6635C4FF, 0x0035C4FF), floatArrayOf(0.78f, 0.9f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 1.12f, p)

        // Chrome bezel.
        p.shader = SweepGradient(cx, cy,
            intArrayOf(0xFFE8EEF5.toInt(), 0xFF6E7987.toInt(), 0xFFFFFFFF.toInt(), 0xFF56606C.toInt(),
                0xFFDDE4EC.toInt(), 0xFF6E7987.toInt(), 0xFFE8EEF5.toInt()), null)
        c.drawCircle(cx, cy, r, p)

        // Blue face, lighter in the middle like brushed metal under a light.
        val face = r * 0.93f
        p.shader = RadialGradient(cx, cy - face * 0.15f, face * 1.05f,
            intArrayOf(0xFF7FA6DE.toInt(), 0xFF2F5296.toInt(), 0xFF142650.toInt(), 0xFF0A1430.toInt()),
            floatArrayOf(0f, 0.35f, 0.75f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, face, p)
        // Soft shine across the top.
        p.shader = RadialGradient(cx, cy - face * 0.55f, face * 0.6f,
            0x44FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, face, p)
        p.shader = null

        // Red zone glow inside the rim.
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.BUTT
        val bandR = face - size * 0.03f
        oval.set(cx - bandR, cy - bandR, cx + bandR, cy + bandR)
        val redStart = 135f + 270f * (redFrom / max)
        p.strokeWidth = size * 0.035f
        p.color = 0x99FF4D4D.toInt()
        c.drawArc(oval, redStart, 405f - redStart, false, p)

        // Lit track showing the current revs.
        if (s != null && s > 0f) {
            p.color = if (hot) 0xCCFF4D4D.toInt() else 0x9935C4FF.toInt()
            c.drawArc(oval, 135f, 270f * (s / max).coerceIn(0f, 1f), false, p)
        }

        // Ticks and numbers.
        val tickOuter = bandR - size * 0.03f
        p.strokeCap = Paint.Cap.ROUND
        var t = 0f
        while (t <= max + 0.01f) {
            val major = abs((t / majorStep) - (t / majorStep).roundToInt()) < 0.01f
            val a = angleFor(t)
            val len = if (major) size * 0.08f else size * 0.04f
            p.strokeWidth = if (major) size * 0.016f else size * 0.008f
            p.color = if (t >= redFrom) 0xFFFF6B6B.toInt() else if (major) Color.WHITE else 0xAAFFFFFF.toInt()
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            c.drawLine(cx + ca * tickOuter, cy + sa * tickOuter,
                cx + ca * (tickOuter - len), cy + sa * (tickOuter - len), p)
            if (major) {
                val lr = tickOuter - len - size * 0.07f
                text.textSize = size * 0.085f
                text.color = if (t >= redFrom) 0xFFFF6B6B.toInt() else Color.WHITE
                c.drawText((t / labelDivide).roundToInt().toString(), cx + ca * lr, cy + sa * lr + text.textSize * 0.35f, text)
            }
            t += minorStep
        }

        // Needle: soft blue glow underneath, white on top.
        if (s != null) {
            val a = angleFor(s)
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            val tip = tickOuter - size * 0.02f
            p.color = 0x6635C4FF
            p.strokeWidth = size * 0.05f
            c.drawLine(cx, cy, cx + ca * tip, cy + sa * tip, p)
            p.color = 0xFFF2F6FF.toInt()
            p.strokeWidth = size * 0.02f
            c.drawLine(cx, cy, cx + ca * tip, cy + sa * tip, p)
        }

        // Big readout in the middle, over the needle.
        text.setShadowLayer(size * 0.02f, 0f, 0f, 0xCC000000.toInt())
        text.color = if (hot) 0xFFFF6B6B.toInt() else Color.WHITE
        text.textSize = size * 0.15f
        c.drawText(target?.roundToInt()?.toString() ?: "--", cx, cy + size * 0.05f, text)
        text.color = 0xFFDCE6F5.toInt()
        text.textSize = size * 0.07f
        c.drawText(label, cx, cy + size * 0.13f, text)
        text.color = 0xAADCE6F5.toInt()
        text.textSize = size * 0.04f
        c.drawText(unit, cx, cy + size * 0.19f, text)
        text.clearShadowLayer()
    }

    companion object {
        val RED = 0xFFFF4D4D.toInt()
        val GREY = 0xFF9AA4B2.toInt()
    }
}
