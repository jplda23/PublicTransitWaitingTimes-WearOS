package com.example.metrotimes.presentation

import android.annotation.SuppressLint
import android.content.Context
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val LOCATION_TIMEOUT_MS = 15_000L

class LocationHelper(private val context: Context) {

    private val client = LocationServices.getFusedLocationProviderClient(context)

    /**
     * Requests a single fresh GPS fix. Caller must have already checked/
     * requested ACCESS_FINE_LOCATION permission before calling this.
     *
     * getCurrentLocation()'s success/failure listeners simply never fire when
     * there's no fix available (e.g. indoors, no GPS lock yet) - confirmed by
     * this hanging indefinitely on-device with no callback either way. Without
     * a timeout that stalls the whole refresh loop forever, holding the wake
     * lock (and draining battery) the entire time. Returning null on timeout
     * lets callers treat it exactly like any other failed fix.
     */
    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocation(): android.location.Location? =
        withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                    .addOnSuccessListener { location -> cont.resume(location) }
                    .addOnFailureListener { cont.resume(null) }
            }
        }
}