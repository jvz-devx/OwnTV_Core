package tv.own.owntv.core.epg

import androidx.room.useReaderConnection
import tv.own.owntv.core.database.OwnTVDatabase

/**
 * What is stored of a source, to tell which programmes of its feed are new or changed, and which the feed no
 * longer lists. A fresh source has nothing to compare with.
 *
 * Every stored programme is in here, however many there are: as numbers, about 12 bytes each, where its row and
 * index entries take some 350 on disk. What the feed itself has listed so far is known to [FeedDedupe].
 */
internal class StoredGuide(private val sourceId: Long) {
    /** One channel's stored rows, sorted by start, and which of them the feed listed. */
    private class Channel(val starts: Numbers, val ids: Numbers, val hashes: IntArray) {
        private val seen = LongArray((hashes.size + 63) / 64)
        fun isSeen(i: Int) = seen[i shr 6] ushr i and 1L != 0L
        fun setSeen(i: Int) { seen[i shr 6] = seen[i shr 6] or (1L shl i) }

        /** Start of the earliest programme the feed delivered for this channel this run. */
        var listedFromMs = Long.MAX_VALUE
    }

    /** Numbers as how many [unit]s they are from the first, in four bytes each. Any that do not fit that way: as they are. */
    private class Numbers(values: LongArray, size: Int, private val unit: Int) {
        private val first = if (size > 0) values[0] else 0L
        private val near: IntArray?
        private val far: LongArray?

        init {
            val fits = (0 until size).all { i -> (values[i] - first).let { it % unit == 0L && it / unit == (it / unit).toInt().toLong() } }
            near = if (fits) IntArray(size) { ((values[it] - first) / unit).toInt() } else null
            far = if (fits) null else values.copyOf(size)
        }

        operator fun get(i: Int): Long = if (near != null) first + near[i].toLong() * unit else far!![i]

        /** Where [value] is among the numbers, which are sorted, or -1. */
        fun find(value: Long): Int {
            if (near == null) return far!!.binarySearch(value).coerceAtLeast(-1)
            val units = (value - first) / unit
            if (units * unit != value - first || units != units.toInt().toLong()) return -1
            return near.binarySearch(units.toInt()).coerceAtLeast(-1)
        }
    }

    private val byChannel = HashMap<String, Channel>()

    /** How many programmes are stored for [channel]. */
    fun count(channel: String): Int = byChannel[channel]?.hashes?.size ?: 0

    /**
     * Loads the source's stored rows in one ordered read, straight into the per-channel arrays.
     * Asking channel by channel as the feed reaches each one was thousands of queries — on a TV about
     * ten seconds of a re-sync.
     */
    suspend fun preload(db: OwnTVDatabase) {
        db.useReaderConnection { connection ->
            connection.usePrepared(
                "SELECT epgChannelId, startMs, id, contentHash FROM epg_programmes WHERE sourceId = ? ORDER BY epgChannelId, startMs",
            ) { statement ->
                statement.bindLong(1, sourceId)
                var channel: String? = null
                var starts = LongArray(64)
                var ids = LongArray(64)
                var hashes = IntArray(64)
                var n = 0
                fun flush() {
                    val key = channel ?: return
                    byChannel[key] = Channel(Numbers(starts, n, unit = 1000), Numbers(ids, n, unit = 1), hashes.copyOf(n))
                    n = 0
                }
                while (statement.step()) {
                    val key = statement.getText(0)
                    if (key != channel) {
                        flush()
                        channel = key
                    }
                    if (n == starts.size) {
                        starts = starts.copyOf(n * 2)
                        ids = ids.copyOf(n * 2)
                        hashes = hashes.copyOf(n * 2)
                    }
                    starts[n] = statement.getLong(1)
                    ids[n] = statement.getLong(2)
                    hashes[n] = statement.getLong(3).toInt()
                    n++
                }
                flush()
            }
        }
    }

    /**
     * What to do with one parsed programme: [UNCHANGED], or the id to write it under, 0 for a new row.
     *
     * [again] = the feed had another programme at the same start on the same channel (feeds list e.g.
     * "Mass" and "Live: Mass" at one start time): the first wins. Letting the later one overwrite
     * it made the stored row alternate between the two, so it was rewritten on every sync.
     */
    fun observe(channel: String, startMs: Long, hash: Int, again: Boolean): Long {
        // Not among the stored channels: everything it lists is new.
        val stored = byChannel[channel] ?: return if (again) UNCHANGED else 0L
        if (startMs < stored.listedFromMs) stored.listedFromMs = startMs
        if (again) return UNCHANGED
        val i = stored.starts.find(startMs)
        if (i < 0) return 0L
        stored.setSeen(i)
        return if (stored.hashes[i] == hash) UNCHANGED else stored.ids[i]
    }

    /**
     * Stored programmes that never appeared in the feed. Only channels the feed reached: one it sent
     * nothing for keeps its guide. What was over before the feed's list begins must stay (most feeds start at
     * about now, and an archive cannot be downloaded again), hence two numbers for each: the row's id, and where
     * the feed's own list for its channel begins. Every call puts the next of them in [into] and returns how
     * many numbers that were, 0 after the last. For when the feed has ended.
     */
    fun nextUnlisted(into: LongArray): Int {
        var n = 0
        while (true) {
            val stored = unlistedIn ?: if (channels.hasNext()) channels.next().also { unlistedIn = it } else return n
            while (stored.listedFromMs != Long.MAX_VALUE && unlistedAt < stored.hashes.size) {
                val i = unlistedAt++
                if (stored.isSeen(i)) continue
                into[n++] = stored.ids[i]
                into[n++] = stored.listedFromMs
                if (n == into.size) return n
            }
            unlistedIn = null
            unlistedAt = 0
        }
    }

    private val channels by lazy { byChannel.values.iterator() }
    private var unlistedIn: Channel? = null
    private var unlistedAt = 0

    companion object {
        const val UNCHANGED = -1L
    }
}
