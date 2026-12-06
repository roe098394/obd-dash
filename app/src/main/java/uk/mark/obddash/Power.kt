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

    // ---------- live charging current ----------
    // Shows whether the battery is actually gaining on the car cable: "+300mA" going in,
    // "−200mA" going out. Phones disagree on units (µA or mA) and on which way is plus, so the
    // sign is learned: unplugged, the battery can only be draining.

    private const val KEY_FLIP = "currentFlip"
    private var unpluggedSince = 0L

    /** Battery current in mA, + = charging the battery, − = draining it. Null if the phone won't say. */
    fun currentMa(c: Context): Int? {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val raw = try { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) } catch (_: Exception) { return null }
        if (raw == 0 || raw == Int.MIN_VALUE) return null
        var ma = if (kotlin.math.abs(raw) > 20_000) raw / 1000 else raw
        val p = prefs(c)
        val now = android.os.SystemClock.elapsedRealtime()
        if (charging(c)) {
            unpluggedSince = 0L
        } else {
            if (unpluggedSince == 0L) unpluggedSince = now
            // Unplugged it must be draining – remember which way round this phone reports. Only
            // after 30 s off the charger: straight after unplugging (e.g. swapping plugs) the
            // phone can still report the old charging current and would teach it backwards.
            if (now - unpluggedSince >= 30_000 && kotlin.math.abs(ma) > 50) {
                val flip = ma > 0
                if (p.getBoolean(KEY_FLIP, false) != flip) p.edit().putBoolean(KEY_FLIP, flip).apply()
            }
        }
        if (p.getBoolean(KEY_FLIP, false)) ma = -ma
        return ma
    }

    /** "+300mA" / "−200mA", or "" if unknown. */
    fun currentLabel(c: Context): String {
        val ma = currentMa(c) ?: return ""
        return if (ma >= 0) " +${ma}mA" else " −${-ma}mA"
    }

    /** Hands-free listening is only worth the battery while charging and not nearly flat. */
    fun handsFreeOk(c: Context): Boolean = charging(c) && percent(c) >= 30
}
