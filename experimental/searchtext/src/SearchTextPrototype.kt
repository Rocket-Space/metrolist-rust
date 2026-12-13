package experimental.searchtext

import com.metrolist.shared.utils.containsNormalized
import com.metrolist.shared.utils.normalizeForSearch
import kotlin.random.Random

/**
 * Isolated prototype of a persisted, normalized `song.searchText`.
 *
 * Logical model: it reproduces the fields and operations of the Room prototype without
 * touching the production database. SQL timings are measured separately with the
 * SQLite script in `experimental/searchtext/sqlite/searchtext_proto.py`; this suite
 * proves functional equivalence with the real Kotlin normalizer.
 */

const val FIELD_SEPARATOR = '\u001F'

fun computeSearchText(vararg fields: String?): String =
    fields
        .asSequence()
        .filterNotNull()
        .filter { it.isNotEmpty() }
        .joinToString(FIELD_SEPARATOR.toString()) { it.normalizeForSearch() }

data class SongRecord(
    val id: String,
    val title: String,
    val customTitle: String? = null,
    val customArtist: String? = null,
    val albumName: String? = null,
    val artists: List<String> = emptyList(),
    val inLibrary: Boolean = true,
)

class SearchTextStore(
    private val persistentEnabled: Boolean = true,
) : AutoCloseable {
    private class Row(
        val id: String,
        var title: String,
        var customTitle: String?,
        var customArtist: String?,
        var albumName: String?,
        val artists: MutableList<String>,
        val inLibrary: Boolean,
    )

    private val songs = LinkedHashMap<String, Row>()
    private val searchTexts = HashMap<String, String>()
    var statements = 0L
        private set

    fun resetStatements() {
        statements = 0
    }

    fun createLegacySchema() = Unit

    fun migrate(): Long {
        val started = System.nanoTime()
        backfill()
        return (System.nanoTime() - started) / 1_000
    }

    fun insertLegacySong(record: SongRecord) {
        statements++
        songs[record.id] =
            Row(record.id, record.title, record.customTitle, record.customArtist, record.albumName, record.artists.toMutableList(), record.inLibrary)
    }

    fun insertSong(record: SongRecord) {
        insertLegacySong(record)
        refresh(record.id)
    }

    fun updateSongMetadata(record: SongRecord) {
        statements += 3
        val row = songs[record.id] ?: return
        row.title = record.title
        row.customTitle = record.customTitle
        row.customArtist = record.customArtist
        row.albumName = record.albumName
        row.artists.clear()
        row.artists += record.artists
        refresh(record.id)
    }

    fun renameArtist(
        oldName: String,
        newName: String,
    ) {
        statements++
        songs.values
            .filter { oldName in it.artists }
            .forEach { row ->
                row.artists.replaceAll { if (it == oldName) newName else it }
                refresh(row.id)
            }
    }

    fun deleteSong(id: String) {
        statements += 2
        songs.remove(id)
        searchTexts.remove(id)
    }

    private fun refresh(id: String) {
        statements += 3
        val row = songs[id] ?: return
        searchTexts[id] = computeSearchText(row.title, row.customTitle, row.customArtist, row.albumName, *row.artists.toTypedArray())
    }

    fun backfill() {
        statements++
        songs.keys.toList().forEach(::refresh)
    }

    fun searchText(id: String): String? = searchTexts[id]

    fun queryCurrent(rawTerm: String): List<String> {
        statements++
        val term = rawTerm.normalizeForSearch()
        return songs.values
            .filter { row ->
                row.title.containsNormalized(term) ||
                    row.customTitle?.containsNormalized(term) == true ||
                    row.customArtist?.containsNormalized(term) == true ||
                    row.albumName?.containsNormalized(term) == true ||
                    row.artists.any { it.containsNormalized(term) }
            }.sortedWith(COMPARATOR)
            .map { it.id }
    }

    fun queryPersistent(rawTerm: String): List<String> {
        statements++
        val term = rawTerm.normalizeForSearch()
        return songs.values
            .filter { searchTexts[it.id]?.contains(term) == true }
            .sortedWith(COMPARATOR)
            .map { it.id }
    }

    /** Fallback contract: if the persisted query throws, use the original query. */
    fun query(rawTerm: String): List<String> =
        if (persistentEnabled) runCatching { queryPersistent(rawTerm) }.getOrElse { queryCurrent(rawTerm) } else queryCurrent(rawTerm)

    fun storedChars(): Long = searchTexts.values.sumOf { it.length.toLong() }

    fun databaseBytes(): Long =
        songs.values.sumOf { row ->
            (row.title.length + (row.customTitle?.length ?: 0) + (row.customArtist?.length ?: 0) + (row.albumName?.length ?: 0) +
                row.artists.sumOf { it.length } + (searchTexts[row.id]?.length ?: 0)).toLong()
        } * 2

    /** Everything a backup would carry for the song table. */
    fun exportSnapshot(): Map<String, SongRecord> =
        songs.values.associate {
            it.id to SongRecord(it.id, it.title, it.customTitle, it.customArtist, it.albumName, it.artists.toList(), it.inLibrary)
        }

    /**
     * Restores a snapshot. If [persistedTexts] is given they are kept as-is, which models
     * importing a backup written by another platform/normalizer.
     */
    fun importSnapshot(
        snapshot: Map<String, SongRecord>,
        persistedTexts: Map<String, String>? = null,
    ) {
        songs.clear()
        searchTexts.clear()
        snapshot.values.forEach(::insertLegacySong)
        if (persistedTexts != null) searchTexts.putAll(persistedTexts) else backfill()
    }

    override fun close() = Unit

    companion object {
        private val COMPARATOR =
            compareBy<Row> { (it.customTitle ?: it.title).lowercase() }
                .thenBy { it.id }
    }
}

