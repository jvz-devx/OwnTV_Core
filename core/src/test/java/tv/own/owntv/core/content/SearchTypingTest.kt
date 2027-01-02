package tv.own.owntv.core.content

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository

/** A search that is left while the database works on one of its statements starts no other one. */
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
    private val db = jvmTestDatabase(driver)
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
    private val reader = SearchReader(db.channelDao(), db.categoryDao(), db.movieDao(), db.seriesDao(), db.profileDao(), store, db.epgDao(), settings)

    @After
    fun close() = db.close()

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

    private companion object {
        val TABLES = listOf("channels_fts", "movies_fts", "series_fts", "epg_programmes")
    }
}
