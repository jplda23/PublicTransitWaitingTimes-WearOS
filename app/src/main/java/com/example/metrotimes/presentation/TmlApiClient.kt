package com.example.metrotimes.presentation

import android.util.JsonReader
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "TmlApiClient"

data class TmlArrival(
    val stopId: String,
    val tripId: String,
    val arrivalEpochSeconds: Long,
    val delaySeconds: Int,
    // The last stop_id in this trip's visible remaining stop_time_update sequence -
    // a reasonable stand-in for "where it's headed" since the feed doesn't include a
    // headsign. Usually matches the route's real terminus; for circular routes it's
    // just the furthest visible point along the loop, not a true endpoint.
    val destinationStopId: String?
)

/**
 * Client for TML's public GO Hub API (https://go.tmlmobilidade.pt/reference/open-data).
 * Covers Metro, Carris Metropolitana buses, CP trains, trams and ferries.
 * No API key required as of writing.
 */
class TmlApiClient {

    companion object {
        private const val TRIP_UPDATES_URL = "https://go.tmlmobilidade.pt/hub/api/v1/realtime/trip-updates/gtfs"

        // agency_id -> transport mode, confirmed by inspecting live data:
        // exactly 4 lines under "2" with stop codes matching real Metro
        // station abbreviations (EC=Encarnação, MO=Moscavide, SS=São
        // Sebastião); "1" line numbers match real Carris bus routes; "3"
        // pattern_ids are named Sintra/Azambuja/Sado, matching CP train lines.
        private val AGENCY_TYPE_MAP = mapOf(
            "1" to StopType.BUS,
            "2" to StopType.METRO,
            "3" to StopType.TRAIN,
            "4" to StopType.FERRY,
            "41" to StopType.BUS,
            "42" to StopType.BUS,
            "43" to StopType.BUS,
            "44" to StopType.BUS
        )
    }

    /** Maps a stop's agency_ids to a transport mode, using the first one we recognize. */
    fun stopTypeForAgencyIds(agencyIds: List<String>): StopType =
        agencyIds.firstNotNullOfOrNull { AGENCY_TYPE_MAP[it] } ?: StopType.UNKNOWN

    /**
     * Downloads the full trip-updates feed (all active trips region-wide) ONCE and
     * filters for every stop in [stopIds] in that same pass - showing several nearby
     * stops costs the same one fetch as showing just one. NOTE: this is a bulk
     * endpoint, not a per-stop query, so we pay the cost of downloading the whole
     * feed (a few MB) on every refresh regardless - there's no way around that
     * without a server-side proxy. Parsing is streamed (JsonReader, not org.json's
     * DOM parser) straight off the response body so we never hold the whole payload
     * as a String or object tree at once, which is what was making this take a very
     * long time on watch hardware.
     *
     * CAVEAT: stop ids here are the bundled stops list's "_id" (TML's own internal
     * stop identifier, see scripts/build_stops_asset.js), which is NOT confirmed to
     * be the same value this feed uses as "stop_id" for every agency (Metro's
     * real-time feed is known to use letter codes like "CR"/"EC" instead of this
     * numeric format). If a stop never shows arrivals, this ID mismatch is the
     * first thing to check.
     */
    suspend fun fetchUpcomingArrivals(stopIds: Set<String>, limitPerStop: Int = 3): Map<String, List<TmlArrival>> =
        withContext(Dispatchers.IO) {
            Log.d(TAG, "opening connection to $TRIP_UPDATES_URL")
            val connection = URL(TRIP_UPDATES_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000

            val results = mutableMapOf<String, MutableList<TmlArrival>>()
            try {
                // HttpURLConnection throws if you call .inputStream on a non-2xx
                // response - check the status first and read .errorStream instead,
                // rather than let that surface as a confusing crash.
                val responseCode = connection.responseCode
                Log.d(TAG, "responseCode=$responseCode")
                if (responseCode !in 200..299) {
                    val err = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    throw IOException("HTTP $responseCode fetching trip-updates: ${err?.take(200)}")
                }

                JsonReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "data") readData(reader, stopIds, results) else reader.skipValue()
                    }
                    reader.endObject()
                }
                Log.d(TAG, "parse complete, matches for ${results.size} of ${stopIds.size} stops")
            } catch (e: Exception) {
                Log.e(TAG, "fetchUpcomingArrivals failed", e)
                throw e
            } finally {
                connection.disconnect()
            }

            results.mapValues { (_, arrivals) -> arrivals.sortedBy { it.arrivalEpochSeconds }.take(limitPerStop) }
        }

    private fun readData(reader: JsonReader, stopIds: Set<String>, out: MutableMap<String, MutableList<TmlArrival>>) {
        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() == "entity") {
                reader.beginArray()
                var count = 0
                while (reader.hasNext()) {
                    readEntity(reader, stopIds, out)
                    count++
                    if (count % 200 == 0) Log.d(TAG, "parsed $count entities so far")
                }
                reader.endArray()
                Log.d(TAG, "finished entity array, $count total")
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readEntity(reader: JsonReader, stopIds: Set<String>, out: MutableMap<String, MutableList<TmlArrival>>) {
        var tripId: String? = null
        var lastStopId: String? = null
        // Key order within an entity isn't guaranteed (trip_id could come before or
        // after stop_time_update), so buffer matches here and flush once we know tripId.
        val matches = mutableListOf<Triple<String, Long, Int>>()

        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() != "trip_update") {
                reader.skipValue()
                continue
            }
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "trip" -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "trip_id") tripId = reader.nextString() else reader.skipValue()
                        }
                        reader.endObject()
                    }
                    "stop_time_update" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            // Every entry updates lastStopId (regardless of match), so it
                            // ends up holding the trip's furthest visible stop - its
                            // effective destination.
                            lastStopId = readStopTimeUpdate(reader, stopIds, matches) ?: lastStopId
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
        reader.endObject()

        val resolvedTripId = tripId ?: return
        for ((stopId, arrivalEpochSeconds, delaySeconds) in matches) {
            out.getOrPut(stopId) { mutableListOf() }.add(
                TmlArrival(stopId, resolvedTripId, arrivalEpochSeconds, delaySeconds, lastStopId)
            )
        }
    }

    private fun readStopTimeUpdate(
        reader: JsonReader,
        stopIds: Set<String>,
        out: MutableList<Triple<String, Long, Int>>
    ): String? {
        var stuStopId: String? = null
        var arrivalEpochSeconds: Long? = null
        var delaySeconds = 0

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "stop_id" -> stuStopId = reader.nextString()
                "arrival" -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "time" -> arrivalEpochSeconds = reader.nextLong()
                            "delay" -> delaySeconds = reader.nextInt()
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val resolvedStopId = stuStopId
        if (resolvedStopId != null && resolvedStopId in stopIds && arrivalEpochSeconds != null) {
            out.add(Triple(resolvedStopId, arrivalEpochSeconds, delaySeconds))
        }
        return resolvedStopId
    }
}