private fun <T> List<T>.percentile(fraction: Int): T = this[((size - 1) * fraction / 100).coerceIn(0, lastIndex)]

@Suppress("UNUSED_EXPRESSION")
private fun <T> benchmark(
    repetitions: Int,
    block: () -> T,
): List<Long> {
    val times = ArrayList<Long>(repetitions)
    repeat(repetitions) {
        val started = System.nanoTime()
        block()
        times += (System.nanoTime() - started) / 1_000
    }
    return times.sorted()
}

private fun populate(
    store: SearchTextStore,
    count: Int,
    seed: Int,
) {
    val random = Random(seed)
    val artists = (0 until maxOf(50, count / 8)).map { "Artist ${random.nextInt(10_000)} $it" }
    for (index in 0 until count) {
        store.insertSong(
            SongRecord(
                id = "s$index",
                title = "Song number $index " + listOf("Amor", "Café", "Delta", "Ocean", "Niño").random(random),
                customTitle = if (index % 97 == 0) "Custom $index" else null,
                albumName = "Album ${index % 400}",
                artists = List(1 + index % 3) { artists[random.nextInt(artists.size)] }.distinct(),
            ),
        )
    }
}

private fun check(
    condition: Boolean,
    message: () -> String,
) {
    if (!condition) throw AssertionError(message())
}

private fun compareQueries(
    store: SearchTextStore,
    terms: List<String>,
    context: String,
) {
    for (term in terms) {
        val current = store.queryCurrent(term)
        val persistent = store.queryPersistent(term)
        check(current == persistent) { "$context: '$term' current=${current.size} persistent=${persistent.size}" }
    }
}

