package uk.mark.obddash

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Cheapest petrol nearby, from the UK government's Fuel Finder scheme (every forecourt has to
 * report its prices). Needs a free developer login: the client ID and secret are typed into
 * Setup on the phone and kept there only (the repo is public).
 *
 * The API has no "near me" search, so once a week it downloads every forecourt and keeps the
 * ones within ~40 km; prices for those are refreshed once a day while the car is running.
 */
object FuelPrices {
    const val KEY_ID = "fuelFinderClientId"
    const val KEY_SECRET = "fuelFinderClientSecret"
    private const val BASE = "https://www.fuel-finder.service.gov.uk/api/v1"
    private const val KEEP_KM = 40.0

    class Station(val id: String, val name: String, val postcode: String, val lat: Double, val lon: Double)

    @Volatile private var stations: List<Station> = emptyList()
    @Volatile private var prices: Map<String, Double> = emptyMap()   // node id -> pence a litre (E10)
    @Volatile var status = "not set up"; private set
    @Volatile private var busy = false
    private val io = Executors.newSingleThreadExecutor()
    private var loaded = false

    fun hasKey(p: SharedPreferences) =
        !p.getString(KEY_ID, "").isNullOrBlank() && !p.getString(KEY_SECRET, "").isNullOrBlank()

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.UK).format(Date())

    /** Call now and then while driving; only goes online when something's actually due. */
    fun refreshIfDue(c: Context, p: SharedPreferences, la: Double, lo: Double, force: Boolean = false) {
        if (!loaded) load(c)
        if (busy || !hasKey(p)) return
        val stationsDue = stations.isEmpty() ||
            System.currentTimeMillis() - p.getLong("fuelStationsAt", 0L) > 7 * 86_400_000L ||
            Places.dist(la, lo, p.getFloat("fuelCentreLat", 0f).toDouble(), p.getFloat("fuelCentreLon", 0f).toDouble()) > 25_000
        val pricesDue = p.getString("fuelPricesDay", "") != today() || prices.isEmpty()
        if (!force && !stationsDue && !pricesDue) return
        // Don't retry a failure more than every 15 minutes.
        if (!force && System.currentTimeMillis() - p.getLong("fuelLastTry", 0L) < 15 * 60_000) return
        p.edit().putLong("fuelLastTry", System.currentTimeMillis()).apply()
        busy = true
        status = "updating…"
        io.execute {
            try {
                val token = token(p)
                if (stationsDue || force) {
                    val keep = ArrayList<Station>()
                    pages(token, "/pfs") { e ->
                        if (e.optBoolean("permanent_closure", false)) return@pages
                        val loc = e.optJSONObject("location") ?: return@pages
                        val sla = loc.optDouble("latitude", Double.NaN)
                        val slo = loc.optDouble("longitude", Double.NaN)
                        if (sla.isNaN() || slo.isNaN()) return@pages
                        if (Places.dist(la, lo, sla, slo) > KEEP_KM * 1000) return@pages
                        val name = e.optString("brand_name").ifEmpty { e.optString("trading_name") }
                        keep.add(Station(e.optString("node_id"), tidy(name, e.optString("trading_name")),
                            loc.optString("postcode"), sla, slo))
                    }
                    stations = keep
                    p.edit().putLong("fuelStationsAt", System.currentTimeMillis())
                        .putFloat("fuelCentreLat", la.toFloat()).putFloat("fuelCentreLon", lo.toFloat()).apply()
                }
                val ids = stations.map { it.id }.toHashSet()
                val got = HashMap<String, Double>()
                pages(token, "/pfs/fuel-prices") { e ->
                    val id = e.optString("node_id")
                    if (id !in ids) return@pages
                    val fps = e.optJSONArray("fuel_prices") ?: return@pages
                    var e10: Double? = null
                    var e5: Double? = null
                    for (i in 0 until fps.length()) {
                        val f = fps.getJSONObject(i)
                        val v = f.optDouble("price", Double.NaN)
                        if (v.isNaN() || v <= 0) continue
                        val pence = if (v < 10) v * 100 else v
                        when (f.optString("fuel_type").uppercase(Locale.UK)) {
                            "E10" -> e10 = pence
                            "E5" -> e5 = pence
                        }
                    }
                    (e10 ?: e5)?.let { got[id] = it }
                }
                prices = got
                p.edit().putString("fuelPricesDay", today()).apply()
                save(c)
                status = "${got.size} forecourts nearby, prices from today"
            } catch (e: Exception) {
                status = "couldn't update (${e.message ?: e.javaClass.simpleName})"
            } finally { busy = false }
        }
    }

    /** Cheapest within [km], nearest first among equal prices. */
    fun cheapest(la: Double, lo: Double, km: Double = 8.0, n: Int = 3): List<Triple<Station, Double, Double>> =
        stations.mapNotNull { s ->
            val price = prices[s.id] ?: return@mapNotNull null
            val d = Places.dist(la, lo, s.lat, s.lon)
            if (d > km * 1000) null else Triple(s, price, d / 1609.34)
        }.sortedWith(compareBy<Triple<Station, Double, Double>>({ it.second }, { it.third })).take(n)

    /** One line for Claude, or null if there's nothing to say. */
    fun describe(la: Double, lo: Double): String? {
        val list = cheapest(la, lo)
        if (list.isEmpty()) return null
        return "Cheapest unleaded (E10) nearby today: " + list.joinToString("; ") { (s, p, mi) ->
            String.format(Locale.UK, "%s %s %.1fp (%.1f miles away)", s.name, s.postcode, p, mi)
        }
    }

    // ---------- API ----------

    private fun token(p: SharedPreferences): String {
        val body = JSONObject()
            .put("client_id", p.getString(KEY_ID, "")?.trim())
            .put("client_secret", p.getString(KEY_SECRET, "")?.trim())
        val c = (URL("$BASE/oauth/generate_access_token").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("Content-Type", "application/json")
        }
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode == 401) throw Exception("ID or secret not accepted")
        if (c.responseCode !in 200..299) throw Exception("login HTTP ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        c.disconnect()
        val d = j.optJSONObject("data") ?: j
        return d.getString("access_token")
    }

    /** Walks every batch (500 a time) of a list endpoint. */
    private fun pages(token: String, path: String, each: (JSONObject) -> Unit) {
        var batch = 1
        while (batch < 60) {
            val c = (URL("$BASE$path?batch-number=" + URLEncoder.encode(batch.toString(), "UTF-8"))
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 60_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/json")
            }
            val code = c.responseCode
            if (code == 404) { c.disconnect(); return }
            if (code !in 200..299) { c.disconnect(); throw Exception("HTTP $code") }
            val text = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val arr: JSONArray = text.trim().let { t ->
                if (t.startsWith("[")) JSONArray(t)
                else JSONObject(t).let { o -> o.optJSONArray("data") ?: JSONArray() }
            }
            if (arr.length() == 0) return
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(each)
            if (arr.length() < 500) return
            batch++
        }
    }

    private fun tidy(brand: String, trading: String): String {
        val b = brand.trim().ifEmpty { trading.trim() }
        return b.lowercase(Locale.UK).split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.UK) } }
    }

    // ---------- Saved copy, so it works straight away after a restart ----------

    private fun file(c: Context) = File(c.filesDir, "fuel_prices.json")

    private fun save(c: Context) {
        try {
            val arr = JSONArray()
            for (s in stations) {
                arr.put(JSONObject().put("id", s.id).put("n", s.name).put("pc", s.postcode)
                    .put("la", s.lat).put("lo", s.lon).put("p", prices[s.id] ?: JSONObject.NULL))
            }
            file(c).writeText(arr.toString())
        } catch (_: Exception) {}
    }

    private fun load(c: Context) {
        loaded = true
        try {
            val f = file(c)
            if (!f.exists()) return
            val arr = JSONArray(f.readText())
            val st = ArrayList<Station>(); val pr = HashMap<String, Double>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val s = Station(o.getString("id"), o.getString("n"), o.optString("pc"), o.getDouble("la"), o.getDouble("lo"))
                st.add(s)
                if (!o.isNull("p")) pr[s.id] = o.getDouble("p")
            }
            stations = st; prices = pr
            status = "${pr.size} forecourts nearby (saved copy)"
        } catch (_: Exception) {}
    }
}
