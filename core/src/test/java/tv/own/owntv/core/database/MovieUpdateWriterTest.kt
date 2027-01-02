package tv.own.owntv.core.database

import androidx.room.execSQL
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import kotlin.random.Random

/** A film written by its changed columns ends up as Room's own update of every column leaves it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MovieUpdateWriterTest {

    private val byColumn = database()
    private val byRow = database()

    @After
    fun tearDown() { byColumn.close(); byRow.close() }

    private fun database() = jvmTestDatabase().also { db ->
        runBlocking {
            for (id in 1L..2L) db.sourceDao().insert(SourceEntity(id = id, name = "Playlist $id", type = SourceType.XTREAM, url = "http://example.invalid"))
            db.categoryDao().upsertAll((1L..3L).map { CategoryEntity(id = it, sourceId = 1, mediaType = MediaType.MOVIE, name = "c$it", remoteId = "$it") })
        }
    }

    private fun OwnTVDatabase.read(sql: String): List<String> = runBlocking {
        useReaderConnection { c ->
            c.usePrepared(sql) { s -> buildList { while (s.step()) add((0 until s.getColumnCount()).joinToString("|") { if (s.isNull(it)) "-" else s.getText(it) }) } }
        }
    }

    private fun OwnTVDatabase.search(word: String) = read("SELECT rowid FROM movies_fts WHERE movies_fts MATCH '$word' ORDER BY rowid")

    private val everything = "SELECT " + MovieUpdateWriter.COLUMNS.joinToString { "`${it.name}`" } + ", id FROM movies ORDER BY id"
    private val schema = "SELECT type, name, sql FROM sqlite_master ORDER BY name"

    private fun movie(id: Long) = MovieEntity(id = id, sourceId = 1, name = "Film ${WORDS[id.toInt() % WORDS.size]} $id", streamUrl = "http://example.invalid/$id", remoteId = "$id", sortOrder = id.toInt())

    @Test
    fun `every column of the table is written`() {
        assertEquals(byRow.read("SELECT name FROM pragma_table_info('movies')").toSet() - "id", MovieUpdateWriter.COLUMNS.map { it.name }.toSet())
    }

    @Test
    fun `any mix of changes is stored as an update of the whole row stores it`() = runBlocking<Unit> {
        val stored = (1L..1_200L).map(::movie)
        for (db in listOf(byColumn, byRow)) db.movieDao().insertAllNormalized(stored)
        val random = Random(7)
        val before = byRow.read(schema)
        var films = stored
        // Few films at a time keep the search triggers, many put them aside.
        for (share in listOf(1.0, 0.02, 0.5, 1.0)) {
            val sent = films.map { if (random.nextDouble() < share) changed(it, random) else it }
            // A film the playlist sends that is gone by now changes nothing.
            byColumn.bulkUpdate(sent + movie(9_999))
            byRow.movieDao().updateAllNormalized(sent + movie(9_999))
            assertEquals(byRow.read(everything), byColumn.read(everything))
            for (word in WORDS + "film") assertEquals(word, byRow.search(word), byColumn.search(word))
            assertEquals(before, byColumn.read(schema))
            byColumn.useWriterConnection { it.execSQL("INSERT INTO movies_fts(movies_fts) VALUES('integrity-check')") }
            assertEquals(listOf("ok"), byColumn.read("PRAGMA integrity_check"))
            films = sent
        }
    }

    private fun changed(m: MovieEntity, r: Random): MovieEntity {
        fun text() = if (r.nextInt(4) == 0) null else "t${r.nextInt(50)}"
        fun number() = if (r.nextInt(4) == 0) null else r.nextInt(3)
        var out = m.copy(contentHash = r.nextInt())
        repeat(1 + r.nextInt(3)) {
            out = when (r.nextInt(23)) {
                0 -> out.copy(categoryId = number()?.let { it + 1L })
                1, 2 -> out.copy(name = "Film ${WORDS.random(r)} ${WORDS.random(r)}")
                3 -> out.copy(posterUrl = text())
                4 -> out.copy(backdropUrl = text())
                5 -> out.copy(year = number())
                6 -> out.copy(rating = number()?.let { it / 3.0 })
                7 -> out.copy(durationSecs = number())
                8 -> out.copy(plot = text())
                9 -> out.copy(streamUrl = "http://example.invalid/${r.nextInt(50)}")
                10 -> out.copy(containerExt = text())
                11 -> out.copy(addedAt = number()?.let { it + 5_000_000_000L })
                12 -> out.copy(sortOrder = r.nextInt(5_000))
                13 -> out.copy(httpHeaders = text())
                14 -> out.copy(drmConfig = text())
                15 -> out.copy(manifestType = text())
                16 -> out.copy(canonicalTitle = text().orEmpty())
                17 -> out.copy(titleSignature = text().orEmpty())
                18 -> out.copy(parsedYear = number())
                19 -> out.copy(providerLanguage = text())
                20 -> out.copy(qualityRank = r.nextInt(6))
                21 -> out.copy(advertisedCapabilities = text())
                else -> out.copy(sourceId = 1L + r.nextInt(2), remoteId = m.remoteId + "x" + r.nextInt(10))
            }
        }
        return out
    }

    private suspend fun OwnTVDatabase.bulkUpdate(films: List<MovieEntity>) = BulkInsertHelper(this).updateMovies(films)

    @Test
    fun `a new title is found and the old one no longer is, whatever else changed`() = runBlocking<Unit> {
        val films = (1L..500L).map { movie(it).copy(name = "Silver $it") }
        byColumn.movieDao().insertAllNormalized(films)
        byColumn.bulkUpdate(films.map { if (it.id == 42L) it.copy(name = "Golden 42") else it.copy(rating = 5.0) })
        assertEquals(listOf("42"), byColumn.search("golden"))
        assertEquals(499, byColumn.search("silver").size)
        // And the next one alone, with the triggers as they were.
        byColumn.bulkUpdate(listOf(films[6].copy(name = "Golden 7")))
        assertEquals(listOf("7", "42"), byColumn.search("golden"))
    }

    @Test
    fun `of two with one id the last counts`() = runBlocking<Unit> {
        val film = movie(1)
        val sent = listOf(film.copy(name = "Renamed", rating = 1.0), film.copy(rating = 9.0), movie(2).copy(year = 1999), movie(2))
        for (db in listOf(byColumn, byRow)) db.movieDao().insertAllNormalized(listOf(film, movie(2)))
        byColumn.bulkUpdate(sent)
        byRow.movieDao().updateAllNormalized(sent)
        assertEquals(byRow.read(everything), byColumn.read(everything))
        assertEquals(emptyList<String>(), byColumn.search("renamed"))
    }

    @Test
    fun `a write that fails leaves the films, the search and its triggers alone`() = runBlocking<Unit> {
        val films = (1L..500L).map(::movie)
        byColumn.movieDao().insertAllNormalized(films)
        val rows = byColumn.read(everything)
        val tables = byColumn.read(schema)
        // The last film asks for a category that does not exist.
        val failure = runCatching { byColumn.bulkUpdate(films.map { it.copy(rating = 1.0, categoryId = if (it.id == 500L) 77 else null) }) }
        assertTrue(failure.isFailure)
        assertEquals(rows, byColumn.read(everything))
        assertEquals(tables, byColumn.read(schema))
        byColumn.bulkUpdate(listOf(films[0].copy(name = "Later")))
        assertEquals(listOf("1"), byColumn.search("later"))
    }

    @Test
    fun `a screen that shows the films hears of the change`() = runBlocking<Unit> {
        val films = (1L..500L).map(::movie)
        byColumn.movieDao().insertAllNormalized(films)
        val seen = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val watching = launch { byColumn.invalidationTracker.createFlow("movies").collect { seen.send(1) } }
        withTimeout(10_000) { seen.receive() }
        byColumn.bulkUpdate(films.map { it.copy(rating = 2.0) })
        withTimeout(10_000) { seen.receive() }
        watching.cancel()
    }

    private companion object {
        val WORDS = "north river night silver atlas été 7 москва".split(" ")
    }
}
