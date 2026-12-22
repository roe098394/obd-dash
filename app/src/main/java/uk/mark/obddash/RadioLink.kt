package uk.mark.obddash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper

/**
 * Hands the car radio's Bluetooth over to the iPhone and back, without touching the OBD dongle.
 *
 * The radio only takes one phone at a time. "Give to iPhone" makes this phone drop its music
 * and hands-free links to the radio and tells Android not to let the radio straight back in,
 * so the radio is free to grab the iPhone. "Take back" allows it again and reconnects.
 *
 * Android has no public way for an ordinary app to do this, so it uses the hidden connect /
 * disconnect calls that Android 10 (the P30 Pro) still lets apps use. Newer Android may refuse.
 */
object RadioLink {
    private const val KEY_GIVEN = "radioGivenToIphone"
    private const val KEY_ADDRS = "radioBtAddrs"
    /** What the car radio calls itself, so a Bluetooth speaker on this phone is left alone. */
    private const val RADIO_NAME = "SWL-BT"
    private const val PRIORITY_OFF = 0
    private const val PRIORITY_ON = 100

    fun givenAway(prefs: SharedPreferences) = prefs.getBoolean(KEY_GIVEN, false)

    /** Flips the radio between this phone and the iPhone. [done] gets a line for the status bar. */
    fun toggle(context: Context, prefs: SharedPreferences, done: (String) -> Unit) {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val main = Handler(Looper.getMainLooper())
        if (adapter == null || !adapter.isEnabled) { done("Bluetooth is off"); return }
        val giveAway = !givenAway(prefs)
        val proxies = HashMap<Int, BluetoothProfile>()
        var finished = false

        fun act() {
            if (finished) return
            finished = true
            val result = try {
                if (giveAway) giveToIphone(adapter, proxies, prefs) else takeBack(adapter, proxies, prefs)
            } catch (e: Exception) {
                "Couldn't switch the radio (${e.javaClass.simpleName})"
            }
            proxies.forEach { (p, proxy) -> try { adapter.closeProfileProxy(p, proxy) } catch (_: Exception) {} }
            done(result)
        }

        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                proxies[profile] = proxy
                if (proxies.size == 2) act()
            }
            override fun onServiceDisconnected(profile: Int) {}
        }
        adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
        adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)
        // If one of the profiles never answers, carry on with what we've got.
        main.postDelayed({ act() }, 3000)
    }

    @SuppressLint("MissingPermission")
    private fun giveToIphone(adapter: BluetoothAdapter, proxies: Map<Int, BluetoothProfile>, prefs: SharedPreferences): String {
        val obd = prefs.getString("device", null)
        val targets = LinkedHashMap<String, BluetoothDevice>()
        proxies.values.forEach { p ->
            p.connectedDevices.forEach { d -> if (d.address != obd) targets[d.address] = d }
        }
        val radios = targets.filterValues { it.name?.startsWith(RADIO_NAME, ignoreCase = true) == true }
        if (radios.isNotEmpty()) targets.keys.retainAll(radios.keys)
        if (targets.isEmpty()) {
            // Not connected right now, but still stop the radio we know about getting back in.
            savedRadios(adapter, prefs).forEach { d -> proxies.values.forEach { call(it, "setPriority", d, PRIORITY_OFF) } }
            prefs.edit().putBoolean(KEY_GIVEN, true).apply()
            return "Radio isn't connected to this phone – the iPhone can have it"
        }
        var ok = false
        for (d in targets.values) {
            for (p in proxies.values) {
                call(p, "setPriority", d, PRIORITY_OFF)
                if (call(p, "disconnect", d)) ok = true
            }
        }
        if (!ok) return "Android wouldn't let go of the radio – use the radio's phone list instead"
        prefs.edit()
            .putBoolean(KEY_GIVEN, true)
            .putString(KEY_ADDRS, targets.keys.joinToString(","))
            .apply()
        val names = targets.values.joinToString(", ") { it.name ?: it.address }
        return "Let go of $names – the radio's free for the iPhone"
    }

    private fun savedRadios(adapter: BluetoothAdapter, prefs: SharedPreferences): List<BluetoothDevice> =
        prefs.getString(KEY_ADDRS, "")!!.split(",").filter { it.isNotBlank() }
            .mapNotNull { try { adapter.getRemoteDevice(it) } catch (_: Exception) { null } }

    @SuppressLint("MissingPermission")
    private fun takeBack(adapter: BluetoothAdapter, proxies: Map<Int, BluetoothProfile>, prefs: SharedPreferences): String {
        val radios = savedRadios(adapter, prefs)
        prefs.edit().putBoolean(KEY_GIVEN, false).apply()
        if (radios.isEmpty()) return "Reconnect the radio from this phone's Bluetooth settings"
        var ok = false
        for (d in radios) {
            for (p in proxies.values) {
                call(p, "setPriority", d, PRIORITY_ON)
                if (call(p, "connect", d)) ok = true
            }
        }
        return if (ok) "Taking the radio back – disconnect it on the iPhone if it won't come"
        else "Allowed the radio back – pick this phone in the radio's Bluetooth list"
    }

    /** Calls a hidden profile method; true if Android accepted it. */
    private fun call(proxy: BluetoothProfile, name: String, d: BluetoothDevice, arg: Int? = null): Boolean = try {
        val r = if (arg == null)
            proxy.javaClass.getMethod(name, BluetoothDevice::class.java).invoke(proxy, d)
        else
            proxy.javaClass.getMethod(name, BluetoothDevice::class.java, Int::class.javaPrimitiveType).invoke(proxy, d, arg)
        r as? Boolean ?: true
    } catch (_: Exception) { false }
}
