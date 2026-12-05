package uk.mark.obddash

import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live car numbers shared between the dash and the companion screen.
 * The dash (MainActivity) fills this in as readings arrive; the companion reads it
 * to fill its strip, colour its eyes and tell Claude what the car is doing.
 */
object CarState {
    @Volatile var connected = false
    @Volatile var rpm: Int? = null
    @Volatile var speedKmh: Int? = null
    @Volatile var coolantC: Int? = null
    @Volatile var intakeC: Int? = null
    @Volatile var loadPct: Int? = null
    @Volatile var volts: Float? = null

    @Volatile var litres: Double? = null
    @Volatile var milesLeft: Double? = null
    @Volatile var milesSinceLight: Double? = null
    @Volatile var mpg: Double? = null
    @Volatile var pricePence: Float? = null

    @Volatile var todayMiles = 0.0
    @Volatile var driveMins = 0
    @Volatile var idleMins = 0
    @Volatile var fuelCostToday = 0.0

    @Volatile var faultCodes: List<String> = emptyList()

    /** 0 = all fine, 1 = keep an eye on it (amber), 2 = sort it now (red). */
    val warnLevel: Int
        get() {
            val c = coolantC
            val v = volts
            val m = milesLeft
            val since = milesSinceLight
            val running = (rpm ?: 0) > 500
            return when {
                c != null && c >= 105 -> 2
                since != null && since >= MainActivity.FUEL_LIGHT_WARN_MILES -> 2
                m != null && m < 10 -> 2
                running && v != null && v < 12.8f -> 1
                m != null && m < 25 -> 1
                faultCodes.isNotEmpty() -> 1
                else -> 0
            }
        }

    /** What the car is doing right now, in plain words, for Claude. */
    fun describe(): String {
        val sb = StringBuilder()
        val now = SimpleDateFormat("EEEE d MMMM, HH:mm", Locale.UK).format(Date())
        sb.append("Time: $now\n")
        sb.append(if (connected) "OBD dongle: connected\n" else "OBD dongle: not connected (live engine numbers unknown)\n")
        if (connected) {
            rpm?.let { sb.append("Revs: $it rpm\n") }
            speedKmh?.let { sb.append("Speed: ${(it * 0.621371).toInt()} mph\n") }
            coolantC?.let { sb.append("Coolant: $it °C\n") }
            intakeC?.let { sb.append("Intake air: $it °C\n") }
            loadPct?.let { sb.append("Engine load: $it%\n") }
            volts?.let { sb.append(String.format(Locale.UK, "Battery: %.1f V\n", it)) }
        }
        litres?.let { sb.append(String.format(Locale.UK, "Fuel in tank (estimate): %.1f litres of 35\n", it)) }
        milesLeft?.let { sb.append("Miles of fuel left (estimate): ${it.toInt()}\n") }
        milesSinceLight?.let { sb.append("Fuel light is ON, ${it.toInt()} miles driven since it came on\n") }
        mpg?.let { sb.append(String.format(Locale.UK, "Average: %.0f mpg\n", it)) }
        pricePence?.let { sb.append(String.format(Locale.UK, "Last fuel price paid: %.1fp a litre\n", it)) }
        sb.append(String.format(Locale.UK, "Today: %.1f miles, %d min driving, %d min idling, about £%.2f of fuel used\n",
            todayMiles, driveMins, idleMins, fuelCostToday))
        sb.append(if (faultCodes.isEmpty()) "Stored fault codes: none\n" else "Stored fault codes: ${faultCodes.joinToString(", ")}\n")
        return sb.toString()
    }
}

/** Today's delivery earnings against the daily target, reset each day. */
object Earnings {
    private const val KEY_DATE = "earnDate"
    private const val KEY_TODAY = "earnToday"
    const val KEY_TARGET = "earnTarget"

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.UK).format(Date())

    fun today(prefs: SharedPreferences): Double {
        if (prefs.getString(KEY_DATE, "") != today()) return 0.0
        return prefs.getFloat(KEY_TODAY, 0f).toDouble()
    }

    fun target(prefs: SharedPreferences): Double = prefs.getFloat(KEY_TARGET, 121f).toDouble()

    fun add(prefs: SharedPreferences, pounds: Double) = set(prefs, today(prefs) + pounds)

    fun set(prefs: SharedPreferences, pounds: Double) {
        prefs.edit().putString(KEY_DATE, today()).putFloat(KEY_TODAY, pounds.coerceAtLeast(0.0).toFloat()).apply()
    }
}
