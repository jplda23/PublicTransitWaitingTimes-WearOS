package com.example.metrotimes.presentation.lisbon

import android.content.Context
import org.json.JSONObject

/**
 * Resolves a GTFS trip_id's embedded line code to its readable short_name, using
 * a bundled lookup built from TML's lines endpoint (see scripts/build_lines_asset.js).
 * Falls back to the raw trip_id if the code can't be resolved.
 */
class LisbonLineLookup(private val context: Context) {

    // "[agencyId]lineCode" -> readable short_name, e.g. "[41]1001" -> "1001", "[2]D" -> "Vm",
    // "[1]203" -> "783" (a line's own internal number is NOT always its public-facing
    // number - see resolve() shape 2 below).
    private val prefixToName: Map<String, String> by lazy { loadLookup() }

    private fun loadLookup(): Map<String, String> {
        val json = context.assets.open("lines.json")
            .bufferedReader()
            .use { it.readText() }

        val obj = JSONObject(json)
        return obj.keys().asSequence().associateWith { obj.getString(it) }
    }

    /**
     * Resolves [tripId] to a readable line name/number. Different agencies encode
     * the line differently in their trip_ids, so this tries two known shapes:
     *
     * 1. Bracket-prefix (Carris Metropolitana buses, Metro): the line code sits
     *    right after a purely-numeric agency bracket, e.g. "[41]1001" out of
     *    "[07MSC][41]1001_0_1_..." (skips the leading non-numeric vehicle/block
     *    bracket "[07MSC]"), or "[2]D" out of "[2]D_2_4.D44" for Metro.
     * 2. Date-delimited (Carris urban buses, agency "1"): a line code sits right
     *    after an 8-digit date, e.g. "203" out of "[82YP2][1]7819_20260606_203_2_25".
     *
     * CAVEAT (found by field-testing against a real bus - see MainActivity.kt
     * history): for shape 2, that code is the line's own INTERNAL number, which is
     * NOT necessarily what's printed on the bus / at the stop - e.g. this exact
     * trip_id's "203" is internally line "[1]203", but that line's actual
     * public-facing short_name is "783". So both shapes end up needing the same
     * bundled prefix->name lookup; shape 2 just needs it unconditionally, since its
     * raw code is never a rider-facing number on its own.
     *
     * Falls back to the raw [tripId] if nothing matches (observed for a handful of
     * agencies with entirely different, non-numeric trip_id schemes).
     */
    fun resolve(tripId: String): String {
        extractBracketPrefix(tripId)?.let { prefix -> prefixToName[prefix]?.let { return it } }
        extractDateDelimitedPrefix(tripId)?.let { prefix -> prefixToName[prefix]?.let { return it } }
        return tripId
    }

    companion object {
        private val BRACKET_PREFIX_REGEX = Regex("""\[(\d+)\]([^_]+)""")
        private val DATE_DELIMITED_REGEX = Regex("""\[(\d+)\]\d+_\d{8}_(\d+)_""")

        private fun extractBracketPrefix(tripId: String): String? {
            val match = BRACKET_PREFIX_REGEX.findAll(tripId).lastOrNull() ?: return null
            return "[${match.groupValues[1]}]${match.groupValues[2]}"
        }

        private fun extractDateDelimitedPrefix(tripId: String): String? {
            val match = DATE_DELIMITED_REGEX.find(tripId) ?: return null
            return "[${match.groupValues[1]}]${match.groupValues[2]}"
        }
    }
}
