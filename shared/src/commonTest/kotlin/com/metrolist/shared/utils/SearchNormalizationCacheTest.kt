package com.metrolist.shared.utils

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The bounded normalization cache added to [containsNormalized] must be invisible:
 * results after cache churn and eviction equal the uncached [normalizeForSearch] path.
 */
class SearchNormalizationCacheTest {
    @Test
    fun cachedContainsMatchesDirectNormalizationAfterEviction() {
        val query = "arbol".normalizeForSearch()
        val values =
            (0 until 3000).map { index -> "Árbol número $index" } +
                listOf("Café", "Straße", "İstanbul", "日本語", "emoji 🎵", "")
        for (value in values) {
            assertEquals(
                value.normalizeForSearch().contains(query),
                value.containsNormalized(query),
                "mismatch for '$value'",
            )
        }
    }

    @Test
    fun emptyQueryMatchesEverything() {
        assertEquals(true, "cualquier texto".containsNormalized(""))
    }
}
