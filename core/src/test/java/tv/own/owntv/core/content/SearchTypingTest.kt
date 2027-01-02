package tv.own.owntv.core.content

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository

/** A search that is left while the database works on one of its statements starts no other one, and holds up no next one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SearchTypingTest {
    private val app = RuntimeEnvironment.getApplication()

    /** The searched tables in the order their statements ran, and what happens when one starts. */
    private val ran = Collections.synchronizedList(ArrayList<String>())
    @Volatile private var onRun: (String) -> Unit = {}

    private val driver = object : SQLiteDriver {
        private val real = BundledSQLiteDriver()
        override fun open(fileName: String): SQLiteConnection {
            val connection = real.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = connection.prepare(sql)
                    val table = TABLES.firstOrNull { sql.startsWith("SELECT") && it in sql } ?: return statement
                    return object : SQLiteStatement by statement {
                        private var running = false
                        override fun step(): Boolean {
                            if (!running) { running = true; ran += table; onRun(table) }
                            return statement.step()
                        }
                        override fun reset() { running = false; statement.reset() }
                    }
                }
            }
        }
    }
    /** In a file, as in the app: one in memory has a single connection. */
    private val db = Room.databaseBuilder(app, OwnTVDatabase::class.java, "typing-test.db")
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).setDriver(driver).build()
    private val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = SettingsRepository(app, LocaleStore.from(app), settingsScope)
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
    private val reader = SearchReader(db.channelDao(), db.categoryDao(), db.movieDao(), db.seriesDao(), db.profileDao(), store, db.epgDao(), settings)

    @After
    fun close() {
        settingsScope.cancel()
        db.close()
        app.deleteDatabase("typing-test.db")
    }

    @Test
    fun `no statement starts after the one that was running when the next letter came`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        val sources = ActiveProfileSources(1, db.sourceDao().getAllOnce())
        ran.clear()
        reader.searchSteps(1, sources, "news").toList()
        assertEquals(TABLES, ran.distinct())

        for ((at, table) in TABLES.withIndex()) {
            ran.clear()
            var search: Job? = null
            onRun = { if (it == table) search!!.cancel() }
            search = launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) { reader.searchSteps(1, sources, "news").toList() }
            search.start()
            search.join()
            assertEquals(TABLES.take(at + 1), ran.toList())
        }
    }

    @Test
    fun `while someone types one statement reads the guide, and the catalogue does not wait for it`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        val sources = ActiveProfileSources(1, db.sourceDao().getAllOnce())
        reader.searchSteps(1, sources, "warm").toList()

        val atTheGuide = CountDownLatch(1)
        val guideGoesOn = CountDownLatch(1)
        onRun = { if (it == "epg_programmes") { atTheGuide.countDown(); guideGoesOn.await(20, TimeUnit.SECONDS) } }
        try {
            ran.clear()
            var left = launch(Dispatchers.Default) { reader.searchSteps(1, sources, "ne").toList() }
            atTheGuide.await(5, TimeUnit.SECONDS)
            // More letters than the database has connections to read with.
            for (text in listOf("new", "news", "newsn", "newsni", "newsnig", "newsnigh")) {
                left.cancel()
                val found = CompletableDeferred<SearchStep>()
                left = launch(Dispatchers.Default) { reader.searchSteps(1, sources, text).collect { found.complete(it) } }
                val first = withTimeoutOrNull(3_000) { found.await() }
                assertEquals("the catalogue for $text", text, first?.query)
            }
            assertEquals("one statement in the guide", 1, ran.count { it == "epg_programmes" })
            assertEquals("the rest of the app can read", 1L, withTimeoutOrNull(3_000) { db.profileDao().getById(1)?.id })
            guideGoesOn.countDown()
            withTimeout(5_000) { left.join() }
        } finally {
            guideGoesOn.countDown()
        }
    }

    @Test
    fun `while someone types one search reads the catalogue`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        val sources = ActiveProfileSources(1, db.sourceDao().getAllOnce())
        val goesOn = CountDownLatch(1)
        onRun = { if (it == "movies_fts") goesOn.await(20, TimeUnit.SECONDS) }
        try {
            ran.clear()
            val letters = listOf("ne", "new", "news", "newsn", "newsni", "newsnig").map { text ->
                launch(Dispatchers.Default) { reader.searchSteps(1, sources, text).toList() }.also { delay(50); it.cancel() }
            }
            assertEquals(listOf("channels_fts", "movies_fts"), ran.toList())
            assertEquals("the rest of the app can read", 1L, withTimeoutOrNull(3_000) { db.profileDao().getById(1)?.id })
            goesOn.countDown()
            withTimeout(5_000) { letters.forEach { it.join() } }
            assertEquals("and the letters in between read nothing", listOf("channels_fts", "movies_fts"), ran.toList())
        } finally {
            goesOn.countDown()
        }
    }

    private companion object {
        val TABLES = listOf("channels_fts", "movies_fts", "series_fts", "epg_programmes")
    }
}
