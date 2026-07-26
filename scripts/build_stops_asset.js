// Regenerates app/src/main/assets/stops/lisbon.json from TML's live stops endpoint.
//
// Stop locations barely change, so the app bundles a snapshot instead of
// downloading TML's full ~11 MB stops payload (with dozens of fields we
// don't use) on every cold start. Only live arrivals are fetched at runtime.
//
// Metro and Train (CP) have no live feed via TML's hub at all - they run
// their own separate live systems (see MetroApiClient / CpApiClient), each
// keyed by that operator's OWN station code, not TML's stop id. So for
// those two agencies this also resolves and attaches:
//   - metroCode: Metro de Lisboa's 2-letter station code (matched by name
//     against metrolisboa.pt's own station list)
//   - cpCode: CP's "94-XXXXX" station code (matched by nearest coordinate
//     against CP's own station list, since names between TML and CP aren't
//     guaranteed to match exactly)
//
// Usage: node scripts/build_stops_asset.js [stops.json] [cp-stations.json]
// Both bracketed args are optional local-file overrides (skip the network
// fetch for that source) - e.g. if this machine's Node trust store doesn't
// recognize a cert chain, download the JSON separately and pass its path.
//   stops.json:       https://go.tmlmobilidade.pt/hub/api/v1/network/stops
//   cp-stations.json:  https://api-gateway.cp.pt/cp/services/travel-api/stations
//                      (needs headers - see CP_HEADERS below)

const fs = require("fs");
const path = require("path");
const https = require("https");

const STOPS_URL = "https://go.tmlmobilidade.pt/hub/api/v1/network/stops";
const CP_STATIONS_URL = "https://api-gateway.cp.pt/cp/services/travel-api/stations";
// Public, read-only key CP's own website ships to every visitor's browser for
// this exact purpose (found in https://www.cp.pt/fe-config.json) - see
// CpApiClient.kt for the equivalent Kotlin-side usage.
const CP_HEADERS = {
  "X-Api-Key": "ca3923e4-1d3c-424f-a3d0-9554cf3ef859",
  "x-cp-connect-secret": "74bd06d5a2715c64c2f848c5cdb56e6b",
  "x-cp-connect-id": "1483ea620b920be6328dcf89e808937a",
};
const OUTPUT_PATH = path.join(__dirname, "..", "app", "src", "main", "assets", "stops", "lisbon.json");

// Metro de Lisboa's own station list (metrolisboa.pt/viajar/proximoscomboios) -
// small and essentially static, so it's simplest to just inline it here rather
// than bundle/fetch it separately.
const METRO_STATIONS = [
  { code: "AP", name: "Aeroporto" }, { code: "AM", name: "Alameda" },
  { code: "AF", name: "Alfornelos" }, { code: "AL", name: "Alvalade" },
  { code: "AH", name: "Alto dos Moinhos" }, { code: "AS", name: "Amadora Este" },
  { code: "AX", name: "Ameixoeira" }, { code: "AN", name: "Anjos" },
  { code: "AE", name: "Areeiro" }, { code: "AR", name: "Arroios" },
  { code: "AV", name: "Avenida" }, { code: "BC", name: "Baixa-Chiado" },
  { code: "BV", name: "Bela Vista" }, { code: "CR", name: "Cabo Ruivo" },
  { code: "CS", name: "Cais do Sodré" }, { code: "CG", name: "Campo Grande" },
  { code: "CP", name: "Campo Pequeno" }, { code: "CA", name: "Carnide" },
  { code: "CH", name: "Chelas" }, { code: "CU", name: "Cidade Universitária" },
  { code: "CM", name: "Colégio Militar/Luz" }, { code: "EN", name: "Encarnação" },
  { code: "EC", name: "Entre Campos" }, { code: "IN", name: "Intendente" },
  { code: "JZ", name: "Jardim Zoológico" }, { code: "LA", name: "Laranjeiras" },
  { code: "LU", name: "Lumiar" }, { code: "MP", name: "Marquês de Pombal" },
  { code: "MM", name: "Martim Moniz" }, { code: "MO", name: "Moscavide" },
  { code: "OD", name: "Odivelas" }, { code: "OL", name: "Olaias" },
  { code: "OS", name: "Olivais" }, { code: "OR", name: "Oriente" },
  { code: "PA", name: "Parque" }, { code: "PI", name: "Picoas" },
  { code: "PO", name: "Pontinha" }, { code: "PE", name: "Praça de Espanha" },
  { code: "QC", name: "Quinta das Conchas" }, { code: "RA", name: "Rato" },
  { code: "RB", name: "Reboleira" }, { code: "RE", name: "Restauradores" },
  { code: "RM", name: "Roma" }, { code: "RO", name: "Rossio" },
  { code: "SS", name: "S. Sebastião" }, { code: "SA", name: "Saldanha" },
  { code: "SP", name: "Santa Apolónia" }, { code: "SR", name: "Senhor Roubado" },
  { code: "TE", name: "Telheiras" }, { code: "TP", name: "Terreiro do Paço" },
];

