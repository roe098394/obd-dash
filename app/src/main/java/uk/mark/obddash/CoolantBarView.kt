package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/** Coolant temperature as a big number with a blue → red bar under it (0–120 °C). */
class CoolantBarView(context: Context) : View(context) {

    var value: Float? = null
        set(v) {
            field = v
            if (v == null) shown = null else if (shown == null) shown = 0f
            postInvalidateOnAnimation()
        }
    private var shown: Float? = null

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val bar = RectF()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val target = value
        var s = shown
        if (target != null && s != null) {
            s += (target - s) * 0.15f
            if (abs(target - s) < 0.3f) s = target
            shown = s
            if (s != target) postInvalidateOnAnimation()
        }
        val hot = (target ?: 0f) >= HOT

        val padX = w * 0.1f
        bar.set(padX, h * 0.5f, w - padX, h * 0.5f + h * 0.075f)
        val rad = bar.height() / 2

        // Red glow behind the hot end of the bar.
        p.shader = RadialGradient(bar.right, bar.centerY(), w * 0.3f,
            if (hot) 0x88FF3B3B.toInt() else 0x44FF3B3B, 0x00FF3B3B, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p)

        // Big number with a small °C after it.
        val num = target?.roundToInt()?.toString() ?: "--"
        text.setShadowLayer(h * 0.02f, 0f, 0f, 0xCC000000.toInt())
        text.textAlign = Paint.Align.LEFT
        text.textSize = h * 0.2f
        val numW = text.measureText(num)
        text.textSize = h * 0.085f
        val degW = text.measureText("°C")
        val left = w / 2 - (numW + degW * 1.05f) / 2
        text.color = if (hot) GaugeView.RED else Color.WHITE
        text.textSize = h * 0.2f
        c.drawText(num, left, h * 0.4f, text)
        text.textSize = h * 0.085f
        c.drawText("°C", left + numW + degW * 0.05f, h * 0.4f, text)
        text.clearShadowLayer()

        // Bar: chrome-edged track, then the coloured fill up to the temperature.
        p.shader = LinearGradient(0f, bar.top, 0f, bar.bottom, 0xFF8F98A3.toInt(), 0xFF2A3038.toInt(), Shader.TileMode.CLAMP)
        c.drawRoundRect(bar.left - 2, bar.top - 2, bar.right + 2, bar.bottom + 2, rad + 2, rad + 2, p)
        p.shader = null
        p.color = 0xFF0C0F13.toInt()
        c.drawRoundRect(bar, rad, rad, p)
        if (s != null && s > 0f) {
            val frac = (s / MAX).coerceIn(0f, 1f)
            p.shader = LinearGradient(bar.left, 0f, bar.right, 0f,
                intArrayOf(0xFF35C4FF.toInt(), 0xFF8E9BB2.toInt(), 0xFFFF4D4D.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            c.drawRoundRect(bar.left, bar.top, bar.left + bar.width() * frac, bar.bottom, rad, rad, p)
            p.shader = null
        }

        // Scale ends and label.
        text.textSize = h * 0.07f
        text.textAlign = Paint.Align.LEFT
        text.color = 0xFF35C4FF.toInt()
        c.drawText("0°C", bar.left, bar.bottom + h * 0.1f, text)
        text.textAlign = Paint.Align.RIGHT
        text.color = 0xFFFF4D4D.toInt()
        c.drawText("${MAX.toInt()}°C", bar.right, bar.bottom + h * 0.1f, text)
        text.textAlign = Paint.Align.CENTER
        text.color = Look.TEXT_LABEL
        text.textSize = h * 0.065f
        c.drawText("COOLANT", w / 2, bar.bottom + h * 0.22f, text)
    }

    companion object {
        const val MAX = 120f
        const val HOT = 105f
    }
}
