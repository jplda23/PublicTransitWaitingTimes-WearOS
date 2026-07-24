package com.example.metrotimes.presentation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwipeToDismissBox
import androidx.wear.compose.material3.Text
import com.example.metrotimes.presentation.theme.MetroTimesTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

private const val TAG = "MainActivity"

// How often to hit the network for fresh arrival predictions (bus + CP; the
// full trip-updates feed is a few MB so this stays relatively infrequent).
private const val REFRESH_INTERVAL_MS = 30_000L
// Metro's own live page refreshes every 10s and its payload is tiny, so its
// arrivals get their own faster loop instead of waiting on the full refresh.
private const val METRO_REFRESH_INTERVAL_MS = 10_000L
// How often to recalculate "minutes from now" using the local clock, between refreshes.
private const val TICK_INTERVAL_MS = 1_000L
private const val AVG_WALK_METERS_PER_MIN = 83.0 // ~5 km/h
private const val NEARBY_STOP_COUNT = 15

data class NearbyStopArrivals(
    val stop: Stop,
    val stopType: StopType,
    val walkMinutes: Int,
    val arrivals: List<ArrivalInfo>,
    val isFavorite: Boolean
)

sealed class UiState {
    object CheckingPermission : UiState()
    object PermissionDenied : UiState()
    object LocatingGps : UiState()
    object LoadingArrivals : UiState()
    data class Ready(val stops: List<NearbyStopArrivals>) : UiState()
    data class Error(val message: String) : UiState()
}

class MainActivity : ComponentActivity() {

    private lateinit var stopRepository: CombinedStopRepository
    private lateinit var locationHelper: LocationHelper
    private lateinit var arrivalsRepository: ArrivalsRepository
    private lateinit var favoritesStore: FavoritesStore

