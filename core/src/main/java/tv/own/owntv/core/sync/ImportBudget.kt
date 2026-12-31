package tv.own.owntv.core.sync

import android.content.Context
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.player.BoxMemory

/**
 * How much of a playlist an import holds at a time. What it stores is the same on every box; a weak one,
 * where the heap of the app is 96 to 128 MB, only writes it in smaller portions. A guide keeps one size:
 * smaller portions hardly lowered its peak and cost up to four times as many transactions.
 */
internal data class ImportBudget(
    /** Rows per write on a first import, and on a re-sync. */
    val freshChunk: Int = BulkInsertHelper.CHUNK_FRESH,
    val chunk: Int = BulkInsertHelper.CHUNK,
    /**
     * How many of live/movies/series of an Xtream panel may be in flight at once; each holds two chunks.
     * Three lets all of them overlap instead of leaving one waiting on the other two — the panel answers
     * each phase with one bulk request, so this is three requests, not three streams, and a panel's
     * `max_connections` limit counts streams. Raise it no further: the per-category fallback fans out
     * underneath this, and a panel that rate-limits answers 429.
     *
     * Counted per playlist, not per box: with one count for all, a slow panel would hold up the channels of
     * every other playlist, and a sync that only waits still uses up the ten minutes its job may run.
     */
    val phases: Int = 3,
) {
    companion object {
        fun of(context: Context): ImportBudget = of(BoxMemory.of(context))

        fun of(box: BoxMemory): ImportBudget = when (box) {
            BoxMemory.TINY -> ImportBudget(freshChunk = 2_500, chunk = 1_500, phases = 1)
            BoxMemory.SMALL -> ImportBudget(freshChunk = 5_000, chunk = 2_500, phases = 2)
            BoxMemory.TV, BoxMemory.ROOMY -> ImportBudget()
        }
    }
}
