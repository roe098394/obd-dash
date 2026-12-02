package uk.mark.obddash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/** A round 270° gauge with a big number in the middle. */
class GaugeView(
    context: Context,
    private val label: String,
    private val unit: String,
    private val max: Float,
    private val redFrom: Float,
    private val divideShownBy: Int = 1,
) : View(context) {

    var value: Float? = null
        set(v) {
            field = v
            invalidate()
        }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val oval = RectF()

    override fun onDraw(c: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val stroke = size * 0.07f
        val r = size / 2f - stroke
        val cx = width / 2f
        val cy = height / 2f
        oval.set(cx - r, cy - r, cx + r, cy + r)

        arcPaint.strokeWidth = stroke
        arcPaint.color = TRACK
        c.drawArc(oval, 135f, 270f, false, arcPaint)

        val v = value
        if (v != null) {
            val frac = (v / max).coerceIn(0f, 1f)
            arcPaint.color = if (v >= redFrom) RED else BLUE
            if (frac > 0f) c.drawArc(oval, 135f, 270f * frac, false, arcPaint)
        }

        textPaint.color = Color.WHITE
        textPaint.textSize = size * 0.30f
        val shown = v?.let { (it / divideShownBy).roundToInt().toString() } ?: "--"
        c.drawText(shown, cx, cy + size * 0.10f, textPaint)

        textPaint.color = GREY
        textPaint.textSize = size * 0.09f
        c.drawText(unit, cx, cy + size * 0.23f, textPaint)
        textPaint.textSize = size * 0.08f
        c.drawText(label, cx, cy + r * 0.92f, textPaint)
    }

    companion object {
        val TRACK = 0xFF2A2F36.toInt()
        val BLUE = 0xFF35C4FF.toInt()
        val RED = 0xFFFF4D4D.toInt()
        val GREY = 0xFF9AA4B2.toInt()
    }
}