    // This watch's system suspends very aggressively (observed via logcat: full
    // suspend/resume cycles roughly every 1-2s even in the foreground), which was
    // stalling GPS fixes and network fetches indefinitely. A partial wake lock held
    // for the duration of each fetch keeps the CPU from suspending mid-operation.
    private val wakeLock: PowerManager.WakeLock by lazy {
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MetroTimes:networkFetch")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        stopRepository = CombinedStopRepository(this)
        locationHelper = LocationHelper(this)
        arrivalsRepository = ArrivalsRepository(this, stopRepository)
        favoritesStore = FavoritesStore(this)

        setContent {
            MetroTimesTheme {
                MetroNowApp(
                    hasPermission = { hasLocationPermission() },
                    requestPermission = { onGranted -> requestLocationPermission(onGranted) },
                    acquireWakeLock = { wakeLock.acquire(30_000L) },
                    releaseWakeLock = { if (wakeLock.isHeld) wakeLock.release() },
                    locationHelper = locationHelper,
                    stopRepository = stopRepository,
                    arrivalsRepository = arrivalsRepository,
                    favoritesStore = favoritesStore
                )
            }
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private var pendingPermissionCallback: ((Boolean) -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingPermissionCallback?.invoke(granted)
    }

    private fun requestLocationPermission(onResult: (Boolean) -> Unit) {
        pendingPermissionCallback = onResult
        permissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

@Composable
fun MetroNowApp(
    hasPermission: () -> Boolean,
    requestPermission: (onResult: (Boolean) -> Unit) -> Unit,
    acquireWakeLock: () -> Unit,
    releaseWakeLock: () -> Unit,
    locationHelper: LocationHelper,
    stopRepository: CombinedStopRepository,
    arrivalsRepository: ArrivalsRepository,
    favoritesStore: FavoritesStore
) {
    var uiState by remember { mutableStateOf<UiState>(UiState.CheckingPermission) }
    // Ticks forward once per second so the countdown updates smoothly between
    // network refreshes, without needing a new network call every tick.
    var nowEpochSeconds by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    // Lets the refresh button wake up the refresh loop early instead of waiting
    // out the rest of REFRESH_INTERVAL_MS. Buffered so a tap isn't lost if it
    // lands in the brief window before the loop starts awaiting it.
    val manualRefresh = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    var favoriteIds by remember { mutableStateOf(favoritesStore.getFavoriteIds()) }
    // Shared by both the main screen's per-stop star and the search screen's
    // results: flips persisted state, then wakes the refresh loop immediately
    // so the favorite's arrivals show up without waiting out the full interval.
    val toggleFavorite: (String) -> Unit = { stopId ->
        favoritesStore.toggleFavorite(stopId)
        favoriteIds = favoritesStore.getFavoriteIds()
        manualRefresh.tryEmit(Unit)
    }

    // --- Permission check, runs once when the screen first appears ---
    LaunchedEffect(Unit) {
        if (!hasPermission()) {
            requestPermission { granted ->
                uiState = if (granted) UiState.LocatingGps else UiState.PermissionDenied
            }
        } else {
            uiState = UiState.LocatingGps
        }
    }

    // --- Local 1-second clock tick, runs forever once started ---
    LaunchedEffect(Unit) {
        while (true) {
            delay(TICK_INTERVAL_MS)
            nowEpochSeconds = System.currentTimeMillis() / 1000
        }
    }

    // --- Location + nearby stops, then a refresh loop every REFRESH_INTERVAL_MS.
    // Keyed on Unit (not uiState) deliberately: this coroutine WRITES uiState
    // itself repeatedly, and LaunchedEffect(uiState) would see each of those
    // writes as a key change and restart/cancel itself right after writing -
    // e.g. right after "uiState = LoadingArrivals" it would get relaunched with
    // that new key, abandoning the coroutine that was about to fetch arrivals -
    // which silently ate the refresh loop entirely. See MainActivity.kt history.
    LaunchedEffect(Unit) {
        val initial = snapshotFlow { uiState }.first {
            it == UiState.LocatingGps || it == UiState.PermissionDenied
        }
        if (initial == UiState.PermissionDenied) return@LaunchedEffect

        acquireWakeLock()
        try {
            Log.d(TAG, "fetching initial location")
            val location = locationHelper.getCurrentLocation()
            if (location == null) {
                uiState = UiState.Error("No GPS fix. Move outdoors and reopen.")
                return@LaunchedEffect
            }

            val nearby = try {
                stopRepository.nearestStops(location.latitude, location.longitude, NEARBY_STOP_COUNT)
            } catch (e: Exception) {
                uiState = UiState.Error("Couldn't load stop data. Check connection.")
                return@LaunchedEffect
            }
            val combined = mergeFavorites(nearby, favoriteIds, stopRepository, location.latitude, location.longitude)

            if (combined.isEmpty()) {
                uiState = UiState.Error("No stop data available.")
                return@LaunchedEffect
            }

            uiState = UiState.LoadingArrivals
            Log.d(TAG, "fetching arrivals for ${combined.size} stops")
            val ready = try {
                fetchReadyState(combined, favoriteIds, arrivalsRepository)
            } catch (e: Exception) {
                Log.e(TAG, "initial arrivals fetch failed", e)
                uiState = UiState.Error("Couldn't load arrivals. Check connection.")
                return@LaunchedEffect
            }
            Log.d(TAG, "setting Ready with ${ready.stops.size} stops")
            uiState = ready
        } finally {
            releaseWakeLock()
        }

        // --- Refresh loop: every REFRESH_INTERVAL_MS (or immediately if the
        // refresh button fires manualRefresh), re-check GPS (the nearby stops
        // may have changed if the user walked), then re-fetch arrivals. ---
        while (true) {
            withTimeoutOrNull(REFRESH_INTERVAL_MS) { manualRefresh.first() }

            acquireWakeLock()
            try {
                Log.d(TAG, "refresh: fetching location")
                val freshLocation = locationHelper.getCurrentLocation() ?: continue
                val freshNearby = try {
                    stopRepository.nearestStops(freshLocation.latitude, freshLocation.longitude, NEARBY_STOP_COUNT)
                } catch (e: Exception) {
                    continue
                }
                val freshCombined = mergeFavorites(
                    freshNearby, favoriteIds, stopRepository, freshLocation.latitude, freshLocation.longitude
                )
                if (freshCombined.isEmpty()) continue

                val ready = try {
                    fetchReadyState(freshCombined, favoriteIds, arrivalsRepository)
                } catch (e: Exception) {
                    continue
                }
                Log.d(TAG, "refresh: setting Ready with ${ready.stops.size} stops")
                uiState = ready
            } finally {
                releaseWakeLock()
            }
        }
    }

    // --- Metro-only quick refresh: Metro's live payload is tiny and its own
    // page refreshes every 10s, so re-fetch just its arrivals on that cadence
    // rather than waiting on the much slower full bus+CP refresh above. Keyed
    // on Unit for the same reason as the loop above - it must not restart
    // every time it writes uiState. Only touches Ready state's Metro entries,
    // leaving bus/CP arrivals exactly as the last full refresh left them. ---
    LaunchedEffect(Unit) {
        while (true) {
            delay(METRO_REFRESH_INTERVAL_MS)

            val current = uiState
            if (current !is UiState.Ready) continue
            val metroStops = current.stops.filter { it.stopType == StopType.METRO }
            if (metroStops.isEmpty()) continue

            try {
                val freshArrivals = arrivalsRepository.getArrivalsForStops(metroStops.map { it.stop })
                val latest = uiState
                if (latest !is UiState.Ready) continue
                uiState = UiState.Ready(
                    latest.stops.map { nsa ->
                        if (nsa.stopType == StopType.METRO) {
                            nsa.copy(arrivals = freshArrivals[nsa.stop] ?: nsa.arrivals)
                        } else {
                            nsa
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "metro quick-refresh failed", e)
            }
        }
    }

    // Two screens only (main + search), so a full nav-graph library is more
    // than this needs - SwipeToDismissBox alone gives the standard Wear OS
    // swipe-from-left-to-go-back gesture, with onDismissed just flipping
    // showSearch back off.
    var showSearch by remember { mutableStateOf(false) }

    AppScaffold {
        SwipeToDismissBox(onDismissed = { showSearch = false }) { isBackground ->
            if (isBackground || !showSearch) {
                MainScreen(
                    uiState = uiState,
                    nowEpochSeconds = nowEpochSeconds,
                    onRefresh = { manualRefresh.tryEmit(Unit) },
                    onToggleFavorite = toggleFavorite,
                    onSearchClick = { showSearch = true }
                )
            } else {
                SearchScreen(
                    stopRepository = stopRepository,
                    favoriteIds = favoriteIds,
                    onToggleFavorite = toggleFavorite
                )
            }
        }
    }
}

@Composable
private fun MainScreen(
    uiState: UiState,
    nowEpochSeconds: Long,
    onRefresh: () -> Unit,
    onToggleFavorite: (String) -> Unit,
    onSearchClick: () -> Unit
) {
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(contentPadding = contentPadding, state = listState) {
            when (uiState) {
                is UiState.CheckingPermission -> item { Text("Checking permission…") }
                is UiState.PermissionDenied -> item { Text("Location permission needed.") }
                is UiState.LocatingGps -> item { Text("Finding you…") }
                is UiState.LoadingArrivals -> item { Text("Checking next arrivals…") }
                is UiState.Error -> item { Text(uiState.message) }
                is UiState.Ready -> {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) {
                                Text("Refresh", style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(onClick = onSearchClick, modifier = Modifier.weight(1f)) {
                                Text("Search", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    val (favorites, nearby) = uiState.stops.partition { it.isFavorite }
                    if (favorites.isNotEmpty()) {
                        item {
                            ListHeader {
                                Text("Favorites", style = MaterialTheme.typography.titleMedium)
                            }
                        }
                        favorites.forEach { nearbyStop ->
                            item { StopNameToggle(nearbyStop, onToggleFavorite) }
                            item {
                                Text("${stopTypeLabel(nearbyStop.stopType)} · ${nearbyStop.walkMinutes} min walk")
                            }
                            if (nearbyStop.arrivals.isEmpty()) {
                                item { Text("No upcoming arrivals found") }
                            } else {
                                items(nearbyStop.arrivals) { arrival ->
                                    ArrivalRow(arrival, nearbyStop.stopType, nowEpochSeconds)
                                }
                            }
                        }
                    }
                    if (nearby.isNotEmpty()) {
                        item {
                            ListHeader {
                                Text("Nearby", style = MaterialTheme.typography.titleMedium)
                            }
                        }
                        nearby.forEach { nearbyStop ->
                            item { StopNameToggle(nearbyStop, onToggleFavorite) }
                            item {
                                Text("${stopTypeLabel(nearbyStop.stopType)} · ${nearbyStop.walkMinutes} min walk")
                            }
                            if (nearbyStop.arrivals.isEmpty()) {
                                item { Text("No upcoming arrivals found") }
                            } else {
                                items(nearbyStop.arrivals) { arrival ->
                                    ArrivalRow(arrival, nearbyStop.stopType, nowEpochSeconds)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StopNameToggle(nearbyStop: NearbyStopArrivals, onToggleFavorite: (String) -> Unit) {
    val star = if (nearbyStop.isFavorite) "★" else "☆"
    OutlinedButton(onClick = { onToggleFavorite(nearbyStop.stop.id) }) {
        Text("$star ${nearbyStop.stop.name}", style = MaterialTheme.typography.titleMedium)
    }
}

private fun stopTypeLabel(stopType: StopType): String = when (stopType) {
    StopType.METRO -> "Metro"
    StopType.BUS -> "Bus"
    StopType.TRAIN -> "Train"
    StopType.FERRY -> "Ferry"
    StopType.UNKNOWN -> "Stop"
}

@Composable
private fun ArrivalRow(arrival: ArrivalInfo, stopType: StopType, nowEpochSeconds: Long) {
    val secondsLeft = (arrival.arrivalEpochSeconds - nowEpochSeconds).coerceAtLeast(0)
    val timeText = if (stopType == StopType.METRO) {
        // Metro's own live page shows mm'ss'' precision, and its API already
        // returns exact seconds-until-arrival, so use the same precision here
        // instead of rounding it away.
        val m = secondsLeft / 60
        val s = secondsLeft % 60
        "$m:${s.toString().padStart(2, '0')}"
    } else {
        val minutesLeft = (secondsLeft / 60.0).roundToInt()
        "$minutesLeft min"
    }
    val destinationSuffix = arrival.destination?.let { " → $it" } ?: ""
    Text(
        "${arrival.line}$destinationSuffix: $timeText",
        modifier = Modifier.padding(vertical = 2.dp)
    )
}

/**
 * Merges GPS-nearest stops with favorited stops (which may be far away and
 * outside [nearby] entirely), computing distance for favorites the same way
 * nearestStops does. Dedups by stop id - a favorite that's already among the
 * nearest stops isn't listed twice.
 */
private fun mergeFavorites(
    nearby: List<Pair<Stop, Double>>,
    favoriteIds: Set<String>,
    stopRepository: CombinedStopRepository,
    lat: Double,
    lon: Double
): List<Pair<Stop, Double>> {
    val favoriteStops = favoriteIds.mapNotNull { id -> stopRepository.stopById(id) }
        .map { it to CombinedStopRepository.haversineMeters(lat, lon, it.lat, it.lon) }
    return (favoriteStops + nearby).distinctBy { it.first.id }
}

private suspend fun fetchReadyState(
    stops: List<Pair<Stop, Double>>,
    favoriteIds: Set<String>,
    arrivalsRepository: ArrivalsRepository
): UiState.Ready {
    val arrivalsByStop = arrivalsRepository.getArrivalsForStops(stops.map { it.first })
    for ((stop, arrivals) in arrivalsByStop) {
        for (a in arrivals) Log.d(TAG, "arrival: stop=${stop.name} line=${a.line} dest=${a.destination}")
    }
    return UiState.Ready(
        stops.map { (stop, distanceMeters) ->
            NearbyStopArrivals(
                stop = stop,
                stopType = arrivalsRepository.typeForStop(stop),
                walkMinutes = (distanceMeters / AVG_WALK_METERS_PER_MIN).roundToInt().coerceAtLeast(1),
                arrivals = arrivalsByStop[stop] ?: emptyList(),
                isFavorite = stop.id in favoriteIds
            )
        }
    )
}
