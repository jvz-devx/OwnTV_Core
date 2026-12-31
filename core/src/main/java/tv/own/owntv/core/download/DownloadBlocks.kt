package tv.own.owntv.core.download

import android.app.ActivityManager
import android.content.Context
import tv.own.owntv.core.player.PlayerBudget

/**
 * How many connections a download may open and how many pieces of 4 MB it may hold, by the memory of the
 * device. Fewer connections can make a download slower, where a provider limits each of them; fewer pieces
 * that wait do not. So a television of 2 GB only gives up the second.
 */
internal enum class BlockRoom(val connections: Int) {
    /** 68 MB with all connections open. */
    PLENTY(ConnectionRamp.MAX_CONNECTIONS),
    /** 40 MB. */
    LESS(ConnectionRamp.MAX_CONNECTIONS),
    /** 24 MB. */
    LITTLE(4);

    /** How many pieces may be in memory with [open] connections, those still coming in counted too. */
    fun blocks(open: Int): Int = open + if (this == PLENTY) maxOf(open + 1, WAITING) else WAITING

    companion object {
        /** Pieces that may wait in memory beyond one per connection, for a slow one ahead of them. */
        private const val WAITING = 2

        /** Boxes of 1 and 1.5 GB. One of 2 GB reports about 1.9. */
        private const val LITTLE_BELOW_BYTES = 1_850_000_000L

        fun of(context: Context): BlockRoom {
            if (!PlayerBudget.of(context).lowSpec) return PLENTY
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            return ofLowSpec(memory.totalMem, manager.isLowRamDevice)
        }

        fun ofLowSpec(totalBytes: Long, lowRamDevice: Boolean): BlockRoom =
            if (lowRamDevice || totalBytes < LITTLE_BELOW_BYTES) LITTLE else LESS
    }
}

/**
 * The pieces of one file on their way from the connections to the disk, and the memory they lie in.
 * A piece is 4 MB. With a new array for each, a film of 8 GB made 2,000 of them, all to be cleaned up
 * while something else was playing. So an array goes round: [take], [loaded], [next], [written], and
 * then the next piece. One that failed gives its array back as well, and is fetched again.
 *
 * Used by every connection at once.
 */
internal class DownloadBlocks(from: Long, private val total: Long, private val blockBytes: Int) {

    /** `[start, start + length)` of the file. Only the last one is shorter than its array. */
    class Block(val start: Long, val length: Int, val bytes: ByteArray)

    private val free = ArrayDeque<ByteArray>(KEEP)
    private val ready = HashMap<Long, Block>()
    private val retry = ArrayDeque<Long>()
    private var next = from
    private var held = 0

    /** How many arrays were made. */
    @get:Synchronized
    var made = 0
        private set

    @get:Synchronized
    val moreToFetch: Boolean get() = retry.isNotEmpty() || next < total

    /**
     * The next piece to fetch, or null when none is left or [limit] pieces are in memory already. One that
     * failed goes before all others and past the limit: the ones in memory may all be waiting for it.
     */
    @Synchronized
    fun take(limit: Int): Block? {
        val start = retry.removeFirstOrNull() ?: next.takeIf { it < total && held < limit }?.also { next += blockBytes } ?: return null
        held++
        return Block(start, minOf(blockBytes.toLong(), total - start).toInt(), free.removeLastOrNull() ?: ByteArray(blockBytes).also { made++ })
    }

    @Synchronized
    fun loaded(block: Block) {
        ready[block.start] = block
    }

    /** Not fetched, or not whole. */
    @Synchronized
    fun failed(block: Block) {
        retry.addFirst(block.start)
        giveBack(block)
    }

    /** The piece that starts at [start], when it is there. */
    @Synchronized
    fun next(start: Long): Block? = ready.remove(start)

    @Synchronized
    fun written(block: Block) = giveBack(block)

    private fun giveBack(block: Block) {
        held--
        if (free.size < KEEP) free.addLast(block.bytes)
    }

    private companion object {
        /** Empty arrays kept for the next pieces. More only lie idle after a moment in which the disk was slow. */
        const val KEEP = 4
    }
}
