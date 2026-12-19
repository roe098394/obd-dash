package uk.mark.obddash

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Run by the auto-tap helper, only while the Just Eat button has armed it:
 *  - login screen: types the saved email and password and taps Sign in (or Continue on an
 *    email-only step);
 *  - code screen: pops up a big number pad over Just Eat. Mark reads the code on his iPhone,
 *    taps it in, and OK puts it in the code box and taps Verify/Continue.
 * It never presses anything on the face-scan screens.
 */
class JustEatHelper(private val svc: AccessibilityService) {

    private var lastTap = 0L
    private var signInTaps = 0
    private var emailNode: String? = null   // the field we last filled, so we don't fill it again
    private var passNode: String? = null
    private var pad: View? = null
    private var padDismissedUntil = 0L
    private var digits = StringBuilder()
    private var shownDigits: TextView? = null

    /** Returns true if it acted on this screen. */
    fun onScreen(root: AccessibilityNodeInfo): Boolean {
        if (!JustEat.armed) { hidePad(); return false }
        val pkg = root.packageName?.toString()
        if (pkg == svc.packageName) return false
        val texts = mutableListOf<String>()
        collect(root, texts, 0)
        val all = texts.joinToString(" ").lowercase(Locale.UK)
        // Just Eat's own app, or its sign-in page if it opens in the browser.
        val onJustEat = JustEat.isJustEat(pkg) ||
            ((pkg?.contains("chrome") == true || pkg?.contains("browser") == true) &&
                (all.contains("just eat") || all.contains("justeat") || all.contains("just-eat")))
        if (!onJustEat) { hidePad(); return false }

        val edits = mutableListOf<AccessibilityNodeInfo>()
        findAll(root, 0, edits) { it.isEditable }
        if (edits.isEmpty()) { hidePad(); return false }
        val pass = edits.firstOrNull { it.isPassword }

        if (pass == null && looksLikeCodeScreen(all, edits)) {
            showPad()
            return true
        }
        hidePad()
        if (!JustEat.hasLogin) return false

        val now = System.currentTimeMillis()
        var filled = false
        val email = edits.firstOrNull { !it.isPassword && isEmailField(it, all) }
        if (email != null) {
            val id = nodeKey(email)
            val current = email.text?.toString()?.trim() ?: ""
            if (emailNode != id && !current.equals(JustEat.email, ignoreCase = true)) {
                setText(email, JustEat.email)
                filled = true
            }
            emailNode = id
        }
        if (pass != null) {
            val id = nodeKey(pass)
            if (passNode != id) {
                setText(pass, JustEat.password)
                passNode = id
                filled = true
            }
        }
        // Tap Sign in once the boxes are filled (Continue/Next on an email-only first step).
        if ((pass != null || email != null) && signInTaps < 4 && now - lastTap > 2500) {
            val words = if (pass != null) listOf("sign in", "log in", "login", "sign-in", "continue")
                else listOf("continue", "next", "sign in", "log in")
            val btn = findButton(root, words)
            if (btn != null) {
                if (filled) {
                    // Give the screen a moment to take the text before pressing.
                    root.refresh()
                }
                if (clickable(btn).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    signInTaps++
                    lastTap = now
                }
            }
        }
        return filled || email != null || pass != null
    }

    private fun looksLikeCodeScreen(all: String, edits: List<AccessibilityNodeInfo>): Boolean {
        // Several one-digit boxes in a row, or one box on a screen talking about a code.
        val small = edits.count { it.maxTextLength in 1..2 }
        if (small >= 4) return true
        val aboutCode = all.contains("code") || all.contains("verif") || all.contains("one-time") ||
            all.contains("otp") || all.contains("passcode")
        val aboutLogin = all.contains("password")
        return aboutCode && !aboutLogin
    }

    private fun isEmailField(n: AccessibilityNodeInfo, all: String): Boolean {
        val hint = (n.hintText?.toString() ?: "") + " " + (n.viewIdResourceName ?: "") + " " +
            (n.contentDescription?.toString() ?: "") + " " + (n.text?.toString() ?: "")
        val h = hint.lowercase(Locale.UK)
        return h.contains("email") || h.contains("e-mail") || h.contains("username") ||
            (all.contains("email") && !all.contains("code"))
    }

    // ---------- The big number pad ----------

    private fun showPad() {
        if (pad != null || System.currentTimeMillis() < padDismissedUntil) return
        digits = StringBuilder()
        val ctx = svc
        val wm = ctx.getSystemService(android.content.Context.WINDOW_SERVICE) as WindowManager
        val dark = Color.argb(235, 12, 12, 12)

        val shown = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            letterSpacing = 0.3f
            text = "—"
        }
        shownDigits = shown
        val close = Button(ctx).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(Color.WHITE)
            background = round(Color.rgb(120, 30, 30))
            setOnClickListener {
                padDismissedUntil = System.currentTimeMillis() + 60_000
                hidePad()
            }
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(ctx).apply {
                text = "Just Eat code"
                setTextColor(Color.rgb(255, 128, 0))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(shown, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LinearLayout.LayoutParams(dp(64f), dp(56f)))
        }

