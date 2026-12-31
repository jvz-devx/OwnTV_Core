package tv.own.owntv.core.customize

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.util.LatestOnly

/** The title in the shade while the provider is silent, put together as the recording worker does it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LockedNotificationTitlesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
    private val locked = LockedNotificationTitles(store, db.downloadDao(), db.movieDao(), db.seriesDao(), db.recordingDao(), db.channelDao())

    @Before
    fun fill() = runBlocking<Unit> {
        store.importAll(emptyMap())
        settings.setCustomizePin(1, "1234")
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        db.categoryDao().insertAll(listOf(CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "5")))
        db.channelDao().insertAll(listOf(ChannelEntity(id = 1, sourceId = 1, categoryId = 11, name = "C", streamUrl = "u", remoteId = "1")))
        db.recordingDao().upsert(
            RecordingEntity(
                id = 1, profileId = 1, sourceId = 1, channelId = 1, channelName = "C", streamUrl = "u", title = "Show",
                programmeStartMs = 0, programmeStopMs = 1, startMs = 0, stopMs = 1,
            ),
        )
    }

    @After
    fun close() = db.close()

    @Test
    fun `a lock takes the title away without another report`() = runBlocking {
        val posted = Channel<String?>(Channel.UNLIMITED)
        val titles = NotificationTitles { locked.hidesRecording(it) }
        val shown = MutableStateFlow<Long?>(null)
        val notification = LatestOnly<Long>(this) { id ->
            shown.value = id
            val title = "Show".takeIf { titles.mayShow(id) }
            titles.postIfNew(listOf(title)) { posted.trySend(title) }
        }
        val locks = launch(Dispatchers.Default) { locked.recordingLocks(shown.filterNotNull()).collect { notification.again() } }
        notification.offer(1)
        withTimeout(10_000) {
            assertEquals("Show", posted.receive())
            store.setCategoryLocked(1, MediaType.LIVE, "1:5", locked = true)
            assertEquals(null, posted.receive())
        }
        locks.cancel()
        notification.close()
    }
}
