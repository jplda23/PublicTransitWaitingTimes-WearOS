package com.example.metrotimes.presentation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray

/** A registered city's rough center, used only to pick which city's stops to load for a given GPS fix. */
private data class CityRegion(val id: String, val centerLat: Double, val centerLon: Double)

class CombinedStopRepository(private val context: Context) {

    // Each city's stops load lazily, on first actual need, and are cached from
    // then on - a user is only ever near one city at a time, so there's no
    // reason to hold every registered city's full stop list in memory (or
    // parse its JSON) for the whole app session. Adding a city is: bundle its
    // own assets/stops/<id>.json, add a case in stopsForCity(), and register
    // its center below.
    private val stopsByCity = mutableMapOf<String, List<Stop>>()

    private fun stopsForCity(cityId: String): List<Stop> =
        stopsByCity.getOrPut(cityId) {
            when (cityId) {
                "lisbon" -> loadLisbonStops()
                // "copenhagen" -> loadCopenhagenStops() - registered below already;
                // add the loader here once Copenhagen's bundled asset exists.
                else -> emptyList()
            }
        }

    private fun loadLisbonStops(): List<Stop> {
        val json = context.assets.open("stops/lisbon.json")
            .bufferedReader()
            .use { it.readText() }

        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            val metroCode = obj.optString("metroCode", null)
            val cpCode = obj.optString("cpCode", null)
            Stop(
                city = "lisbon",
                id = obj.getString("id"),
                name = obj.getString("name"),
                lat = obj.getDouble("lat"),
                lon = obj.getDouble("lon"),
                type = lisbonAgencyType(obj.optJSONArray("agencyIds").toStringList()),
                externalIds = buildMap {
                    // Every Lisbon stop is at least reachable through TML's hub by
                    // its own id, whether or not it also has a more specific live
                    // source below - see LisbonBusProvider.
                    put("lisbonBus", obj.getString("id"))
                    metroCode?.let { put("lisbonMetro", it) }
                    cpCode?.let { put("lisbonCp", it) }
                }
            )
        }
    }

    private fun JSONArray?.toStringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { getString(it) }

    // agency_id -> transport mode, confirmed by inspecting live data: exactly 4
    // lines under "2" with stop codes matching real Metro station abbreviations
    // (EC=Encarnação, MO=Moscavide, SS=São Sebastião); "1" line numbers match
    // real Carris bus routes; "3" pattern_ids are named Sintra/Azambuja/Sado,
    // matching CP train lines. Resolved once here at load time so Stop itself
    // never has to carry TML's own raw agency codes around.
    private fun lisbonAgencyType(agencyIds: List<String>): StopType =
        agencyIds.firstNotNullOfOrNull { LISBON_AGENCY_TYPE_MAP[it] } ?: StopType.UNKNOWN

    /**
     * Returns the [count] nearest stops to the given coordinates within [cityId]'s own
     * stops, nearest first, each paired with its distance in meters. Loads (and caches)
     * only that one city's stops asset; runs on Dispatchers.IO since that parse is real
     * (if local) work on first load, even though no network is involved.
     *
     * Callers are expected to resolve [cityId] once via [detectCityId] (e.g. right after
     * the first GPS fix of a session) and reuse it on every subsequent refresh, rather
     * than re-detecting on every call - which city you're in essentially never changes
     * mid-session, so there's no reason to recompute it every 30 seconds.
     */
    suspend fun nearestStops(cityId: String, lat: Double, lon: Double, count: Int = 5): List<Pair<Stop, Double>> =
        withContext(Dispatchers.IO) {
            stopsForCity(cityId)
                .map { it to haversineMeters(lat, lon, it.lat, it.lon) }
                .sortedBy { it.second }
                .take(count)
        }

    /** Nearest registered city to (lat, lon), or null if none are within MAX_CITY_DISTANCE_METERS. */
    fun detectCityId(lat: Double, lon: Double): String? =
        REGISTERED_CITIES
            .map { it.id to haversineMeters(lat, lon, it.centerLat, it.centerLon) }
            .minByOrNull { it.second }
            ?.takeIf { it.second <= MAX_CITY_DISTANCE_METERS }
            ?.first

    /** Looks up a Lisbon stop's name by its raw (TML) id - used to turn a trip's final visible stop into a readable destination. */
    fun nameForStopId(stopId: String): String? = stopsForCity("lisbon").find { it.id == stopId }?.name

    /** All of [cityId]'s bundled stops, for search - loads/parses that city's asset on first call same as nearestStops. */
    suspend fun allStops(cityId: String): List<Stop> = withContext(Dispatchers.IO) { stopsForCity(cityId) }

    /** Looks up a bundled stop by its uniqueId (city:id) - used to resolve a favorited stop back to its Stop, regardless of which city it's in. */
    fun stopById(uniqueId: String): Stop? {
        val cityId = uniqueId.substringBefore(':', missingDelimiterValue = "")
        return stopsForCity(cityId).find { it.uniqueId == uniqueId }
    }

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0

        // Generous enough to cover a whole metro area (commuter towns included)
        // without risking a false match to a city hundreds of km away.
        private const val MAX_CITY_DISTANCE_METERS = 50_000.0

        private val REGISTERED_CITIES = listOf(
            CityRegion(id = "lisbon", centerLat = 38.7223, centerLon = -9.1393),
            // Registered now so the app already recognizes Copenhagen GPS fixes,
            // even though its stops asset/provider don't exist yet - stopsForCity
            // just returns empty for it until both are added.
            CityRegion(id = "copenhagen", centerLat = 55.6761, centerLon = 12.5683)
        )

        private val LISBON_AGENCY_TYPE_MAP = mapOf(
            "1" to StopType.BUS,
            "2" to StopType.METRO,
            "3" to StopType.TRAIN,
            "4" to StopType.FERRY,
            "41" to StopType.BUS,
            "42" to StopType.BUS,
            "43" to StopType.BUS,
            "44" to StopType.BUS
        )

        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                    cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                    sin(dLon / 2) * sin(dLon / 2)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return EARTH_RADIUS_METERS * c
        }
    }
}
