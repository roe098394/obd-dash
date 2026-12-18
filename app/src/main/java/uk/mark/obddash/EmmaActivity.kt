package uk.mark.obddash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Hidden Emma video call (Nuance Labs). Opened by tapping the battery % three times.
 *
 * Loads app.nuancelabs.ai, presses "Start conversation" by itself, and lets the page use the
 * mic and camera without asking. Sign in once in here and the login is kept.
 *
 * Voice only, face covered. Follows Rusty's Microphone setting:
 *  - phone (default): the phone's own mic, with her voice played like music over the radio's
 *    Bluetooth. No call link, so the radio doesn't show its call screen.
 *  - car radio: the radio's hands-free mic and speakers, like a phone call.
 */
class EmmaActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var cover: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var clicks = 0
    private val am by lazy { getSystemService(AUDIO_SERVICE) as android.media.AudioManager }
    private val audioThread = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var carLinkOpen = false
    private val useCarMic by lazy {
        val prefs = getSharedPreferences("dash", MODE_PRIVATE)
        Ears.moveToPhoneMic(prefs)
        prefs.getString(Ears.KEY_MIC, Ears.MIC_PHONE) == Ears.MIC_CAR
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val need = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 7)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    clicks = 0
                    handler.post(pressStart)
                }
            }
            webChromeClient = object : WebChromeClient() {
                // Mic and camera: only for Nuance's own pages.
                override fun onPermissionRequest(request: PermissionRequest) {
                    val host = request.origin?.host ?: ""
                    if (host == "nuancelabs.ai" || host.endsWith(".nuancelabs.ai"))
                        runOnUiThread { request.grant(request.resources) }
                    else request.deny()
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        root.addView(web, FrameLayout.LayoutParams(-1, -1))

        // Covers her face. The call carries on underneath, voice only.
        cover = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            text = "Emma\n\nVoice only (" + (if (useCarMic) "car mic" else "phone mic") + ")"
            isClickable = true // stops taps reaching the page underneath
        }
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))

        // Big End button, always on top.
        val end = TextView(this).apply {
            text = "END"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(200, 30, 30))
            gravity = Gravity.CENTER
            setOnClickListener { finish() }
        }
        val d = resources.displayMetrics.density
        root.addView(end, FrameLayout.LayoutParams((140 * d).toInt(), (80 * d).toInt(),
            Gravity.TOP or Gravity.END).apply { setMargins(0, (12 * d).toInt(), (12 * d).toInt(), 0) })

        setContentView(root)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)

        web.loadUrl(URL)
        handler.post(keepAudio)
    }

    /** Looks for the "Start conversation" button and presses it. Tries for about 15 seconds. */
    private val pressStart = object : Runnable {
        override fun run() {
            if (isFinishing) return
            web.evaluateJavascript(
                "(function(){var b=[].slice.call(document.querySelectorAll('button,a,[role=button]'))" +
                ".find(function(e){return /start conversation/i.test(e.textContent||'')});" +
                "if(b){b.click();return 'yes'}return 'no'})()"
            ) { r ->
                if (r?.contains("yes") != true && ++clicks < 30) handler.postDelayed(this, 500)
            }
        }
    }

    /** Opens the car link once, or keeps checking the call hasn't wandered off the phone's mic. */
    private val keepAudio = object : Runnable {
        override fun run() {
            if (!useCarMic) audioThread.execute { phoneMic() }
            else if (!carLinkOpen) { carLinkOpen = true; audioThread.execute { carMic() } }
            handler.postDelayed(this, 1000)
        }
    }

    /** Radio's hands-free mic and speakers (same link as a phone call). */
    @Suppress("DEPRECATION")
    private fun carMic() {
        try {
            am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = false
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices
                    .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
        } catch (_: Exception) {}
    }

    /**
     * Phone's own mic, sound over the radio's music link. The web page flips the phone into call
     * mode when the call starts (which would open the radio's call link or use the phone's
     * loudspeaker), so this is run every second and puts it back whenever that's happened.
     */
    @Suppress("DEPRECATION")
    private fun phoneMic() {
        try {
            if (am.mode == android.media.AudioManager.MODE_NORMAL && !am.isBluetoothScoOn && !am.isSpeakerphoneOn) return
            audioBack()
            // The web page may have opened the call link through the app-wide audio manager.
            if (android.os.Build.VERSION.SDK_INT < 31)
                (applicationContext.getSystemService(AUDIO_SERVICE) as android.media.AudioManager).stopBluetoothSco()
        } catch (_: Exception) {}
    }

    /** Back to normal so music and Rusty work as before. */
    @Suppress("DEPRECATION")
    private fun audioBack() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            am.isSpeakerphoneOn = false
            am.mode = android.media.AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush() // keep the login
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Ends the call properly so the mic and camera are let go.
        web.loadUrl("about:blank")
        web.destroy()
        audioThread.execute { audioBack() }
        audioThread.shutdown()
        super.onDestroy()
    }

    companion object {
        const val URL = "https://app.nuancelabs.ai/"

        /** Three taps within a second and a half on [v] runs [action]. */
        fun onTripleTap(v: View, action: () -> Unit) {
            val taps = ArrayList<Long>()
            v.isClickable = true
            v.setOnClickListener {
                val now = System.currentTimeMillis()
                taps.add(now)
                taps.removeAll { now - it > 1500 }
                if (taps.size >= 3) { taps.clear(); action() }
            }
        }

        /** Three taps within a second and a half on the battery % opens Emma. */
        fun tripleTap(v: View) {
            val taps = ArrayList<Long>()
            v.isClickable = true
            v.setOnClickListener {
                val now = System.currentTimeMillis()
                taps.add(now)
                taps.removeAll { now - it > 1500 }
                if (taps.size >= 3) {
                    taps.clear()
                    v.context.startActivity(android.content.Intent(v.context, EmmaActivity::class.java))
                }
            }
        }
    }
}
