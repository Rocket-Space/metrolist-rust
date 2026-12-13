package com.metrolist.shared.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playlist.LibraryBookmarkMutations
import com.metrolist.shared.state.SongLibraryState
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.state.SongMetadataState

@Composable
fun SongLikeState.isLikedAsState(songId: String): Boolean {
    val ids = likedSongIds.collectAsState()
    val preview = remotePreview.collectAsState()
    // H2.1: read the sets inside derivedStateOf so a row only invalidates when its own
    // boolean changes, not on every like/preview emission of the whole library.
    return remember(songId) {
        derivedStateOf {
            songId.isNotBlank() && (songId in ids.value || preview.value?.containsKey(songId) == true)
        }
    }.value
}

@Composable
fun SongLikeState.isDislikedAsState(songId: String): Boolean {
    val ids = dislikedSongIds.collectAsState()
    return remember(songId) { derivedStateOf { songId.isNotBlank() && songId in ids.value } }.value
}

@Composable
fun SongLibraryState.isInLibraryAsState(song: SongItem): Boolean {
    val storedInLibrary = SongMetadataState.isInLibraryAsState(song)
    return LibraryBookmarkMutations.choice("song:${song.id}") ?: storedInLibrary
}
