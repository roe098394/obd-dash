package uk.mark.obddash

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/** Is the car phone on charge (car running), and how full is it. */
object Power {
    private fun state(c: Context): Intent? =
        try { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }

    fun charging(c: Context): Boolean = (state(c)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    fun percent(c: Context): Int {
        val i = state(c) ?: return 100
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level < 0 || scale <= 0) 100 else level * 100 / scale
    }

    /**
     * The car phone's own panel is broken (black with green flashes) and nobody looks at it – the
     * radio mirrors the picture, which brightness doesn't touch. Turning the panel right down
     * saves a lot on the P30's OLED, so the battery can actually gain on the car charger.
     */
    fun dimPanel(a: android.app.Activity) {
        a.window.attributes = a.window.attributes.apply { screenBrightness = 0.01f }
    }

    // ---------- phone-wide brightness ----------
    // dimPanel only works while C1 Dash itself is on screen. This turns the phone's own
    // brightness setting to the lowest (and auto-brightness off) while it's charging in the
    // car, so the panel stays dark in C1 Home, Maps and everything else too. The radio mirrors
    // the picture before brightness is applied, so it isn't affected. The old setting is put
    // back when the phone is unplugged. Needs "Modify system settings" allowed for C1 Dash.

    const val KEY_DIM_ALL = "dimEverywhere"
    private const val KEY_SAVED_LEVEL = "savedBrightness"
    private const val KEY_SAVED_MODE = "savedBrightnessMode"

    private fun prefs(c: Context) = c.getSharedPreferences("dash", Context.MODE_PRIVATE)

    fun canDimAll(c: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 23 || android.provider.Settings.System.canWrite(c)

    fun dimAllOn(c: Context): Boolean = prefs(c).getBoolean(KEY_DIM_ALL, true)

    /** Call when charging starts or stops (and at start-up) to dim or restore the phone. */
    fun applyDimAll(c: Context, charging: Boolean = charging(c)) {
        if (!canDimAll(c)) return
        val cr = c.contentResolver
        val p = prefs(c)
        try {
            if (charging && dimAllOn(c)) {
                if (!p.contains(KEY_SAVED_LEVEL)) {
                    p.edit()
                        .putInt(KEY_SAVED_LEVEL, android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128))
                        .putInt(KEY_SAVED_MODE, android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, 0))
                        .apply()
                }
                android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, 0)
            } else if (p.contains(KEY_SAVED_LEVEL)) {
                android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, p.getInt(KEY_SAVED_LEVEL, 128))
                android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, p.getInt(KEY_SAVED_MODE, 0))
                p.edit().remove(KEY_SAVED_LEVEL).remove(KEY_SAVED_MODE).apply()
            }
        } catch (_: Exception) {}
    }

    /** Opens Android's "Modify system settings" screen for C1 Dash. */
    fun askDimAllPermission(a: android.app.Activity) {
        try {
            a.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                android.net.Uri.parse("package:" + a.packageName)))
        } catch (_: Exception) {
            try { a.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)) } catch (_: Exception) {}
        }
    }

    /** Hands-free listening is only worth the battery while charging and not nearly flat. */
    fun handsFreeOk(c: Context): Boolean = charging(c) && percent(c) >= 30
}
