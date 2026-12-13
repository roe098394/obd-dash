package uk.mark.obddash

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the car is and what's around it, from the phone's GPS and free OpenStreetMap data:
 *  - street and town (so Rusty knows where you are)
 *  - the speed limit of the road you're on
 *  - fixed speed cameras ahead (warned once each, about 400 yards out)
 *  - whether you're stopped at traffic lights, a level crossing, or crawling in traffic
 *
 * Only runs while the car is on (phone charging). Data use is small: one tiny lookup every
 * ~150 m for the speed limit, and the cameras/lights for the surrounding area every ~1 km.
 */
object Places {

    enum class Stop { MOVING, STOPPED, LIGHTS, LEVEL_CROSSING, TRAFFIC }

    interface Listener {
        fun onLimit(mph: Int?)
        fun onCamera(yards: Int, limitMph: Int?)
        fun onStopChanged(stop: Stop, seconds: Int)
        fun onOverLimit(mph: Int, limit: Int)
    }

    @Volatile var lat: Double? = null; private set
    @Volatile var lon: Double? = null; private set
    @Volatile var road: String? = null; private set
    @Volatile var town: String? = null; private set
    @Volatile var limitMph: Int? = null; private set
    @Volatile var stop = Stop.MOVING; private set
    @Volatile var cameraAheadYards: Int? = null; private set
    @Volatile private var bearing: Float? = null
    @Volatile private var gpsMph: Int? = null

    private class Node(val id: Long, val lat: Double, val lon: Double, val maxspeed: Int?)

    @Volatile private var cameras: List<Node> = emptyList()
    @Volatile private var lights: List<Node> = emptyList()
    @Volatile private var crossings: List<Node> = emptyList()

    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private var lm: LocationManager? = null
    private var listener: Listener? = null
    private var appCtx: Context? = null

    // What's been fetched, and from where.
    private var packLat = 0.0; private var packLon = 0.0; private var packAt = 0L
    @Volatile private var packBusy = false
    private var limitLat = 0.0; private var limitLon = 0.0; private var limitAt = 0L
    @Volatile private var limitBusy = false
    private var geoLat = 0.0; private var geoLon = 0.0; private var geoAt = 0L
    @Volatile private var geoBusy = false

    private val warned = HashMap<Long, Long>()
    private val history = ArrayDeque<Pair<Long, Int>>()   // (time, mph) for the last few minutes
    private var stoppedSince = 0L
    private var overSince = 0L
    private var lastOverNag = 0L

