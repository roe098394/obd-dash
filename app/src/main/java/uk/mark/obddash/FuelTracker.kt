package uk.mark.obddash

import android.content.SharedPreferences

/**
 * Estimates fuel left in the C1 from revs and engine load, and learns to be more accurate
 * each time the fuel light comes on.
 *
 * Fuel flow comes from how much air the 1.0 engine pulls in (revs × load × engine size),
 * divided by the petrol air/fuel ratio. A correction factor is tuned every time the user
 * says "fuel light just came on", because we then know roughly how much was really used.
 */
class FuelTracker(private val prefs: SharedPreferences) {

    /** Litres in the tank, or null until the user has told us a starting point. */
    var litres: Double? = prefs.getFloat("fuelL", -1f).toDouble().takeIf { it >= 0 }
        private set

    private var factor = prefs.getFloat("fuelFactor", 1f).toDouble()
    private var usedSinceLight = prefs.getFloat("fuelUsedSinceLight", 0f).toDouble()
    private var addedSinceLight = prefs.getFloat("fuelAddedSinceLight", 0f).toDouble()
    private var lightSeen = prefs.getBoolean("fuelLightSeen", false)

    /** Miles driven since "Fuel light just came on" was tapped, or null once fuel is added. */
    var milesSinceLight: Double? = prefs.getFloat("fuelMilesSinceLight", -1f).toDouble().takeIf { it >= 0 }
        private set

    // Long-run economy, for the miles-left figure.
    private var totalMiles = prefs.getFloat("fuelTotalMiles", 0f).toDouble()
    private var totalLitres = prefs.getFloat("fuelTotalLitres", 0f).toDouble()

    var lastPricePence: Float = prefs.getFloat("fuelPrice", 145.9f)
        private set

    /** Miles per gallon: learned once there's enough driving, otherwise a typical C1 figure. */
    val mpg: Double
        get() = if (totalMiles > 30 && totalLitres > 1) (totalMiles / (totalLitres / LITRES_PER_GALLON)) else 55.0

    val milesLeft: Double?
        get() = litres?.let { it / LITRES_PER_GALLON * mpg }

    /** Called with each reading. hours = time since the last reading. */
    /** Returns the litres used during this step. */
    fun tick(rpm: Int?, loadPct: Int?, speedKmh: Int?, hours: Double): Double {
        if (hours > 0 && speedKmh != null) milesSinceLight = milesSinceLight?.plus(speedKmh * hours * 0.621371)
        if (rpm == null || rpm < 300 || hours <= 0) return 0.0
        val load = (loadPct ?: 25).coerceIn(5, 100)
        val airGramsPerSec = ENGINE_LITRES * rpm / 120.0 * load / 100.0 * AIR_GRAMS_PER_LITRE
        val fuelLitresPerHour = airGramsPerSec / AFR / PETROL_GRAMS_PER_LITRE * 3600 * factor
        val used = fuelLitresPerHour * hours
        usedSinceLight += used
        totalLitres += used
        totalMiles += (speedKmh ?: 0) * hours * 0.621371
        litres = litres?.let { (it - used).coerceAtLeast(0.0) }
        return used
    }

    /** Miles driven while the dongle was off (counted from GPS): use the learned mpg. */
    fun gapMiles(miles: Double): Double {
        if (miles <= 0) return 0.0
        milesSinceLight = milesSinceLight?.plus(miles)
        val used = miles / mpg * LITRES_PER_GALLON
        usedSinceLight += used
        litres = litres?.let { (it - used).coerceAtLeast(0.0) }
        return used
    }

    fun addFuel(pounds: Double, pencePerLitre: Float) {
        val added = pounds * 100 / pencePerLitre
        lastPricePence = pencePerLitre
        addedSinceLight += added
        milesSinceLight = null
        litres = ((litres ?: LIGHT_LITRES) + added).coerceAtMost(TANK_LITRES)
        save()
    }

    /** Set the tank to a known level by hand (e.g. after moving the dash to another phone profile). */
    fun setLitres(l: Double) {
        litres = l.coerceIn(0.0, TANK_LITRES)
        save()
    }

    /**
     * The fuel light has just come on: about 5 litres left. Re-tune the estimate from this –
     * unless [learn] is false (the phone was off for some of the driving, so the count is short).
     */
    fun fuelLightOn(learn: Boolean = true) {
        val known = litres
        if (learn && lightSeen && known != null && usedSinceLight > 3) {
            // From the last light to now we really used (5 + added − 5) = added litres.
            val reallyUsed = addedSinceLight
            if (reallyUsed > 3) {
                val wanted = factor * reallyUsed / usedSinceLight
                factor = (factor * 0.5 + wanted * 0.5).coerceIn(0.5, 2.0)
            }
        }
        lightSeen = true
        milesSinceLight = 0.0
        litres = LIGHT_LITRES
        usedSinceLight = 0.0
        addedSinceLight = 0.0
        save()
    }

    fun save() {
        prefs.edit()
            .putFloat("fuelL", (litres ?: -1.0).toFloat())
            .putFloat("fuelFactor", factor.toFloat())
            .putFloat("fuelUsedSinceLight", usedSinceLight.toFloat())
            .putFloat("fuelAddedSinceLight", addedSinceLight.toFloat())
            .putBoolean("fuelLightSeen", lightSeen)
            .putFloat("fuelMilesSinceLight", (milesSinceLight ?: -1.0).toFloat())
            .putFloat("fuelTotalMiles", totalMiles.toFloat())
            .putFloat("fuelTotalLitres", totalLitres.toFloat())
            .putFloat("fuelPrice", lastPricePence)
            .apply()
    }

    companion object {
        const val ENGINE_LITRES = 0.998      // C1 1.0 three-cylinder
        const val AIR_GRAMS_PER_LITRE = 1.184
        const val AFR = 14.7                 // petrol air/fuel ratio
        const val PETROL_GRAMS_PER_LITRE = 745.0
        const val TANK_LITRES = 35.0
        const val LIGHT_LITRES = 5.0         // roughly what's left when the C1's light comes on
        const val LITRES_PER_GALLON = 4.546
    }
}
