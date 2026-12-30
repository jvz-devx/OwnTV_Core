package tv.own.owntv.core.database

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.dao.CategoryItemCount
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import kotlin.random.Random

/** The counts beside the groups and of the All lists are what counting row by row gives, read from an index. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupCountsTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val random = Random(5)

    /** Playlist and category of every item, by section. */
    private val items = HashMap<MediaType, List<Pair<Long, Long?>>>()

    /** A category's id says its playlist (hundreds) and its section (tens). The last one of each stays empty. */
    private fun categoriesOf(source: Long, type: MediaType) = (1L..5L).map { source * 100 + type.ordinal * 10 + it }

    @Before
    fun fill() = runBlocking<Unit> {
        for (s in 1L..3L) {
            db.sourceDao().insert(SourceEntity(id = s, name = "P$s", type = SourceType.XTREAM, url = "http://h/$s", createdAt = s))
            for (type in SECTIONS) {
                db.categoryDao().insertAll(categoriesOf(s, type).map { CategoryEntity(id = it, sourceId = s, mediaType = type, name = "C$it", remoteId = "$it") })
            }
        }
        for (type in SECTIONS) {
            items[type] = List(400) {
                val source = random.nextLong(1, 4)
                source to categoriesOf(source, type).dropLast(1).random(random).takeIf { random.nextInt(8) > 0 }
            }
        }
        db.channelDao().insertAll(items.getValue(MediaType.LIVE).mapIndexed { i, (s, c) -> ChannelEntity(sourceId = s, categoryId = c, name = "Ch$i", streamUrl = "u", remoteId = "$i") })
        db.movieDao().insertAll(items.getValue(MediaType.MOVIE).mapIndexed { i, (s, c) -> MovieEntity(sourceId = s, categoryId = c, name = "M$i", streamUrl = "u", remoteId = "$i") })
        db.seriesDao().insertSeries(items.getValue(MediaType.SERIES).mapIndexed { i, (s, c) -> SeriesEntity(sourceId = s, categoryId = c, name = "S$i", remoteId = "$i") })
    }

    @After
    fun close() = db.close()

    private suspend fun counts(type: MediaType, sources: List<Long>): List<CategoryItemCount> = when (type) {
        MediaType.LIVE -> db.channelDao().observeCountsByCategory(sources)
        MediaType.MOVIE -> db.movieDao().observeCountsByCategory(sources)
        else -> db.seriesDao().observeCountsByCategory(sources)
    }.first()

    private suspend fun without(type: MediaType, sources: List<Long>, hidden: List<Long>): Int = when (type) {
        MediaType.LIVE -> db.channelDao().countAllExcluding(sources, hidden)
        MediaType.MOVIE -> db.movieDao().countAllExcluding(sources, hidden)
        else -> db.seriesDao().countAllExcluding(sources, hidden)
    }.first()

    private val playlists = listOf(listOf(1L), listOf(2L, 3L), listOf(3L, 1L, 2L), listOf(-1L), listOf(9L))

    @Test
    fun `each category has the count of its own rows`() = runBlocking {
        for (type in SECTIONS) for (sources in playlists) {
            val expected = items.getValue(type).filter { it.first in sources && it.second != null }.groupingBy { it.second!! }.eachCount()
                .map { CategoryItemCount(it.key, it.value) }.sortedBy { it.categoryId }
            assertEquals("$type $sources", expected, counts(type, sources))
        }
    }

    @Test
    fun `all without the hidden categories`() = runBlocking {
        for (type in SECTIONS) for (sources in playlists) {
            val every = SECTIONS.flatMap { t -> (1L..3L).flatMap { categoriesOf(it, t) } }
            // Also categories of a playlist that is off, of another section, and one that no longer exists.
            for (hidden in listOf(emptyList(), listOf(9_999L), every, every.shuffled(random).take(12), categoriesOf(2, type))) {
                val expected = items.getValue(type).count { it.first in sources && (it.second == null || it.second !in hidden) }
                assertEquals("$type $sources $hidden", expected, without(type, sources, hidden))
            }
        }
    }

    @Test
    fun `no count reads the rows themselves`() = runBlocking {
        for (type in SECTIONS) {
            driver.clear()
            counts(type, listOf(1, 2))
            without(type, listOf(1, 2), categoriesOf(1, type))
            val table = if (type == MediaType.LIVE) "channels" else if (type == MediaType.MOVIE) "movies" else "series"
            val plans = driver.plans.filterKeys { "COUNT(*)" in it }
            assertEquals(2, plans.size)
            plans.forEach { (sql, plan) ->
                val reads = plan.filter { table in it }
                assertTrue("$sql\n$plan", reads.isNotEmpty() && reads.all { "USING COVERING INDEX" in it } && plan.none { "TEMP B-TREE" in it })
            }
        }
    }

    private companion object {
        val SECTIONS = listOf(MediaType.LIVE, MediaType.MOVIE, MediaType.SERIES)
    }
}