fun main() {
    println("== Functional tests ==")

    // 1. Migration from a previous database.
    run {
        val store = SearchTextStore()
        store.createLegacySchema()
        store.insertLegacySong(SongRecord("1", "Café del Mar", albumName = "Verano", artists = listOf("Árbol")))
        store.insertLegacySong(SongRecord("2", "Canción de prueba", customTitle = "Playa", artists = listOf("The Beatles")))
        val micros = store.migrate()
        compareQueries(store, listOf("cafe", "arbol", "playa", "beatles", "ancion"), "migration")
        println("migration + backfill: $micros us; searchText(1)='${store.searchText("1")}'")
        store.close()
    }

    // 2. Clean install and Unicode/partial equivalence.
    run {
        val store = SearchTextStore()
        store.createLegacySchema()
        store.migrate()
        val records =
            listOf(
                SongRecord("a", "Café del Mar", artists = listOf("São Paulo"), albumName = "Álbum Íntimo"),
                SongRecord("b", "東京タワー", artists = listOf("Björk")),
                SongRecord("c", "Straße", customArtist = "İstanbul"),
                SongRecord("d", "Mötley Crüe", albumName = "Dr. Feelgood"),
                SongRecord("e", "Canción de prueba", artists = listOf("The Beatles")),
            )
        records.forEach(store::insertSong)
        compareQueries(store, listOf("cafe", "arbol", "sao", "album", "intimo", "東京", "bjork", "strasse", "istanbul", "motley", "feelgood", "ancion", "eatles"), "unicode")
        println("unicode/partial equivalence OK")

        // 3. Metadata update.
        store.updateSongMetadata(records[4].copy(customTitle = "Nuevo título", artists = listOf("Quarrymen")))
        compareQueries(store, listOf("nuevo", "quarrymen", "beatles", "canción"), "metadata update")
        check(store.query("beatles").isEmpty()) { "old artist still matches after update" }
        println("metadata update OK")

        // 4. Artist rename updates every affected song.
        store.renameArtist("Quarrymen", "Los Beatles")
        compareQueries(store, listOf("los beatles", "quarrymen"), "artist rename")
        check(store.query("quarrymen").isEmpty()) { "old artist name still matches after rename" }
        println("artist rename OK")

        // 5. Delete.
        store.deleteSong("a")
        compareQueries(store, listOf("cafe", "sao", "album"), "delete")
        check(store.query("cafe").isEmpty()) { "deleted song still matches" }
        println("delete OK")

        // 6. Backup/restore with recompute.
        val snapshot = store.exportSnapshot()
        // Simulate text persisted by a different platform normalizer (no accent stripping).
        val staleTexts = snapshot.mapValues { (_, record) -> record.title.lowercase() }
        val restored = SearchTextStore()
        restored.importSnapshot(snapshot, staleTexts)
        val staleMatches = restored.queryPersistent("cancion").size
        restored.backfill()
        val recomputedMatches = restored.queryPersistent("cancion").size
        check(staleMatches != recomputedMatches) { "stale normalizer should differ" }
        println("backup import: matches before recompute=$staleMatches after=$recomputedMatches")
        restored.close()
        store.close()
    }

    println()
    println("== Benchmarks (p50/p90/p95 us, logic only, SQL excluded) ==")
    for (count in listOf(1_000, 10_000, 50_000)) {
        val store = SearchTextStore()
        populate(store, count, seed = count)
        val backfillMicros = store.migrate()
        println("N=$count backfill=${backfillMicros / 1000} ms approxDbBytes=${store.databaseBytes()} searchTextChars=${store.storedChars()}")
        for (term in listOf("ab", "zz", "a")) {
            val current = benchmark(7) { store.queryCurrent(term) }
            val persistent = benchmark(7) { store.queryPersistent(term) }
            println(
                "  '$term' current p50=${current.percentile(50)} p90=${current.percentile(90)} p95=${current.percentile(95)} | " +
                    "persistent p50=${persistent.percentile(50)} p90=${persistent.percentile(90)} p95=${persistent.percentile(95)}",
            )
        }
        val update =
            benchmark(50) {
                store.updateSongMetadata(SongRecord("s0", "Renamed ${System.nanoTime()}", artists = listOf("New Artist")))
            }
        val delete =
            benchmark(50) {
                val id = "tmp${System.nanoTime()}"
                store.insertSong(SongRecord(id, "Temp"))
                store.deleteSong(id)
            }
        println("  metadata update p50=${update.percentile(50)} us; insert+delete p50=${delete.percentile(50)} us")
        store.close()
    }
    println()
    println("All searchText prototype tests passed.")
}
