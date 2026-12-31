package tv.own.owntv.core.categorylock

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.ItemCategory
import tv.own.owntv.core.database.dao.observeListed
import tv.own.owntv.core.database.dao.observeRulesListed
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.recording.SeriesRecording

/** The lists of recordings while a sync writes channels: only one that moves a recorded channel is of interest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MovedChannelListsTest {
    private val db = jvmTestDatabase()

    @Before
    fun fill() = runBlocking<Unit> {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "http://h", createdAt = 1))
        db.categoryDao().insertAll(listOf(OPEN, LOCKED).map { CategoryEntity(id = it, sourceId = 1, mediaType = MediaType.LIVE, name = "G$it", remoteId = "$it") })
        db.channelDao().insertAll(listOf(channel(1), channel(2)))
        db.recordingDao().upsert(
            RecordingEntity(
                id = 1, profileId = 1, sourceId = 1, channelId = 1, channelName = "C1", streamUrl = "u", title = "Show",
                programmeStartMs = 0, programmeStopMs = 1, startMs = 0, stopMs = 1,
            ),
        )
        db.recordingDao().upsertRule(RecordingRuleEntity(id = 1, profileId = 1, sourceId = 1, channelId = 1, channelName = "C1", title = "Show", titleKey = "show"))
    }

    @After
    fun close() = db.close()

    private fun channel(id: Long, name: String = "C$id", category: Long = OPEN) =
        ChannelEntity(id = id, sourceId = 1, categoryId = category, name = name, streamUrl = "u", remoteId = "$id")

    private suspend fun categoryOf(channel: Long): ItemCategory =
        db.channelDao().getById(channel)?.let { ItemCategory.Found(it.categoryId) } ?: ItemCategory.Unresolved

    @Test
    fun `a recording leaves the list when a sync moves its channel into a locked category`() = followsTheChannel(
        db.recordingDao().observeListed(1).withoutSealed(flowOf(setOf(LOCKED)), flowOf(true), ::categoryOf).map { list -> list.map { it.id } },
    )

    @Test
    fun `so does a programme that is recorded every time`() = followsTheChannel(
        db.recordingDao().observeRulesListed(1).map { rules -> rules.map { SeriesRecording(it, null) } }
            .withoutSealed(flowOf(setOf(LOCKED)), flowOf(true), ::categoryOf).map { list -> list.map { it.rule.id } },
    )

    private fun followsTheChannel(lists: Flow<List<Long>>) = runBlocking {
        val seen = MutableStateFlow(emptyList<List<Long>>())
        val job = launch(Dispatchers.IO) { lists.collect { list -> seen.update { it + listOf(list) } } }
        suspend fun waitFor(vararg expected: List<Long>) {
            withTimeout(10_000) { seen.first { it.size >= expected.size } }
            delay(300) // for one too many
            assertEquals(expected.toList(), seen.value)
        }
        waitFor(listOf(1L))
        // What a sync writes most: other channels, and this one without moving it.
        db.channelDao().updateAll(listOf(channel(1, name = "New name"), channel(2, category = LOCKED)))
        waitFor(listOf(1L))
        db.channelDao().updateAll(listOf(channel(1, category = LOCKED)))
        waitFor(listOf(1L), emptyList())
        db.channelDao().updateAll(listOf(channel(1)))
        waitFor(listOf(1L), emptyList(), listOf(1L))
        job.cancel()
    }

    private companion object {
        const val OPEN = 10L
        const val LOCKED = 20L
    }
}
