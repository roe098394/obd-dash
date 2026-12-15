package uk.mark.obddash

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.ImageDecoder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Rusty on the dash: Mark's mechanic sitting on his workbench, cut out of a green-screen clip so
 * he sits right in the garage background. Shown as transparent animated WebP clips, with a
 * coloured glow on the floor under the bench (green listening, amber/red warnings), a speech
 * bubble for what he says and a small status line.
 */
class RustyView(context: Context) : FrameLayout(context) {

    /** Clips not made yet fall back to the idle one. */
    enum class Clip(val res: Int) {
        IDLE(R.raw.rusty_idle),
        LISTENING(R.raw.rusty_listening),
        TALKING(R.raw.rusty_talking),
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private val glow = View(context)
    private val image = ImageView(context)
    private val bubble = TextView(context)
    private val status = TextView(context)
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private val cache = HashMap<Int, Drawable>()
    private var currentRes = 0

    init {
        clipChildren = false
        glow.visibility = INVISIBLE
        addView(glow, LayoutParams(0, 0, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        image.scaleType = ImageView.ScaleType.FIT_END
        // Rusty's picture/animation is switched off: the spot stays tappable (tap = talk to him,
        // hold = his settings), and his speech bubble, status line and coloured glow still show.
        if (!SHOW_RUSTY) image.visibility = GONE
        addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        bubble.apply {
            setTextColor(0xFF111111.toInt())
            textSize = 17f
            maxLines = 3
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = GradientDrawable().apply {
                setColor(0xF2F2F6FF.toInt())
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(2f), 0xFF1A1A1A.toInt())
            }
            visibility = GONE
        }
        addView(bubble, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12f), dp(6f), dp(12f), 0) })

        status.apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = dp(10f).toFloat()
            }
            visibility = GONE
        }
        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(8f), 0, dp(8f), dp(4f)) })

        play(Clip.IDLE)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        post {
            // Glow sits on the floor under the bench: roughly the drawn width, a flat oval.
            val shown = minOf(w.toFloat(), h * IMAGE_ASPECT)
            val gw = (shown * 0.95f).toInt()
            val gh = (h * 0.16f).toInt()
            glow.layoutParams = LayoutParams(gw, gh, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = -gh / 3 }
            bubble.maxWidth = (w * 0.8f).toInt()
            status.maxWidth = (w * 0.9f).toInt()
            image.scaleType = ImageView.ScaleType.FIT_END
            // FIT_END puts him bottom-right; centre him horizontally instead.
            image.layoutParams = LayoutParams(shown.toInt(), LayoutParams.MATCH_PARENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            requestLayout()
        }
    }

    /** Switch to another clip (does nothing if it's already showing). */
    fun play(c: Clip) {
        if (c.res == currentRes) return
        currentRes = c.res
        if (!SHOW_RUSTY) return   // nothing to draw (saves decoding and animating the clips)
        cache[c.res]?.let { show(it); return }
        val res = c.res
        loader.execute {
            val d: Drawable? = try {
                if (Build.VERSION.SDK_INT >= 28)
                    ImageDecoder.decodeDrawable(ImageDecoder.createSource(resources, res))
                else null
            } catch (_: Exception) { null }
            main.post {
                if (d != null) cache[res] = d
                if (currentRes == res && d != null) show(d)
            }
        }
    }

    private fun show(d: Drawable) {
        (image.drawable as? Animatable)?.stop()
        image.setImageDrawable(d)
        if (d is Animatable && !saver) d.start()
    }

    /** Battery saver: Rusty stands still (animating him costs the phone real power). */
    var saver = false
        set(v) {
            if (field == v) return
            field = v
            (image.drawable as? Animatable)?.let { if (v) it.stop() else it.start() }
        }

    /** Coloured glow on the floor under him (green listening, amber/red warnings), or none. */
    fun setRing(color: Int?) {
        if (color == null) { glow.visibility = INVISIBLE; return }
        glow.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = maxOf(glow.width, dp(120f)) / 2f
            colors = intArrayOf((color and 0x00FFFFFF) or 0xAA000000.toInt(), color and 0x00FFFFFF)
        }
        glow.visibility = VISIBLE
    }

    /** What Rusty says, in a speech bubble for a few seconds (longer for longer lines). */
    fun say(text: String?) {
        main.removeCallbacks(hideBubble)
        if (text.isNullOrBlank()) { bubble.visibility = GONE; return }
        bubble.text = text
        bubble.visibility = VISIBLE
        main.postDelayed(hideBubble, (3000L + text.length * 70L).coerceAtMost(15_000L))
    }

    private val hideBubble = Runnable { bubble.visibility = GONE }

    /** Small status line along the bottom ("Listening…", errors), or clear it. */
    fun status(text: String?) {
        main.removeCallbacks(hideStatus)
        if (text.isNullOrBlank()) { status.visibility = GONE; return }
        status.text = text
        status.visibility = VISIBLE
        main.postDelayed(hideStatus, 8000)
    }

    private val hideStatus = Runnable { status.visibility = GONE }

    /** A bit darker after dark so he doesn't glare at night. */
    fun setNight(night: Boolean) {
        if (night) image.setColorFilter(PorterDuffColorFilter(0x55000000, PorterDuff.Mode.SRC_ATOP))
        else image.clearColorFilter()
    }

    companion object {
        /** Mark asked for Rusty's animation to be taken off the dash. Set true to bring him back. */
        const val SHOW_RUSTY = false
        /** Width / height of the Rusty clips. */
        private const val IMAGE_ASPECT = 491f / 400f
    }
}
