package tv.own.owntv.core.database

import androidx.room.execSQL
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tv.own.owntv.core.player.MemoryAlarm

/**
 * The `-wal` file goes back to [WAL_KEPT_BYTES] after a large import. SQLite keeps it at its largest size for
 * ever otherwise, on boxes with a few GB of storage.
 *
 * The limit belongs to a connection and not to the database, so it is set on each one as it opens: Room's own
 * callback only sees the first, and Room does not say which of them writes.
 */
internal class WalLimitDriver(private val real: SQLiteDriver) : SQLiteDriver by real {
    override fun open(fileName: String): SQLiteConnection = real.open(fileName).also { connection ->
        runCatching { connection.execSQL("PRAGMA journal_size_limit=$WAL_KEPT_BYTES") }
    }
}

/** Twice what SQLite lets the file grow to between checkpoints, so everyday writing never cuts it. */
private const val WAL_KEPT_BYTES = 8 * 1024 * 1024

/**
 * Gives the page caches back each time the device runs short of memory. They are not made
 * smaller on a weak box: with 2 MB for the writer a large import took longer, and they only hurt in a shortage.
 */
internal fun OwnTVDatabase.shrinkWhenMemoryIsShort(scope: CoroutineScope): Job = scope.launch {
    MemoryAlarm.raised.collect {
        try {
            shrinkMemory()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A closed or damaged database has its own handling; this is only housekeeping.
        }
    }
}

/**
 * The writer, and the reader that was used last: Room hands readers out from the top of a stack, so that is
 * the one with the full cache. Asking for more of them would open connections that do not exist yet.
 */
internal suspend fun OwnTVDatabase.shrinkMemory() {
    useWriterConnection { it.execSQL("PRAGMA shrink_memory") }
    useReaderConnection { it.execSQL("PRAGMA shrink_memory") }
}
