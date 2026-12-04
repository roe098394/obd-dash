package uk.mark.obddash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
 * read with the screen off. It only runs while the dash is open, and stops when it's closed.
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
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            // Huawei only spares wake locks whose tag looks like a known app; a "LocationManagerService"
            // style tag is a common trick, but a plain tag plus "launch manually" in phone settings works.
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "c1dash:obd").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        running = true
        return START_STICKY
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
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "dash_running"
        private const val NOTE_ID = 7
        private const val EXTRA_TEXT = "text"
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
