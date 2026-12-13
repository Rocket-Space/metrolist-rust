package experimental.searchtext

import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Pure model of the `LibraryViewModel` SONGS reload triggered by a like change.
 *
 * The reference path re-queries the saved playlists, the liked rows, the whole library
 * and the downloads (4 queries in this model). The incremental path reuses the cached
 * base lists, re-queries only the like-dependent inputs and falls back to the reference
 * on any inconsistency. No production code is touched.
 */

data class LibraryData(
    val likedPlaylist: MutableList<String> = mutableListOf(),
    var otherPlaylistSongs: List<String> = emptyList(),
    val storedSongs: MutableMap<String, String> = mutableMapOf(),
    var librarySongs: List<String> = emptyList(),
    var downloadedSongs: List<String> = emptyList(),
    val podcasts: Set<String> = emptySet(),
)

class FakeDao(var data: LibraryData) {
    var queries = 0
    var failNext = false

    fun songsFromSavedPlaylists(): List<String> {
        queries++
        return data.likedPlaylist + data.otherPlaylistSongs
    }

    fun getSongsByIds(ids: List<String>): Map<String, String> {
        queries++
        if (failNext) {
            failNext = false
            throw IllegalStateException("simulated DAO failure")
        }
        return ids.mapNotNull { id -> data.storedSongs[id]?.let { id to it } }.toMap()
    }

    fun songsByCreateDateAsc(): List<String> {
        queries++
        return data.librarySongs
    }

    fun downloadedSongs(): List<String> {
        queries++
        return data.downloadedSongs
    }
}

data class ReloadResult(
    val songs: List<String>,
    val collectionSongs: List<String>,
)

fun fullReload(
    dao: FakeDao,
    likes: List<String>,
): ReloadResult {
    val playlistSongs = dao.songsFromSavedPlaylists()
    val storedLikes = dao.getSongsByIds(likes)
    val collection =
        (playlistSongs + likes.map { storedLikes[it] ?: it })
            .filterNot { it in dao.data.podcasts }
            .distinct()
    val songs = dao.songsByCreateDateAsc()
    dao.downloadedSongs()
    return ReloadResult(songs, collection)
}

class IncrementalLikes(private val dao: FakeDao) {
    private data class Base(
        val otherPlaylistSongs: List<String>,
        val librarySongs: List<String>,
        val downloadedSongs: List<String>,
    )

    sealed interface Outcome {
        data class Applied(val result: ReloadResult, val queries: Int) : Outcome

        data class Fallback(val reason: String, val result: ReloadResult, val queries: Int) : Outcome

        data object Stale : Outcome
    }

    private var base: Base? = null
    private var likedRows: Map<String, String> = emptyMap()
    private var appliedGeneration = -1L
    private val lock = SynchronizedObject()

    /** Any non-like change (insert, delete, download, metadata, artist) invalidates. */
    fun invalidate() = synchronized(lock) { base = null }

    fun appliedGeneration(): Long = synchronized(lock) { appliedGeneration }

    fun likedIds(): Set<String> = synchronized(lock) { likedRows.keys.toSet() }

    fun onLikes(
        likes: List<String>,
        generation: Long,
    ): Outcome = synchronized(lock) { onLikesLocked(likes, generation) }

    private fun onLikesLocked(
        likes: List<String>,
        generation: Long,
    ): Outcome {
        if (generation <= appliedGeneration) return Outcome.Stale
        val cached = base
        if (cached == null) return full(likes, generation)
        dao.queries = 0
        return try {
            val playlistSongs = dao.songsFromSavedPlaylists()
            val newIds = likes.filter { it !in likedRows }
            val stored = dao.getSongsByIds(newIds)
            val rows = likedRows.filterKeys { it in likes } + stored
            val collection =
                (playlistSongs + likes.map { rows[it] ?: it })
                    .filterNot { it in dao.data.podcasts }
                    .distinct()
            likedRows = likes.associateWith { rows[it] ?: it }
            appliedGeneration = generation
            Outcome.Applied(ReloadResult(cached.librarySongs, collection), dao.queries)
        } catch (error: Exception) {
            invalidate()
            val result = full(likes, generation)
            Outcome.Fallback(error.message ?: "error", result.result, result.queries)
        }
    }

    private fun full(
        likes: List<String>,
        generation: Long,
    ): Outcome.Applied {
        dao.queries = 0
        val result = fullReload(dao, likes)
        base = Base(dao.data.otherPlaylistSongs, result.songs, dao.data.downloadedSongs)
        likedRows = likes.associateWith { dao.data.storedSongs[it] ?: it }
        appliedGeneration = generation
        return Outcome.Applied(result, dao.queries)
    }
}

private fun randomLibrary(random: Random, songs: Int): Pair<LibraryData, MutableList<String>> {
    val ids = (0 until songs).map { "s$it" }
    val data =
        LibraryData(
            otherPlaylistSongs = ids.filter { it.hashCode() % 7 == 0 },
            storedSongs = ids.associateWith { "Title $it" }.toMutableMap(),
            librarySongs = ids,
            downloadedSongs = ids.filter { it.hashCode() % 5 == 0 },
            podcasts = ids.filter { it.hashCode() % 23 == 0 }.toSet(),
        )
    val likes = ids.filter { it.hashCode() % 4 == 0 }.toMutableList()
    data.likedPlaylist.addAll(likes)
    return data to likes
}

