package uk.mark.obddash

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Taps Cancel on the "Use USB to…" pop-up (Transfer files / Charge only) that comes up when the
 * phone is plugged into the car. It only acts when the window mentions USB together with those
 * options and has a Cancel button, so it leaves every other dialog alone.
 */
class UsbPopupService : AccessibilityService() {

    private var lastTap = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName == packageName) return
        val root = rootInActiveWindow ?: return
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

    override fun onInterrupt() {}

    companion object {
        fun isOn(ctx: Context): Boolean {
            val me = ComponentName(ctx, UsbPopupService::class.java).flattenToString()
            val on = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
