package uk.mark.obddash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Makes the Huawei act as a Bluetooth keyboard for the iPhone, so dash buttons can open apps
 * on the iPhone: Cmd+H (home), Cmd+Space (search), type the app's name, Enter.
 *
 * Needs Android 9+ and a phone that supports the Bluetooth "HID device" profile. If the phone
 * doesn't, [supported] goes false and the status says so.
 */
@SuppressLint("MissingPermission")
class IphoneKeyboard(private val ctx: Context, private val onStatus: (String) -> Unit) {

    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private val prefs = ctx.getSharedPreferences("dash", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val sender = Executors.newSingleThreadExecutor()

    private var hid: BluetoothHidDevice? = null
    @Volatile private var host: BluetoothDevice? = null
    @Volatile var registered = false
        private set
    @Volatile var supported = true
        private set

    val connected: Boolean get() = host != null

    private fun status(s: String) = main.post { onStatus(s) }

    fun start() {
        if (Build.VERSION.SDK_INT < 28 || adapter == null) {
            supported = false
            return
        }
        val ok = try {
            adapter.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    hid = proxy as BluetoothHidDevice
                    register()
                }
                override fun onServiceDisconnected(profile: Int) {
                    hid = null
                    registered = false
                    host = null
                }
            }, BluetoothProfile.HID_DEVICE)
        } catch (e: Exception) { false }
        if (!ok) supported = false
        // If Huawei has stripped the feature, the proxy never connects.
        main.postDelayed({ if (hid == null) supported = false }, 6000)
    }

    fun stop() {
        try { hid?.unregisterApp() } catch (_: Exception) {}
        try { if (hid != null) adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) } catch (_: Exception) {}
        hid = null
        registered = false
        host = null
    }

    /** Try again to become the keyboard, e.g. after another keyboard app has let go. */
    fun ensureRegistered() {
        if (hid != null && !registered) register()
    }

    private fun register() {
        val h = hid ?: return
        try { h.unregisterApp() } catch (_: Exception) {}
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "C1 Dash Remote", "Buttons for iPhone", "C1 Dash",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD, DESCRIPTOR
        )
        try {
            h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
        } catch (e: Exception) {
            supported = false
            status("This phone can't act as a keyboard: ${e.message}")
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, reg: Boolean) {
            registered = reg
            if (reg) {
                connectSaved()
            } else {
                status("Couldn't become the iPhone's keyboard – close any other keyboard app and try again")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    prefs.edit().putString(KEY_IPHONE, device.address).apply()
                    status("iPhone connected for buttons")
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host?.address == device.address) host = null
                }
            }
        }
    }

    /** Reconnect to the iPhone we paired with before. */
    fun connectSaved() {
        val h = hid ?: return
        val addr = prefs.getString(KEY_IPHONE, null) ?: return
        if (host != null) return
        try { h.connect(adapter?.getRemoteDevice(addr)) } catch (_: Exception) {}
    }

    /** Remember this (already paired) iPhone and connect to it as its keyboard. */
    fun useDevice(address: String) {
        prefs.edit().putString(KEY_IPHONE, address).apply()
        host = null
        if (!registered) {
            // Connect as soon as registration succeeds (onAppStatusChanged → connectSaved).
            ensureRegistered()
            return
        }
        val h = hid ?: return
        try { h.connect(adapter?.getRemoteDevice(address)) } catch (_: Exception) {}
    }

    /** Lets the iPhone find the Huawei as a keyboard for 2 minutes. */
    fun discoverableIntent(): android.content.Intent =
        android.content.Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)

    /** Goes to the iPhone's home screen, searches for [appName] and opens it. */
    fun openApp(appName: String) {
        if (host == null) {
            connectSaved()
            status("iPhone not connected – is its Bluetooth on and is it nearby?")
            return
        }
        sender.execute {
            press(MOD_GUI, KEY_H)          // Cmd+H: home screen
            Thread.sleep(500)
            press(MOD_GUI, KEY_SPACE)      // Cmd+Space: search
            Thread.sleep(700)
            type(appName)
            Thread.sleep(600)
            press(0, KEY_ENTER)            // open the top result
        }
    }

    private fun type(text: String) {
        for (ch in text) {
            val (mod, code) = keyFor(ch) ?: continue
            press(mod, code)
        }
    }

    private fun press(mod: Int, key: Int) {
        val h = hid ?: return
        val dev = host ?: return
        try {
            h.sendReport(dev, REPORT_ID, byteArrayOf(mod.toByte(), 0, key.toByte(), 0, 0, 0, 0, 0))
            Thread.sleep(25)
            h.sendReport(dev, REPORT_ID, ByteArray(8))
            Thread.sleep(25)
        } catch (_: Exception) {}
    }

    private fun keyFor(c: Char): Pair<Int, Int>? = when (c) {
        in 'a'..'z' -> 0 to (KEY_A + (c - 'a'))
        in 'A'..'Z' -> MOD_SHIFT to (KEY_A + (c - 'A'))
        in '1'..'9' -> 0 to (KEY_1 + (c - '1'))
        '0' -> 0 to KEY_0
        ' ' -> 0 to KEY_SPACE
        '-' -> 0 to 0x2D
        '.' -> 0 to 0x37
        else -> null
    }

    companion object {
        const val KEY_IPHONE = "iphoneAddress"
        private const val REPORT_ID = 1
        private const val MOD_SHIFT = 0x02
        private const val MOD_GUI = 0x08   // Cmd on the iPhone
        private const val KEY_A = 0x04
        private const val KEY_H = 0x0B
        private const val KEY_1 = 0x1E
        private const val KEY_0 = 0x27
        private const val KEY_ENTER = 0x28
        private const val KEY_SPACE = 0x2C

        // Standard keyboard report with report ID 1: modifiers, reserved, 6 keys (+ LEDs out).
        private val DESCRIPTOR = byteArrayOf(
            0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x01,
            0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(), 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
            0x95.toByte(), 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x03, 0x91.toByte(), 0x01,
            0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
            0xC0.toByte()
        )
    }
}
