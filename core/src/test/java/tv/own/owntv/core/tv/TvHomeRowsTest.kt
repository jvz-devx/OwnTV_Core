package tv.own.owntv.core.tv

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.TvProviderProgramEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

/** What OwnTV puts on the TV's own home screen: the episode to go on with, and only channels everybody may see. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TvHomeRowsTest {

    /** The TV's own table of home rows, by address. */
    class Launcher : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
            MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf(ContentUris.parseId(uri))) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = ContentUris.withAppendedId(uri, ++last).also { shown[it] = ContentValues(values!!) }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int {
            shown[uri]?.putAll(values!!) ?: return 0
            return 1
        }
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = if (shown.remove(uri) != null) 1 else 0

        companion object {
            val shown = LinkedHashMap<Uri, ContentValues>()
            private var last = 100L
        }
    }

    private val app = RuntimeEnvironment.getApplication()

    /** The unit tests are built without the texts of the app; what they say does not matter here. */
    @Suppress("DEPRECATION")
    private val context = object : ContextWrapper(app) {
        private val texts = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getText(id: Int): CharSequence = "text"
        }
        override fun getResources(): Resources = texts
        override fun createConfigurationContext(config: Configuration): Context = this
    }
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val locales = LocaleStore.from(app)
    private val settings = SettingsRepository(app, locales)
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
    private val planner = LauncherRecommendationPlanner(
        db.sourceDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.categoryDao(), db.profileDao(), store, settings,
    )
    private val home = TvHomeRepository(
        context, db.sourceDao(), db.channelDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.tvProviderProgramDao(),
        store, settings, planner, locales, LiveLogoPosterArt(app, OkHttpClient()),
    )

    @Before
    fun fill() = runBlocking<Unit> {
        Launcher.shown.clear()
        Robolectric.buildContentProvider(Launcher::class.java).create(ProviderInfo().apply { authority = TvContractCompat.AUTHORITY })
        store.importAll(emptyMap())
        settings.setCustomizePin(1, null)
        settings.setAndroidTvHomeEnabled(true)
        settings.setHistoryEnabled(1, MediaType.SERIES, true)
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        for (profile in 1L..2L) {
            db.profileDao().insert(ProfileEntity(id = profile, name = "P$profile", avatarColor = 0, isKids = profile == 2L))
            db.sourceDao().link(ProfileSourceCrossRef(profile, 1))
        }
    }

    @After
    fun close() = db.close()

    private suspend fun rows(profile: Long, surface: TvProviderSurface) = db.tvProviderProgramDao().getForSurface(profile, surface)

    @Test
    fun `an episode goes on where it stopped, a finished one makes way for the next`() = runBlocking {
        db.seriesDao().insertSeries(listOf(SeriesEntity(id = 1, sourceId = 1, name = "Show", remoteId = "1")))
        // Stored out of order: the next one is the next to watch, not the next row.
        db.seriesDao().upsertEpisodes(listOf(3, 1, 2).map { EpisodeEntity(id = 20L - it, seriesId = 1, seasonNumber = 1, episodeNumber = it, name = "E$it", streamUrl = "u", remoteId = "e$it") })
        fun shown() = Launcher.shown.values.map { Triple(it.getAsString("title"), it.getAsInteger("watch_next_type"), it.getAsInteger("last_playback_position_millis")) }
        fun listsRead() = driver.plans.keys.count { "FROM episodes WHERE seriesId" in it }
        val goOn = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
        val next = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT

        driver.clear()
        home.publishEpisodeProgress(1, 19, positionMs = 40_000, durationMs = 100_000)
        assertEquals(listOf(Triple("E1", goOn, 40_000)), shown())
        assertEquals(listOf(19L), rows(1, TvProviderSurface.WATCH_NEXT).map { it.targetItemId })
        assertEquals("the list of the show is not needed", 0, listsRead())

        home.publishEpisodeProgress(1, 19, positionMs = 99_000, durationMs = 100_000)
        assertEquals(listOf(Triple("E2", next, 0)), shown())
        assertEquals(listOf(18L), rows(1, TvProviderSurface.WATCH_NEXT).map { it.targetItemId })
        assertEquals(1, listsRead())
        db.tvProviderProgramDao().deleteForProfile(1)
        Launcher.shown.clear()

        home.publishEpisodeProgress(1, 17, positionMs = 40_000, durationMs = 100_000)
        assertEquals(listOf(Triple("E3", goOn, 40_000)), shown())
        home.publishEpisodeProgress(1, 17, positionMs = 99_000, durationMs = 100_000)
        assertEquals("nothing after the last one", emptyList<Any>(), shown())
        assertEquals(emptyList<TvProviderProgramEntity>(), rows(1, TvProviderSurface.WATCH_NEXT))
    }

    @Test
    fun `channels of a locked or adult group stay out, all of them and from the next update on`() = runBlocking {
        db.categoryDao().insertAll(listOf("News", "Family", "XXX").mapIndexed { i, name -> CategoryEntity(id = 11L + i, sourceId = 1, mediaType = MediaType.LIVE, name = name, remoteId = "$i") })
        // Two of each group, mixed, and one in no group; the last one was watched last.
        val groups = listOf(11L, 12L, 13L, 11L, 12L, 13L, null)
        db.channelDao().insertAll(groups.mapIndexed { i, group -> ChannelEntity(id = i + 1L, sourceId = 1, categoryId = group, name = "C${i + 1}", streamUrl = "u", remoteId = "${i + 1}") })
        for (profile in 1L..2L) {
            for (id in 1L..7L) db.historyDao().record(WatchHistoryEntity(profileId = profile, mediaType = MediaType.LIVE, itemId = id, watchedAt = id))
        }
        suspend fun refresh(profile: Long): List<String> {
            // The row itself, as it is once the TV knows it. Published long ago, so nothing is put off.
            db.tvProviderProgramDao().upsert(
                TvProviderProgramEntity(id = profile, profileId = profile, surface = TvProviderSurface.RECENT_LIVE, mediaType = MediaType.LIVE, groupId = 0, targetItemId = profile, providerProgramId = profile, lastPublishedAt = 0),
            )
            home.refreshRecentLive(profile)
            val shown = Launcher.shown.values.filter { it.getAsLong("channel_id") == profile }.sortedByDescending { it.getAsInteger("weight") }.map { it.getAsString("title") }
            assertEquals("what is kept is what is shown", shown.toSet(), rows(profile, TvProviderSurface.RECENT_LIVE).filter { it.groupId != 0L }.map { "C${it.targetItemId}" }.toSet())
            return shown
        }

        store.setCategoryLocked(1, MediaType.LIVE, "1:0", locked = true)
        assertEquals("a lock without a PIN hides nothing", listOf("C7", "C6", "C5", "C4", "C3", "C2", "C1"), refresh(1))
        settings.setCustomizePin(1, "1234")
        assertEquals(listOf("C7", "C6", "C5", "C3", "C2"), refresh(1))
        store.setCategoryLocked(1, MediaType.LIVE, "1:1", locked = true)
        assertEquals(listOf("C7", "C6", "C3"), refresh(1))

        assertEquals("a child", listOf("C7", "C5", "C4", "C2", "C1"), refresh(2))
    }
}
