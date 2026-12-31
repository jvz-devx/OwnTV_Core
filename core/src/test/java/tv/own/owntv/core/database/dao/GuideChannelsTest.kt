package tv.own.owntv.core.database.dao

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.nameKeyOf
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/** A folder of the guide, and channels picked by id, are what the list of All has of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuideChannelsTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val dao = db.channelDao()

    /** Guide ids as playlists write them: other letters, spaces, none, one only another playlist has a guide for. */
    private val guideIds = listOf("bbc", " BBC ", "ÉCOLE", "école", "\tbbc", "\u00A0bbc", null, "", " ", "elsewhere", "feed", "nothing")
    private val names = listOf("BBC 1", "BBC_1", "BBC%1", "bbcx1", "École", "école", "News")

    @Before
    fun fill() = runBlocking<Unit> {
        for (s in 1L..3L) {
            db.sourceDao().insert(SourceEntity(id = s, name = "P$s", type = SourceType.M3U, url = "http://h/$s", createdAt = s))
            db.categoryDao().insertAll((0L..2L).map { CategoryEntity(id = s * 10 + it, sourceId = s, mediaType = MediaType.LIVE, name = "C$it") })
        }
        var id = 0L
        val rows = buildList {
            for (s in 1L..2L) for (guide in guideIds) for (name in names) {
                id++
                // Folders 0 and 1, and none. Numbers come back often, and some channels have none.
                val folder = (s * 10 + id % 3).takeIf { id % 3 != 2L }
                add(ChannelEntity(id = id, sourceId = s, categoryId = folder, name = name, streamUrl = "u", remoteId = "$id", number = (id % 5).toInt().takeIf { it > 0 }, sortOrder = (500 - id).toInt(), epgChannelId = guide))
            }
        }
        dao.insertAll(rows)
        // 3 is a guide feed of its own. "elsewhere" has programmes in playlist 2 only.
        val stored = listOf(1L to "bbc", 1L to "école", 2L to "elsewhere", 3L to "feed")
        db.epgDao().upsertProgrammes(stored.flatMap { (source, guide) -> (1L..3L).map { EpgProgrammeEntity(sourceId = source, epgChannelId = guide, startMs = it, stopMs = it + 1, title = "T") } })
    }

    @After
    fun close() = db.close()

    private suspend fun all(sources: List<Long>, key: String, withoutGuide: Boolean) =
        if (withoutGuide) dao.channelsForGuide(sources, key, 20_000) else dao.channelsWithGuide(sources, key, 20_000)

    @Test
    fun `a folder and picked channels are the same rows in the same order as in All`() = runBlocking {
        var found = 0
        for (sources in listOf(listOf(1L, 3L), listOf(2L, 3L), listOf(1L, 2L, 3L), listOf(1L))) {
            for (query in listOf("", "bbc 1", "bbc_1", "bbc%1", "%", "%%%%x", "école", "ÉCOLE", "nobody")) for (withoutGuide in listOf(true, false)) {
                val case = "$sources '$query' $withoutGuide"
                val all = all(sources, nameKeyOf(query), withoutGuide)
                found += all.size
                for (folder in listOf(10L, 11L, 12L, 20L, 21L)) {
                    assertEquals("$case folder $folder", all.filter { it.categoryId == folder }, dao.guideChannelsInFolder(folder, sources, nameKeyOf(query), withoutGuide, 20_000))
                }
                val picked = (1L..200L).filter { it % 7 in 2..4 }.shuffled(java.util.Random(3))
                assertEquals("$case ids", all.filter { it.id in picked }, dao.guideChannelsByIds(picked, sources, nameKeyOf(query), withoutGuide))
            }
        }
        assertTrue(found > 500)
        assertEquals(emptyList<ChannelEntity>(), dao.guideChannelsByIds(emptyList(), listOf(1L), "", true))
    }

    @Test
    fun `only the guide of the playlists that are asked for counts, and letters fold as in All`() = runBlocking {
        suspend fun guideIdsOf(vararg sources: Long) =
            listOf(10L, 11L).flatMap { dao.guideChannelsInFolder(it, sources.toList(), "", false, 20_000) }.mapTo(HashSet()) { it.epgChannelId }
        assertEquals(setOf("bbc", " BBC ", "école", "feed"), guideIdsOf(1, 3))
        assertEquals(setOf("bbc", " BBC ", "école", "feed", "elsewhere"), guideIdsOf(1, 2, 3))
    }

    @Test
    fun `a full folder is cut after the search and where All would cut it`() = runBlocking {
        val whole = dao.guideChannelsInFolder(10, listOf(1L), nameKeyOf("news"), true, 20_000)
        assertTrue(whole.size > 3)
        assertEquals(whole.take(3), dao.guideChannelsInFolder(10, listOf(1L), nameKeyOf("news"), true, 3))
    }

    @Test
    fun `neither reads the whole playlist or the whole guide`() = runBlocking {
        driver.clear()
        dao.guideChannelsInFolder(10, listOf(1L, 3L), "", false, 20_000)
        dao.guideChannelsByIds(listOf(1L, 2L), listOf(1L, 3L), "", false)
        val plans = driver.plans.filterKeys { "epg_programmes" in it }
        assertEquals(2, plans.size)
        for ((sql, plan) in plans) {
            val byWhat = if ("c.id IN" in sql) "rowid=?" else "categoryId=?"
            assertTrue("$sql\n$plan", plan.any { byWhat in it } && plan.any { "epgChannelId=?" in it } && plan.none { it.startsWith("SCAN") })
        }
    }
}
