package tv.own.owntv.core.database

import androidx.room.TransactionScope
import androidx.room.execSQL
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteStatement
import tv.own.owntv.core.database.entity.MovieEntity

/**
 * Writes films that a playlist sent again with something changed, and of each film only the columns
 * that differ from what is stored.
 *
 * Room's `@Update` names every column, so SQLite takes the film out of all thirteen indexes and the
 * search table and puts it back, for what is usually one new rating. An UPDATE that names the changed
 * columns alone leaves every other index as it is.
 */
internal class MovieUpdateWriter(private val db: OwnTVDatabase) {

    /** [movies] carry the id of the stored film each one replaces; of two with one id the last counts. One transaction. */
    suspend fun update(movies: List<MovieEntity>) {
        if (movies.isEmpty()) return
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                val byChange = changedColumns(movies.associateBy { it.id }.values)
                // The search table follows a film's name through Room's triggers. They run on any update of a
                // film, so the films that keep their name are written while the two triggers are away.
                val (renamed, sameName) = byChange.entries.partition { it.key and NAME_BIT != 0L }
                renamed.forEach { (columns, rows) -> write(columns, rows) }
                if (sameName.sumOf { it.value.size } < WORTH_A_SCHEMA_CHANGE) {
                    sameName.forEach { (columns, rows) -> write(columns, rows) }
                } else {
                    withoutSearchTriggers { sameName.forEach { (columns, rows) -> write(columns, rows) } }
                }
            }
        }
    }

    /** The films by which columns differ from the stored ones, one bit for each of [COLUMNS]. */
    private suspend fun TransactionScope<*>.changedColumns(movies: Collection<MovieEntity>): Map<Long, List<MovieEntity>> {
        val byChange = LinkedHashMap<Long, MutableList<MovieEntity>>()
        usePrepared(COMPARE) { statement ->
            for (movie in movies) {
                for (i in COLUMNS.indices) COLUMNS[i].bind(statement, i + 1, movie)
                statement.bindLong(COLUMNS.size + 1, movie.id)
                val changed = if (statement.step()) statement.getLong(0) else 0L
                statement.reset()
                if (changed != 0L) byChange.getOrPut(changed) { ArrayList() }.add(movie)
            }
        }
        return byChange
    }

    private suspend fun TransactionScope<*>.write(columns: Long, movies: List<MovieEntity>) {
        val changed = COLUMNS.filterIndexed { i, _ -> columns and (1L shl i) != 0L }
        usePrepared("UPDATE `movies` SET " + changed.joinToString { "`${it.name}` = ?" } + " WHERE `id` = ?") { statement ->
            for (movie in movies) {
                for (i in changed.indices) changed[i].bind(statement, i + 1, movie)
                statement.bindLong(changed.size + 1, movie.id)
                statement.step()
                statement.reset()
            }
        }
    }

    /** Both triggers are back before the transaction ends, so no one else ever sees the table without them. */
    private suspend fun TransactionScope<*>.withoutSearchTriggers(block: suspend () -> Unit) {
        val triggers = usePrepared("SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND name IN ('${SEARCH_TRIGGER}_BEFORE_UPDATE', '${SEARCH_TRIGGER}_AFTER_UPDATE')") {
            buildList { while (it.step()) add(it.getText(0) to it.getText(1)) }
        }
        triggers.forEach { (name, _) -> execSQL("DROP TRIGGER `$name`") }
        block()
        triggers.forEach { (_, sql) -> execSQL(sql) }
    }

    /** A column and how a film's value for it is bound. */
    internal class Column(val name: String, val bind: SQLiteStatement.(index: Int, movie: MovieEntity) -> Unit)

    internal companion object {
        /** Every column of the table but `id`. */
        val COLUMNS: List<Column> = listOf(
            Column("sourceId") { i, m -> bindLong(i, m.sourceId) },
            Column("categoryId") { i, m -> bindLongOrNull(i, m.categoryId) },
            Column("name") { i, m -> bindText(i, m.name) },
            Column("posterUrl") { i, m -> bindTextOrNull(i, m.posterUrl) },
            Column("backdropUrl") { i, m -> bindTextOrNull(i, m.backdropUrl) },
            Column("year") { i, m -> bindIntOrNull(i, m.year) },
            Column("rating") { i, m -> if (m.rating == null) bindNull(i) else bindDouble(i, m.rating) },
            Column("durationSecs") { i, m -> bindIntOrNull(i, m.durationSecs) },
            Column("plot") { i, m -> bindTextOrNull(i, m.plot) },
            Column("streamUrl") { i, m -> bindText(i, m.streamUrl) },
            Column("containerExt") { i, m -> bindTextOrNull(i, m.containerExt) },
            Column("remoteId") { i, m -> bindTextOrNull(i, m.remoteId) },
            Column("addedAt") { i, m -> bindLongOrNull(i, m.addedAt) },
            Column("sortOrder") { i, m -> bindLong(i, m.sortOrder.toLong()) },
            Column("httpHeaders") { i, m -> bindTextOrNull(i, m.httpHeaders) },
            Column("drmConfig") { i, m -> bindTextOrNull(i, m.drmConfig) },
            Column("manifestType") { i, m -> bindTextOrNull(i, m.manifestType) },
            Column("contentHash") { i, m -> bindLong(i, m.contentHash.toLong()) },
            Column("canonicalTitle") { i, m -> bindText(i, m.canonicalTitle) },
            Column("titleSignature") { i, m -> bindText(i, m.titleSignature) },
            Column("parsedYear") { i, m -> bindIntOrNull(i, m.parsedYear) },
            Column("providerLanguage") { i, m -> bindTextOrNull(i, m.providerLanguage) },
            Column("qualityRank") { i, m -> bindLong(i, m.qualityRank.toLong()) },
            Column("advertisedCapabilities") { i, m -> bindTextOrNull(i, m.advertisedCapabilities) },
            Column("nameKey") { i, m -> bindText(i, m.nameKey) },
        )

        private fun SQLiteStatement.bindTextOrNull(index: Int, text: String?) = if (text == null) bindNull(index) else bindText(index, text)
        private fun SQLiteStatement.bindIntOrNull(index: Int, number: Int?) = if (number == null) bindNull(index) else bindLong(index, number.toLong())
        private fun SQLiteStatement.bindLongOrNull(index: Int, number: Long?) = if (number == null) bindNull(index) else bindLong(index, number)

        private val NAME_BIT = 1L shl COLUMNS.indexOfFirst { it.name == "name" }
        private val COMPARE =
            "SELECT " + COLUMNS.withIndex().joinToString(" | ") { (i, column) -> "((`${column.name}` IS NOT ?) << $i)" } + " FROM `movies` WHERE `id` = ?"

        private const val SEARCH_TRIGGER = "room_fts_content_sync_movies_fts"

        /**
         * After a schema change every connection reads the schema again. For fewer films than this the
         * triggers take a few milliseconds, which is not worth that.
         */
        private const val WORTH_A_SCHEMA_CHANGE = 200
    }
}
