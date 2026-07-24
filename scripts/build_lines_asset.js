// Regenerates app/src/main/assets/lines.json from TML's live lines endpoint.
//
// Arrivals only carry a raw GTFS trip_id (e.g. "[07MSC][41]1001_0_1_1100_1129_0_7"
// for a bus, "[2]D_2_4.D44" for Metro) - not a readable line name. This asset maps
// the line-code PREFIX embedded in a trip_id (e.g. "[41]1001", "[2]D") to that
// line's short_name/long_name, so the app can resolve it without hitting the
// network at runtime.
//
// The prefix is NOT always the line's own "_id": bus trip_ids embed the line's
// numeric _id directly ("[41]1001"), but Metro trip_ids embed a pattern-derived
// letter code ("[2]D" for Linha Vermelha, whose _id is actually "[2]4") - that
// letter only shows up in the line's pattern_ids/route_ids, not its _id. So this
// derives prefixes from _id, route_ids, AND pattern_ids, and maps all of them to
// the same line.
//
// Usage: node scripts/build_lines_asset.js
// (same certificate caveat as build_stops_asset.js - pass a pre-downloaded path
// as an argument to skip the network fetch if this machine's trust store balks)

const fs = require("fs");
const path = require("path");
const https = require("https");

const LINES_URL = "https://go.tmlmobilidade.pt/hub/api/v1/network/lines";
const OUTPUT_PATH = path.join(__dirname, "..", "app", "src", "main", "assets", "lines.json");

// Matches a purely-numeric bracketed agency code immediately followed by a
// line code that runs up to the next underscore, e.g. "[41]1001" out of
// "[41]1001_0_1", or "[2]D" out of "[2]D_0_0".
const PREFIX_REGEX = /\[(\d+)\]([^_]+)/g;

function loadFromUrl(url) {
  return new Promise((resolve, reject) => {
    https.get(url, (res) => {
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

function extractPrefixes(ids) {
  const prefixes = new Set();
  for (const id of ids) {
    for (const match of id.matchAll(PREFIX_REGEX)) {
      prefixes.add(`[${match[1]}]${match[2]}`);
    }
  }
  return prefixes;
}

function buildLookup(rawJson) {
  const root = JSON.parse(rawJson);
  const lookup = {};

  for (const line of root.data) {
    const shortName = line.short_name || line.long_name;
    if (!shortName) continue;

    const sourceIds = [line._id, ...(line.route_ids || []), ...(line.pattern_ids || [])];
    for (const prefix of extractPrefixes(sourceIds)) {
      lookup[prefix] = shortName;
    }
  }
  return lookup;
}

async function main() {
  const localPath = process.argv[2];
  const rawJson = localPath
    ? fs.readFileSync(localPath, "utf8")
    : await loadFromUrl(LINES_URL);

  const lookup = buildLookup(rawJson);
  fs.writeFileSync(OUTPUT_PATH, JSON.stringify(lookup));

  console.log(`Wrote ${Object.keys(lookup).length} line prefixes to ${OUTPUT_PATH}`);
  console.log(`Output size: ${(fs.statSync(OUTPUT_PATH).size / 1024).toFixed(1)} KB`);
}

main().catch((err) => {
  console.error(err.message);
  process.exit(1);
});