    fun hasPermission(c: Context) =
        c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Start following the GPS. Returns false if location permission hasn't been given. */
    @SuppressLint("MissingPermission")
    fun start(c: Context, l: Listener): Boolean {
        listener = l
        appCtx = c.applicationContext
        if (!hasPermission(c)) return false
        if (lm != null) return true
        val m = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps, Looper.getMainLooper())
            lm = m
            true
        } catch (_: Exception) { false }
    }

    fun stop() {
        try { lm?.removeUpdates(gps) } catch (_: Exception) {}
        lm = null
        gpsMph = null
        cameraAheadYards = null
        stoppedSince = 0L; overSince = 0L
        history.clear()
        if (stop != Stop.MOVING) { stop = Stop.MOVING }
    }

    val running get() = lm != null

    private val gps = object : LocationListener {
        override fun onLocationChanged(loc: Location) = update(loc)
        @Deprecated("old API") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    /** Best speed we've got: the car's own reading, otherwise the GPS. */
    fun mphNow(): Int? =
        CarState.speedKmh?.let { (it * 0.621371).roundToInt() }.takeIf { CarState.connected } ?: gpsMph

    // ---------- Miles while the dongle isn't connected ----------
    private var prevLa = 0.0
    private var prevLo = 0.0
    private var prevAt = 0L
    private var gapKm = 0.0

    /** Distance driven on GPS alone since last asked (the dongle wasn't giving a speed). */
    @Synchronized fun takeGapKm(): Double { val k = gapKm; gapKm = 0.0; return k }

    @Synchronized private fun countGap(loc: Location) {
        if (!loc.hasAccuracy() || loc.accuracy > 30f) return
        val now = android.os.SystemClock.elapsedRealtime()
        val obdQuiet = now - CarState.obdSpeedAt > 5_000
        if (prevAt != 0L && now - prevAt < 30_000 && obdQuiet && loc.hasSpeed() && loc.speed > 1.5f) {
            val d = dist(prevLa, prevLo, loc.latitude, loc.longitude)
            // Ignore GPS jumps: nothing the C1 does covers more than ~70 m a second.
            if (d < (now - prevAt) / 1000.0 * 70 + 20) gapKm += d / 1000.0
        }
        prevLa = loc.latitude; prevLo = loc.longitude; prevAt = now
    }

    private fun update(loc: Location) {
        countGap(loc)
        val la = loc.latitude
        val lo = loc.longitude
        lat = la; lon = lo
        gpsMph = if (loc.hasSpeed()) (loc.speed * 2.23694f).roundToInt() else null
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 2f) bearing = loc.bearing
        val now = System.currentTimeMillis()

        if (packAt == 0L || dist(la, lo, packLat, packLon) > 900 || now - packAt > 20 * 60_000) fetchPack(la, lo)
        if (now - limitAt > 6_000 && (limitAt == 0L || dist(la, lo, limitLat, limitLon) > 150)) fetchLimit(la, lo)
        if (now - geoAt > 30_000 && (geoAt == 0L || dist(la, lo, geoLat, geoLon) > 300)) fetchPlaceName(la, lo)

        val mph = mphNow() ?: 0
        checkCameras(la, lo, mph, now)
        checkStopped(la, lo, mph, now)
        checkOverLimit(mph, now)
    }

    // ---------- Speed cameras ----------

    private fun checkCameras(la: Double, lo: Double, mph: Int, now: Long) {
        val heading = bearing
        var nearest: Int? = null
        warned.entries.removeAll { now - it.value > 10 * 60_000 }
        for (c in cameras) {
            val d = dist(la, lo, c.lat, c.lon)
            if (d > 600) continue
            if (heading == null || mph < 10) continue
            if (angleDiff(heading, bearingTo(la, lo, c.lat, c.lon)) > 35f) continue   // not ahead of us
            val yards = (d * 1.0936).roundToInt()
            if (nearest == null || yards < nearest) nearest = yards
            if (d < 420 && !warned.containsKey(c.id)) {
                warned[c.id] = now
                val rounded = ((yards + 25) / 50) * 50
                val l = listener
                val limit = c.maxspeed ?: limitMph
                main.post { l?.onCamera(rounded.coerceAtLeast(50), limit) }
            }
        }
        cameraAheadYards = nearest
    }

    // ---------- Stopped / traffic ----------

    private fun checkStopped(la: Double, lo: Double, mph: Int, now: Long) {
        history.addLast(now to mph)
        while (history.isNotEmpty() && now - history.first().first > 180_000) history.removeFirst()

        val crawling = run {
            if (history.size < 2 || now - history.first().first < 150_000) return@run false
            val avg = history.sumOf { it.second } / history.size.toDouble()
            val max = history.maxOf { it.second }
            avg < 8 && max < 22 && (limitMph ?: 30) >= 30
        }

        val kind: Stop
        var secs = 0
        if (mph < 2) {
            if (stoppedSince == 0L) stoppedSince = now
            secs = ((now - stoppedSince) / 1000).toInt()
            kind = when {
                secs < 4 -> stop
                crossings.any { dist(la, lo, it.lat, it.lon) < 80 } -> Stop.LEVEL_CROSSING
                lights.any { dist(la, lo, it.lat, it.lon) < 45 } -> Stop.LIGHTS
                crawling -> Stop.TRAFFIC
                else -> Stop.STOPPED
            }
        } else {
            stoppedSince = 0L
            kind = if (crawling) Stop.TRAFFIC else Stop.MOVING
        }
        if (kind != stop) {
            stop = kind
            val l = listener
            main.post { l?.onStopChanged(kind, secs) }
        }
    }

    /** How long we've been sat still, in seconds (0 if moving). */
    fun stoppedSeconds(): Int =
        if (stoppedSince == 0L) 0 else ((System.currentTimeMillis() - stoppedSince) / 1000).toInt()

    // ---------- Over the limit ----------

    private fun checkOverLimit(mph: Int, now: Long) {
        val limit = limitMph
        if (limit != null && mph >= limit + 4) {
            if (overSince == 0L) overSince = now
            if (now - overSince > 15_000 && now - lastOverNag > 4 * 60_000) {
                lastOverNag = now
                val l = listener
                main.post { l?.onOverLimit(mph, limit) }
            }
        } else {
            overSince = 0L
        }
    }

    // ---------- Fetching from OpenStreetMap ----------

    private fun fetchPack(la: Double, lo: Double) {
        if (packBusy) return
        packBusy = true
        packAt = System.currentTimeMillis(); packLat = la; packLon = lo
        io.execute {
            try {
                val q = """
                    [out:json][timeout:25];
                    (
                      node(around:3000,$la,$lo)[highway=speed_camera];
                      node(around:1200,$la,$lo)[highway=traffic_signals];
                      node(around:1200,$la,$lo)[crossing=traffic_signals];
                      node(around:3000,$la,$lo)[railway=level_crossing];
                    );
                    out body;
                """.trimIndent()
                val els = JSONObject(overpass(q)).getJSONArray("elements")
                val cams = ArrayList<Node>(); val lts = ArrayList<Node>(); val xs = ArrayList<Node>()
                for (i in 0 until els.length()) {
                    val e = els.getJSONObject(i)
                    val t = e.optJSONObject("tags") ?: JSONObject()
                    val n = Node(e.getLong("id"), e.getDouble("lat"), e.getDouble("lon"), parseLimit(t.optString("maxspeed")))
                    when {
                        t.optString("highway") == "speed_camera" -> cams.add(n)
                        t.optString("railway") == "level_crossing" -> xs.add(n)
                        else -> lts.add(n)
                    }
                }
                cameras = cams; lights = lts; crossings = xs
            } catch (_: Exception) {
                packAt = System.currentTimeMillis() - 19 * 60_000   // try again in about a minute
            } finally { packBusy = false }
        }
    }

    private val roadTypes = setOf(
        "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential",
        "living_street", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link", "road"
    )

    private fun fetchLimit(la: Double, lo: Double) {
        if (limitBusy) return
        limitBusy = true
        limitAt = System.currentTimeMillis(); limitLat = la; limitLon = lo
        io.execute {
            try {
                val q = "[out:json][timeout:10];way(around:18,$la,$lo)[highway];out tags;"
                val els = JSONObject(overpass(q)).getJSONArray("elements")
                var best: JSONObject? = null
                var bestScore = -1
                val myRoad = road
                for (i in 0 until els.length()) {
                    val t = els.getJSONObject(i).optJSONObject("tags") ?: continue
                    val type = t.optString("highway")
                    if (type !in roadTypes) continue
                    var score = 1
                    if (t.has("maxspeed")) score += 2
                    if (myRoad != null && t.optString("name").equals(myRoad, ignoreCase = true)) score += 4
                    if (score > bestScore) { bestScore = score; best = t }
                }
                val t = best
                val mph = when {
                    t == null -> limitMph   // nothing found – keep what we had
                    t.has("maxspeed") -> parseLimit(t.optString("maxspeed"))
                    t.optString("highway").startsWith("motorway") -> 70
                    else -> null
                }
                if (mph != limitMph) {
                    limitMph = mph
                    val l = listener
                    main.post { l?.onLimit(mph) }
                }
            } catch (_: Exception) {
                limitAt = System.currentTimeMillis() - 3_000
            } finally { limitBusy = false }
        }
    }

    private fun fetchPlaceName(la: Double, lo: Double) {
        if (geoBusy) return
        geoBusy = true
        geoAt = System.currentTimeMillis(); geoLat = la; geoLon = lo
        io.execute {
            try {
                var r: String? = null
                var t: String? = null
                try {
                    @Suppress("DEPRECATION")
                    val a = appCtx?.let { Geocoder(it, Locale.UK).getFromLocation(la, lo, 1) }?.firstOrNull()
                    if (a != null) {
                        r = a.thoroughfare
                        t = a.subLocality ?: a.locality ?: a.subAdminArea
                    }
                } catch (_: Exception) {}
                if (r == null || t == null) {
                    val j = JSONObject(get("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=17&lat=$la&lon=$lo"))
                    val ad = j.optJSONObject("address")
                    if (ad != null) {
                        if (r == null) r = ad.optString("road").ifEmpty { null }
                        if (t == null) t = listOf("suburb", "village", "town", "city").firstNotNullOfOrNull { k -> ad.optString(k).ifEmpty { null } }
                    }
                }
                if (r != null) road = r
                if (t != null) town = t
            } catch (_: Exception) {
                geoAt = System.currentTimeMillis() - 20_000
            } finally { geoBusy = false }
        }
    }

    /** "30 mph" → 30, "GB:nsl_single" → 60, "48" (km/h) → 30. */
    fun parseLimit(raw: String?): Int? {
        val s = raw?.trim()?.lowercase(Locale.UK) ?: return null
        if (s.isEmpty()) return null
        if (s.contains("nsl_dual") || s.contains("motorway")) return 70
        if (s.contains("nsl") || s == "national") return 60
        val n = Regex("(\\d+)").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (s.contains("mph")) n else ((n * 0.621371) / 5).roundToInt() * 5
    }

    // ---------- For Rusty ----------

    /** Plain words for Claude about where we are. */
    fun describe(): String {
        if (lat == null) return "Location: GPS not on yet\n"
        val sb = StringBuilder()
        val where = listOfNotNull(road, town).joinToString(", ")
        sb.append("Location (GPS): ${where.ifEmpty { "somewhere around Newcastle (street not known yet)" }}\n")
        limitMph?.let { sb.append("Speed limit here: $it mph\n") }
        when (stop) {
            Stop.LIGHTS -> sb.append("Right now: stopped at traffic lights (${stoppedSeconds()} s so far)\n")
            Stop.LEVEL_CROSSING -> sb.append("Right now: waiting at a railway level crossing (${stoppedSeconds()} s so far)\n")
            Stop.TRAFFIC -> sb.append("Right now: stuck in slow, stop-start traffic\n")
            Stop.STOPPED -> sb.append("Right now: stopped (${stoppedSeconds()} s), probably parked or dropping off\n")
            Stop.MOVING -> {}
        }
        cameraAheadYards?.let { sb.append("Fixed speed camera ahead in about $it yards\n") }
        val la = lat; val lo = lon
        if (la != null && lo != null) FuelPrices.describe(la, lo)?.let { sb.append(it).append('\n') }
        return sb.toString()
    }

    // ---------- Small helpers ----------

    private fun overpass(q: String): String {
        val body = "data=" + URLEncoder.encode(q, "UTF-8")
        var last: Exception? = null
        for (host in listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")) {
            try {
                val c = (URL(host).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true
                    connectTimeout = 10_000; readTimeout = 25_000
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode !in 200..299) { c.disconnect(); throw Exception("HTTP ${c.responseCode}") }
                return c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
            } catch (e: Exception) { last = e }
        }
        throw last ?: Exception("overpass")
    }

    private fun get(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        if (c.responseCode !in 200..299) { c.disconnect(); throw Exception("HTTP ${c.responseCode}") }
        return c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
    }

    private const val USER_AGENT = "C1Dash/1.0 (personal car dashboard; github.com/roe098394/obd-dash)"

    /** Metres between two points. */
    fun dist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val r = 6_371_000.0
        val dLa = Math.toRadians(la2 - la1)
        val dLo = Math.toRadians(lo2 - lo1)
        val a = sin(dLa / 2) * sin(dLa / 2) +
            cos(Math.toRadians(la1)) * cos(Math.toRadians(la2)) * sin(dLo / 2) * sin(dLo / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun bearingTo(la1: Double, lo1: Double, la2: Double, lo2: Double): Float {
        val y = sin(Math.toRadians(lo2 - lo1)) * cos(Math.toRadians(la2))
        val x = cos(Math.toRadians(la1)) * sin(Math.toRadians(la2)) -
            sin(Math.toRadians(la1)) * cos(Math.toRadians(la2)) * cos(Math.toRadians(lo2 - lo1))
        return ((Math.toDegrees(atan2(y, x)) + 360) % 360).toFloat()
    }

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }
}
