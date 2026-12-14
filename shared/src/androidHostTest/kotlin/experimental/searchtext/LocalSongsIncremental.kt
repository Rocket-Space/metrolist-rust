package experimental.searchtext

import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

data class LocalSongRow(
    val id: String,
    val title: String,
    val isPodcast: Boolean = false,
    val downloadedAt: Long? = null,
    val metadataRevision: Long = 0,
)

interface LocalSongsDao {
    suspend fun playlistSongs(): List<LocalSongRow>
    suspend fun songsByIds(ids: List<String>): Map<String, LocalSongRow>
    suspend fun downloadedSongIds(): Set<String>
}

data class IncrementalKey(val databaseId: String, val accountKey: String)

sealed interface IncrementalOutcome {
    data class Applied(val songs: List<LocalSongRow>, val queries: Int, val hydrated: Int) : IncrementalOutcome
    data class NeedFullReload(val reason: String) : IncrementalOutcome
}

private const val DOWNLOAD_DATE = 1L

class LocalSongsIncremental(private val dao: LocalSongsDao, private val maxCachedLikes: Int = 50_000) {
    private data class Cache(
        val key: IncrementalKey,
        val generation: Long,
        val likesGeneration: Long,
        val playlistSongs: List<LocalSongRow>,
        val likedRows: Map<String, LocalSongRow>,
        val downloadedIds: Set<String>,
    )

    private var cache: Cache? = null

    fun invalidate() { cache = null }

