package tv.own.owntv.core.sync

import tv.own.owntv.core.database.entity.ContentHashProjection
import tv.own.owntv.core.util.TextHash

/** Between name and group in the key of an M3U item, and before the number of a repeated one. */
internal const val KEY_SEPARATOR = '\u0001'

/** The size of a table for [count] entries: a power of two, at most three quarters full. */
private fun tableSize(count: Int): Int = Integer.highestOneBit(maxOf(count, 12) / 3 * 4 + 4) shl 1

/** Where [hash] is in [table], or the free place it belongs in. */
private fun placeOf(table: LongArray, hash: Long): Int {
    val mask = table.size - 1
    var i = hash.toInt() and mask
    while (table[i] != 0L && table[i] != hash) i = (i + 1) and mask
    return i
}

/** The keys a pass has seen, as [TextHash] numbers: about 13 bytes each instead of the text and a map entry. */
internal class KeyHashSet : AbstractMutableSet<String>() {
    private var table = LongArray(tableSize(0))
    override var size = 0
        private set

    override fun contains(element: String): Boolean = table[placeOf(table, TextHash.of(element))] != 0L

    override fun add(element: String): Boolean {
        val hash = TextHash.of(element)
        val place = placeOf(table, hash)
        if (table[place] != 0L) return false
        table[place] = hash
        if (++size > table.size / 4 * 3) {
            val old = table
            table = LongArray(old.size * 2)
            for (h in old) if (h != 0L) table[placeOf(table, h)] = h
        }
        return true
    }

    override fun iterator(): MutableIterator<String> = throw UnsupportedOperationException("Only the hashes are kept")
}

/**
 * How often each `name␁group` came by, counted apart for each of [kinds] uses. The counters number the
 * repeats of an M3U item, and with them tell which keys were given out, so no set of those is needed.
 */
internal class KeyCounts(kinds: Int) {
    private var table = LongArray(tableSize(0))
    private var used = 0
    private val counts = arrayOfNulls<IntArray>(kinds)
    private val totals = IntArray(kinds)

    /** Counts [hash] once more and returns the new count. */
    fun next(kind: Int, hash: Long): Int {
        var place = placeOf(table, hash)
        if (table[place] == 0L) {
            if (used + 1 > table.size / 4 * 3) {
                grow()
                place = placeOf(table, hash)
            }
            table[place] = hash
            used++
        }
        val own = counts[kind] ?: IntArray(table.size).also { counts[kind] = it }
        totals[kind]++
        return ++own[place]
    }

    private fun grow() {
        val old = table
        table = LongArray(old.size * 2)
        val places = IntArray(old.size) { i -> if (old[i] == 0L) -1 else placeOf(table, old[i]).also { table[it] = old[i] } }
        for (kind in counts.indices) {
            val from = counts[kind] ?: continue
            val to = IntArray(table.size)
            for (i in places.indices) if (places[i] >= 0) to[places[i]] = from[i]
            counts[kind] = to
        }
    }

    private fun count(kind: Int, hash: Long): Int = counts[kind]?.get(placeOf(table, hash)) ?: 0

    /** Whether [key] was given out: `name␁group` itself, or `name␁group␁#n` when it came by n times. */
    private fun isGiven(kind: Int, key: String): Boolean {
        if (count(kind, TextHash.of(key)) > 0) return true
        val mark = key.lastIndexOf(KEY_SEPARATOR)
        if (mark < 0 || mark + 2 >= key.length || key[mark + 1] != '#' || key[mark + 2] == '0') return false
        var n = 0L
        for (i in mark + 2 until key.length) {
            if (key[i] !in '0'..'9' || n > Int.MAX_VALUE) return false
            n = n * 10 + (key[i] - '0')
        }
        return n >= 2 && count(kind, TextHash.of(key, end = mark)) >= n
    }

    /** The keys given out for [kind]. Answers what is in it; it cannot list them. */
    fun given(kind: Int): Set<String> = object : AbstractSet<String>() {
        override val size get() = totals[kind]
        override fun contains(element: String) = isGiven(kind, element)
        override fun iterator(): Iterator<String> = throw UnsupportedOperationException("Only the hashes are kept")
    }
}

/** How many stored rows sit at each position, without an object per row. */
internal class PositionCounts(expected: Int = 0) {
    private var positions = IntArray(tableSize(expected))
    /** One more than the rows there; 0 is a free place in the table. */
    private var counts = IntArray(positions.size)
    private var used = 0

    fun at(position: Int): Int = maxOf(counts[placeOf(position)] - 1, 0)

