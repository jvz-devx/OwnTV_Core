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
import tv.own.owntv.core.player.BoxMemory
import tv.own.owntv.core.player.MemoryAlarm

/**
 * SQLite's page cache of every connection on a weak box, in KiB, or null where the first connection gets
 * [ROOMY_CACHE_KIB] and the others keep SQLite's own 2 MiB. Room opens up to five: one writer, four readers.
 * What does not fit is read again from the system's own cache of the file, which the system can take back.
 */
internal fun weakBoxCacheKib(box: BoxMemory): Int? = when (box) {
    BoxMemory.TINY -> 1_000
    BoxMemory.SMALL -> 2_000
    else -> null
}

internal const val ROOMY_CACHE_KIB = 8_000

/**
 * Sets what belongs to a connection and not to the database, on each one as it opens: Room's own callback
 * only sees the first, and Room does not say which of them writes.
 *
 * The `-wal` file goes back to [WAL_KEPT_BYTES] after a large import. SQLite keeps it at its largest size for
 * ever otherwise, on boxes with a few GB of storage.
 */
internal class TunedDriver(private val real: SQLiteDriver, private val cacheKib: Int?) : SQLiteDriver by real {
    override fun open(fileName: String): SQLiteConnection = real.open(fileName).also { connection ->
        runCatching {
            connection.execSQL("PRAGMA journal_size_limit=$WAL_KEPT_BYTES")
            cacheKib?.let { connection.execSQL("PRAGMA cache_size=-$it") }
        }
    }
}

/** Twice what SQLite lets the file grow to between checkpoints, so everyday writing never cuts it. */
private const val WAL_KEPT_BYTES = 8 * 1024 * 1024

/** Gives the page caches back each time the device runs short of memory. */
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
