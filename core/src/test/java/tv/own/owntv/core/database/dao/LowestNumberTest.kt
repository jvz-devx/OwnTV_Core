package tv.own.owntv.core.database.dao

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LowestNumberTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val dao = db.channelDao()

    @Before
    fun fill() = runBlocking<Unit> {
        for (s in 1L..2L) {
            db.sourceDao().insert(SourceEntity(id = s, name = "P$s", type = SourceType.M3U, url = "http://h/$s", createdAt = s))
            db.categoryDao().insertAll((0L..1L).map { CategoryEntity(id = s * 10 + it, sourceId = s, mediaType = MediaType.LIVE, name = "C$it") })
        }
        // Playlist 1: 12 twice, 120 in folder 11, 125 without a folder, one without a number. Playlist 2: 121.
        dao.insertAll(
            listOf(1L to (12 to 10L), 1L to (12 to 11L), 1L to (120 to 11L), 1L to (125 to null), 1L to (null to 10L), 2L to (121 to 20L))
                .mapIndexed { i, (source, rest) -> ChannelEntity(id = i + 1L, sourceId = source, categoryId = rest.second, name = "N$i", streamUrl = "u", remoteId = "$i", number = rest.first) },
        )
    }

    @After
    fun close() = db.close()

    @Test
    fun `the lowest number in the range, of that playlist only`() = runBlocking {
        assertEquals(120, dao.lowestNumber(1, 120, 129, emptySet()))
        assertEquals(125, dao.lowestNumber(1, 121, 129, emptySet()))
        assertEquals(121, dao.lowestNumber(2, 120, 129, emptySet()))
        assertEquals(12, dao.lowestNumber(1, 0, 99_999, emptySet()))
        assertNull(dao.lowestNumber(1, 126, 1_299, emptySet()))
    }

    @Test
    fun `a folder that is left out does not count, a channel without one does`() = runBlocking {
        assertEquals(125, dao.lowestNumber(1, 120, 129, setOf(11)))
        assertNull(dao.lowestNumber(2, 120, 129, setOf(20)))
    }

    @Test
    fun `it is read from the index on the number`() = runBlocking {
        driver.clear()
        dao.lowestNumber(1, 120, 129, setOf(11))
        val plan = driver.plans.entries.single { "MIN(number)" in it.key }.value
        assertTrue("$plan", plan.any { "index_channels_sourceId_number (sourceId=? AND number>? AND number<?)" in it })
    }
}
