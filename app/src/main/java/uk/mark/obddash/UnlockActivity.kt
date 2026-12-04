package uk.mark.obddash

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast

/**
 * Invisible screen that swipes the lock screen away when Smart Lock already trusts the phone
 * (OBD dongle / speaker connected), so the mirror on the radio isn't stuck behind the lock screen.
 * Never gets past a PIN: if the phone isn't trusted it does nothing.
 *
 * Huawei ignores a dismiss request made before the window is actually on screen, so the request
 * is sent once the window is attached, and the older FLAG_DISMISS_KEYGUARD is set as a backup.
 */
class UnlockActivity : Activity() {

    private val km by lazy { getSystemService(KEYGUARD_SERVICE) as KeyguardManager }
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 26 || !km.isKeyguardLocked || km.isDeviceLocked) { finish(); return }
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.decorView.postDelayed({ if (!isFinishing) finish() }, 5_000)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ask()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) ask()
    }

    private fun ask() {
        if (asked || isFinishing || Build.VERSION.SDK_INT < 26) return
        asked = true
        try {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { result("Unlocked by Smart Lock") }
                override fun onDismissError() { result("Unlock refused by the phone") }
                override fun onDismissCancelled() { result("Unlock cancelled") }
            })
        } catch (e: Exception) {
            result("Unlock failed: ${e.javaClass.simpleName}")
        }
    }

    private fun result(msg: String) {
        lastResult = msg
        if (msg != shown) {
            shown = msg
            try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
        }
        finish()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        @Volatile var lastResult = ""
        @Volatile private var shown = ""
    }
}
