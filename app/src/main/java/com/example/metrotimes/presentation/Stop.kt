package com.example.metrotimes.presentation

data class Stop(
    // Whichever city's own data this stop came from, e.g. "lisbon". id below
    // is only unique *within* that city's own source data - two different
    // cities can hand out the same raw id independently of each other, so
    // anything treating a stop as a unique key (a Map, favorites storage,
    // dedup) must use uniqueId below instead of id alone.
    val city: String,
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    // Resolved once at load time from whichever city-specific data this stop
    // came from (e.g. Lisbon's raw TML agency ids) - Stop itself never holds a
    // provider's own classification codes, only the generic result.
    val type: StopType = StopType.UNKNOWN,
    // Provider-specific identifiers for this stop, keyed by provider name (e.g.
    // "lisbonMetro" -> Metro's own 2-letter station code, "lisbonCp" -> CP's
    // station code). A TransitProvider.canServe(stop) checks for its own key
    // here rather than Stop knowing about any specific city or provider -
    // that's what keeps Stop itself city-agnostic as more cities are added.
    val externalIds: Map<String, String> = emptyMap()
) {
    /** Globally unique across every city's stops - use this as a Map key, in favorites storage, or for dedup. */
    val uniqueId: String get() = "$city:$id"
}
