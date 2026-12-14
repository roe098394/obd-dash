package uk.mark.obddash

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** Shared look: carbon-fibre background and bevelled metal panels. */
object Look {
    val TEXT_LABEL = 0xFFC9D1DB.toInt()
    val GREEN = 0xFF4CD964.toInt()
    val AMBER = 0xFFFFB020.toInt()
    val RED = 0xFFFF3B3B.toInt()
    val OFF = 0xFF59616C.toInt()
}

/** Dark carbon-fibre weave with a blue glow on the left and a red glow in the middle. */
class CarbonDrawable(private val density: Float) : Drawable() {
    private val weave = Paint()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        // One 2x2 weave cell, scaled up: two shades in a checker, each with a light→dark sheen.
        val cell = (6 * density).toInt().coerceAtLeast(4)
        val bmp = Bitmap.createBitmap(cell * 2, cell * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        for (i in 0..1) for (j in 0..1) {
            val horizontal = (i + j) % 2 == 0
            val x0 = (i * cell).toFloat()
            val y0 = (j * cell).toFloat()
            p.shader = if (horizontal)
                LinearGradient(x0, y0, x0, y0 + cell, 0xFF1D2128.toInt(), 0xFF101318.toInt(), Shader.TileMode.CLAMP)
            else
                LinearGradient(x0, y0, x0 + cell, y0, 0xFF181B21.toInt(), 0xFF0C0E12.toInt(), Shader.TileMode.CLAMP)
            c.drawRect(x0, y0, x0 + cell, y0 + cell, p)
        }
        weave.shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawRect(b, weave)
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        glow.shader = RadialGradient(w * 0.2f, h * 0.45f, h * 0.75f,
            0x5535C4FF, 0x0035C4FF, Shader.TileMode.CLAMP)
        canvas.drawRect(b, glow)
        glow.shader = RadialGradient(w * 0.42f, h * 0.2f, h * 0.45f,
            0x33FF3B3B, 0x00FF3B3B, Shader.TileMode.CLAMP)
        canvas.drawRect(b, glow)
        glow.shader = RadialGradient(w * 0.6f, h * 0.55f, h * 0.5f,
            0x33FF3B3B, 0x00FF3B3B, Shader.TileMode.CLAMP)
        canvas.drawRect(b, glow)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/**
 * A bevelled metal panel: bright chrome edge at the top-left fading to dark at the bottom-right,
 * dark brushed inside. Optional coloured indicator line along the bottom (for buttons).
 */
class BevelDrawable(private val density: Float, indicator: Int? = null) : Drawable() {
    var indicator: Int? = indicator
        set(v) { field = v; invalidateSelf() }
    var pressed = false
        set(v) { field = v; invalidateSelf() }
    /** Optional picture drawn as big as fits in the middle, above the indicator line. */
    var icon: Drawable? = null
        set(v) { field = v; invalidateSelf() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val rad = 5 * density
        val frame = 2.5f * density
        r.set(b.left + 0.5f, b.top + 0.5f, b.right - 0.5f, b.bottom - 0.5f)

        // Chrome frame.
        p.shader = LinearGradient(r.left, r.top, r.right, r.bottom,
            intArrayOf(0xFFB8C0CA.toInt(), 0xFF5D6570.toInt(), 0xFF2A3038.toInt(), 0xFF8F98A3.toInt()),
            floatArrayOf(0f, 0.35f, 0.7f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(r, rad, rad, p)

        // Dark inside, a touch lighter at the top.
        r.inset(frame, frame)
        val top = if (pressed) 0xFF1A1E24.toInt() else 0xFF2A313B.toInt()
        val bottom = if (pressed) 0xFF0C0F13.toInt() else 0xFF11151B.toInt()
        p.shader = LinearGradient(0f, r.top, 0f, r.bottom, top, bottom, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(r, rad * 0.7f, rad * 0.7f, p)

        // Thin highlight just inside the top edge.
        p.shader = null
        p.color = 0x22FFFFFF
        canvas.drawRect(r.left + rad, r.top, r.right - rad, r.top + density, p)

        indicator?.let { col ->
            val lw = r.width() * 0.32f
            val cx = r.centerX()
            val y = r.bottom - 5 * density
            p.color = col
            canvas.drawRoundRect(cx - lw / 2, y, cx + lw / 2, y + 2.5f * density, density, density, p)
        }

        icon?.let { ic ->
            val pad = 4 * density
            val bottom = r.bottom - (if (indicator != null) 8 * density else pad)
            val size = minOf(r.width() - 2 * pad, bottom - r.top - pad)
            if (size > 0) {
                val cx = r.centerX()
                val cy = (r.top + pad + bottom) / 2f
                ic.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
                ic.draw(canvas)
            }
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Wi-Fi symbol: a dot with three arcs fanning up from it. */
class WifiIconDrawable(private val density: Float) : Drawable() {
    var color: Int = 0xFFFFFFFF.toInt()
        set(value) { field = value; invalidateSelf() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun getIntrinsicWidth() = (26 * density).toInt()
    override fun getIntrinsicHeight() = (22 * density).toInt()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val cx = b.left + w / 2f
        val cy = b.top + h * 0.92f          // fan point near the bottom
        val stroke = w * 0.10f
        arc.strokeWidth = stroke
        arc.color = color
        dot.color = color
        canvas.drawCircle(cx, cy - stroke * 0.5f, stroke * 0.85f, dot)
        val maxR = (h * 0.92f - stroke / 2f).coerceAtMost(w / 2f / 0.72f)
        for (i in 1..3) {
            val r = maxR * i / 3f
            val oval = RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval, 225f, 90f, false, arc)
        }
    }

    override fun setAlpha(alpha: Int) { arc.alpha = alpha; dot.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { arc.colorFilter = colorFilter; dot.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** A big pink ribbon bow (Laura's button) – drawn, so it looks the same on any phone. */
class PinkBowDrawable : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val tailL = Path().apply { moveTo(45f, 54f); lineTo(30f, 93f); lineTo(37f, 88f); lineTo(42f, 95f); lineTo(53f, 58f); close() }
    private val tailR = Path().apply { moveTo(55f, 54f); lineTo(70f, 93f); lineTo(63f, 88f); lineTo(58f, 95f); lineTo(47f, 58f); close() }
    private val loopL = Path().apply { moveTo(44f, 42f); cubicTo(30f, 22f, 10f, 14f, 5f, 26f); cubicTo(1f, 37f, 6f, 58f, 18f, 62f); cubicTo(28f, 65f, 38f, 58f, 44f, 54f); close() }
    private val loopR = Path().apply { moveTo(56f, 42f); cubicTo(70f, 22f, 90f, 14f, 95f, 26f); cubicTo(99f, 37f, 94f, 58f, 82f, 62f); cubicTo(72f, 65f, 62f, 58f, 56f, 54f); close() }
    private val foldL = Path().apply { moveTo(44f, 46f); cubicTo(34f, 38f, 22f, 34f, 16f, 40f); cubicTo(22f, 42f, 32f, 46f, 42f, 52f); close() }
    private val foldR = Path().apply { moveTo(56f, 46f); cubicTo(66f, 38f, 78f, 34f, 84f, 40f); cubicTo(78f, 42f, 68f, 46f, 58f, 52f); close() }
    private val shineL = Path().apply { moveTo(12f, 28f); cubicTo(16f, 22f, 24f, 22f, 30f, 27f) }
    private val shineR = Path().apply { moveTo(70f, 27f); cubicTo(76f, 22f, 84f, 22f, 88f, 28f) }
    private val knot = RectF(41f, 38f, 59f, 59f)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val k = minOf(b.width(), b.height()) / 100f
        if (k <= 0f) return
        canvas.save()
        canvas.translate(b.exactCenterX() - 50f * k, b.exactCenterY() - 50f * k)
        canvas.scale(k, k)
        line.color = 0xFFA8205A.toInt(); line.strokeWidth = 1.6f

        fill.shader = LinearGradient(0f, 54f, 0f, 95f, 0xFFF0559C.toInt(), 0xFFD93A82.toInt(), Shader.TileMode.CLAMP)
        for (t in arrayOf(tailL, tailR)) { canvas.drawPath(t, fill); canvas.drawPath(t, line) }
        fill.shader = LinearGradient(0f, 18f, 0f, 64f, 0xFFFFA6D2.toInt(), 0xFFF0559C.toInt(), Shader.TileMode.CLAMP)
        for (l in arrayOf(loopL, loopR)) { canvas.drawPath(l, fill); canvas.drawPath(l, line) }
        fill.shader = null
        fill.color = 0xCCD93A82.toInt()
        canvas.drawPath(foldL, fill); canvas.drawPath(foldR, fill)

        val shine = Paint(line).apply { color = 0xE6FFE0EF.toInt(); strokeWidth = 2.5f }
        canvas.drawPath(shineL, shine); canvas.drawPath(shineR, shine)

        fill.color = 0xFFF25CA2.toInt()
        canvas.drawRoundRect(knot, 6f, 6f, fill)
        canvas.drawRoundRect(knot, 6f, 6f, line)
        shine.color = 0xFFFFD0E6.toInt(); shine.strokeWidth = 2.2f
        canvas.drawLine(45f, 42f, 52f, 42f, shine)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
