package tv.own.owntv.core.database

import androidx.room.Room
import androidx.room.execSQL
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.MemoryAlarm
import tv.own.owntv.core.player.MemoryPressure
import java.util.Collections

/** What the database holds on to, on the engine the app ships. */
@RunWith(RobolectricTestRunner::class)
class DatabaseMemoryTest {
    private val asked = Collections.synchronizedList(ArrayList<String>())
    private val named = Collections.synchronizedList(ArrayList<String>())

    /** SQLite itself, noting each column name it is asked for by a read of the playlists. */
    private val engine = object : SQLiteDriver {
        private val real = BundledSQLiteDriver()
        override fun open(fileName: String): SQLiteConnection {
            val connection = real.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = connection.prepare(sql)
                    if (!sql.startsWith("SELECT * FROM sources")) return statement
                    return object : SQLiteStatement by statement {
                        override fun getColumnName(index: Int) = statement.getColumnName(index).also { named += it }
                    }
                }
            }
        }
    }

    /** The app's driver, noting each statement. */
    private val driver = object : SQLiteDriver {
        private val real = WalLimitDriver(engine)
        override fun open(fileName: String): SQLiteConnection {
            val connection = real.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement { asked += sql; return connection.prepare(sql) }
            }
        }
    }
    private val app = RuntimeEnvironment.getApplication()
    private val db = Room.databaseBuilder(app, OwnTVDatabase::class.java, "memory-test.db").setDriver(driver).build()
    private val scope = CoroutineScope(Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        app.deleteDatabase("memory-test.db")
    }

    private suspend fun blob(bytes: Int) = db.useWriterConnection { it.execSQL("INSERT INTO big VALUES (zeroblob($bytes))") }

    @Test
    fun `the wal file is small again after a large import`() = runBlocking {
        val wal = app.getDatabasePath("memory-test.db-wal")
        db.useWriterConnection { it.execSQL("CREATE TABLE big (b BLOB)") }
        blob(40 shl 20)
        assertTrue("${wal.length()}", wal.length() > 40 shl 20)
        repeat(3) { blob(10) }
        assertTrue("${wal.length()}", wal.length() <= 8 shl 20)
    }

    @Test
    fun `memory pressure empties the caches and loses nothing`() = runBlocking {
        db.useWriterConnection { it.execSQL("CREATE TABLE big (b BLOB)") }
        blob(1 shl 20)
        val job = db.shrinkWhenMemoryIsShort(scope)
        withTimeout(10_000) {
            while (asked.count { it == "PRAGMA shrink_memory" } < 2) {
                MemoryAlarm.raise(MemoryPressure.LOW)
                delay(50)
            }
        }
        job.cancel()
        assertEquals(1L shl 20, db.useReaderConnection { c -> c.usePrepared("SELECT length(b) FROM big") { it.step(); it.getLong(0) } })
    }

    @Test
    fun `a statement asks for each column name once and reads every row right`() = runBlocking {
        val sources = listOf(
            SourceEntity(id = 1, name = "One", type = SourceType.M3U, url = "http://h/1", epgUrl = "http://h/guide", sortOrder = 4),
            SourceEntity(id = 2, name = "Two", type = SourceType.XTREAM, url = "http://h/2", username = "u", maxConnections = 3),
        )
        sources.forEach { db.sourceDao().insert(it) }
        // The second read gets the statement of the first one again.
        assertEquals(sources, sources.map { db.sourceDao().getById(it.id) })
        assertTrue("sortOrder" in named)
        assertEquals(named.distinct(), named.toList())
    }

    @Test
    fun `the writer and a reader both have the limit`() = runBlocking {
        val sql = "PRAGMA journal_size_limit"
        assertEquals(8L shl 20, db.useWriterConnection { c -> c.usePrepared(sql) { it.step(); it.getLong(0) } })
        assertEquals(8L shl 20, db.useReaderConnection { c -> c.usePrepared(sql) { it.step(); it.getLong(0) } })
    }
}
