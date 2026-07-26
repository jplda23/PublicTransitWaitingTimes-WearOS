package com.example.metrotimes.presentation

/**
 * One live transit data source (e.g. Lisbon's Metro API, or Copenhagen's
 * Rejseplanen API). ArrivalsRepository holds a list of these and dispatches
 * each stop to whichever provider claims it via canServe - adding a new city
 * is writing a new TransitProvider implementation and registering it, without
 * touching ArrivalsRepository's dispatch logic itself.
 */
interface TransitProvider {

    /** Whether this provider can supply live arrivals for [stop] - checked in registration order, first match wins. */
    fun canServe(stop: Stop): Boolean

    /** The transport mode to show for [stop], for UI grouping/labels. Only called for stops this provider claimed. */
    fun typeFor(stop: Stop): StopType

    /** Fetches arrivals for [stops] (all already claimed by this provider via canServe), keyed by stop. */
    suspend fun fetchArrivals(stops: List<Stop>): Map<Stop, List<ArrivalInfo>>
}
