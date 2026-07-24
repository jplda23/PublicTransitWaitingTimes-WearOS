package com.example.metrotimes.presentation

data class Stop(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    // Which transit agencies serve this stop, e.g. "2" for Metro. Known
    // upfront from TML's stops endpoint - see TmlApiClient.stopTypeForAgencyIds.
    val agencyIds: List<String> = emptyList(),
    // Metro and Train don't have live data through TML's hub at all - they run
    // their own separate live systems, each keyed by that operator's own station
    // code (matched to this stop at build time - see build_stops_asset.js).
    val metroCode: String? = null,
    val cpCode: String? = null
)