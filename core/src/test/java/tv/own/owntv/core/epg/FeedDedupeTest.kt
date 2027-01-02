package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.util.TextHash

class FeedDedupeTest {

    private val min = 60_000L

    private fun FeedDedupe.accept(channel: String, startMs: Long, stopMs: Long, title: String) = accept(channel, startMs, stopMs, TextHash.of(title))

    @Test fun `the case-variant copy of a programme is dropped, the first kept`() {
        val d = FeedDedupe()
        // SkyCinemaClassics.de 13:33:10–14:56:28, then skycinemaclassics.de 13:35–15:00, both lowercased.
        assertTrue(d.accept("skycinemaclassics.de", 813 * min + 10_000, 896 * min + 28_000, "Der Held mit der Maske"))
        assertFalse(d.accept("skycinemaclassics.de", 815 * min, 900 * min, "Der Held mit der Maske"))
    }

    @Test fun `a real repeat later the same day is kept`() {
        val d = FeedDedupe()
        assertTrue(d.accept("c", 0, 60 * min, "News"))
        assertTrue(d.accept("c", 120 * min, 180 * min, "News"))
    }

    @Test fun `overlapping but different titles are both kept`() {
        val d = FeedDedupe()
        assertTrue(d.accept("c", 0, 60 * min, "Film A"))
        assertTrue(d.accept("c", 30 * min, 90 * min, "Film B"))
    }

    @Test fun `back to back is not an overlap`() {
        val d = FeedDedupe()
        assertTrue(d.accept("c", 0, 60 * min, "Loop"))
        assertTrue(d.accept("c", 60 * min, 120 * min, "Loop"))
    }

    @Test fun `channels are independent`() {
        val d = FeedDedupe()
        assertTrue(d.accept("a", 0, 60 * min, "Film"))
        assertTrue(d.accept("b", 0, 60 * min, "Film"))
    }

    /** The rule written down the long way, over feeds in and out of order of time, with stops far off. */
    @Test fun `every answer is that of comparing with all accepted programmes`() {
        class Slot(val startMs: Long, val stopMs: Long, val title: String)
        repeat(50) { seed ->
            val random = java.util.Random(seed.toLong())
            val d = FeedDedupe()
            val accepted = HashMap<String, MutableList<Slot>>()
            repeat(2_000) { i ->
                val channel = "c${random.nextInt(3)}"
                val start = (if (random.nextInt(4) == 0) random.nextInt(2_000) else i) * 7 * min
                val stop = if (random.nextInt(200) == 0) Long.MAX_VALUE / 2 else start + (1 + random.nextInt(90)) * min
                val title = "Film ${random.nextInt(6)}"
                val slots = accepted.getOrPut(channel) { ArrayList() }
                val fresh = slots.none { it.title == title && it.startMs < stop && start < it.stopMs }
                assertEquals("seed $seed, programme $i", fresh, d.accept(channel, start, stop, title))
                if (fresh) slots.add(Slot(start, stop, title))
            }
        }
    }
}
