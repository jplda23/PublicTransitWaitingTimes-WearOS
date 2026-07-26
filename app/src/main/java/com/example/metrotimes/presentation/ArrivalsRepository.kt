package com.example.metrotimes.presentation

import android.content.Context
import com.example.metrotimes.presentation.lisbon.CpApiClient
import com.example.metrotimes.presentation.lisbon.LisbonBusProvider
import com.example.metrotimes.presentation.lisbon.LisbonLineLookup
import com.example.metrotimes.presentation.lisbon.LisbonMetroProvider
import com.example.metrotimes.presentation.lisbon.LisbonTrainProvider
import com.example.metrotimes.presentation.lisbon.MetroApiClient
import com.example.metrotimes.presentation.lisbon.TmlApiClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

enum class StopType { METRO, BUS, TRAIN, FERRY, UNKNOWN }

data class ArrivalInfo(
    val stationName: String,
    val arrivalEpochSeconds: Long,
    val line: String,
    val type: StopType,
    val destination: String?
)

/**
 * Dispatches each stop to whichever registered TransitProvider claims it (see
 * TransitProvider.kt), fans out the per-provider fetches in parallel, and
 * merges the results. Adding a city means registering its provider(s) here -
 * this class doesn't hardcode which cities or APIs exist.
 */
class ArrivalsRepository(
    context: Context,
    stopRepository: CombinedStopRepository,
    private val providers: List<TransitProvider> = defaultLisbonProviders(context, stopRepository)
) {
    /**
     * Known immediately from the stop's own data, no need to wait for arrivals. A stop
     * can be claimed by more than one provider (e.g. a Metro station that's also a bus
     * stop right outside), so this returns every type that applies, not just one -
     * falls back to {UNKNOWN} only if no provider claims the stop at all.
     */
    fun typesForStop(stop: Stop): Set<StopType> {
        val types = providers.filter { it.canServe(stop) }.map { it.typeFor(stop) }.toSet()
        return types.ifEmpty { setOf(StopType.UNKNOWN) }
    }

    /**
     * Fetches arrivals for all [stops], keyed by stop. A stop claimed by more than one
     * provider gets fetched from *every* provider that claims it, not just the first -
     * their results are merged together rather than one overwriting the other. Stops
     * with no matching provider at all are simply omitted.
     *
     * [onlyType], if set, restricts this to providers that resolve to that one type for
     * a given stop - e.g. MainActivity's Metro-only quick-refresh loop passes METRO here
     * so a stop that's *also* a bus stop doesn't drag in a full (expensive) bus-feed
     * fetch on that faster 10s cadence; the plain full refresh leaves this null to fetch
     * from every provider that applies, as usual.
     */
    suspend fun getArrivalsForStops(
        stops: List<Stop>,
        onlyType: StopType? = null
    ): Map<Stop, List<ArrivalInfo>> = coroutineScope {
        val stopsByProvider: Map<TransitProvider, List<Stop>> = providers
            .associateWith { provider ->
                stops.filter { stop -> provider.canServe(stop) && (onlyType == null || provider.typeFor(stop) == onlyType) }
            }
            .filterValues { it.isNotEmpty() }

        val results = stopsByProvider
            .map { (provider, providerStops) -> async { provider.fetchArrivals(providerStops) } }
            .awaitAll()

        val merged = mutableMapOf<Stop, MutableList<ArrivalInfo>>()
        for (resultMap in results) {
            for ((stop, arrivals) in resultMap) {
                merged.getOrPut(stop) { mutableListOf() }.addAll(arrivals)
            }
        }
        merged
    }
}

private fun defaultLisbonProviders(context: Context, stopRepository: CombinedStopRepository): List<TransitProvider> =
    listOf(
        // Order doesn't affect dispatch - every provider that canServe(stop) a
        // given stop gets asked, independently (see getArrivalsForStops), so a
        // stop tagged both "lisbonMetro" and "lisbonBus" (every Lisbon stop is
        // tagged "lisbonBus" - see CombinedStopRepository.loadLisbonStops) gets
        // arrivals from both, merged together.
        LisbonMetroProvider(MetroApiClient()),
        LisbonTrainProvider(CpApiClient()),
        LisbonBusProvider(TmlApiClient(), LisbonLineLookup(context), stopRepository)
    )
