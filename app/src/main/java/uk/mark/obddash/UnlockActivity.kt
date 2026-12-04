package uk.mark.obddash

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle

/**
 * Invisible screen that swipes the lock screen away when Smart Lock already trusts the phone
 * (OBD dongle connected), so the mirror on the radio isn't stuck behind "swipe up to unlock".
 * Never gets past a PIN: if the phone isn't trusted, the dismiss request simply fails.
 */
class UnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (Build.VERSION.SDK_INT >= 26 && km.isKeyguardLocked && !km.isDeviceLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = finish()
                override fun onDismissError() = finish()
                override fun onDismissCancelled() = finish()
            })
            window.decorView.postDelayed({ if (!isFinishing) finish() }, 4_000)
        } else {
            finish()
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }
}
