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
class FeedDedupe {
    /**
     * The accepted programmes of one channel: start, stop and the [TextHash] of the title, three numbers each.
     * They stay until the feed ends, so no object and no title is kept for the hundreds of thousands of them.
     */
    private class Slots {
        var numbers = LongArray(8 * 3)
        var used = 0
        var latestStop = Long.MIN_VALUE
    }

    private val byChannel = HashMap<String, Slots>()

    /** True when this programme is new for [channelKey]; false for a copy of one already accepted. */
    fun accept(channelKey: String, startMs: Long, stopMs: Long, title: String): Boolean {
        val slots = byChannel.getOrPut(channelKey) { Slots() }
        val hash = TextHash.of(title)
        var numbers = slots.numbers
        // Feeds list a channel in order of time, so nearly always there is nothing to compare with.
        if (startMs < slots.latestStop) {
            var i = 0
            while (i < slots.used) {
                if (numbers[i + 2] == hash && numbers[i] < stopMs && startMs < numbers[i + 1]) return false
                i += 3
            }
        }
        if (slots.used == numbers.size) {
            numbers = numbers.copyOf(slots.used * 2)
            slots.numbers = numbers
        }
        numbers[slots.used] = startMs
        numbers[slots.used + 1] = stopMs
        numbers[slots.used + 2] = hash
        slots.used += 3
        if (stopMs > slots.latestStop) slots.latestStop = stopMs
        return true
    }
}
