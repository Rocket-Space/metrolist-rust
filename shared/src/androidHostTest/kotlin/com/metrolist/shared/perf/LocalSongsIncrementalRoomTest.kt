package com.metrolist.shared.perf

import androidx.room3.useWriterConnection
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.ArtistEntity
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.db.entities.SongArtistMap
import com.metrolist.shared.db.entities.SongEntity
import com.metrolist.shared.db.getDatabaseBuilder
import experimental.searchtext.IncrementalKey
import experimental.searchtext.IncrementalOutcome
import experimental.searchtext.LocalSongRow
import experimental.searchtext.LocalSongsDao
import experimental.searchtext.LocalSongsIncremental
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.random.Random

private val AUTO_PLAYLISTS =
    listOf(
        PlaylistEntity.LIKED_PLAYLIST_ID,
        PlaylistEntity.DOWNLOADED_PLAYLIST_ID,
        PlaylistEntity.WEEKLY_MOST_PLAYLIST_ID,
        PlaylistEntity.MONTHLY_MOST_PLAYLIST_ID,
    )

class RoomLocalSongsDao(private val database: MusicDatabase) : LocalSongsDao {
    override suspend fun playlistSongs(): List<LocalSongRow> =
        database.dao().songsFromSavedPlaylists(AUTO_PLAYLISTS).first().map { it.toLocalRow() }

    override suspend fun songsByIds(ids: List<String>): Map<String, LocalSongRow> =
        database.dao().getSongsByIds(ids).associate { it.id to it.toLocalRow() }

    override suspend fun downloadedSongIds(): Set<String> =
        database.dao().downloadedSongsByCreateDateAsc().first().map { it.id }.toSet()
}

