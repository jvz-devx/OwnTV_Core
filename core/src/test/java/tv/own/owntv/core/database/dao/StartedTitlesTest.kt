package tv.own.owntv.core.database.dao

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/** The short questions Home, History and the guide ask: what was started, and is there anything at all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartedTitlesTest {
    private val db = jvmTestDatabase()

    @Before
    fun fill() = runBlocking {
        listOf(1L, 2L).forEach {
            db.profileDao().insert(ProfileEntity(id = it, name = "P$it", avatarColor = 0))
            db.sourceDao().insert(SourceEntity(id = it, name = "S$it", type = SourceType.M3U, url = "http://h/$it", createdAt = it))
        }
        db.seriesDao().insertSeries((1L..3L).map { SeriesEntity(id = it, sourceId = 1, name = "Show $it", remoteId = "$it") })
        db.seriesDao().upsertEpisodes((1L..3L).flatMap { show ->
            (1..3).map { EpisodeEntity(id = show * 10 + it, seriesId = show, seasonNumber = 1, episodeNumber = it, name = "E$it", streamUrl = "u") }
        })
    }

    @After
    fun close() = db.close()

    private suspend fun watched(profile: Long, type: MediaType, item: Long, at: Long) =
        db.progressDao().save(PlaybackProgressEntity(profileId = profile, mediaType = type, itemId = item, positionMs = item, durationMs = 100, updatedAt = at))

    @Test
    fun latestEpisodePerShowOfThisProfile() = runBlocking {
        watched(1, MediaType.EPISODE, 12, at = 50)
        watched(1, MediaType.EPISODE, 11, at = 40)
        watched(1, MediaType.EPISODE, 22, at = 70)
        watched(1, MediaType.EPISODE, 21, at = 70) // the same moment: the row saved later wins
        watched(1, MediaType.MOVIE, 13, at = 90)
        watched(2, MediaType.EPISODE, 31, at = 99)

        val latest = db.seriesDao().latestEpisodes(1)
        assertEquals(listOf(21L, 12L), latest.map { it.episode.id })
        assertEquals(latest.map { it.episode.id }, latest.map { it.progress.itemId })
        assertEquals(db.progressDao().get(1, MediaType.EPISODE, 21), latest.first().progress)
        assertEquals(db.seriesDao().getEpisodeById(21), latest.first().episode)

        // A moment before, between and at the positions: always the same rows, without the older shows.
        for (since in listOf(0L, 39L, 40L, 49L, 50L, 69L, 70L)) {
            assertEquals("since $since", latest.filter { it.progress.updatedAt > since }, db.seriesDao().latestEpisodes(1, since))
        }
    }

    @Test
    fun startedIdsAreTheOnesOfTheFullRows() = runBlocking {
        val dao = db.progressDao()
        listOf(7L, 5L).forEach { watched(1, MediaType.MOVIE, it, at = it) }
        listOf(22L, 11L, 12L).forEach { watched(1, MediaType.EPISODE, it, at = it) }
        watched(2, MediaType.MOVIE, 9, at = 1)
        watched(2, MediaType.EPISODE, 31, at = 1)

        assertEquals(listOf(5L, 7L), dao.observeMovieProgressIds(1).first())
        assertEquals(listOf(1L, 2L), dao.observeStartedSeriesIds(1).first())
        assertEquals(dao.observeMovieProgress(1).first().map { it.itemId }.toSet(), dao.observeMovieProgressIds(1).first().toSet())
        // Saving a position again replaces the row; the list stays equal.
        watched(1, MediaType.MOVIE, 5, at = 100)
        assertEquals(listOf(5L, 7L), dao.observeMovieProgressIds(1).first())
    }

    @Test
    fun categoriesByIdAreTheOnesReadOneByOne() = runBlocking {
        val dao = db.categoryDao()
        dao.insertAll(listOf(11L, 12L, 13L).map { CategoryEntity(id = it, sourceId = 1, mediaType = MediaType.MOVIE, name = "G$it", remoteId = "$it") })
        // 99 is gone, as after a sync.
        assertEquals(listOf(dao.getById(11), dao.getById(13)), dao.getByIds(listOf(13, 99, 11)).sortedBy { it.id })
        assertEquals(emptyList<CategoryEntity>(), dao.getByIds(emptyList()))
    }

    @Test
    fun isThereAnything() = runBlocking {
        val channels = db.channelDao()
        db.categoryDao().insertAll(listOf(11L, 12L).map { CategoryEntity(id = it, sourceId = 1, mediaType = MediaType.LIVE, name = "G$it", remoteId = "$it") })
        channels.insertAll(listOf(ChannelEntity(id = 1, sourceId = 1, categoryId = 11, name = "A", streamUrl = "u", remoteId = "1")))
        assertTrue(channels.hasChannelsInCategory(11))
        assertFalse(channels.hasChannelsInCategory(12))

        assertFalse(channels.hasCatchup(listOf(1, 2)).first())
        channels.insertAll(listOf(ChannelEntity(id = 2, sourceId = 2, name = "B", streamUrl = "u", remoteId = "2", catchup = true)))
        assertFalse(channels.hasCatchup(listOf(1)).first())
        assertTrue(channels.hasCatchup(listOf(1, 2)).first())
        assertFalse(channels.hasCatchup(emptyList()).first())

        db.epgDao().upsertProgrammes(listOf(EpgProgrammeEntity(sourceId = 2, epgChannelId = "b", startMs = 1, stopMs = 2, title = "T")))
        assertFalse(db.epgDao().hasProgrammes(listOf(1)))
        assertTrue(db.epgDao().hasProgrammes(listOf(1, 2)))
        assertFalse(db.epgDao().hasProgrammes(emptyList()))
    }
}
