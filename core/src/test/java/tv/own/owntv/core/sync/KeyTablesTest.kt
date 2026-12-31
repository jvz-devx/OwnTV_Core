package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ContentHashProjection
import tv.own.owntv.core.util.TextHash
import java.util.Random

/** The tables of an import against the ordinary maps and sets they stand in for. */
class KeyTablesTest {

    private val sep = KEY_SEPARATOR

    @Test
    fun `a million similar names have a million hashes`() {
        val hashes = LongArray(1_000_000) { TextHash.of(if (it % 2 == 0) "${it / 2}" else "Kanal ${it / 2}${sep}Group ${it % 40}") }
        assertEquals(hashes.size, hashes.sorted().distinct().size)
    }

    @Test
    fun `the hash of a joined name is that of the text`() {
        assertEquals(TextHash.of("The End${sep}Films"), TextHash.ofJoined("Movie, The End ", 7, 14, sep, "Films"))
        assertEquals(TextHash.of("News$sep"), TextHash.ofJoined("News", 0, 4, sep, null))
    }

    @Test
    fun `the set of keys answers as a HashSet`() {
        val random = Random(1)
        val set = KeyHashSet()
        val plain = HashSet<String>()
        repeat(50_000) {
            val key = "k${random.nextInt(30_000)}"
            assertEquals(plain.add(key), set.add(key))
            val other = "k${random.nextInt(40_000)}"
            assertEquals(other in plain, other in set)
        }
        assertEquals(plain.size, set.size)
    }

    /** Counters per use, and which keys they gave out, against a map of counters and a set of keys each. */
    @Test
    fun `the counts number and remember keys as maps and sets did`() {
        val random = Random(2)
        val kinds = 3
        val counts = KeyCounts(kinds)
        val plain = List(kinds) { HashMap<String, Int>() }
        val given = List(kinds) { HashSet<String>() }
        assertTrue(counts.given(0).isEmpty())
        repeat(60_000) {
            val kind = random.nextInt(kinds)
            // Group "#2" makes a first key that looks like the number of a repeat.
            val base = "n${random.nextInt(9_000)}" + sep + (if (random.nextInt(9) == 0) "#2" else "g${random.nextInt(2)}")
            val n = plain[kind].merge(base, 1, Int::plus)!!
            assertEquals(n, counts.next(kind, TextHash.of(base)))
            given[kind] += if (n == 1) base else "$base$sep#$n"
        }
        for (kind in 0 until kinds) {
            val view = counts.given(kind)
            assertEquals(given[kind].size, view.size)
            assertTrue(given[kind].all { it in view })
            for (base in plain.flatMap { it.keys }) for (suffix in listOf("", "$sep#1", "$sep#2", "$sep#3", "$sep#9", "$sep#02", "$sep#", "$sep#2x", "$sep#99999999999999999999")) {
                assertEquals(base + suffix, base + suffix in given[kind], base + suffix in view)
            }
        }
    }

    @Test
    fun `positions are counted as in a map`() {
        val random = Random(3)
        val counts = PositionCounts()
        val plain = HashMap<Int, Int>()
        fun position() = if (random.nextBoolean()) random.nextInt(5_000) else random.nextInt(500) * 10_000 - 1_000_000
        repeat(100_000) {
            val at = position()
            if (random.nextInt(3) == 0) {
                counts.remove(at)
                plain.computeIfPresent(at) { _, n -> (n - 1).takeIf { it > 0 } }
            } else {
                counts.add(at)
                plain.merge(at, 1, Int::plus)
            }
            val other = position()
            assertEquals(plain[other] ?: 0, counts.at(other))
        }
    }

    @Test
    fun `stored rows are found by key, also under another name`() {
        val rows = List(10_000) { ContentHashProjection("r$it", it + 1L, it * 31, it % 9_000) }
        val stored = StoredRows(rows)
        assertEquals(rows.size, stored.size)
        for (row in rows) {
            val at = stored.find(row.remoteId)
            assertEquals(row, ContentHashProjection(row.remoteId, stored.idAt(at), stored.contentHashAt(at), stored.sortOrderAt(at)))
        }
        assertEquals(-1, stored.find("r10000"))
        assertEquals(-1, stored.find(null))
        assertFalse("other" in stored)
        val named = stored.alsoKnownAs(mapOf("other" to stored.find("r7")))
        assertEquals(8L, named.idAt(named.find("other")))
        assertEquals(8L, named.idAt(named.find("r7")))
        assertEquals(-1, StoredRows(emptyList()).find("r1"))
    }
}
