package uk.mark.obddash

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Rusty on the dash: Mark's animated mechanic (clips made in Gemini) playing in a rounded panel
 * where the rev dial used to be, with a glowing ring for listening / warnings, a speech bubble for
 * what he says, and a small status line.
 */
class RustyView(context: Context) : FrameLayout(context) {

    enum class Clip(val res: Int) {
        IDLE(R.raw.rusty_idle),
        LISTENING(R.raw.rusty_listening),
        TALKING(R.raw.rusty_talking),
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private val dial = FrameLayout(context)
    /** Mark's Gemini-drawn bolted metal bezel, laid over the clip (transparent middle). */
    private val bezel = android.widget.ImageView(context).apply { setImageResource(R.drawable.rusty_bezel) }
    private val video = TextureView(context)
    private val ring = View(context)
    private val shade = View(context)
    private val bubble = TextView(context)
    private val status = TextView(context)
    private val main = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var clip = Clip.IDLE
    private var videoW = 854
    private var videoH = 480

    init {
        // A round dial, like the gauges: the clip plays inside a circle with a bezel ring.
        dial.setBackgroundColor(0xFFFEFEFE.toInt())   // matches the clips' paper-white background
        dial.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        dial.clipToOutline = true
        dial.addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        shade.setBackgroundColor(Color.BLACK)
        shade.alpha = 0f
        dial.addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(dial, LayoutParams(0, 0, Gravity.CENTER))
        addView(ring, LayoutParams(0, 0, Gravity.CENTER))
        addView(bezel, LayoutParams(0, 0, Gravity.CENTER))

        bubble.apply {
            setTextColor(0xFF111111.toInt())
            textSize = 17f
            maxLines = 3
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = GradientDrawable().apply {
                setColor(0xF2F2F6FF.toInt())
                cornerRadius = dp(16f).toFloat()
            }
            visibility = GONE
        }
        addView(bubble, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12f), dp(10f), dp(12f), 0) })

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
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(8f), 0, dp(8f), dp(8f)) })

        setRing(null)

        video.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                start(clip, force = true)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fit()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                release()
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = minOf(w, h) - dp(4f)
        if (size <= 0) return
        // The bezel's window is ~74% of its width; the clip sits just under its inner edge.
        val inner = (size * 0.75f).toInt()
        post {
            bezel.layoutParams = LayoutParams(size, size, Gravity.CENTER)
            dial.layoutParams = LayoutParams(inner, inner, Gravity.CENTER)
            ring.layoutParams = LayoutParams(inner + dp(6f), inner + dp(6f), Gravity.CENTER)
            bubble.maxWidth = (size * 0.64f).toInt()
            (bubble.layoutParams as LayoutParams).topMargin = (h - size) / 2 + (size * 0.17f).toInt()
            (status.layoutParams as LayoutParams).bottomMargin = (h - size) / 2 + (size * 0.16f).toInt()
            status.maxWidth = (size * 0.64f).toInt()
            requestLayout()
        }
    }

    /** Switch to another clip (does nothing if it's already playing). */
    fun play(c: Clip) {
        if (c == clip && player != null) return
        clip = c
        start(c, force = false)
    }

    private fun start(c: Clip, force: Boolean) {
        val s = surface ?: return
        try {
            var mp = player
            if (mp == null) {
                mp = MediaPlayer()
                player = mp
            } else {
                mp.reset()
            }
            mp.setSurface(s)
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) { videoW = w; videoH = h; fit() } }
            mp.setDataSource(context, Uri.parse("android.resource://${context.packageName}/${c.res}"))
            mp.isLooping = c != Clip.LISTENING
            mp.setOnCompletionListener { if (clip == Clip.LISTENING) { it.seekTo(LISTEN_LOOP_FROM); it.start() } }
            mp.prepare()
            mp.start()
            main.removeCallbacks(listenLoop)
            if (c == Clip.LISTENING) main.postDelayed(listenLoop, 300)
        } catch (_: Exception) {
            release()
        }
    }

    /** Listening clip: hand goes up in the first second and down near the end – keep it at his ear. */
    private val listenLoop = object : Runnable {
        override fun run() {
            val mp = player ?: return
            if (clip != Clip.LISTENING) return
            try { if (mp.currentPosition > LISTEN_LOOP_TO) mp.seekTo(LISTEN_LOOP_FROM) } catch (_: Exception) {}
            main.postDelayed(this, 200)
        }
    }

    /** Fill the circle with the clip's full height, centred on Rusty (who sits left of centre). */
    private fun fit() {
        val vw = video.width.toFloat()
        val vh = video.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        val h = vh * ZOOM
        val w = h * videoW / videoH
        val m = Matrix()
        // TextureView stretches the video to the view; rescale to the real shape, then move it so
        // FOCUS_X of the picture lands in the middle of the dial.
        m.setScale(w / vw, h / vh)
        m.postTranslate(vw / 2f - FOCUS_X * w, vh / 2f - FOCUS_Y * h)
        video.setTransform(m)
    }

    private fun release() {
        main.removeCallbacks(listenLoop)
        player?.let { try { it.release() } catch (_: Exception) {} }
        player = null
    }

    /** Coloured glow round the panel (green listening, amber/red warnings), or none. */
    fun setRing(color: Int?) {
        ring.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (color == null) 0f else 8f), color ?: Color.TRANSPARENT)
        }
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

    /** Darker after dark so the white scene doesn't glare at night. */
    fun setNight(night: Boolean) {
        shade.alpha = if (night) 0.45f else 0f
    }

    companion object {
        private const val LISTEN_LOOP_FROM = 2500
        /** Where Rusty is in the clips (fraction of width/height) and how far to zoom in. */
        private const val FOCUS_X = 0.42f
        private const val FOCUS_Y = 0.50f
        private const val ZOOM = 0.80f
        private const val LISTEN_LOOP_TO = 7200
    }
}
