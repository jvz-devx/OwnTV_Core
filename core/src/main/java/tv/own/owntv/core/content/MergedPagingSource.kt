package tv.own.owntv.core.content

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.Embedded
import androidx.room.RoomRawQuery
import kotlinx.coroutines.CancellationException
import tv.own.owntv.core.database.dao.PlacedItem
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity

/*
 * All films or all shows of the profile's playlists, sorted by name, rating or date.
 *
 * As one plain query, Room counts such a list by sorting it, and a page sorted by rating or date sorts the
 * whole catalogue with every column in hand. Here the count is a plain one, and rating and date read the
 * ids playlist by playlist from the index of each playlist: only as many as the page needs, and the rows
 * of the page alone are read in full.
 */

/** A row of the list, with the size of the list when the query was asked for it. */
interface Listed<T> {
    val item: T
    val total: Int
}

data class ListedMovie(@Embedded override val item: MovieEntity, override val total: Int) : Listed<MovieEntity>

data class ListedSeries(@Embedded override val item: SeriesEntity, override val total: Int) : Listed<SeriesEntity>

/** How the list is sorted. The id decides between equals; by name the index already hands them out that way,
 *  and naming the id there makes SQLite sort the whole catalogue. */
internal enum class MergedSort(val columns: String?, val orderBy: String) {
    NAME(null, "nameKey ASC, name ASC"),
    RATING("rating, name", "rating DESC, name ASC, id ASC"),
    DATE_ADDED("addedAt, sortOrder", "addedAt DESC, sortOrder DESC, id DESC"),
}

/** Rows [offset] until [offset] + [limit] of [table]. [counted] adds the size of the list, read in the same
 *  statement, so the two cannot disagree. */
internal fun mergedQuery(table: String, sort: MergedSort, sourceIds: List<Long>, offset: Int, limit: Int, counted: Boolean): RoomRawQuery {
    val marks = sourceIds.joinToString(",") { "?" }
    val total = if (counted) "(SELECT COUNT(*) FROM $table WHERE sourceId IN ($marks))" else "-1"
    val byName = sort.columns == null
    val sql = if (byName) {
        "SELECT *, $total AS total FROM $table WHERE sourceId IN ($marks) ORDER BY ${sort.orderBy} LIMIT ? OFFSET ?"
    } else {
        val perPlaylist = sourceIds.joinToString(" UNION ALL ") {
            "SELECT * FROM (SELECT id, ${sort.columns} FROM $table WHERE sourceId = ? ORDER BY ${sort.orderBy} LIMIT ?)"
        }
        "SELECT *, $total AS total FROM $table " +
            "WHERE id IN (SELECT id FROM ($perPlaylist) ORDER BY ${sort.orderBy} LIMIT ? OFFSET ?) ORDER BY ${sort.orderBy}"
    }
    return RoomRawQuery(sql) { statement ->
        var at = 1
        if (counted) for (id in sourceIds) statement.bindLong(at++, id)
        for (id in sourceIds) {
            statement.bindLong(at++, id)
            if (!byName) statement.bindLong(at++, offset.toLong() + limit)
        }
        statement.bindLong(at++, limit.toLong())
        statement.bindLong(at, offset.toLong())
    }
}

/**
 * Pages through [mergedQuery]. The size of the list is read with the first page and kept, as Room's own
 * lists do. [changes] is loaded before that, so a change of the table invalidates this list too.
 */
internal class MergedPagingSource<T : Any>(
    private val table: String,
    private val sort: MergedSort,
    sourceIds: List<Long>,
    private val changes: PagingSource<Int, PlacedItem>,
    private val read: suspend (RoomRawQuery) -> List<Listed<T>>,
    private val count: suspend (List<Long>) -> Int,
) : PagingSource<Int, T>() {
    private val ids = sourceIds.distinct().ifEmpty { listOf(-1L) }
    private var total = UNKNOWN

    init {
        changes.registerInvalidatedCallback(::invalidate)
        registerInvalidatedCallback { changes.invalidate() }
    }

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> = try {
        val first = total == UNKNOWN
        if (first) changes.load(LoadParams.Refresh(key = 0, loadSize = 1, placeholdersEnabled = false))
        var window = pageWindow(params, if (first) Int.MAX_VALUE else total)
        var rows = rows(window, counted = first)
        if (first) {
            val size = rows.firstOrNull()?.total ?: if (window.first == 0) 0 else count(ids)
            total = size
            // Opened past the end of a list that has become shorter: its last page.
            val beyond = rows.isEmpty() && size > 0
            window = pageWindow(params, size)
            if (beyond) rows = rows(window, counted = false)
        } else {
            // A page further on looks for a change itself, as Room's lists do, instead of waiting to hear of one.
            changes.load(LoadParams.Append(key = 0, loadSize = 1, placeholdersEnabled = false))
        }
        if (invalid) LoadResult.Invalid() else pageOf(rows.map { it.item }, window, total)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LoadResult.Error(e)
    }

    private suspend fun rows(window: IntRange, counted: Boolean): List<Listed<T>> =
        if (window.isEmpty()) emptyList()
        else read(mergedQuery(table, sort, ids, window.first, window.last - window.first + 1, counted))

    private companion object {
        const val UNKNOWN = -1
    }
}
