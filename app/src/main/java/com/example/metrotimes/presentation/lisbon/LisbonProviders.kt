package com.example.metrotimes.presentation.lisbon

import android.util.Log
import com.example.metrotimes.presentation.ArrivalInfo
import com.example.metrotimes.presentation.CombinedStopRepository
import com.example.metrotimes.presentation.Stop
import com.example.metrotimes.presentation.StopType
import com.example.metrotimes.presentation.TransitProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private const val TAG = "LisbonProviders"
private const val CP_ARRIVALS_LIMIT = 3

/**
 * Bus arrivals via TML's hub - shares one live trip-updates fetch across every
 * stop in a single call, rather than per-stop like Metro/CP below.
 */
class LisbonBusProvider(
    private val tmlApiClient: TmlApiClient,
    private val lineLookup: LisbonLineLookup,
    private val stopRepository: CombinedStopRepository
) : TransitProvider {

    override fun canServe(stop: Stop): Boolean = "lisbonBus" in stop.externalIds

    override fun typeFor(stop: Stop): StopType = stop.type

    override suspend fun fetchArrivals(stops: List<Stop>): Map<Stop, List<ArrivalInfo>> {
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
            val type = typeFor(stop)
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
}

/** Metro de Lisboa's own live system - no data through TML's hub at all, fetched per station. */
class LisbonMetroProvider(private val metroApiClient: MetroApiClient) : TransitProvider {

    override fun canServe(stop: Stop): Boolean = "lisbonMetro" in stop.externalIds

    override fun typeFor(stop: Stop): StopType = StopType.METRO

    override suspend fun fetchArrivals(stops: List<Stop>): Map<Stop, List<ArrivalInfo>> = coroutineScope {
        stops.associateWith { stop -> async { fetchOne(stop) } }.mapValues { it.value.await() }
    }

    private suspend fun fetchOne(stop: Stop): List<ArrivalInfo> {
        val code = stop.externalIds["lisbonMetro"] ?: return emptyList()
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
}

/** CP's own live system - no data through TML's hub at all, fetched per station. */
class LisbonTrainProvider(private val cpApiClient: CpApiClient) : TransitProvider {

    override fun canServe(stop: Stop): Boolean = "lisbonCp" in stop.externalIds

    override fun typeFor(stop: Stop): StopType = StopType.TRAIN

    override suspend fun fetchArrivals(stops: List<Stop>): Map<Stop, List<ArrivalInfo>> = coroutineScope {
        stops.associateWith { stop -> async { fetchOne(stop) } }.mapValues { it.value.await() }
    }

    private suspend fun fetchOne(stop: Stop): List<ArrivalInfo> {
        val code = stop.externalIds["lisbonCp"] ?: return emptyList()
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
