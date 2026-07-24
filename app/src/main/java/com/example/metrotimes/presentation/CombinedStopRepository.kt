package com.example.metrotimes.presentation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray

class CombinedStopRepository(private val context: Context) {

    // Bundled from TML's stops list at build time (see scripts/build_stops_asset.js) -
    // stop locations barely change, so there's no reason to hit the network (an ~11 MB
    // payload with dozens of fields we don't use) on every cold start just to find the
    // nearest stop. Only live arrivals are fetched at runtime.
    private val stops: List<Stop> by lazy { loadStops() }
    private val stopsById: Map<String, Stop> by lazy { stops.associateBy { it.id } }

    private fun loadStops(): List<Stop> {
        val json = context.assets.open("stops.json")
            .bufferedReader()
            .use { it.readText() }

        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            Stop(
                id = obj.getString("id"),
                name = obj.getString("name"),
                lat = obj.getDouble("lat"),
                lon = obj.getDouble("lon"),
                agencyIds = obj.optJSONArray("agencyIds").toStringList(),
                metroCode = obj.optString("metroCode", null),
                cpCode = obj.optString("cpCode", null)
            )
        }
    }

    private fun JSONArray?.toStringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { getString(it) }

    /**
     * Returns the [count] nearest stops to the given coordinates, nearest first, each
     * paired with its distance in meters. Parses the bundled stops asset on first
     * call; runs on Dispatchers.IO since that parse is real (if local) work, even
     * though no network is involved.
     */
    suspend fun nearestStops(lat: Double, lon: Double, count: Int = 5): List<Pair<Stop, Double>> =
        withContext(Dispatchers.IO) {
            stops
                .map { it to haversineMeters(lat, lon, it.lat, it.lon) }
                .sortedBy { it.second }
                .take(count)
        }

    /** Looks up a bundled stop's name by id - used to turn a trip's final visible stop into a readable destination. */
    fun nameForStopId(stopId: String): String? = stopsById[stopId]?.name

    /** All bundled stops, for search - loads/parses the asset on first call same as nearestStops. */
    suspend fun allStops(): List<Stop> = withContext(Dispatchers.IO) { stops }

    /** Looks up a bundled stop by id - used to resolve a favorited stop id back to its Stop. */
    fun stopById(stopId: String): Stop? = stopsById[stopId]

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0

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