package com.example.metrotimes.presentation.lisbon

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TAG = "CpApiClient"

data class CpArrival(
    val arrivalEpochSeconds: Long,
    val destinationName: String,
    val line: String,
    val trainNumber: Int
)

/**
 * CP (Comboios de Portugal) also runs its own separate live system, apart
 * from TML's hub. This calls the same endpoint cp.pt's own station-detail
 * page uses, with the same API key/headers that page ships to every
 * visitor's browser (found in its public fe-config.json/JS bundles - not
 * something private).
 */
class CpApiClient {

    companion object {
        private const val BASE_URL = "https://api-gateway.cp.pt/cp/services/travel-api/stations"
        private const val API_KEY = "ca3923e4-1d3c-424f-a3d0-9554cf3ef859"
        private const val CONNECT_SECRET = "74bd06d5a2715c64c2f848c5cdb56e6b"
        private const val CONNECT_ID = "1483ea620b920be6328dcf89e808937a"
        private val DATE_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE
        private val ZONE = ZoneId.of("Europe/Lisbon")

        // CP lists a service day's early-morning trains (e.g. "00:15") against
        // that same calendar date even when checked late at night - confirmed by
        // comparing live responses for real stations against the current time:
        // anchoring "00:15" to today's date while it's 23:00 today computes a
        // timestamp 23 hours in the PAST, not the few minutes from now it
        // actually is, and the staleness filter downstream then (correctly, by
        // its own logic) throws it away. No real train is ever legitimately
        // this many hours late, so treat it as tonight/tomorrow instead.
        private const val ROLLOVER_THRESHOLD_SECONDS = 12 * 3600L
        private const val ONE_DAY_SECONDS = 24 * 3600L
    }

    /** Fetches today's remaining stops for [stationCode] (CP's own code, e.g. "94-31039"). */
    suspend fun fetchUpcomingArrivals(stationCode: String): List<CpArrival> =
        withContext(Dispatchers.IO) {
            val today = LocalDate.now(ZONE)
            val url = "$BASE_URL/$stationCode/timetable/${today.format(DATE_FORMAT)}"
            Log.d(TAG, "fetching arrivals for $stationCode")

            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("X-Api-Key", API_KEY)
            connection.setRequestProperty("x-cp-connect-secret", CONNECT_SECRET)
            connection.setRequestProperty("x-cp-connect-id", CONNECT_ID)

            try {
                // Same reasoning as MetroApiClient/TmlApiClient: HttpURLConnection
                // throws if you call .inputStream on a non-2xx response - check the
                // status first rather than let that surface as a confusing crash.
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    val err = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    throw IOException("HTTP $responseCode fetching CP arrivals for $stationCode: ${err?.take(200)}")
                }

                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val stops = root.optJSONArray("stationStops") ?: return@withContext emptyList()

                val nowEpochSeconds = System.currentTimeMillis() / 1000
                val results = mutableListOf<CpArrival>()
                for (i in 0 until stops.length()) {
                    val stop = stops.getJSONObject(i)
                    // Prefer departure (when you'd board here); fall back to arrival
                    // for trains that terminate at this stop with nowhere further to go.
                    // NOTE: org.json's optString(key, fallback) only uses the fallback
                    // when the key is *absent* - if it's present but JSON null (which CP's
                    // real responses often are, for whichever of these two doesn't apply
                    // to a given train), it returns the literal text "null" instead, which
                    // then crashed LocalTime.parse below. optStringOrNull treats "present
                    // but null" the same as "absent", same as the isNull check just below
                    // already does for "delay".
                    val timeString = stop.optStringOrNull("departureTime") ?: stop.optStringOrNull("arrivalTime") ?: continue
                    val delayMinutes = if (stop.isNull("delay")) 0 else stop.optInt("delay")

                    var epoch = today.atTime(LocalTime.parse(timeString))
                        .plusMinutes(delayMinutes.toLong())
                        .atZone(ZONE).toEpochSecond()
                    if (epoch < nowEpochSeconds - ROLLOVER_THRESHOLD_SECONDS) {
                        epoch += ONE_DAY_SECONDS
                    }

                    val destination = stop.optJSONObject("trainDestination")?.optStringOrNull("designation") ?: continue
                    val service = stop.optJSONObject("trainService")?.optStringOrNull("designation") ?: "Comboio"
                    val trainNumber = stop.optInt("trainNumber")

                    results.add(CpArrival(epoch, destination, service, trainNumber))
                }
                Log.d(TAG, "$stationCode: ${results.size} arrivals")
                results
            } catch (e: Exception) {
                Log.e(TAG, "fetchUpcomingArrivals failed for $stationCode", e)
                throw e
            } finally {
                connection.disconnect()
            }
        }

    /** org.json's optString(key, fallback) only falls back when [key] is absent, not when present-but-JSON-null - this treats both the same. */
    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key, null)
}
