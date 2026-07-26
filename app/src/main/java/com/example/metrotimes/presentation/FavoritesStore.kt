package com.example.metrotimes.presentation

import android.content.Context

/**
 * Persists the user's favorited stop uniqueIds (Stop.uniqueId, not the raw
 * per-city Stop.id - see Stop.kt) locally. A favorite stop always shows in the
 * main list regardless of distance, in addition to the nearest-N stops.
 */
class FavoritesStore(context: Context) {

    private val prefs = context.getSharedPreferences("favorites", Context.MODE_PRIVATE)

    fun getFavoriteIds(): Set<String> = prefs.getStringSet(KEY_FAVORITE_IDS, emptySet()) ?: emptySet()

    fun isFavorite(stopId: String): Boolean = stopId in getFavoriteIds()

    fun toggleFavorite(stopId: String) {
        val updated = getFavoriteIds().toMutableSet()
        if (!updated.add(stopId)) updated.remove(stopId)
        prefs.edit().putStringSet(KEY_FAVORITE_IDS, updated).apply()
    }

    companion object {
        private const val KEY_FAVORITE_IDS = "favorite_stop_ids"
    }
}
