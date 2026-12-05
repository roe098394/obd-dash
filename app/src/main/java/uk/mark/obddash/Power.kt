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

    /** Hands-free listening is only worth the battery while charging and not nearly flat. */
    fun handsFreeOk(c: Context): Boolean = charging(c) && percent(c) >= 30
}
