package tv.own.owntv.core.categorylock

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import tv.own.owntv.core.customize.ItemCategory
import tv.own.owntv.core.customize.isSealed
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.recording.SeriesRecording

/**
 * These recordings without those of a channel filed under a [sealed] category. [categoryOf] gives a
 * channel's category; a recording whose channel is gone (a re-sync gave it a new id) can no longer be
 * tied to a category, so it stays out while [anySealed] says the profile has a lock that is not open.
 */
fun Flow<List<RecordingEntity>>.withoutSealed(
    sealed: Flow<Set<Long>>,
    anySealed: Flow<Boolean>,
    categoryOf: suspend (channelId: Long) -> ItemCategory,
): Flow<List<RecordingEntity>> = withoutSealedBy(sealed, anySealed, categoryOf) { it.channelId }

/** The same for "record every showing" instructions: a locked channel's show stays out of the list too. */
@JvmName("seriesWithoutSealed")
fun Flow<List<SeriesRecording>>.withoutSealed(
    sealed: Flow<Set<Long>>,
    anySealed: Flow<Boolean>,
    categoryOf: suspend (channelId: Long) -> ItemCategory,
): Flow<List<SeriesRecording>> = withoutSealedBy(sealed, anySealed, categoryOf) { it.rule.channelId }

private fun <T> Flow<List<T>>.withoutSealedBy(
    sealed: Flow<Set<Long>>,
    anySealed: Flow<Boolean>,
    categoryOf: suspend (channelId: Long) -> ItemCategory,
    channelOf: (T) -> Long,
): Flow<List<T>> = flow {
    // A running recording sends the whole list again and again. While the channels and the locks are the same,
    // what each channel is filed under is not read again for a minute.
    val categories = HashMap<Long, ItemCategory>()
    var channels = emptySet<Long>()
    var locks: Pair<Set<Long>, Boolean>? = null
    var readAt = 0L
    emitAll(
        combine(this@withoutSealedBy, sealed, anySealed) { rows, ids, any ->
            if (ids.isEmpty() && !any) return@combine rows
            val listed = rows.mapTo(HashSet(), channelOf)
            val now = System.nanoTime()
            if (listed != channels || locks != ids to any || now - readAt > CATEGORIES_KEPT_NS) {
                categories.clear()
                channels = listed
                locks = ids to any
                readAt = now
            }
            rows.filterNot { row ->
                val channel = channelOf(row)
                val category = categories[channel] ?: categoryOf(channel).also { categories[channel] = it }
                category.isSealed({ any }) { id -> id in ids }
            }
        },
    )
}

private const val CATEGORIES_KEPT_NS = 60_000_000_000L
