package com.example.metrotimes.presentation

import android.content.Context
import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private const val TAG = "ArrivalsRepository"

enum class StopType { METRO, BUS, TRAIN, FERRY, UNKNOWN }

data class ArrivalInfo(
    val stationName: String,
    val arrivalEpochSeconds: Long,
    val line: String,
    val type: StopType,
    val destination: String?
)

private const val CP_ARRIVALS_LIMIT = 3

class ArrivalsRepository(
    context: Context,
    private val stopRepository: CombinedStopRepository,
    private val tmlApiClient: TmlApiClient = TmlApiClient(),
    private val metroApiClient: MetroApiClient = MetroApiClient(),
    private val cpApiClient: CpApiClient = CpApiClient()
) {
    private val lineLookup = LineLookup(context)

    /** Known immediately from the stop's agency_ids, no need to wait for arrivals. */
    fun typeForStop(stop: Stop): StopType = tmlApiClient.stopTypeForAgencyIds(stop.agencyIds)

    /**
     * Fetches arrivals for all [stops], keyed by stop. Bus stops share a single
     * live trip-updates fetch. Metro and Train have no data through TML's hub
     * at all - each runs its own separate live system (MetroApiClient /
     * CpApiClient), fetched per stop in parallel.
     */
    suspend fun getArrivalsForStops(stops: List<Stop>): Map<Stop, List<ArrivalInfo>> = coroutineScope {
        val metroStops = stops.filter { it.metroCode != null }
        val cpStops = stops.filter { it.cpCode != null }
        val busStops = stops.filter { it.metroCode == null && it.cpCode == null }

        val busResults = async { getLiveBusArrivals(busStops) }
        val metroResults = metroStops.associateWith { stop -> async { getMetroArrivals(stop) } }
        val cpResults = cpStops.associateWith { stop -> async { getCpArrivals(stop) } }

        busResults.await() +
            metroResults.mapValues { it.value.await() } +
            cpResults.mapValues { it.value.await() }
    }

    private suspend fun getLiveBusArrivals(stops: List<Stop>): Map<Stop, List<ArrivalInfo>> {
        if (stops.isEmpty()) return emptyMap()
        val nowEpochSeconds = System.currentTimeMillis() / 1000
        val rawByStopId = try {
            tmlApiClient.fetchUpcomingArrivals(stops.map { it.id }.toSet())
        } catch (e: Exception) {
            // One failed fetch shouldn't crash the whole nearby-stops screen - the
            // watch's own aggressive suspend/sleep behavior (see MainActivity.kt
            // history) or a flaky connection can make any of these calls fail
            // intermittently; better to show empty arrivals for these stops than
            // to take down everything else that did load.
            Log.e(TAG, "bus arrivals fetch failed", e)
            emptyMap()
        }

        return stops.associateWith { stop ->
            val type = tmlApiClient.stopTypeForAgencyIds(stop.agencyIds)
            (rawByStopId[stop.id] ?: emptyList())
                .filter { it.arrivalEpochSeconds >= nowEpochSeconds - 60 } // drop stale/just-passed
                .map { arrival ->
                    ArrivalInfo(
                        stationName = stop.name,
                        arrivalEpochSeconds = arrival.arrivalEpochSeconds,
                        line = lineLookup.resolve(arrival.tripId),
                        type = type,
                        destination = arrival.destinationStopId?.let { stopRepository.nameForStopId(it) }
                    )
                }
        }
    }

    private suspend fun getMetroArrivals(stop: Stop): List<ArrivalInfo> {
        val code = stop.metroCode ?: return emptyList()
        return try {
            val nowEpochSeconds = System.currentTimeMillis() / 1000
            metroApiClient.fetchUpcomingArrivals(code)
                .filter { it.arrivalEpochSeconds >= nowEpochSeconds - 60 }
                .sortedBy { it.arrivalEpochSeconds }
                .map { arrival ->
                    ArrivalInfo(
                        stationName = stop.name,
                        arrivalEpochSeconds = arrival.arrivalEpochSeconds,
                        line = arrival.line,
                        type = StopType.METRO,
                        destination = arrival.destinationName
                    )
                }
        } catch (e: Exception) {
            // Was crashing the whole app when a Metro stop was nearby: this ran
            // inside a coroutineScope's async{}, so an uncaught exception here
            // failed every sibling too (bus, CP, other Metro stops), and on the
            // very first fetch (unlike the refresh loop) nothing upstream caught
            // it either - see MainActivity.kt's fetchReadyState call site.
            Log.e(TAG, "metro arrivals fetch failed for ${stop.name}", e)
            emptyList()
        }
    }

    private suspend fun getCpArrivals(stop: Stop): List<ArrivalInfo> {
        val code = stop.cpCode ?: return emptyList()
        return try {
            val nowEpochSeconds = System.currentTimeMillis() / 1000
            cpApiClient.fetchUpcomingArrivals(code)
                .filter { it.arrivalEpochSeconds >= nowEpochSeconds - 60 }
                .sortedBy { it.arrivalEpochSeconds }
                .take(CP_ARRIVALS_LIMIT)
                .map { arrival ->
                    ArrivalInfo(
                        stationName = stop.name,
                        arrivalEpochSeconds = arrival.arrivalEpochSeconds,
                        line = arrival.line,
                        type = StopType.TRAIN,
                        destination = arrival.destinationName
                    )
                }
        } catch (e: Exception) {
            Log.e(TAG, "CP arrivals fetch failed for ${stop.name}", e)
            emptyList()
        }
    }
}
