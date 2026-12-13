/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.db.entities

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * Single row (id = 1) describing the persisted search index.
 *
 * [normalizerVersion] detects text written by another platform or an older
 * [com.metrolist.shared.utils.normalizeForSearch]; [ready] tells the query whether it may
 * use `song.searchText` instead of the original per-field matcher.
 */
@Entity(tableName = "search_index_state")
data class SearchIndexStateEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val normalizerVersion: Int,
    @ColumnInfo(defaultValue = "0") val ready: Boolean = false,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
