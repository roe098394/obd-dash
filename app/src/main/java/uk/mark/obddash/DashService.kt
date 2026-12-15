package uk.mark.obddash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps C1 Dash alive while the phone is locked.
 *
 * Without this, everything (the dongle thread, spoken warnings, shift beep, engine sound,
 * radio, stats upload) lives only in the dash screen. Lock the phone and that screen is
 * stopped, Android/EMUI treats the app as "in the background", throttles its threads and
 * Huawei's battery manager kills it within a few minutes.
 *
 * A foreground service with a small "C1 Dash running" notification puts the whole app at
 * foreground priority, and a partial wake lock keeps the CPU awake so the dongle keeps being
 * read with the screen off. The wake lock is only held while the phone is charging (the car is
 * running); unplugged overnight, the phone sleeps normally. It only runs while the dash is open, and stops when it's closed.
 */
class DashService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = buildNotification(intent?.getStringExtra(EXTRA_TEXT) ?: "Reading the car")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTE_ID, n)
            }
        } catch (_: Exception) {
            // Missing Bluetooth permission on newer Android: fall back to an ordinary service.
        }
        if (!watching) {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            registerReceiver(powerReceiver, f)
            val s = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenReceiver, s)
            watching = true
        }
        // Only keep the CPU awake while charging (= car running). With the car off overnight
        // the phone sleeps normally, so the battery isn't drained.
        setAwake(isCharging())
        Power.applyDimAll(this, isCharging())
        running = true
        startUnlockWatch()
        return START_STICKY
    }

    private var watching = false

    // ---------- swipe the lock screen away when Smart Lock trusts the phone ----------
    // Each time the screen comes on (or the car starts), check every few seconds for ~30 s (Smart Lock can
    // be slow to notice the dongle). Only acts when the phone is already trusted – never skips a PIN.

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var unlockTries = 0
    private val unlockTick = object : Runnable {
        override fun run() {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            if (!km.isKeyguardLocked) return                  // already unlocked – done
            if (Build.VERSION.SDK_INT >= 26 && !km.isDeviceLocked) {
                try {
                    startActivity(Intent(this@DashService, UnlockActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                } catch (_: Exception) {}
            }
            // A few tries over ~30 s is plenty; stops as soon as it's unlocked (check above).
            if (++unlockTries < 8) handler.postDelayed(this, 4_000)
        }
    }

    private fun startUnlockWatch() {
        handler.removeCallbacks(unlockTick)
        unlockTries = 0
        handler.postDelayed(unlockTick, 1_000)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) handler.removeCallbacks(unlockTick)
            else startUnlockWatch()
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            setAwake(intent.action == Intent.ACTION_POWER_CONNECTED)
            Power.applyDimAll(context, intent.action == Intent.ACTION_POWER_CONNECTED)
            if (intent.action == Intent.ACTION_POWER_CONNECTED) {
                handler.removeCallbacks(screenOffTick)
                startUnlockWatch()
            } else {
                // Car off: switch the phone's screen off shortly after, to save the battery.
                // The wait rides out the power dropping while the engine cranks.
                handler.removeCallbacks(screenOffTick)
                handler.postDelayed(screenOffTick, SCREEN_OFF_DELAY_MS)
            }
        }
    }

    private val screenOffTick = Runnable {
        // Not while he's unplugged it to scan an address with the camera.
        if (!isCharging() && !AddressScanner.active) UsbPopupService.lockScreen()
    }

    private fun isCharging(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        return i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    private fun setAwake(on: Boolean) {
        try {
            if (on) {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "c1dash:obd").apply {
                        setReferenceCounted(false)
                    }
                }
                wakeLock?.let { if (!it.isHeld) it.acquire() }
            } else {
                wakeLock?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "C1 Dash running", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("C1 Dash")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        if (watching) {
            try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
            try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
            watching = false
        }
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "dash_running"
        private const val NOTE_ID = 7
        private const val EXTRA_TEXT = "text"
        /** How long after the charger goes before the screen is switched off. */
        private const val SCREEN_OFF_DELAY_MS = 20_000L
        @Volatile var running = false
            private set

        fun start(ctx: Context, text: String? = null) {
            val i = Intent(ctx, DashService::class.java)
            if (text != null) i.putExtra(EXTRA_TEXT, text)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Exception) {}
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, DashService::class.java)) } catch (_: Exception) {}
        }
    }
}