// A few names don't normalize to an exact match between TML's and Metro's
// station lists - mapped by hand after inspecting build output.
const METRO_NAME_ALIASES = {
  "s sebastiao": "sao sebastiao",
  "colegio militar": "colegio militarluz",
};

function normalizeName(s) {
  const n = s
    .normalize("NFD").replace(/[̀-ͯ]/g, "") // strip accents
    .toLowerCase()
    .replace(/[.\-/]/g, "")
    .replace(/\s+/g, " ")
    .trim();
  return METRO_NAME_ALIASES[n] || n;
}

const EARTH_RADIUS_METERS = 6_371_000;
function haversineMeters(lat1, lon1, lat2, lon2) {
  const toRad = (d) => (d * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
  return EARTH_RADIUS_METERS * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

function loadFromUrl(url, headers) {
  return new Promise((resolve, reject) => {
    https.get(url, { headers }, (res) => {
      if (res.statusCode !== 200) {
        reject(new Error(`HTTP ${res.statusCode} fetching ${url}`));
        return;
      }
      const chunks = [];
      res.on("data", (chunk) => chunks.push(chunk));
      res.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
      res.on("error", reject);
    }).on("error", reject);
  });
}

function attachMetroCode(stop) {
  const target = normalizeName(stop.name);
  const match = METRO_STATIONS.find((m) => normalizeName(m.name) === target);
  if (match) {
    stop.metroCode = match.code;
  } else {
    console.warn(`  no Metro code match for "${stop.name}" (normalized: "${target}")`);
  }
}

function attachCpCode(stop, cpStations) {
  let best = null;
  let bestDist = Infinity;
  for (const cp of cpStations) {
    const lat = parseFloat(cp.latitude);
    const lon = parseFloat(cp.longitude);
    if (Number.isNaN(lat) || Number.isNaN(lon)) continue;
    const dist = haversineMeters(stop.lat, stop.lon, lat, lon);
    if (dist < bestDist) {
      bestDist = dist;
      best = cp;
    }
  }
  // 500m is generous enough for coordinate rounding differences between the
  // two agencies' data, but tight enough to avoid matching the wrong station.
  if (best && bestDist <= 500) {
    stop.cpCode = best.code;
  } else {
    console.warn(`  no CP code match for "${stop.name}" (closest was ${bestDist.toFixed(0)}m away)`);
  }
}

function trim(rawJson, cpStations) {
  const root = JSON.parse(rawJson);
  const entries = root.data;

  const stops = [];
  for (const entry of entries) {
    const id = entry._id;
    const name = entry.name || entry.short_name;
    const lat = entry.latitude;
    const lon = entry.longitude;
    const agencyIds = entry.agency_ids || [];
    if (id == null || !name || typeof lat !== "number" || typeof lon !== "number") continue;

    const stop = { id: String(id), name, lat, lon, agencyIds };
    if (agencyIds.includes("2")) attachMetroCode(stop);
    if (agencyIds.includes("3")) attachCpCode(stop, cpStations);
    stops.push(stop);
  }
  return stops;
}

async function main() {
  const stopsLocalPath = process.argv[2];
  const cpLocalPath = process.argv[3];

  const rawStopsJson = stopsLocalPath
    ? fs.readFileSync(stopsLocalPath, "utf8")
    : await loadFromUrl(STOPS_URL);

  const rawCpJson = cpLocalPath
    ? fs.readFileSync(cpLocalPath, "utf8")
    : await loadFromUrl(CP_STATIONS_URL, CP_HEADERS);
  const cpStations = JSON.parse(rawCpJson);

  console.log("Matching Metro/CP station codes (warnings below are expected for a handful of edge stops)...");
  const stops = trim(rawStopsJson, cpStations);

  fs.writeFileSync(OUTPUT_PATH, JSON.stringify(stops));

  const metroMatched = stops.filter((s) => s.metroCode).length;
  const cpMatched = stops.filter((s) => s.cpCode).length;
  console.log(`Wrote ${stops.length} stops to ${OUTPUT_PATH}`);
  console.log(`Metro codes matched: ${metroMatched}/${stops.filter((s) => s.agencyIds.includes("2")).length}`);
  console.log(`CP codes matched: ${cpMatched}/${stops.filter((s) => s.agencyIds.includes("3")).length}`);
  console.log(`Output size: ${(fs.statSync(OUTPUT_PATH).size / 1024 / 1024).toFixed(2)} MB`);
}

main().catch((err) => {
  console.error(err.message);
  process.exit(1);
});
