package uk.mark.obddash

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Footwell light: the car phone's broken screen just glows, so this turns the whole screen into
 * a light. Tap to step through bright → dim → off (back to where you were).
 *
 * Note the radio mirrors the phone, so the radio's screen goes white too – use it while parked.
 */
class LightActivity : Activity() {
    private var step = 0
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
        view = TextView(this).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            textSize = 16f
            setPadding(0, 0, 0, 40)
            setOnClickListener { next() }
        }
        setContentView(view)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
        show()
    }

    private fun next() {
        step++
        if (step > 1) { finish(); return }
        show()
    }

    private fun show() {
        val bright = step == 0
        view.setBackgroundColor(if (bright) Color.WHITE else 0xFF505050.toInt())
        view.setTextColor(if (bright) Color.GRAY else Color.DKGRAY)
        view.text = if (bright) "Light: FULL – tap to dim" else "Light: DIM – tap to turn off"
        window.attributes = window.attributes.apply { screenBrightness = if (bright) 1f else 0.08f }
    }
}
