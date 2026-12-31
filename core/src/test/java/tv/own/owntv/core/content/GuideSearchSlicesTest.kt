package tv.own.owntv.core.content

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository
import kotlin.random.Random

/** The guide is searched a few hours at a time, after the catalogue, and finds what one read of it all found. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuideSearchSlicesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))

    @After
    fun close() = db.close()

    /** The database's guide, noting each slice that is read. */
    private inner class CountedGuide(private val onRead: suspend (Int) -> Unit = {}) : EpgDao by db.epgDao() {
        var reads = 0

        override suspend fun searchTitles(query: String, from: Long, to: Long, limit: Int) = super<EpgDao>.searchTitles(query, from, to, limit)

        override suspend fun titlesStartingBetween(query: String, start: Long, end: Long, minStop: Long, limit: Int): List<EpgProgrammeEntity> {
            onRead(++reads)
            return db.epgDao().titlesStartingBetween(query, start, end, minStop, limit)
        }
    }

    /** [count] programmes from 30 hours before [now] until 20 hours after, some of them on for most of a day. */
    private suspend fun guide(now: Long, count: Int): List<EpgProgrammeEntity> {
        val random = Random(3)
        val titles = listOf("News at one", "The NEWS", "Newsnight", "Football", "Один дома", "ОДИН", "Late film")
        val programmes = List(count) { i ->
            val start = now - 30 * HOUR + i * 50 * HOUR / count
            EpgProgrammeEntity(
                id = i + 1L, sourceId = 1, epgChannelId = "g${i % 7}", startMs = start,
                stopMs = start + (if (i % 9 == 0) random.nextLong(5, 30) * HOUR else random.nextLong(5, 120) * 60_000), title = titles.random(random),
            )
        }.shuffled(random)
        db.epgDao().upsertProgrammes(programmes)
        return programmes
    }

    @Test
    fun `slices find what one read found, in the same order`() = runBlocking {
        val now = 1_700_000_000_000L
        val all = guide(now, 2_000)
        val from = now - 2 * HOUR
        val to = now + 14 * HOUR
        for (query in listOf("news", "One", "один", "Дома", "nothing", "", "%")) for (limit in listOf(300, 7)) {
            val expected = all.filter { it.startMs > from - 24 * HOUR && it.startMs < to && it.stopMs > from }
                .filter { query == "%" || it.title.lowercase().contains(query.lowercase()) }.sortedBy { it.startMs }.take(limit)
            assertEquals("$query $limit", expected.map { it.id }, db.epgDao().searchTitles(query, from, to, limit).map { it.id })
        }
        val early = db.epgDao().searchTitles("news", from, to, 300).first()
        assertTrue("what began long before and is still on comes first", early.startMs < now - 10 * HOUR && early.stopMs > from)
        assertEquals(emptyList<Long>(), db.epgDao().searchTitles("news", from, from - 25 * HOUR, 300).map { it.id })
    }

    @Test
    fun `it stops at the limit and when nobody waits for it`() = runBlocking {
        val now = 1_700_000_000_000L
        guide(now, 2_000)
        val whole = CountedGuide()
        whole.searchTitles("nothing", now - 2 * HOUR, now + 14 * HOUR, 300)
        assertEquals("40 hours in slices of three", 14, whole.reads)
        val limited = CountedGuide()
        assertEquals(3, limited.searchTitles("news", now - 2 * HOUR, now + 14 * HOUR, 3).size)
        assertTrue("${limited.reads}", limited.reads < 14)

        val left = CountedGuide { read -> if (read == 2) currentCoroutineContext().cancel() }
        launch { left.searchTitles("nothing", now - 2 * HOUR, now + 14 * HOUR, 300) }.join()
        assertEquals(2, left.reads)
    }

    @Test
    fun `every slice seeks its hours in the index`() = runBlocking {
        driver.clear()
        db.epgDao().searchTitles("news", 0, HOUR, 10)
        db.epgDao().searchTitles("один", 0, HOUR, 10)
        val searches = driver.plans.filterKeys { "epg_programmes" in it }
        assertEquals(2, searches.size)
        searches.forEach { (sql, plan) ->
            assertEquals(sql, listOf("SEARCH epg_programmes USING INDEX index_epg_programmes_startMs_stopMs (startMs>? AND startMs<?)"), plan)
        }
    }

    @Test
    fun `the catalogue comes before the guide has been read`() = runBlocking {
        val now = System.currentTimeMillis()
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        db.channelDao().insertAll(listOf(ChannelEntity(id = 5, sourceId = 1, name = "News channel", streamUrl = "u", epgChannelId = "g1")))
        db.movieDao().insertAll(listOf(MovieEntity(id = 6, sourceId = 1, name = "News of the world", streamUrl = "u")))
        db.epgDao().upsertProgrammes(listOf(EpgProgrammeEntity(id = 7, sourceId = 1, epgChannelId = "g1", startMs = now - HOUR, stopMs = now + HOUR, title = "The news")))
        val guide = CountedGuide()
        val reader = SearchReader(db.channelDao(), db.categoryDao(), db.movieDao(), db.seriesDao(), db.profileDao(), store, guide, settings)
        val sources = ActiveProfileSources(1, db.sourceDao().getAllOnce())

        val steps = reader.searchSteps(1, sources, "news").toList()
        assertEquals(listOf(true, false), steps.map { it.programmesPending })
        assertEquals(listOf("news", "news"), steps.map { it.query })
        assertEquals(steps[0].results, steps[1].results.copy(programmes = emptyList()))
        assertEquals(listOf(5L), steps[0].results.channels.map { it.channel.id })
        assertEquals(listOf(6L), steps[0].results.movies.map { it.id })
        assertEquals(listOf(7L), steps[1].results.programmes.map { it.programme.id })
        assertEquals(reader.search(1, sources, "news"), steps[1].results)

        val none = reader.searchSteps(1, ActiveProfileSources(1, emptyList()), "news").toList().single()
        assertTrue(none.results.isEmpty && !none.programmesPending)
        val filmsOnly = ActiveProfileSources(1, sources.sources.map { it.copy(syncLive = false) })
        val step = reader.searchSteps(1, filmsOnly, "news").toList().single()
        assertFalse("no guide to wait for", step.programmesPending)
        assertEquals(listOf(6L), step.results.movies.map { it.id })
        assertEquals(steps[0], reader.searchSteps(1, sources, "news").first())
    }

    private companion object {
        const val HOUR = 60 * 60_000L
    }
}