    fun add(position: Int) {
        val place = placeOf(position)
        if (counts[place] != 0) {
            counts[place]++
            return
        }
        positions[place] = position
        counts[place] = 2
        if (++used > positions.size / 4 * 3) grow()
    }

    fun remove(position: Int) {
        val place = placeOf(position)
        if (counts[place] > 1) counts[place]--
    }

    /** True when no row sits at any position from [from] up to [until]. A gap of over [MAX_GAP] counts as taken. */
    fun isFree(from: Int, until: Int): Boolean {
        if (until.toLong() - from > MAX_GAP) return false
        for (position in from until until) if (at(position) > 0) return false
        return true
    }

    private fun grow() {
        val oldPositions = positions
        val oldCounts = counts
        positions = IntArray(oldPositions.size * 2)
        counts = IntArray(positions.size)
        for (i in oldPositions.indices) if (oldCounts[i] != 0) {
            val place = placeOf(oldPositions[i])
            positions[place] = oldPositions[i]
            counts[place] = oldCounts[i]
        }
    }

    private fun placeOf(position: Int): Int {
        val mask = positions.size - 1
        // Spread first: the sort keys of a Stalker portal come in steps.
        var i = (position * SPREAD).let { it xor (it ushr 16) } and mask
        while (counts[i] != 0 && positions[i] != position) i = (i + 1) and mask
        return i
    }

    private companion object {
        const val SPREAD = -0x61c88647
        const val MAX_GAP = 1_000
    }
}

/**
 * One source's stored rows as loaded at the start of a pass, plus how many rows sit at each
 * position right now. The rows never change during the pass; [occupied] follows every write,
 * because a pass is written chunk by chunk and a range statement shifts whatever is in its span
 * when it runs. Judged against the start-of-pass positions instead, a chunk shifted rows an earlier
 * chunk had already put in place: one TV re-sync left 1,129 positions shared by two to four films,
 * and each later re-sync moved those films again.
 *
 * Kept in plain arrays with the key as its [TextHash]: about 45 bytes a row in all, where the maps of
 * keys and objects took more than 200, for every row of the source until its pass ends.
 */
internal class StoredRows private constructor(
    /** Index of the row + 1, placed by the hash of its key; 0 is free. */
    private val table: IntArray,
    private val keys: LongArray,
    private val ids: LongArray,
    private val contentHashes: IntArray,
    private val sortOrders: IntArray,
    private val occupied: PositionCounts,
    private val otherNames: Map<String, Int>,
) {
    constructor(rows: List<ContentHashProjection>) : this(
        table = IntArray(tableSize(rows.size)),
        keys = LongArray(rows.size) { TextHash.of(rows[it].remoteId) },
        ids = LongArray(rows.size) { rows[it].id },
        contentHashes = IntArray(rows.size) { rows[it].contentHash },
        sortOrders = IntArray(rows.size) { rows[it].sortOrder },
        occupied = PositionCounts(rows.size),
        otherNames = emptyMap(),
    ) {
        for (row in keys.indices) {
            table[placeOf(keys[row])] = row + 1
            occupied.add(sortOrders[row])
        }
    }

    val size: Int get() = keys.size

    /** The row stored under [key], for the functions below; -1 when there is none. */
    fun find(key: String?): Int {
        if (key == null) return -1
        val row = table[placeOf(TextHash.of(key))] - 1
        return if (row >= 0 || otherNames.isEmpty()) row else otherNames[key] ?: -1
    }

    operator fun contains(key: String): Boolean = find(key) >= 0

    fun idAt(row: Int): Long = ids[row]
    fun contentHashAt(row: Int): Int = contentHashes[row]
    fun sortOrderAt(row: Int): Int = sortOrders[row]

    /** The same rows, some of them also found under the keys of [names]. */
    fun alsoKnownAs(names: Map<String, Int>) = StoredRows(table, keys, ids, contentHashes, sortOrders, occupied, names)

    private fun placeOf(hash: Long): Int {
        val mask = table.size - 1
        var i = hash.toInt() and mask
        while (table[i] != 0 && keys[table[i] - 1] != hash) i = (i + 1) and mask
        return i
    }

    /** [SyncSupport.collapsePositionRuns] against where the rows are now. */
    fun collapse(moves: List<Pair<Int, PositionMove>>) = SyncSupport.collapsePositionRuns(moves, occupied)

    fun place(at: Int) = occupied.add(at)

    fun relocate(from: Int, to: Int) {
        if (from == to) return
        occupied.remove(from)
        occupied.add(to)
    }
}