        val grid = GridLayout(ctx).apply {
            columnCount = 4
            rowCount = 3
        }
        // Landscape car screen: 1-5 / 6-0 would be cramped, so a 4-wide pad: 1 2 3 ⌫ / 4 5 6 0 / 7 8 9 OK
        val keys = listOf("1", "2", "3", "⌫", "4", "5", "6", "0", "7", "8", "9", "OK")
        keys.forEachIndexed { i, k ->
            val b = Button(ctx).apply {
                text = k
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = round(
                    when (k) {
                        "OK" -> Color.rgb(30, 140, 60)
                        "⌫" -> Color.rgb(90, 90, 90)
                        else -> Color.rgb(50, 50, 50)
                    }
                )
                setOnClickListener { key(k) }
            }
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(i / 4, 1f), GridLayout.spec(i % 4, 1f)
            ).apply {
                width = 0; height = 0
                setMargins(dp(5f), dp(5f), dp(5f), dp(5f))
            }
            grid.addView(b, lp)
        }

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(10f))
            background = GradientDrawable().apply { setColor(dark); cornerRadius = dp(18f).toFloat() }
            addView(top, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(grid, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val frame = FrameLayout(ctx).apply {
            addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            val m = svc.resources.displayMetrics
            width = (m.widthPixels * 0.92f).toInt()
            height = (m.heightPixels * 0.88f).toInt()
        }
        try {
            wm.addView(frame, lp)
            pad = frame
        } catch (_: Exception) { }
    }

    private fun key(k: String) {
        when (k) {
            "⌫" -> if (digits.isNotEmpty()) digits.deleteCharAt(digits.length - 1)
            "OK" -> { submitCode(); return }
            else -> if (digits.length < 8) digits.append(k)
        }
        shownDigits?.text = if (digits.isEmpty()) "—" else digits.toString()
    }

    private fun submitCode() {
        val code = digits.toString()
        if (code.isEmpty()) return
        hidePad()
        padDismissedUntil = System.currentTimeMillis() + 8_000   // let Just Eat check it
        val root = svc.rootInActiveWindow ?: return
        val edits = mutableListOf<AccessibilityNodeInfo>()
        findAll(root, 0, edits) { it.isEditable && !it.isPassword }
        if (edits.isEmpty()) return
        val boxes = edits.filter { it.maxTextLength in 1..2 }
        if (boxes.size >= 4) {
            // One digit per box.
            boxes.forEachIndexed { i, b -> if (i < code.length) setText(b, code[i].toString()) }
        } else {
            setText(edits.first(), code)
        }
        root.refresh()
        val btn = findButton(root, listOf("verify", "confirm", "continue", "submit", "sign in", "log in", "next", "done"))
        btn?.let { clickable(it).performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    fun hidePad() {
        val v = pad ?: return
        pad = null
        shownDigits = null
        try { (svc.getSystemService(android.content.Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) { }
    }

    /** Fresh start each time the dash button is pressed. */
    fun reset() {
        signInTaps = 0
        lastTap = 0L
        emailNode = null
        passNode = null
        padDismissedUntil = 0L
        hidePad()
    }

    // ---------- Helpers ----------

    private fun round(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14f).toFloat()
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, svc.resources.displayMetrics).toInt()

    private fun nodeKey(n: AccessibilityNodeInfo): String {
        val r = android.graphics.Rect()
        n.getBoundsInScreen(r)
        return "${n.viewIdResourceName}|${n.windowId}|${r.top}|${n.isPassword}"
    }

    private fun setText(n: AccessibilityNodeInfo, value: String) {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findButton(root: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? {
        for (w in words) {
            val n = find(root, 0) { n ->
                val t = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase(Locale.UK)
                t == w && !n.isEditable && n.isEnabled
            }
            if (n != null) return n
        }
        return null
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        return c ?: n
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 30) return
        n.text?.let { if (!n.isPassword) out.add(it.toString()) }
        n.contentDescription?.let { out.add(it.toString()) }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, depth + 1) }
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

    private fun findAll(n: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>,
                        test: (AccessibilityNodeInfo) -> Boolean) {
        if (depth > 30) return
        if (test(n)) out.add(n)
        for (i in 0 until n.childCount) n.getChild(i)?.let { findAll(it, depth + 1, out, test) }
    }
}
