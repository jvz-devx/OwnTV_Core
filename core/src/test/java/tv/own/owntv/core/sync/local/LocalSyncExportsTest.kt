package tv.own.owntv.core.sync.local

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.backup.UserDataResolver
import tv.own.owntv.core.companion.CompanionController
import tv.own.owntv.core.companion.CompanionServerState
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.jellyfin.JellyfinEpisodes
import tv.own.owntv.core.jellyfin.JellyfinProgress
import tv.own.owntv.core.metadata.MetadataOverrideStore
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.player.ForceMpvStore
import tv.own.owntv.core.player.VodEngineStore
import tv.own.owntv.core.profile.ProfileAvatarStore
import tv.own.owntv.core.repository.SeriesRepository
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.subtitles.OpenSubtitlesAuthStore
import java.io.File
import java.net.ServerSocket

/** The containers this device makes for a sync, each where no other one can touch it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalSyncExportsTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val sync = manager()

    @After
    fun close() {
        sync.stopHosting()
        db.close()
    }

    private fun containers() = File(context.cacheDir, "local-sync").walk().filter { it.isFile }.toList()

    @Test
    fun `a setup sent while this device hosts leaves the hosted one alone`() = runBlocking {
        File(context.cacheDir, "local-sync/outgoing/owntv-backup.own").apply { parentFile!!.mkdirs() }.writeText("from an earlier run")
        val port = ServerSocket(0).use { it.localPort }
        sync.startHosting(port).getOrThrow()
        val hosted = containers().single()
        val bytes = hosted.readBytes()

        // Port 1 answers nobody.
        val other = PairedDevice(id = "tv", name = "TV", address = "127.0.0.1", port = 1, secret = "a".repeat(64), pairedAt = 1)
        assertTrue(sync.send(other, BackupManager.Section.entries.toSet()).isFailure)
        assertEquals("what was sent is gone", listOf(hosted), containers())
        assertArrayEquals(bytes, hosted.readBytes())

        sync.startHosting(port).getOrThrow()
        assertNotEquals("the new session has its own", hosted, containers().single())
        sync.stopHosting()
        repeat(100) { if (containers().isNotEmpty()) Thread.sleep(50) }
        assertEquals(emptyList<File>(), containers())
    }

    @Test
    fun `a start that is broken off leaves nothing behind`() = runBlocking {
        val outgoing = File(context.cacheDir, "local-sync/outgoing")
        val port = ServerSocket(0).use { it.localPort }
        val start = launch(Dispatchers.IO) { sync.startHosting(port) }
        withTimeout(10_000) { while (outgoing.list().isNullOrEmpty()) delay(1) }
        start.cancelAndJoin()
        assertEquals(emptyList<String>(), outgoing.list().orEmpty().toList())
    }

    /** The screen is left while the setup is being made. Not cancelled: that alone cannot stop what is about to be served. */
    @Test
    fun `a stop while the setup is still being made is not undone by it`() = runBlocking {
        val outgoing = File(context.cacheDir, "local-sync/outgoing")
        val port = ServerSocket(0).use { it.localPort }
        val start = async(Dispatchers.IO) { sync.startHosting(port) }
        withTimeout(10_000) { while (outgoing.list().isNullOrEmpty()) delay(1) }
        sync.stopHosting()
        assertTrue(start.await().isSuccess)
        assertEquals(CompanionServerState.Idle, sync.hostState.first())
        repeat(100) { if (containers().isNotEmpty()) delay(50) }
        assertEquals(emptyList<File>(), containers())

        sync.startHosting(port).getOrThrow()
        assertTrue("the next one is served", sync.hostState.first() is CompanionServerState.Listening)
    }

    private fun manager(): LocalSyncManager {
        val locale = LocaleStore(context.getSharedPreferences("locale", 0), null)
        val settings = SettingsRepository(context, locale)
        val okHttp = OkHttpClient()
        val userData = UserDataResolver(
            context, db.channelDao(), db.movieDao(), db.seriesDao(), db.profileDao(), db.favoriteDao(), db.historyDao(),
            db.progressDao(), db.contentOrderDao(), db.customCategoryDao(), db.seriesSortOrderDao(), db.tombstoneDao(), db,
        )
        val backups = BackupManager(
            db.profileDao(), db.sourceDao(), settings,
            CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao())),
            userData,
            EpgSourceStore(context), ForceMpvStore(context, db.playbackQuirkDao()), VodEngineStore(context, db.playbackQuirkDao()), db,
            MetadataOverrideStore(context), db.metadataDao(), OpenSubtitlesAuthStore(context),
            File(context.filesDir, "backgrounds"), File(context.filesDir, "subtitles"), ProfileAvatarStore(context),
        )
        val stalker = StalkerClient(okHttp)
        val jellyfin = JellyfinClient(context, okHttp)
        val series = SeriesRepository(
            db.seriesDao(), db.sourceDao(), XtreamClient(HttpClient(okHttp)), userData, stalker, StalkerAuthManager(stalker),
            JellyfinEpisodes(jellyfin, db.seriesDao(), db.categoryDao()), JellyfinProgress(context, jellyfin, db, settings, userData),
        )
        val paired = PairedDeviceStore(context)
        val agreements = LocalAutoSyncStore(context, paired)
        // Nothing is announced on the network of the machine that runs this.
        val discovery = LocalSyncDiscovery(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        })
        return LocalSyncManager(
            context, CompanionController(context, locale), backups, paired, LocalSyncClient(), discovery, agreements,
            LocalAutoSyncServer(agreements, paired, AutoSyncTransfer(backups, db.profileDao(), series) { context.cacheDir }, AutoSyncLocks(), discovery, { "Test" }),
            settings, db.profileDao(), fetchPlaylists = {},
        )
    }
}