fun main() {
    val random = Random(42)
    val (data, likes) = randomLibrary(random, songs = 400)
    val dao = FakeDao(data)
    val incremental = IncrementalLikes(dao)
    var generation = 0L
    var applied = 0
    var fallbacks = 0
    var fullQueries = 0
    var incrementalQueries = 0

    repeat(500) { step ->
        when (random.nextInt(10)) {
            0, 1, 2 -> {
                val id = "s${random.nextInt(400)}"
                if (id !in likes) {
                    likes += id
                    data.likedPlaylist += id
                }
            }
            3, 4 -> {
                if (likes.isNotEmpty()) {
                    val id = likes.removeAt(random.nextInt(likes.size))
                    data.likedPlaylist.remove(id)
                }
            }
            5 -> {
                val id = "s${random.nextInt(400)}"
                data.storedSongs[id] = "Renamed $id ${random.nextInt(1000)}"
                incremental.invalidate()
            }
            6 -> {
                val id = "s${random.nextInt(400)}"
                data.storedSongs.remove(id)
                data.likedPlaylist.remove(id)
                likes.remove(id)
                incremental.invalidate()
            }
            7 -> {
                data.downloadedSongs = data.downloadedSongs + "s${random.nextInt(400)}"
                incremental.invalidate()
            }
            8 -> {
                // A stale emission must never overwrite a newer one.
                val newer = incremental.onLikes(likes.toList(), ++generation)
                val stale = incremental.onLikes(likes.toList(), generation - 1)
                check(stale is IncrementalLikes.Outcome.Stale) { "stale emission was applied at step $step" }
                if (newer is IncrementalLikes.Outcome.Applied) incrementalQueries += newer.queries
                val reference = fullReload(dao, likes)
                check(newer is IncrementalLikes.Outcome.Applied && newer.result == reference) { "burst mismatch at step $step" }
                return@repeat
            }
            else -> {
                val id = "s${random.nextInt(400)}"
                data.storedSongs.remove(id)
                data.likedPlaylist.remove(id)
                likes.remove(id)
                incremental.invalidate()
            }
        }

        val reference = fullReload(dao, likes)
        fullQueries += 4
        when (val outcome = incremental.onLikes(likes.toList(), ++generation)) {
            is IncrementalLikes.Outcome.Applied -> {
                applied++
                incrementalQueries += outcome.queries
                check(outcome.result == reference) { "incremental mismatch at step $step" }
            }
            is IncrementalLikes.Outcome.Fallback -> {
                fallbacks++
                incrementalQueries += outcome.queries
                check(outcome.result == reference) { "fallback mismatch at step $step" }
            }
            IncrementalLikes.Outcome.Stale -> error("unexpected stale at step $step")
        }
    }

    // Forced DAO failure in the incremental path must fall back to the full reload
    // with the same result.
    incremental.invalidate()
    incremental.onLikes(likes.toList(), ++generation) // establishes the cached base
    dao.failNext = true
    val forced = incremental.onLikes(likes.toList(), ++generation)
    check(forced is IncrementalLikes.Outcome.Fallback) { "expected fallback on DAO failure" }
    check(forced.result == fullReload(dao, likes)) { "fallback result differs" }

    println("equivalence OK: 500 randomized operations, applied=$applied fallbacks=$fallbacks")
    println("queries: full-reload path=$fullQueries, incremental path=$incrementalQueries")
    println("forced DAO failure -> fallback OK")

    // Concurrent stress: several threads emit likes and invalidations at once.
    val concurrentDao = FakeDao(LibraryData(storedSongs = (0 until 400).associate { "s$it" to "Title s$it" }.toMutableMap()))
    val shared = IncrementalLikes(concurrentDao)
    val counter = AtomicLong(0)
    val start = CountDownLatch(1)
    val threads = (0 until 6).map { thread ->
        Thread {
            start.await()
            repeat(200) {
                val generation = counter.incrementAndGet()
                if (thread == 0 && generation % 17 == 0L) shared.invalidate()
                val likes = (0 until 400).filter { it % (1 + (generation % 5).toInt()) == 0 }.map { "s$it" }
                shared.onLikes(likes, generation)
            }
        }.apply { start() }
    }
    start.countDown()
    threads.forEach { it.join() }
    val maxGeneration = counter.get()
    check(shared.appliedGeneration() == maxGeneration) {
        "applied generation ${shared.appliedGeneration()} != max $maxGeneration"
    }
    val expectedLikes = (0 until 400).filter { it % (1 + (maxGeneration % 5).toInt()) == 0 }.map { "s$it" }.toSet()
    check(shared.likedIds() == expectedLikes) { "concurrent final likes mismatch" }
    println("concurrency OK: 6 threads x 200 emissions, appliedGeneration=$maxGeneration")
}
