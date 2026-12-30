package tv.own.owntv.core.content

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.room.RoomRawQuery
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.SourceType
import kotlin.random.Random

/** All films and all shows by name, rating and date: the rows of the plain query, without its full sort. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VodPagingTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val sources = listOf(3L, 1L)

    @After
    fun close() = db.close()

    /** Three playlists of which two are read; few ratings, dates and names, so there are many equals. */
    private suspend fun fill(perPlaylist: Int) {
        val random = Random(11)
        for (s in 1L..3L) db.sourceDao().insert(SourceEntity(id = s, name = "P$s", type = SourceType.XTREAM, url = "http://h/$s", createdAt = s))
        val ids = (1L..perPlaylist * 3L).shuffled(random)
        val rows = ids.mapIndexed { i, id -> id to (i % 3 + 1L) }
        db.movieDao().insertAll(
            rows.map { (id, s) ->
                MovieEntity(
                    id = id, sourceId = s, name = "Film ${random.nextInt(perPlaylist / 4)}", streamUrl = "u", remoteId = "$id",
                    rating = random.nextInt(-3, 10).takeIf { it >= 0 }?.toDouble(), addedAt = random.nextLong(-5, 40).takeIf { it >= 0 },
                    sortOrder = random.nextInt(50),
                )
            },
        )
        db.seriesDao().insertSeries(
            rows.map { (id, s) ->
                SeriesEntity(
                    id = id, sourceId = s, name = "Show ${random.nextInt(perPlaylist / 4)}", remoteId = "$id",
                    rating = random.nextInt(-3, 10).takeIf { it >= 0 }?.toDouble(), addedAt = random.nextLong(-5, 40).takeIf { it >= 0 },
                    sortOrder = random.nextInt(50),
                )
            },
        )
    }

    private suspend fun <T : Any> PagingSource<Int, T>.page(params: LoadParams<Int>) = load(params) as LoadResult.Page<Int, T>

    private suspend fun <T : Any> PagingSource<Int, T>.first(limit: Int, size: Int = 300): List<T> {
        var page = page(LoadParams.Refresh(null, size, false))
        val out = ArrayList(page.data)
        while (page.nextKey != null && out.size < limit) {
            page = page(LoadParams.Append(page.nextKey!!, size, false))
            out += page.data
        }
        return out.take(limit)
    }

    private suspend fun plainMovies(order: String) =
        db.movieDao().listed(RoomRawQuery("SELECT *, 0 AS total FROM movies WHERE sourceId IN (3, 1) ORDER BY $order LIMIT 5000")).map { it.item }

    private suspend fun plainSeries(order: String) =
        db.seriesDao().listed(RoomRawQuery("SELECT *, 0 AS total FROM series WHERE sourceId IN (3, 1) ORDER BY $order LIMIT 5000")).map { it.item }

    @Test
    fun `the first 5,000 rows are those of the plain query, equals by id`() = runBlocking {
        fill(3_000)
        val movies = db.movieDao()
        assertEquals(plainMovies("nameKey ASC, name ASC").map { it.id }, movies.pagingAll(sources).first(5_000).map { it.id })
        assertEquals(plainMovies("rating DESC, name ASC, id ASC"), movies.pagingAllRating(sources).first(5_000))
        assertEquals(plainMovies("addedAt DESC, sortOrder DESC, id DESC"), movies.pagingAllDateAdded(sources).first(5_000))
        assertEquals("as the old query without the id", plainMovies("rating DESC, name ASC").map { it.rating to it.name }, movies.pagingAllRating(sources).first(5_000).map { it.rating to it.name })

        val series = db.seriesDao()
        assertEquals(plainSeries("nameKey ASC, name ASC").map { it.id }, series.pagingAll(sources).first(5_000).map { it.id })
        assertEquals(plainSeries("rating DESC, name ASC, id ASC"), series.pagingAllRating(sources).first(5_000))
        assertEquals(plainSeries("addedAt DESC, sortOrder DESC, id DESC"), series.pagingAllDateAdded(sources).first(5_000))
    }

    @Test
    fun `pages report their place as Room's lists do`() = runBlocking {
        fill(40)
        val all = plainMovies("rating DESC, name ASC, id ASC").map { it.id }
        assertEquals(80, all.size)
        val list = db.movieDao().pagingAllRating(sources)
        assertTrue(list.jumpingSupported)

        val middle = list.page(LoadParams.Refresh(30, 10, true))
        assertEquals(all.subList(30, 40), middle.data.map { it.id })
        assertEquals(listOf(30, 40, 30, 40), listOf(middle.itemsBefore, middle.itemsAfter, middle.prevKey, middle.nextKey))
        val up = list.page(LoadParams.Prepend(30, 40, true))
        assertEquals(all.subList(0, 30), up.data.map { it.id })
        assertEquals(null, up.prevKey)
        val end = list.page(LoadParams.Append(75, 10, true))
        assertEquals(all.subList(75, 80), end.data.map { it.id })
        assertEquals(null, end.nextKey)

        for (source in listOf(db.movieDao().pagingAll(sources), db.movieDao().pagingAllRating(sources), db.movieDao().pagingAllDateAdded(sources))) {
            val past = source.page(LoadParams.Refresh(500, 10, true))
            assertEquals("past the end shows the last page", 10, past.data.size)
            assertEquals(70, past.itemsBefore)
            assertEquals(0, past.itemsAfter)
        }
        for (none in listOf(emptyList(), listOf(9L))) {
            val empty = db.movieDao().pagingAllDateAdded(none).page(LoadParams.Refresh(null, 10, true))
            assertEquals(LoadResult.Page<Int, MovieEntity>(emptyList(), null, null, 0, 0), empty)
            assertEquals(0, db.seriesDao().pagingAll(none).page(LoadParams.Refresh(20, 10, true)).data.size)
        }
    }

    @Test
    fun `a change renews the list, with a next page and without one`() = runBlocking {
        fill(40)
        val list = db.movieDao().pagingAllRating(sources)
        list.page(LoadParams.Refresh(null, 10, true))
        assertFalse(list.invalid)
        db.movieDao().setSortOrder(1, 99)
        list.load(LoadParams.Append(10, 10, true))
        withTimeout(5_000) { while (!list.invalid) delay(10) }
        assertTrue(list.load(LoadParams.Append(10, 10, true)) is LoadResult.Invalid)

        val waiting = db.seriesDao().pagingAll(sources)
        waiting.page(LoadParams.Refresh(null, 10, true))
        db.seriesDao().setSortOrder(1, 99)
        withTimeout(5_000) { while (!waiting.invalid) delay(10) }
    }

    @Test
    fun `the count is a plain one, and rating and date read the catalogue from an index only`() = runBlocking {
        fill(40)
        for (table in listOf("movies", "series")) {
            for (sort in MergedSort.entries) {
                driver.clear()
                if (table == "movies") db.movieDao().listed(mergedQuery(table, sort, sources, 0, 10, counted = true))
                else db.seriesDao().listed(mergedQuery(table, sort, sources, 0, 10, counted = true))
                val (sql, plan) = driver.plans.entries.single()
                val count = plan.indexOfFirst { "SCALAR SUBQUERY" in it }
                assertTrue("$sql\n$plan", count >= 0 && "SEARCH $table USING COVERING INDEX" in plan[count + 1])
                assertTrue("$sql\n$plan", plan.none { it == "SCAN $table" })
                if (sort != MergedSort.NAME) {
                    val index = "SEARCH $table USING COVERING INDEX index_${table}_sourceId_${if (sort == MergedSort.RATING) "rating_name" else "addedAt_sortOrder"} (sourceId=?)"
                    assertEquals("$sql\n$plan", 2, plan.take(count).count { it == index })
                }
            }
        }
    }
}