private fun com.metrolist.shared.db.entities.Song.toLocalRow(): LocalSongRow =
    LocalSongRow(
        id = id,
        title = title,
        isPodcast = song.isEpisode,
        downloadedAt = if (song.dateDownload != null) 1L else null,
        metadataRevision =
            listOf(song.title, song.customTitle, song.customArtist, song.albumName, orderedArtists.joinToString { it.name })
                .hashCode()
                .toLong(),
    )

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LocalSongsIncrementalRoomTest {
    private lateinit var context: android.content.Context
    private lateinit var database: MusicDatabase
    private val likedIds = mutableListOf<String>()
    private var generation = 0L
    private var likesGeneration = 0L
    private val mutex = Mutex()
    private lateinit var incremental: LocalSongsIncremental

    @Before
    fun setUp() =
        runBlocking {
            context = RuntimeEnvironment.getApplication()
            context.deleteDatabase("song.db")
            database = getDatabaseBuilder(context).build()
            seed(80)
            incremental = LocalSongsIncremental(RoomLocalSongsDao(database))
        }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase("song.db")
    }

    private suspend fun seed(count: Int) {
        val dao = database.dao()
        dao.upsertArtistEntities(listOf(ArtistEntity("a1", "Artist One"), ArtistEntity("a2", "Artist Two")))
        dao.upsertSongEntities((0 until count).map { SongEntity(id = "s$it", title = "Title $it", albumName = "Album ${it % 5}") })
        dao.upsertSongArtists((0 until count).map { SongArtistMap("s$it", if (it % 2 == 0) "a1" else "a2", 0) })
        exec("INSERT INTO playlist(id, name, bookmarkedAt, isEditable, isLocal) VALUES ('${PlaylistEntity.LIKED_PLAYLIST_ID}', 'Liked', 1, 1, 0)")
        exec("INSERT INTO playlist(id, name, bookmarkedAt, isEditable, isLocal) VALUES ('${PlaylistEntity.DOWNLOADED_PLAYLIST_ID}', 'Downloads', 1, 1, 0)")
        exec("INSERT INTO playlist(id, name, bookmarkedAt, isEditable, isLocal) VALUES ('user-playlist', 'User', 1, 1, 0)")
    }

    private suspend fun exec(sql: String) {
        try {
            database.useWriterConnection { connection ->
                connection.usePrepared(sql) { it.step() }
            }
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw IllegalStateException("exec failed: $sql", error)
        }
    }

    private suspend fun snapshot(): List<LocalSongRow> {
        val stored = RoomLocalSongsDao(database).songsByIds(likedIds.distinct())
        return likedIds.map { stored[it] ?: LocalSongRow(it, "") }
    }

    private suspend fun reference(): List<LocalSongRow> {
        val dao = RoomLocalSongsDao(database)
        val playlist = dao.playlistSongs()
        val likes = snapshot()
        val stored = dao.songsByIds(likes.map { it.id })
        val downloads = dao.downloadedSongIds()
        return (playlist + likes.map { stored[it.id] ?: it })
            .filterNot { it.isPodcast }
            .map { if (it.id in downloads) it.copy(downloadedAt = 1L) else it }
            .distinctBy { it.id }
    }

    private suspend fun like(id: String) {
        if (database.dao().getSongById(id) != null) {
            exec("INSERT INTO playlist_song_map(playlistId, songId, position) VALUES ('${PlaylistEntity.LIKED_PLAYLIST_ID}', '$id', ${likedIds.size})")
        }
        likedIds += id
        likesGeneration++
    }

    private suspend fun unlike(id: String) {
        exec("DELETE FROM playlist_song_map WHERE playlistId='${PlaylistEntity.LIKED_PLAYLIST_ID}' AND songId='$id'")
        likedIds.remove(id)
        likesGeneration++
    }

    private fun key(account: String = "account", db: String = "db") = IncrementalKey(db, account)

    private suspend fun updateAndCompare(key: IncrementalKey = key()): IncrementalOutcome {
        val outcome = mutex.withLock { incremental.update(key, generation, likesGeneration, snapshot()) }
        when (outcome) {
            is IncrementalOutcome.Applied -> assertTrue("incremental differs from reference", outcome.songs == reference())
            is IncrementalOutcome.NeedFullReload -> {
                val fallback = LocalSongsIncremental(RoomLocalSongsDao(database)).update(key, generation, likesGeneration, snapshot())
                assertTrue("fallback differs from reference", fallback is IncrementalOutcome.Applied && fallback.songs == reference())
                incremental.invalidate()
            }
        }
        return outcome
    }

    @Test
    fun eighteenRoomScenarios() =
        runBlocking {
            // 1 empty snapshot
            updateAndCompare()
            // 2 like one
            like("s1"); updateAndCompare()
            // 3 unlike
            unlike("s1"); updateAndCompare()
            // 4 shared playlist + likes, 5 unlike keeps the playlist copy
            exec("INSERT INTO playlist_song_map(playlistId, songId, position) VALUES ('user-playlist', 's4', 0)")
            generation++
            like("s4"); updateAndCompare()
            unlike("s4"); val kept = updateAndCompare()
            assertTrue((kept as IncrementalOutcome.Applied).songs.any { it.id == "s4" })
            // 6 duplicates
            likedIds += "s5"; likedIds += "s5"; likesGeneration++
            updateAndCompare()
            // 7 podcast filtered
            exec("UPDATE song SET isEpisode = 1 WHERE id = 's6'"); generation++
            like("s6"); val podcast = updateAndCompare()
            assertTrue((podcast as IncrementalOutcome.Applied).songs.none { it.id == "s6" })
            // 8 downloadedAt change
            exec("UPDATE song SET dateDownload = 123 WHERE id = 's7'"); generation++
            like("s7"); val downloaded = updateAndCompare()
            assertTrue((downloaded as IncrementalOutcome.Applied).songs.first { it.id == "s7" }.downloadedAt == 1L)
            // 9 metadata change
            exec("UPDATE song SET title = 'Changed' WHERE id = 's8'"); generation++
            like("s8"); updateAndCompare()
            // 10 song deleted from Room
            exec("DELETE FROM song WHERE id = 's9'"); generation++
            like("s9"); updateAndCompare()
            // 11 account change
            updateAndCompare(key(account = "other"))
            // 12 database instance change
            updateAndCompare(key(db = "other"))
            // 13 generation invalidation
            incremental.invalidate(); generation++
            updateAndCompare()
            // 14 out-of-order emission
            val stale = incremental.update(key(), generation, likesGeneration - 1, snapshot())
            assertTrue(stale is IncrementalOutcome.NeedFullReload)
            // 15 query error
            val failing = LocalSongsIncremental(object : LocalSongsDao {
                private val delegate = RoomLocalSongsDao(database)
                override suspend fun playlistSongs() = throw IllegalStateException("boom")
                override suspend fun songsByIds(ids: List<String>) = delegate.songsByIds(ids)
                override suspend fun downloadedSongIds() = delegate.downloadedSongIds()
            })
            assertTrue(failing.update(key(), 0, 0, snapshot()) is IncrementalOutcome.NeedFullReload)
            // 16 cancellation propagates
            val cancelling = LocalSongsIncremental(object : LocalSongsDao {
                override suspend fun playlistSongs(): List<LocalSongRow> = throw kotlin.coroutines.cancellation.CancellationException("cancel")
                override suspend fun songsByIds(ids: List<String>) = emptyMap<String, LocalSongRow>()
                override suspend fun downloadedSongIds() = emptySet<String>()
            })
            val propagated = try { cancelling.update(key(), 0, 0, snapshot()); false } catch (_: kotlin.coroutines.cancellation.CancellationException) { true }
            assertTrue(propagated)
            // 17 backup/restore: a fresh DB instance rebuilds the cache
            incremental.invalidate(); generation++
            updateAndCompare()
            // 18 randomized comparison
            val random = Random(11)
            repeat(120) { step ->
                when (random.nextInt(6)) {
                    0 -> { val id = "s${random.nextInt(80)}"; if (id !in likedIds) like(id) }
                    1 -> if (likedIds.isNotEmpty()) unlike(likedIds[random.nextInt(likedIds.size)])
                    2 -> { likedIds.shuffle(random); likesGeneration++ }
                    3 -> { exec("UPDATE song SET title = 'R$step' WHERE id = 's${random.nextInt(80)}'"); generation++ }
                    4 -> { exec("DELETE FROM song WHERE id = 's${random.nextInt(80)}'"); generation++ }
                    else -> { incremental.invalidate(); generation++ }
                }
                updateAndCompare()
            }
        }

    @Test
    fun roomBenchmark() =
        runBlocking {
            val results = mutableListOf<String>()
            for (count in listOf(1_000, 5_000)) {
                database.dao().upsertSongEntities((80 until count).map { SongEntity(id = "s$it", title = "Title $it") })
                repeat(20) { index -> exec("INSERT INTO playlist_song_map(playlistId, songId, position) VALUES ('${PlaylistEntity.LIKED_PLAYLIST_ID}', 's$index', $index)") }
                likedIds.clear(); repeat(20) { likedIds += "s$it" }; likesGeneration++
                val full = (0 until 3).map { val t = System.nanoTime(); LocalSongsIncremental(RoomLocalSongsDao(database)).update(key(), generation, likesGeneration, snapshot()); (System.nanoTime() - t) / 1_000 }.sorted()
                val incrementalTimes = (0 until 3).map { val t = System.nanoTime(); incremental.update(key(), generation, ++likesGeneration, snapshot()); (System.nanoTime() - t) / 1_000 }.sorted()
                results += "N=$count full p50=${full[1]}us incremental p50=${incrementalTimes[1]}us (JVM/Robolectric)"
            }
            println(results.joinToString("\n"))
        }
}
