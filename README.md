# MetroTimes

A Wear OS app that shows live public transit arrivals (bus, Metro, train) for the
stops nearest to you, right on your watch. Currently covers **Lisbon**, with
**Copenhagen** support built into the architecture and waiting on API access.

## Features

- Live arrivals for bus, Metro, and train, for the stops closest to your current
  location - no manual station picking needed.
- Lisbon Metro arrivals refresh on their own faster cadence (10s) since that feed is
  small and updates quickly; everything else refreshes every 30s.
- Favorite any station to always see it, regardless of distance.
- Search all bundled stations, not just the nearby ones.
- Built for round Wear OS screens (tested on a OnePlus Watch 3).

## Requirements

- Android Studio (a recent version that supports AGP 9.x / compileSdk 36)
- A Wear OS watch or emulator (minSdk 30)
- `adb`, bundled with Android Studio's SDK tools
- Node.js - only needed if you want to regenerate the bundled stop/line data
  yourself (see [Regenerating bundled data](#regenerating-bundled-data))

## Getting started

### 1. Clone and open

Open the project root in Android Studio and let it sync Gradle. No extra setup
is needed to build Lisbon support - its live data sources don't require any
API key (see [API keys](#api-keys) below for why).

### 2. Build

```bash
./gradlew assembleDebug
```

The debug APK ends up at `app/build/outputs/apk/debug/app-debug.apk`.

### 3. Install and run on a watch

For OnePlus Watch 3, development is done over Wi-Fi, not a USB cable:

1. On the watch: **Settings → Developer options → Wireless debugging** (enable
   it). If this is the first time pairing this watch with this computer, use
   **Pair new device** instead, which shows a 6-digit code and an IP:port.
2. `adb pair <ip>:<port> <code>` (only needed the first time, or after a long
   gap since the last pairing)
3. `adb connect <ip>:<port>`
4. `adb install -r app/build/outputs/apk/debug/app-debug.apk`

The watch will drop its Wi-Fi debugging connection on its own to save battery,
so you'll periodically need to repeat steps 2-3. `adb devices` and
`adb mdns services` are the two commands worth knowing to check current
connection state and rediscover the watch if it drops off.

## API keys

Not every city's live data needs a registered API key:

- **Lisbon** needs nothing. TML, Metro de Lisboa, and CP's live endpoints are
  all called the exact same way their own public websites call them, with
  credentials that ship in those sites' own public JS - no registration, no
  key to manage.
- **Other cities may require one.** Some transit authorities (Copenhagen's
  Rejseplanen, for example) run an official API program that requires
  requesting access and issues a personal key.

Any such key goes in `secrets.properties` at the project root - **create this
file yourself, it's gitignored and must never be committed.** Copy
`secrets.properties.example` and fill in your own values:

```bash
cp secrets.properties.example secrets.properties
```

`app/build.gradle.kts` reads this file at build time and exposes each key to
the app's code as a `BuildConfig` field (e.g. `BuildConfig.REJSEPLANEN_API_KEY`).
Due to API usage limits, each user would need their own
`secrets.properties` with their own key(s).

## Project structure

```
app/src/main/java/com/example/metrotimes/
├── presentation/
│   ├── MainActivity.kt              entry point, UI state machine, refresh loops
│   ├── SearchScreen.kt              search-all-stations screen
│   ├── Stop.kt                      one transit stop (city-agnostic)
│   ├── TransitProvider.kt           interface every city's live-data source implements
│   ├── ArrivalsRepository.kt        dispatches stops to every provider that claims them
│   ├── CombinedStopRepository.kt    loads bundled stop data, per-city, on demand
│   ├── FavoritesStore.kt            persists favorited stations
│   ├── LocationHelper.kt            GPS fix with a timeout
│   ├── theme/                       Compose styling only
│   └── lisbon/                      everything specific to Lisbon's own APIs
│       ├── TmlApiClient.kt          bus arrivals (TML's hub)
│       ├── MetroApiClient.kt        Metro de Lisboa's own live API
│       ├── CpApiClient.kt           Comboios de Portugal's own live API
│       ├── LisbonProviders.kt       TransitProvider implementations wrapping the 3 clients above
│       └── LisbonLineLookup.kt      resolves a bus trip's internal code to its public route number
├── complication/                    Wear OS watch-face complication (template scaffolding)
└── tile/                            Wear OS tile (template scaffolding)

app/src/main/assets/
├── stops/lisbon.json                bundled Lisbon stop list (see scripts/build_stops_asset.js)
└── lines.json                       bundled Lisbon bus route-number lookup

scripts/
├── build_stops_asset.js             regenerates assets/stops/lisbon.json from live APIs
└── build_lines_asset.js             regenerates assets/lines.json from live APIs
```

Everything under `presentation/` (outside of `lisbon/`) is generic and has no
idea Lisbon exists. Everything under `presentation/lisbon/` exists only
because Lisbon's transit agencies each run their own separate, differently-shaped
API, and something has to talk to them.

## Architecture in brief

The app doesn't know about specific cities at its core - it knows about
**stops** and **providers**:

- **`Stop`** is a plain data holder: id, name, coordinates, a resolved
  `StopType` (bus/metro/train/ferry), and `externalIds` - a map of
  provider-specific station codes (e.g. `"lisbonMetro" -> "EN"`). It carries no
  logic and doesn't know which city it came from beyond a plain `city: String`
  field.
- **`TransitProvider`** is the interface every live-data source implements:
  `canServe(stop)` ("is this yours?"), `typeFor(stop)` ("what kind of stop is
  this?"), and `fetchArrivals(stops)` (the actual network call). Lisbon has
  three implementations - one each for bus, Metro, and train - since each of
  those runs its own independent live system.
- **`ArrivalsRepository`** holds a list of registered providers and, for every
  stop it's asked about, finds *every* provider that claims it (a stop can be
  served by more than one - e.g. a Metro station that's also a bus stop right
  outside) and fans out the actual fetches in parallel, merging their results
  together. It has no idea how many cities or providers exist - it just
  iterates the list it was given.
- **`CombinedStopRepository`** loads bundled stop data **per city, on demand**
  - a user is only ever near one city at a time, so there's no reason to hold
  every registered city's full stop list in memory. It picks which city to
  load by comparing the current GPS fix against a small registry of each
  city's rough center coordinates.
- **`MainActivity`** ties it together: a state machine (`UiState`) driving what
  the screen shows, a handful of background refresh loops, and the Compose UI
  itself. It's entirely generic except for one line in `onCreate` that
  currently only registers Lisbon's providers (see below).

## Adding a new city

This is the part the architecture above is specifically shaped for. Adding a
city named, say, `oslo`, means:

1. **Get its live transit API(s) figured out** - what endpoints exist, whether
   they need a registered key (see [API keys](#api-keys)), and what each
   station's own identifier looks like.
2. **Bundle its stop data.** Add `app/src/main/assets/stops/oslo.json`
   (following the pattern in `scripts/build_stops_asset.js`, or writing a
   similar script for Oslo's own data source) - a flat JSON array of stops
   with at least an id, name, lat, and lon.
3. **Add a loader.** In `CombinedStopRepository.kt`, write a
   `loadOsloStops()` mirroring `loadLisbonStops()`, and add an `"oslo" ->
   loadOsloStops()` case to `stopsForCity()`. Tag each stop's `externalIds`
   with whatever provider keys Oslo's API(s) need.
4. **Register the city.** Add an entry to `REGISTERED_CITIES` (its id and a
   rough center coordinate) so GPS fixes near Oslo get routed there.
5. **Write the provider(s).** Implement `TransitProvider` for each of Oslo's
   live data sources - look at `LisbonProviders.kt` for the shape. Put them in
   a new `presentation/oslo/` package, the same way Lisbon's live in
   `presentation/lisbon/`.
6. **Register the provider(s).** In `ArrivalsRepository.kt`, add Oslo's
   provider(s) to the list built in `defaultLisbonProviders` (worth renaming
   that function once it covers more than one city) - and update the one call
   site in `MainActivity.onCreate` if you change its signature.

Nothing else needs to change. The UI, the refresh loops, favorites, search,
and the dedup/merge logic all already work in terms of generic `Stop`s and
`TransitProvider`s, not specific cities.

## Regenerating bundled data

`scripts/build_stops_asset.js` and `scripts/build_lines_asset.js` are
standalone Node scripts (not run automatically by Gradle or the app) that
fetch Lisbon's live reference data, trim it down, and write it into
`app/src/main/assets/`. Run them by hand whenever that upstream data might
have changed:

```bash
node scripts/build_stops_asset.js
node scripts/build_lines_asset.js
```

Each accepts optional local-file arguments to skip the network fetch for a
given source - see the comment at the top of each script for details.

## Known limitations

- Live data quality depends entirely on the upstream transit agencies. TML's
  feed has been observed going stale (serving hours-old data) with no warning
  - if arrivals seem stuck or missing, it may be an upstream issue rather than
  a bug in the app.
- CP's station/destination names are occasionally missing Portuguese accents
  in their own source data (e.g. "Lisboa Santa Apolonia") - not something this
  app can fix on its own.
- Metro de Lisboa's live API uses a Bearer token that rotates periodically;
  the app fetches and caches it dynamically rather than hardcoding it, but if
  Metro changes how that token is exposed, `MetroApiClient.kt` would need
  updating.
