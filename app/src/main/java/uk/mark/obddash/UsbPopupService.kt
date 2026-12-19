package uk.mark.obddash

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Taps Cancel on the "Use USB to…" pop-up (Transfer files / Charge only) that comes up when the
 * phone is plugged into the car. It only acts when the window mentions USB together with those
 * options and has a Cancel button, so it leaves every other dialog alone.
 *
 * Also helps the hotspot button: only for the 30 seconds after it's pressed, it switches Wi-Fi on,
 * taps the iPhone hotspot's name and types its password on the Wi-Fi screen.
 */
class UsbPopupService : AccessibilityService() {

    private var lastTap = 0L

    // Just Eat button: fills the login and shows the big code keypad (only while armed).
    private val justEat by lazy { JustEatHelper(this) }

    // Hotspot helper state, reset for each press of the button.
    private var hsAttempt = 0L
    private var hsSwitchDone = false
    private var hsNameTaps = 0
    private var hsLastNameTap = 0L
    private var hsPassDone = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        justEat.hidePad()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName == packageName) return
        val root = rootInActiveWindow ?: return
        if (Hotspot.pending && helpHotspot(root)) return
        if (justEat.onScreen(root)) return
        if (System.currentTimeMillis() < waCallUntil && helpWhatsAppCall(root)) return
        val texts = mutableListOf<String>()
        collect(root, texts, 0)
        val all = texts.joinToString(" ").lowercase(Locale.UK)
        val isUsbPopup = all.contains("usb") &&
            (all.contains("transfer files") || all.contains("charge only") || all.contains("transfer photos") ||
                all.contains("file transfer") || all.contains("charging only"))
        if (!isUsbPopup) return
        val now = System.currentTimeMillis()
        if (now - lastTap < 1500) return
        val cancel = findCancel(root, 0) ?: return
        lastTap = now
        if (!cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 25) return
        n.text?.let { out.add(it.toString()) }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, depth + 1) }
    }

    private fun findCancel(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 25) return null
        val t = n.text?.toString()?.trim()?.lowercase(Locale.UK)
        if (t == "cancel") {
            var c: AccessibilityNodeInfo? = n
            while (c != null && !c.isClickable) c = c.parent
            return c ?: n
        }
        for (i in 0 until n.childCount) {
            val found = n.getChild(i)?.let { findCancel(it, depth + 1) }
            if (found != null) return found
        }
        return null
    }

    // ---------- Hotspot helper ----------

    private fun helpHotspot(root: AccessibilityNodeInfo): Boolean {
        if (root.packageName == packageName) return false
        if (hsAttempt != Hotspot.pendingUntil) {
            hsAttempt = Hotspot.pendingUntil
            hsSwitchDone = false
            hsNameTaps = 0
            hsLastNameTap = 0L
            hsPassDone = false
        }
        val now = System.currentTimeMillis()

        // Password box after tapping the hotspot: type it and press Connect.
        if (hsNameTaps > 0 && !hsPassDone && Hotspot.password.isNotEmpty()) {
            val edit = find(root, 0) { it.isEditable }
            if (edit != null) {
                hsPassDone = true
                val args = Bundle()
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, Hotspot.password)
                edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                edit.refresh()
                val connect = find(root, 0) { n ->
                    val t = n.text?.toString()?.trim()?.lowercase(Locale.UK)
                    t == "connect" || t == "join"
                }
                connect?.let { clickable(it).performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                return true
            }
        }

        // Wi-Fi (Huawei calls it WLAN) switched off: switch it on.
        if (!hsSwitchDone) {
            val texts = mutableListOf<String>()
            collect(root, texts, 0)
            val all = texts.joinToString(" ").lowercase(Locale.UK)
            if (all.contains("wi-fi") || all.contains("wifi") || all.contains("wlan")) {
                val sw = find(root, 0) { it.isCheckable && (it.className?.toString()?.contains("Switch") == true) }
                if (sw != null) {
                    hsSwitchDone = true
                    if (!sw.isChecked) {
                        clickable(sw).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return true
                    }
                }
            }
        }

        // Tap the hotspot's name once it shows up in the list (at most twice per press).
        if (Hotspot.ssid.isNotEmpty() && hsNameTaps < 2 && now - hsLastNameTap > 5000) {
            val name = find(root, 0) { n -> n.text?.let { Hotspot.same(it.toString(), Hotspot.ssid) } == true }
            if (name != null) {
                hsNameTaps++
                hsLastNameTap = now
                clickable(name).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
        }
        return false
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        return c ?: n
    }

    private fun find(n: AccessibilityNodeInfo, depth: Int, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (depth > 30) return null
        if (test(n)) return n
        for (i in 0 until n.childCount) {
            val found = n.getChild(i)?.let { find(it, depth + 1, test) }
            if (found != null) return found
        }
        return null
    }

    /** Closes the Wi-Fi screen once connected, but never presses Back on the dash itself. */
    private fun closeWifiScreen() {
        val root = rootInActiveWindow ?: return
        if (root.packageName == packageName) return
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * After the dash's Laura button opens her WhatsApp chat, taps the chat's phone (voice call)
     * icon, then "Call" if WhatsApp asks to confirm. Only for 15 seconds after the button.
     */
    private fun helpWhatsAppCall(root: AccessibilityNodeInfo): Boolean {
        val pkg = root.packageName?.toString() ?: return false
        if (!pkg.startsWith("com.whatsapp")) return false
        val now = System.currentTimeMillis()
        if (now - waLastTap < 1200) return true
        if (!waTapped) {
            val btn = find(root, 0) { n ->
                val d = n.contentDescription?.toString()?.lowercase(Locale.UK) ?: ""
                val id = n.viewIdResourceName?.lowercase(Locale.UK) ?: ""
                d == "voice call" || d == "audio call" || d == "call" ||
                    id.contains("voice_call") || id.contains("audio_call") || id.endsWith("menuitem_call")
            } ?: return false
            if (clickable(btn).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                waTapped = true; waLastTap = now
            }
            return true
        }
        // Confirm pop-up ("Start voice call?" → CALL), if WhatsApp shows one.
        val ok = find(root, 0) { n ->
            val t = n.text?.toString()?.trim()?.lowercase(Locale.UK)
            (t == "call" || t == "voice call" || t == "start call") &&
                n.className?.toString()?.contains("Button") == true
        }
        if (ok != null && clickable(ok).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            waCallUntil = 0L; waLastTap = now
            return true
        }
        return false
    }

    override fun onInterrupt() {}

    companion object {
        @Volatile private var instance: UsbPopupService? = null
        @Volatile private var waCallUntil = 0L
        @Volatile private var waTapped = false
        @Volatile private var waLastTap = 0L

        /** Arms the helper to press WhatsApp's call button for the next 15 seconds. */
        fun ringOnWhatsApp() {
            waTapped = false; waLastTap = 0L
            waCallUntil = System.currentTimeMillis() + 15_000
        }

        fun closeWifiScreen() {
            instance?.closeWifiScreen()
        }

        /** Arms the Just Eat login/code helper for the next few minutes. */
        fun armJustEat() {
            JustEat.arm()
            instance?.justEat?.reset()
        }

        /** Switch the screen off (like a press of the power button). Needs Android 9+ and this service on. */
        fun lockScreen(): Boolean {
            if (android.os.Build.VERSION.SDK_INT < 28) return false
            return try { instance?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) == true } catch (_: Exception) { false }
        }

        fun isOn(ctx: Context): Boolean {
            val me = ComponentName(ctx, UsbPopupService::class.java).flattenToString()
            val on = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
