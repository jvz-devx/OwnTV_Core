package tv.own.owntv.core.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.M3uParser
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.player.BoxMemory
import tv.own.owntv.core.repository.EPG_CACHE_SUFFIX
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StalkerEpgLoader
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * What an import leaves in the database, row by row, against digests recorded before the importers were made
 * to use less memory. A digest that changes means a playlist or guide is stored differently than before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportResultTest {

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var db: OwnTVDatabase
    private lateinit var customize: CustomizationStore
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        db = jvmTestDatabase()
        settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", Context.MODE_PRIVATE), null))
        customize = CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
        clearCaches()
    }

    @After
    fun tearDown() {
        db.close()
        clearCaches()
    }

    private fun cache(store: Long) = File(context.cacheDir, "epg_$store$EPG_CACHE_SUFFIX")

    private fun clearCaches() = listOf(-7L, -8L).forEach { cache(it).delete() }

    private fun support() = SyncSupport(db.categoryDao(), db.channelDao(), db.movieDao(), db.seriesDao(), db.sourceDao(), customize, settings, BulkInsertHelper(db))

    @Test
    fun `guides are stored as before`() = runBlocking<Unit> {
        val base = System.currentTimeMillis() / 3_600_000 * 3_600_000
        val feeds = mapOf(
            "/a" to ImportFixtures.guide(folder.newFile("a"), base, channels = 600, hours = -100..75, seed = 1),
            "/a2" to ImportFixtures.guide(folder.newFile("a2"), base, channels = 610, hours = -20..75, seed = 1, edition = 2),
            "/b" to ImportFixtures.guide(folder.newFile("b"), base, channels = 300, hours = -30..60, seed = 9, byTime = true, shiftMin = 7),
        )
        val http = HttpClient(answeringClient { feeds.getValue(it.substringAfterLast(".invalid")) })
        val stalker = StalkerClient(OkHttpClient())
        val repository = EpgRepository(
            db.epgDao(), http, XtreamClient(http), db.channelDao(), customize, settings, context, db, BulkInsertHelper(db), db.sourceDao(),
            StalkerEpgLoader(StalkerAuthManager(stalker), stalker),
        )
        db.sourceDao().insert(SourceEntity(id = 1, name = "Playlist", type = SourceType.M3U, url = "http://example.invalid"))
        fun channels(late: Boolean) = (0 until 550).filter { (it % 11 == 0) == late }.map {
            ChannelEntity(
                sourceId = 1, remoteId = "$it", name = "c$it", streamUrl = "http://example.invalid/$it", epgChannelId = ImportFixtures.wantedId(it), catchup = it % 5 == 0,
            )
        }
        db.channelDao().insertAll(channels(late = false))
        fun step(name: String, ids: Boolean = true) = "$name ${ImportFixtures.guideDigest(db, base, ids)}"
        val stored = ArrayList<String>()

        repository.refreshUrl(-7, "http://guide.invalid/a", null)
        stored += step("first")
        repository.refreshUrl(-7, "http://guide.invalid/a2", null)
        stored += step("again")
        // Channels that came after the guide, from its saved copy; then every channel at once.
        db.channelDao().insertAll(channels(late = true))
        repository.fillFromCache((0 until 550 step 11).mapTo(HashSet()) { ImportFixtures.wantedId(it) })
        stored += step("late")
        repository.fillFromCache((0 until 550).mapTo(HashSet()) { ImportFixtures.wantedId(it) })
        stored += step("all")
        repository.refreshUrl(-8, "http://guide.invalid/b", null)
        stored += step("second feed")
        // Two saved copies: which one is read first is the file system's choice, so without the row ids.
        repository.fillFromCache((0 until 550).mapTo(HashSet()) { ImportFixtures.wantedId(it) })
        stored += step("both", ids = false)

        assertEquals(GUIDES.trim(), stored.joinToString("\n"))
    }

    @Test
    fun `playlists are stored as before`() = assertEquals(PLAYLISTS.trim(), importPlaylists(ImportBudget()))

    @Test
    fun `playlists are stored as before in the small portions of a weak box`() {
        val normal = importPlaylists(ImportBudget(), categoryIds = false)
        db.close()
        setUp()
        assertEquals(normal, importPlaylists(ImportBudget.of(BoxMemory.TINY), categoryIds = false))
    }

    /** What the cut-short import stored is there and the playlist does not count as synced. "Music" is in a later portion. */
    @Test
    fun `a first import tried again gives no channel the row of another`() = runBlocking<Unit> {
        val source = SourceEntity(id = 1, name = "Playlist", type = SourceType.M3U, url = "", epgUrl = "http://example.invalid")
        db.sourceDao().insert(source)
        val syncer = M3uSyncer(
            context, db.sourceDao(), db.categoryDao(), db.channelDao(), db.movieDao(), db.seriesDao(), M3uParser(), HttpClient(OkHttpClient()), BulkInsertHelper(db), support(), ImportBudget(freshChunk = 2),
        )
        suspend fun load(vararg names: String): List<Map<String, Long>> {
            val list = names.joinToString("", prefix = "#EXTM3U\n") { name ->
                val address = "http://example.invalid/${name.replace(' ', '-')}"
                "#EXTINF:-1 group-title=\"Live\",$name\n$address.ts\n#EXTINF:-1 tvg-type=\"movie\" group-title=\"Films\",$name\n$address.mp4\n"
            }
            syncer.sync(source.copy(url = folder.newFile().apply { writeText(list) }.path), SyncCounters(SyncContentTypes()) {}, SyncStatsCollector(1))
            return listOf(db.channelDao().contentHashesForSource(1), db.movieDao().contentHashesForSource(1))
                .map { rows -> rows.associate { it.remoteId.substringBefore('\u0001') to it.id } }
        }
        val before = load("One", "Two", "Three", "Music")
        val after = load("Live, Love, Music", "Two", "Three", "Music")
        for ((old, new) in before zip after) {
            assertEquals(setOf("Live, Love, Music", "Two", "Three", "Music"), new.keys)
            assertEquals(old["Music"], new["Music"])
        }
    }

    /** Series are written once 5,000 episodes are read, so "Music" comes in the second write. */
    @Test
    fun `a first import tried again gives no series the row of another`() = runBlocking<Unit> {
        val source = SourceEntity(id = 1, name = "Playlist", type = SourceType.M3U, url = "", epgUrl = "http://example.invalid")
        db.sourceDao().insert(source)
        val syncer = M3uSyncer(
            context, db.sourceDao(), db.categoryDao(), db.channelDao(), db.movieDao(), db.seriesDao(), M3uParser(), HttpClient(OkHttpClient()), BulkInsertHelper(db), support(), ImportBudget(),
        )
        suspend fun load(first: String): Map<String, Long> {
            val episodes = listOf("$first S01E01") + (1..5000).map { "Long S01E$it" } + "Music S01E01"
            val list = episodes.withIndex().joinToString("", prefix = "#EXTM3U\n") { (i, name) ->
                "#EXTINF:-1 tvg-type=\"series\" group-title=\"Shows\",$name\nhttp://example.invalid/${name.substringBefore(' ')}/$i.mp4\n"
            }
            syncer.sync(source.copy(url = folder.newFile().apply { writeText(list) }.path), SyncCounters(SyncContentTypes()) {}, SyncStatsCollector(1))
            return db.seriesDao().contentHashesForSource(1).associate { it.remoteId.substringBefore('\u0001') to it.id }
        }
        val before = load("One")
        val after = load("Live, Love, Music")
        assertEquals(setOf("Live, Love, Music", "Long", "Music"), after.keys)
        assertEquals(before["Music"], after["Music"])
    }

    private fun importPlaylists(budget: ImportBudget, categoryIds: Boolean = true): String = runBlocking {
        val stored = ArrayList<String>()
        for ((id, vodOnly) in listOf(1L to false, 2L to true)) {
            val source = SourceEntity(id = id, name = "Playlist", type = SourceType.M3U, url = "", epgUrl = "http://example.invalid")
            db.sourceDao().insert(source)
            val syncer = M3uSyncer(
                context, db.sourceDao(), db.categoryDao(), db.channelDao(), db.movieDao(), db.seriesDao(), M3uParser(), HttpClient(OkHttpClient()), BulkInsertHelper(db), support(), budget,
            )
            suspend fun sync(edition: Int, vod: Boolean = vodOnly) = syncer.sync(
                source.copy(
                    url = ImportFixtures.playlist(File(folder.root, "$id-$edition-$vod.m3u"), 45_000, edition, vod).path,
                    lastSyncAt = if (edition == 0 && vod == vodOnly) null else 1,
                ),
                SyncCounters(SyncContentTypes()) {},
                SyncStatsCollector(id),
            )
            sync(0)
            stored += "first ${ImportFixtures.catalogDigest(db, categoryIds)}"
            // Rows as an old version stored them: the name cut at its last comma.
            for (table in listOf("channels", "movies")) {
                ImportFixtures.exec(
                    db,
                    "UPDATE OR IGNORE $table SET remoteId = trim(substr(name, instr(name, ', ') + 1)) || char(1) || substr(remoteId, instr(remoteId, char(1)) + 1) " +
                        "WHERE sourceId = $id AND id % 3 = 0 AND name LIKE '%, %' AND name NOT LIKE '%, %, %'",
                )
            }
            sync(1)
            stored += "again ${ImportFixtures.catalogDigest(db, categoryIds)}"
            sync(1)
            stored += "unchanged ${ImportFixtures.catalogDigest(db, categoryIds)}"
            sync(0, vod = !vodOnly)
            stored += "another list ${ImportFixtures.catalogDigest(db, categoryIds)}"
        }
        stored.joinToString("\n")
    }

    @Test
    fun `an Xtream catalogue is stored as before`() = assertEquals(XTREAM.trim(), importPanel(ImportBudget()))

    @Test
    fun `an Xtream catalogue is stored as before in the small portions of a weak box`() =
        assertEquals(XTREAM.trim(), importPanel(ImportBudget.of(BoxMemory.TINY)))

    /** On the dispatcher a sync really runs on: in one thread the parts always take their turns in order. */
    @Test
    fun `a weak box asks a panel for its channels first`() = runBlocking<Unit>(Dispatchers.IO) {
        val asked = Collections.synchronizedList(ArrayList<String>())
        val answers = ConcurrentHashMap<String, File>()
        val client = answeringClient { url ->
            val action = Regex("action=(\\w+)").find(url)?.groupValues?.get(1)
            if (action != null) asked += action
            answers.computeIfAbsent("$action") { ImportFixtures.panel(File(folder.root, "order-$action"), action, 200, edition = 0) }
        }
        val source = SourceEntity(id = 1, name = "Panel", type = SourceType.XTREAM, url = "http://panel.invalid", username = "u", password = "p")
        db.sourceDao().insert(source)
        val all = SyncContentTypes()
        for (box in listOf(BoxMemory.TINY, BoxMemory.SMALL)) {
            val syncer = XtreamSyncer(XtreamClient(HttpClient(client)), BulkInsertHelper(db), support(), ImportBudget.of(box))
            repeat(40) {
                asked.clear()
                val stats = SyncStatsCollector(1)
                syncer.sync(source.copy(lastSyncAt = 1), SyncCounters(all) {}, stats, all)
                assertEquals(emptyMap<String, String>(), stats.phaseErrors)
                val order = asked.toList()
                assertEquals("$order", setOf("get_live_categories", "get_live_streams", "get_vod_categories", "get_vod_streams", "get_series_categories", "get_series"), order.toSet())
                val before = order.takeWhile { it != "get_live_categories" }
                if (box == BoxMemory.TINY) {
                    assertEquals("$order", emptyList<String>(), before)
                    assertTrue("$order", order.indexOf("get_live_streams") < order.indexOf("get_vod_categories"))
                    assertTrue("$order", order.indexOf("get_vod_streams") < order.indexOf("get_series_categories"))
                } else {
                    // Two at a time: the films may be a moment earlier on the line, never a part that has to wait.
                    assertTrue("$order", "get_series_categories" !in before)
                }
            }
        }
    }

    private fun importPanel(budget: ImportBudget): String = runBlocking {
        val stored = ArrayList<String>()
        var edition = 0
        val answers = HashMap<String, File>()
        val client = answeringClient { url ->
            val action = Regex("action=(\\w+)").find(url)?.groupValues?.get(1)
            synchronized(answers) {
                answers.getOrPut("$edition-$action") { ImportFixtures.panel(File(folder.root, "$edition-$action"), action, 12_000, edition) }
            }
        }
        val source = SourceEntity(id = 1, name = "Panel", type = SourceType.XTREAM, url = "http://panel.invalid", username = "u", password = "p")
        db.sourceDao().insert(source)
        val syncer = XtreamSyncer(XtreamClient(HttpClient(client)), BulkInsertHelper(db), support(), budget)
        for (pass in 0..2) {
            edition = minOf(pass, 1)
            // One kind at a time: side by side, the row ids depend on which answer comes first.
            for (kind in listOf(SyncContentTypes(true, false, false), SyncContentTypes(false, true, false), SyncContentTypes(false, false, true))) {
                val stats = SyncStatsCollector(1)
                syncer.sync(source.copy(lastSyncAt = if (pass == 0) null else 1), SyncCounters(kind) {}, stats, kind)
                assertEquals(emptyMap<String, String>(), stats.phaseErrors)
            }
            stored += ImportFixtures.catalogDigest(db)
        }
        stored.joinToString("\n")
    }

    private companion object {
        const val GUIDES = """
first 51225:c4c202f0afb526d8 600:7e8d928508f0cac8
again 48285:d8c88ea546c0ec1c 577:716abe0cb44f3591
late 52238:60bbb6d7309826f4 577:716abe0cb44f3591
all 52238:d985df3c5ce77d9c 577:716abe0cb44f3591
second feed 73662:7116082387ce2d29 877:b69e03962125f054
both 73662:144bca4dba9f836d 877:0cd2f3533d316426
"""
        const val PLAYLISTS = """
first 71:dbbfe8b68c71eecf 27046:96a8642ef9436cca 13563:609873167fb371ce 748:64cf379820c42da9 1992:57d7476f652c9712 4391:d0a2038d6d6ab603
again 111:ed73fcd43c7dd1db 26119:f3efb7166ac4a8e3 13508:8bbd80e77dc144a7 747:97ea75af312ede5a 1840:381d8fb0c4fda9e7 4386:d78e7f6ac49adf17
unchanged 111:ed73fcd43c7dd1db 26119:f3efb7166ac4a8e3 13584:665ecc9010595f91 747:97ea75af312ede5a 1840:381d8fb0c4fda9e7 4386:d78e7f6ac49adf17
another list 71:afd83e423017ed77 26119:f3efb7166ac4a8e3 33848:1b8b3a6357c6d8d3 429:ce2bc2e19948531a 1255:ae3ee2c15c3d9b59 11152:2778e56f080b10d6
first 102:920d0aadb3afd025 26119:f3efb7166ac4a8e3 67696:e14e7761219cb418 858:c2db9e9a2c80de22 2510:98c09f97f18821a8 22304:cdeb3914d1a7afb6
again 102:730abb50edc267e7 26119:f3efb7166ac4a8e3 66734:bd597d48d8782fe8 1179:ebb229d4328bff1c 3494:15176111d965e3fb 22186:602a023f93664369
unchanged 102:730abb50edc267e7 26119:f3efb7166ac4a8e3 66903:398853c30b702460 1179:ebb229d4328bff1c 3494:9ecd5065993af062 22186:6949c0bde1ad3174
another list 142:008dd5134b6f8802 53165:55a972f4f76d591d 70411:a2c2760ea2f614f2 1177:2e0579f71b142634 3247:e9700cdd6aea1ce9 15543:ec98bd3cf88b1c9b
"""
        const val XTREAM = """
120:5321ed1b9bfbc242 11593:161025014ad16586 11593:30c10a8d75768147 11593:3aab00782895c443 0:e3b0c44298fc1c14 0:e3b0c44298fc1c14
117:54f400823dc73c22 11347:22fd091f0975e832 11347:ab9ac2c2345eccb8 11347:fcdc5ae35f0d3c23 0:e3b0c44298fc1c14 0:e3b0c44298fc1c14
117:54f400823dc73c22 11347:22fd091f0975e832 11347:ab9ac2c2345eccb8 11347:fcdc5ae35f0d3c23 0:e3b0c44298fc1c14 0:e3b0c44298fc1c14
"""
    }
}
