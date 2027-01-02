package tv.own.owntv.core.epg

import tv.own.owntv.core.util.TextHash

/**
 * Drops the second copy of a programme inside one feed, while it is being read.
 *
 * Feeds list some channels twice under ids that differ only by case ("SkyCinemaClassics.de" and
 * "skycinemaclassics.de"), with the same films a minute or two apart. Ids are stored lowercased, so
 * both copies landed on one guide row. They used to be written and then collapsed after the sync —
 * and because the collapsed copy was missing next time, it was written again, every sync, for ever.
 *
 * Same test as [EpgDedupe]: same title and overlapping time. The first copy the feed lists wins, so
 * the kept row is the same on every sync and nothing churns.
 */
class FeedDedupe(
    /** How many programmes a channel is likely to have, so that its list is made that long at once. */
    private val expected: (channelKey: String) -> Int = { 0 },
) {
    /**
     * The accepted programmes of one channel, four numbers each: start, stop and the two halves of the [TextHash]
     * of the title. They stay until the feed ends, and there can be millions.
     */
    private class Slots(expected: Int) {
        var numbers = IntArray(maxOf(expected, 8) * 4)
        var used = 0
        var latestStop = Int.MIN_VALUE
    }

    private val byChannel = HashMap<String, Slots>()

    /** Whether one accepted earlier on the same channel starts when the one [accept] was last true for does. */
    var sameStart = false
        private set

    /** True when this programme is new for [channelKey]; false for a copy of one already accepted. [hash] is the [TextHash] of its title. */
    fun accept(channelKey: String, startMs: Long, stopMs: Long, hash: Long): Boolean {
        val slots = byChannel.getOrPut(channelKey) { Slots(expected(channelKey)) }
        var numbers = slots.numbers
        val start = second(startMs)
        val stop = second(stopMs)
        val high = (hash shr 32).toInt()
        val low = hash.toInt()
        sameStart = false
        // Feeds list a channel in order of time, so nearly always there is nothing to compare with.
        if (start < slots.latestStop) {
            var i = 0
            while (i < slots.used) {
                if (numbers[i + 3] == low && numbers[i + 2] == high && numbers[i] < stop && start < numbers[i + 1]) return false
                if (numbers[i] == start) sameStart = true
                i += 4
            }
        }
        if (slots.used == numbers.size) {
            numbers = numbers.copyOf(slots.used + maxOf(slots.used / 16, 8) * 4)
            slots.numbers = numbers
        }
        numbers[slots.used] = start
        numbers[slots.used + 1] = stop
        numbers[slots.used + 2] = high
        numbers[slots.used + 3] = low
        slots.used += 4
        if (stop > slots.latestStop) slots.latestStop = stop
        return true
    }

    /**
     * XMLTV times are whole seconds from 1970 on, which fit an Int until 2106 when counted from its lowest value. A
     * stop further off than that is as good as the end of it, as no programme that is accepted starts there.
     */
    private fun second(ms: Long): Int = (minOf(ms / 1000, 0xFFFF_FFFFL) + Int.MIN_VALUE).toInt()
}
