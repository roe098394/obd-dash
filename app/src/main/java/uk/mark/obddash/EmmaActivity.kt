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
 * Driving: car radio's mic and speakers, face covered (the radio shows its call screen anyway).
 * Stopped for 5 s: switches to the phone's own mic and loudspeaker, which drops the radio's
 * call link so the radio goes back to the mirrored screen and her face shows. Pull away and
 * it goes straight back to the car mic.
 */
class EmmaActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var cover: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var clicks = 0
    private val am by lazy { getSystemService(AUDIO_SERVICE) as android.media.AudioManager }
    private val audioThread = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** true = car radio mic/speakers, false = phone mic/loudspeaker, null = not set yet. */
    private var carAudio: Boolean? = null
    private var stoppedSince = 0L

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

        // Covers her face while moving. The call carries on underneath, voice only.
        cover = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            text = "Emma\n\nVoice only (car mic)"
            visibility = View.GONE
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
        handler.post(watchSpeed)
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

    /**
     * Moving: car mic, face covered. Stopped 5 s: phone mic, face shown.
     * The wait stops it flipping back and forth at traffic lights.
     */
    private val watchSpeed = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val moving = (Places.mphNow() ?: 0) > 2
            if (moving) stoppedSince = 0L else if (stoppedSince == 0L) stoppedSince = now
            val wantCar = true   // always the car radio's mic and speakers (no video)
            if (wantCar != carAudio) {
                carAudio = wantCar
                audioThread.execute { if (wantCar) carMic() else phoneMic() }
            }
            cover.visibility = if (wantCar) View.VISIBLE else View.GONE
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

    /** Phone's own mic and loudspeaker; closes the radio's call link so it shows the mirror again. */
    @Suppress("DEPRECATION")
    private fun phoneMic() {
        try {
            am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices
                    .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
                am.isSpeakerphoneOn = true   // loudspeaker, not the earpiece
            }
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
