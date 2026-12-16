package uk.mark.obddash

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * C1 Home: a simple landscape home screen for the car radio.
 *
 * Big tiles for the pinned car apps, a clock, the Christmas countdown and the battery along the
 * top, and an "All apps" page. Tap a tile to open it; hold a tile to unpin it. On the All apps
 * page, tap to open and hold to pin. No ads, no search bar, no feed.
 *
 * While it's running it also holds the whole phone in landscape (a 1-pixel invisible overlay that
 * asks for landscape), so other apps don't flip to portrait on the radio.
 */
class LauncherActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("dash", Context.MODE_PRIVATE) }
    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var batteryText: TextView
    private lateinit var xmasText: TextView
    private lateinit var body: FrameLayout
    private var showingAll = false
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            showClock()
            if (::batteryText.isInitialized)
                registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { showBattery(it) }
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Power.dimPanel(this)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        buildUi()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { showBattery(it) }
        LandscapeLock.hold(this)
    }

    override fun onResume() {
        super.onResume()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        hideSystemBars()
        handler.removeCallbacks(tick)
        tick.run()
        LandscapeLock.hold(this)
        showPinned()
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    /** Home button while already home, or Back: go back to the pinned tiles. */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (showingAll) showPinned()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingAll) showPinned()
        // Otherwise do nothing: this is the home screen.
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // ---------- Layout ----------

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = CarbonDrawable(resources.displayMetrics.density)
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        clockText = text(40f, Color.WHITE).apply { setPadding(0, 0, dp(14f), 0) }
        dateText = text(18f, Look.TEXT_LABEL)
        top.addView(clockText)
        top.addView(dateText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        xmasText = text(22f, Color.rgb(255, 80, 80)).apply { setPadding(0, 0, dp(18f), 0) }
        top.addView(xmasText)
        batteryText = text(22f, Color.WHITE)
        top.addView(batteryText)
        EmmaActivity.tripleTap(batteryText) // hidden: tap 3 times for Emma
        root.addView(top, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun text(size: Float, color: Int) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
    }

    // ---------- Pinned tiles ----------

    private data class App(val pkg: String, val label: String, val icon: Drawable?)

    private fun pins(): MutableList<String> {
        val saved = prefs.getString(KEY_PINS, null)
        val list = saved?.split(',')?.filter { it.isNotBlank() }?.toMutableList() ?: defaultPins()
        return list.filter { isLaunchable(it) }.toMutableList()
    }

    private fun savePins(list: List<String>) {
        prefs.edit().putString(KEY_PINS, list.joinToString(",")).apply()
    }

    private fun defaultPins(): MutableList<String> {
        val dialer = try {
            packageManager.resolveActivity(Intent(Intent.ACTION_DIAL), 0)?.activityInfo?.packageName
        } catch (_: Exception) { null }
        return listOfNotNull(
            packageName,                         // C1 Dash
            "com.google.android.apps.maps",
            "com.whatsapp",
            "com.android.chrome",
            "com.sagetech.mirroringapp",
            dialer,
        ).distinct().toMutableList()
    }

    private fun isLaunchable(pkg: String) = packageManager.getLaunchIntentForPackage(pkg) != null

    private fun appFor(pkg: String): App? = try {
        val ai = packageManager.getApplicationInfo(pkg, 0)
        App(pkg, if (pkg == packageName) "C1 Dash" else packageManager.getApplicationLabel(ai).toString(),
            packageManager.getApplicationIcon(ai))
    } catch (_: Exception) { null }

    private fun showPinned() {
        showingAll = false
        body.removeAllViews()
        val apps = pins().mapNotNull { appFor(it) }
        val cells = apps.map { app ->
            tile(app.icon, app.label, onTap = { launch(app.pkg) }, onHold = { confirmUnpin(app) })
        } + tile(null, "All apps", onTap = { showAll() }, onHold = null, glyph = "⋯")
        body.addView(grid(cells, columns = 4, rowsVisible = 2, scroll = cells.size > 8))
    }

    private fun confirmUnpin(app: App) {
        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(arrayOf("Unpin from home", "Move to the front", "Cancel")) { _, which ->
                val list = pins()
                when (which) {
                    0 -> { list.remove(app.pkg); savePins(list); showPinned() }
                    1 -> { list.remove(app.pkg); list.add(0, app.pkg); savePins(list); showPinned() }
                }
            }
            .show()
    }

    // ---------- All apps ----------

    private fun showAll() {
        showingAll = true
        body.removeAllViews()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            packageManager.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .mapNotNull { appFor(it) }
                .sortedBy { it.label.lowercase(Locale.UK) }
        } catch (_: Exception) { emptyList() }
        val pinned = pins().toSet()
        val cells = listOf(tile(null, "Back", onTap = { showPinned() }, onHold = null, glyph = "←")) +
            apps.map { app ->
                tile(app.icon, app.label + if (app.pkg in pinned) " ★" else "",
                    onTap = { launch(app.pkg) },
                    onHold = { togglePin(app) })
            }
        body.addView(grid(cells, columns = 5, rowsVisible = 2, scroll = true))
    }

    private fun togglePin(app: App) {
        val list = pins()
        if (app.pkg in list) list.remove(app.pkg) else list.add(app.pkg)
        savePins(list)
        android.widget.Toast.makeText(this,
            if (app.pkg in list) "${app.label} pinned to home" else "${app.label} unpinned",
            android.widget.Toast.LENGTH_SHORT).show()
        showAll()
    }

    // ---------- Tiles & grid ----------

    private fun tile(icon: Drawable?, label: String, onTap: () -> Unit, onHold: (() -> Unit)?, glyph: String? = null): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val bevel = BevelDrawable(resources.displayMetrics.density)
            background = bevel
            setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
            isClickable = true
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> bevel.pressed = true
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> bevel.pressed = false
                }
                false
            }
            setOnClickListener { onTap() }
            if (onHold != null) setOnLongClickListener { onHold(); true }
        }
        if (icon != null) {
            box.addView(ImageView(this).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            box.addView(TextView(this).apply {
                text = glyph ?: ""
                textSize = 44f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4f), 0, 0)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return box
    }

    /**
     * Lays the cells out [columns] across. Each row is a fixed share of the body's height so that
     * [rowsVisible] rows fill the screen; anything beyond that scrolls.
     */
    private fun grid(cells: List<View>, columns: Int, rowsVisible: Int, scroll: Boolean): View {
        val holder = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = cells.chunked(columns)
        holder.post {
            val rowH = (holder.height / rowsVisible).coerceAtLeast(dp(90f))
            col.removeAllViews()
            for (r in rows) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (i in 0 until columns) {
                    val cell = r.getOrNull(i) ?: View(this)
                    (cell.parent as? android.view.ViewGroup)?.removeView(cell)
                    row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        .apply { setMargins(dp(6f), dp(6f), dp(6f), dp(6f)) })
                }
                col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowH))
            }
        }
        if (scroll) {
            val sv = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
            sv.addView(col)
            holder.addView(sv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        } else {
            holder.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        return holder
    }

    // ---------- Actions ----------

    private fun launch(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg) ?: return
        LandscapeLock.hold(this)
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Couldn't open that app", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Top bar ----------

    private fun showClock() {
        clockText.text = SimpleDateFormat("HH:mm", Locale.UK).format(Date())
        dateText.text = SimpleDateFormat("EEE d MMM", Locale.UK).format(Date())
        val today = java.time.LocalDate.now()
        var xmas = java.time.LocalDate.of(today.year, 12, 25)
        if (today.isAfter(xmas)) xmas = xmas.plusYears(1)
        val days = java.time.temporal.ChronoUnit.DAYS.between(today, xmas)
        xmasText.text = when (days) {
            0L -> "🎄 Merry Christmas!"
            1L -> "🎄 1 day"
            else -> "🎄 $days days"
        }
        xmasText.visibility = if (days <= 60) View.VISIBLE else View.GONE
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = showBattery(intent)
    }

    private fun showBattery(i: Intent) {
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        val plugged = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
        if (level < 0) return
        val pct = level * 100 / scale.coerceAtLeast(1)
        val ma = Power.currentMa(this)
        batteryText.text = (if (plugged) "⚡" else "") + "$pct%" + Power.currentLabel(this)
        batteryText.setTextColor(
            if ((pct <= 15 && !plugged) || (plugged && ma != null && ma < 0)) Look.AMBER else Color.WHITE)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    companion object {
        private const val KEY_PINS = "homePins"
    }
}

/**
 * Holds the whole phone in landscape with an invisible 1-pixel overlay that asks for landscape.
 * Needs "Display over other apps" for C1 Dash (the dash already asks for it).
 */
object LandscapeLock {
    private var view: View? = null

    fun hold(ctx: Context) {
        if (view != null) return
        val app = ctx.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        val v = View(app)
        try {
            (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, lp)
            view = v
        } catch (_: Exception) { }
    }
}