    suspend fun update(
        key: IncrementalKey,
        generation: Long,
        likesGeneration: Long,
        likes: List<LocalSongRow>,
    ): IncrementalOutcome {
        if (likes.size > maxCachedLikes) return IncrementalOutcome.NeedFullReload("like cache budget exceeded")
        val cached = cache?.takeIf { it.key == key }
        if (cached != null && (generation < cached.generation || likesGeneration <= cached.likesGeneration)) {
            return IncrementalOutcome.NeedFullReload("stale generation")
        }
        if (cached == null) return fullReload(key, generation, likesGeneration, likes)
        return try {
            val playlistSongs = dao.playlistSongs()
            val snapshotById = likes.associateBy { it.id }
            val toHydrate = snapshotById.filter { (id, row) -> cached.likedRows[id] != row }.keys.toList()
            val hydrated = if (toHydrate.isEmpty()) emptyMap() else dao.songsByIds(toHydrate)
            val rows = cached.likedRows.toMutableMap()
            for (row in likes) rows[row.id] = hydrated[row.id] ?: row
            val merged = merge(playlistSongs, likes.map { it.id }, rows, cached.downloadedIds)
            cache = cached.copy(generation = generation, likesGeneration = likesGeneration, playlistSongs = playlistSongs, likedRows = rows)
            IncrementalOutcome.Applied(merged, 1 + if (toHydrate.isEmpty()) 0 else 1, hydrated.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            invalidate()
            IncrementalOutcome.NeedFullReload("dao error: ${error.message}")
        }
    }

    private suspend fun fullReload(
        key: IncrementalKey,
        generation: Long,
        likesGeneration: Long,
        likes: List<LocalSongRow>,
    ): IncrementalOutcome =
        try {
            val playlistSongs = dao.playlistSongs()
            val stored = dao.songsByIds(likes.map { it.id }.distinct())
            val rows = likes.associate { it.id to (stored[it.id] ?: it) }
            val downloads = dao.downloadedSongIds()
            cache = Cache(key, generation, likesGeneration, playlistSongs, rows, downloads)
            IncrementalOutcome.Applied(merge(playlistSongs, likes.map { it.id }, rows, downloads), 3, stored.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            invalidate()
            IncrementalOutcome.NeedFullReload("dao error: ${error.message}")
        }

    private fun merge(
        playlist: List<LocalSongRow>,
        likeIds: List<String>,
        rows: Map<String, LocalSongRow>,
        downloads: Set<String>,
    ): List<LocalSongRow> =
        (playlist + likeIds.map { rows[it] ?: LocalSongRow(it, "") })
            .filterNot { it.isPodcast }
            .map { if (it.id in downloads) it.copy(downloadedAt = DOWNLOAD_DATE) else it }
            .distinctBy { it.id }
}

private class FakeDao(val songCount: Int) : LocalSongsDao {
    val songs = (0 until songCount).associate { "s$it" to LocalSongRow("s$it", "Title $it", metadataRevision = 0) }.toMutableMap()
    val playlist = (0 until songCount / 5).map { LocalSongRow("s$it", "Playlist $it") }.toMutableList()
    val likes = mutableListOf<LocalSongRow>()
    val downloads = mutableSetOf<String>()
    var queries = 0
    var failNext = false
    var throwCancellation = false

    private fun enter() {
        queries++
        if (throwCancellation) throw CancellationException("cancelled")
        if (failNext) { failNext = false; throw IllegalStateException("simulated failure") }
    }

    override suspend fun playlistSongs(): List<LocalSongRow> { enter(); return playlist.toList() }
    override suspend fun songsByIds(ids: List<String>): Map<String, LocalSongRow> { enter(); return ids.mapNotNull { id -> songs[id]?.let { id to it } }.toMap() }
    override suspend fun downloadedSongIds(): Set<String> { enter(); return downloads.toSet() }
}

private suspend fun reference(dao: FakeDao): List<LocalSongRow> {
    val stored = dao.songsByIds(dao.likes.map { it.id })
    return (dao.playlist + dao.likes.map { stored[it.id] ?: it })
        .filterNot { it.isPodcast }
        .map { if (it.id in dao.downloads) it.copy(downloadedAt = DOWNLOAD_DATE) else it }
        .distinctBy { it.id }
}

private fun check(condition: Boolean, message: () -> String) { if (!condition) throw AssertionError(message()) }

suspend fun main() {
    // Deterministic cases.
    run {
        val dao = FakeDao(20)
        val incremental = LocalSongsIncremental(dao)
        val key = IncrementalKey("db", "account")
        var generation = 0L
        var likesGeneration = 0L
        dao.likes += dao.songs.getValue("s1")
        val empty = incremental.update(key, generation, ++likesGeneration, emptyList())
        check(empty is IncrementalOutcome.Applied && empty.songs == reference(dao)) { "empty snapshot" }
        dao.likes += dao.songs.getValue("s1")
        val one = incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        check(one is IncrementalOutcome.Applied && one.songs == reference(dao)) { "one like" }
        // Duplicate ids and a podcast.
        dao.likes += dao.songs.getValue("s1")
        dao.likes += LocalSongRow("pod", "Podcast", isPodcast = true)
        val dup = incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        check(dup is IncrementalOutcome.Applied && dup.songs == reference(dao)) { "duplicates/podcast" }
        // Liked song also in a playlist, then unliked: the playlist copy stays.
        dao.playlist += dao.songs.getValue("s2")
        dao.likes += dao.songs.getValue("s2")
        incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        dao.likes.removeAll { it.id == "s2" }
        val unliked = incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        check(unliked is IncrementalOutcome.Applied && unliked.songs == reference(dao)) { "playlist survives unlike" }
        // Download change and metadata change require invalidation.
        dao.downloads += "s1"
        generation++
        incremental.invalidate()
        val afterInvalidation = incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        check(afterInvalidation is IncrementalOutcome.Applied && afterInvalidation.songs == reference(dao)) { "after invalidation" }
        // Out-of-order emission is rejected.
        val stale = incremental.update(key, generation, likesGeneration - 1, dao.likes.toList())
        check(stale is IncrementalOutcome.NeedFullReload) { "stale generation must force reload" }
        // DAO error.
        dao.failNext = true
        val failed = incremental.update(key, generation, ++likesGeneration, dao.likes.toList())
        check(failed is IncrementalOutcome.NeedFullReload) { "dao error must force reload" }
        // Cancellation is not swallowed.
        dao.throwCancellation = true
        val cancelled = try { incremental.update(key, generation, ++likesGeneration, dao.likes.toList()); false } catch (_: CancellationException) { true }
        dao.throwCancellation = false
        check(cancelled) { "cancellation must propagate" }
        // Account change.
        val otherAccount = incremental.update(IncrementalKey("db", "other"), generation, ++likesGeneration, dao.likes.toList())
        check(otherAccount is IncrementalOutcome.Applied && otherAccount.songs == reference(dao)) { "account change" }
    }

    // Randomized equivalence.
    run {
        val random = Random(7)
        val dao = FakeDao(120)
        val incremental = LocalSongsIncremental(dao)
        var key = IncrementalKey("db", "account")
        var generation = 0L
        var likesGeneration = 0L
        var applied = 0
        var fallbacks = 0
        repeat(500) { step ->
            when (random.nextInt(10)) {
                0, 1 -> {
                    val id = "s${random.nextInt(120)}"
                    dao.songs[id]?.let { row -> if (dao.likes.none { it.id == id }) dao.likes += row }
                    likesGeneration++
                }
                2 -> { if (dao.likes.isNotEmpty()) dao.likes.removeAt(random.nextInt(dao.likes.size)); likesGeneration++ }
                3 -> { dao.likes.shuffle(random); likesGeneration++ }
                4 -> { val id = "s${random.nextInt(120)}"; dao.songs[id]?.let { dao.songs[id] = it.copy(title = "Renamed $step", metadataRevision = it.metadataRevision + 1) }; generation++ }
                5 -> { dao.songs.remove("s${random.nextInt(120)}"); generation++ }
                6 -> { val id = "s${random.nextInt(120)}"; if (!dao.downloads.add(id)) dao.downloads.remove(id); generation++ }
                7 -> { dao.playlist += LocalSongRow("p$step", "Playlist $step"); generation++ }
                8 -> { key = IncrementalKey("db", "account${step % 2}"); generation++ }
                else -> { incremental.invalidate(); generation++ }
            }
            val outcome = incremental.update(key, generation, likesGeneration, dao.likes.toList())
            when (outcome) {
                is IncrementalOutcome.Applied -> {
                    applied++
                    check(outcome.songs == reference(dao)) { "mismatch at step $step" }
                }
                is IncrementalOutcome.NeedFullReload -> {
                    fallbacks++
                    val fallback = LocalSongsIncremental(dao).update(key, generation, likesGeneration, dao.likes.toList())
                    check(fallback is IncrementalOutcome.Applied && fallback.songs == reference(dao)) { "fallback mismatch at step $step" }
                    incremental.invalidate()
                }
            }
        }
        println("randomized equivalence OK: 500 operations, applied=$applied fallbacks=$fallbacks")
    }

    // Query / hydration comparison at 1k, 5k, 10k.
    for (count in listOf(1_000, 5_000, 10_000)) {
        val dao = FakeDao(count)
        dao.likes += (0 until count / 10).map { dao.songs.getValue("s$it") }
        val incremental = LocalSongsIncremental(dao)
        dao.queries = 0
        val full = incremental.update(IncrementalKey("db", "a"), 0, 0, dao.likes.toList())
        val fullQueries = dao.queries
        dao.queries = 0
        dao.likes += dao.songs.getValue("s${count / 10}")
        val partial = incremental.update(IncrementalKey("db", "a"), 0, 1, dao.likes.toList())
        val partialQueries = dao.queries
        val fullApplied = full as IncrementalOutcome.Applied
        val partialApplied = partial as IncrementalOutcome.Applied
        println("N=$count full: queries=$fullQueries hydrated=${fullApplied.hydrated} rows=${fullApplied.songs.size} | incremental: queries=$partialQueries hydrated=${partialApplied.hydrated} rows=${partialApplied.songs.size}")
    }
    println("LocalSongsIncremental: all checks passed")
}
