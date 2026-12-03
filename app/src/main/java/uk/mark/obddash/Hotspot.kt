package uk.mark.obddash

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build

/**
 * Joining the iPhone's Personal Hotspot.
 *
 * Android won't let an app join Wi-Fi by itself any more, so the button:
 *  1. registers the hotspot as a "suggested network" (so the phone also joins it on its own when it sees it),
 *  2. starts a Wi-Fi scan and opens the Wi-Fi panel,
 *  3. while [pendingUntil] is set, the helper accessibility service switches Wi-Fi on, taps the hotspot's
 *     name and types the password if asked. Without that service the panel is left open for one tap.
 */
object Hotspot {
    const val KEY_SSID = "hotspotSsid"
    const val KEY_PASS = "hotspotPass"
    private const val KEY_SUGGESTED = "hotspotSuggested"

    /** While now < pendingUntil, the helper service is allowed to act on the Wi-Fi screen. */
    @Volatile var pendingUntil = 0L
    @Volatile var ssid = ""
    @Volatile var password = ""

    val pending get() = System.currentTimeMillis() < pendingUntil

    fun load(prefs: SharedPreferences) {
        ssid = prefs.getString(KEY_SSID, "") ?: ""
        password = prefs.getString(KEY_PASS, "") ?: ""
    }

    /** iPhones name the hotspot with a curly apostrophe (Mark’s iPhone); keyboards type a straight one. */
    fun same(a: String, b: String): Boolean = norm(a) == norm(b)

    private fun norm(s: String) = s.trim().trim('"').replace('’', '\'').replace('‘', '\'').lowercase()

    private fun variants(name: String): List<String> {
        val straight = name.replace('’', '\'')
        val curly = straight.replace('\'', '’')
        return listOf(name, straight, curly).distinct()
    }

    /** Adds the hotspot as a suggested network once per name/password. */
    fun suggest(ctx: Context, prefs: SharedPreferences) {
        if (Build.VERSION.SDK_INT < 29 || ssid.isEmpty()) return
        val tag = "$ssid\u0000$password"
        if (prefs.getString(KEY_SUGGESTED, null) == tag) return
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wifi.removeNetworkSuggestions(emptyList())
            val list = variants(ssid).map { name ->
                val b = WifiNetworkSuggestion.Builder().setSsid(name).setPriority(Int.MAX_VALUE / 2)
                if (password.isNotEmpty()) b.setWpa2Passphrase(password)
                b.build()
            }
            val r = wifi.addNetworkSuggestions(list)
            if (r == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ||
                r == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
            ) prefs.edit().putString(KEY_SUGGESTED, tag).apply()
        } catch (_: Exception) {}
    }

    fun forgetSuggestion(prefs: SharedPreferences) {
        prefs.edit().remove(KEY_SUGGESTED).apply()
    }

    @Suppress("DEPRECATION")
    fun scan(ctx: Context) {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            if (Build.VERSION.SDK_INT < 29 && !wifi.isWifiEnabled) wifi.isWifiEnabled = true
            wifi.startScan()
        } catch (_: Exception) {}
    }
}
