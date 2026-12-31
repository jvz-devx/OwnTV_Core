package tv.own.owntv.core.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProgrammeStashTest {

    @get:Rule val folder = TemporaryFolder()

    private val texts = listOf("", "News", "Größe — 日本 \uD83D\uDCFA", "half a pair \uD83D", "nul \u0000 inside", "x".repeat(70_000), "Ü\uD83D\uDCFA".repeat(40_000))

    private fun programmes(count: Int, byTime: Boolean): List<EpgProgrammeEntity> {
        val random = Random(4)
        fun text() = texts[if (random.nextInt(50) == 0) random.nextInt(texts.size) else random.nextInt(4)]
        return List(count) { i ->
            EpgProgrammeEntity(
                sourceId = -1L - random.nextInt(2),
                epgChannelId = "c${if (byTime) i % 17 else i / 97}",
                startMs = i * 60_000L,
                stopMs = if (random.nextInt(30) == 0) Long.MAX_VALUE else i * 60_000L + random.nextInt(99),
                title = text(),
                description = if (random.nextInt(3) == 0) null else text(),
                categories = if (random.nextBoolean()) null else text(),
                year = if (random.nextBoolean()) null else random.nextInt(),
                rating = if (random.nextBoolean()) null else text(),
                lengthMin = if (random.nextBoolean()) null else random.nextInt(),
                episode = if (random.nextBoolean()) null else text(),
            )
        }
    }

    private fun assertKept(rows: List<EpgProgrammeEntity>, dir: File, limit: Int) = assertKept(rows, ProgrammeStash(dir, limit, { Long.MAX_VALUE }))

    private fun assertKept(rows: List<EpgProgrammeEntity>, stash: ProgrammeStash) = stash.use {
        rows.forEach(stash::add)
        // The channels come in the order of the plain map this replaced: it decides the ids of the rows.
        val plain = HashMap<String, MutableList<EpgProgrammeEntity>>()
        rows.forEach { plain.getOrPut(it.epgChannelId) { ArrayList() }.add(it) }
        assertEquals(plain.keys.toList(), stash.channels.toList())
        for ((channel, own) in plain) assertEquals(own, stash.rows(channel))
    }

    @Test
    fun `programmes come back as they were, from memory and from the file`() {
        for (byTime in listOf(false, true)) for (limit in listOf(1, 7, 100, 5_000)) assertKept(programmes(2_000, byTime), folder.root, limit)
        assertTrue("no file is left behind", folder.root.list()!!.isEmpty())
    }

    @Test
    fun `without room for a file they stay in memory`() = assertKept(programmes(500, byTime = true), File(folder.root, "missing"), limit = 50)

    @Test
    fun `a write that fails halfway loses nothing and gives its room back`() {
        val rows = programmes(2_000, byTime = true)
        for (room in listOf(0L, 100_000L, 3_000_000L)) {
            var length = -1L
            var cut = -1L
            assertKept(rows, ProgrammeStash(folder.root, limit = 100, freeSpace = { Long.MAX_VALUE }) {
                object : RandomAccessFile(it, "rw") {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val fits = minOf(len.toLong(), room - filePointer).toInt()
                        super.write(b, off, fits)
                        if (fits < len) throw IOException("No space left on device")
                    }

                    override fun setLength(newLength: Long) {
                        cut = newLength
                        super.setLength(newLength)
                    }

                    override fun close() {
                        length = length()
                        super.close()
                    }
                }
            })
            assertTrue("$room: the write failed", cut in 0..room)
            assertEquals(cut, length)
        }
    }

    @Test
    fun `the file stops growing while the database still has room`() {
        val rows = programmes(2_000, byTime = true)
        var opened = 0
        var asked = 0
        fun stash(freeSpace: () -> Long) = ProgrammeStash(folder.root, limit = 100, freeSpace) { opened++; RandomAccessFile(it, "rw") }
        assertKept(rows, stash { 199L * 1024 * 1024 })
        assertEquals("nothing is written to a nearly full box", 0, opened)
        assertKept(rows, stash { if (++asked <= 3) Long.MAX_VALUE else 0 })
        assertEquals(1, opened)
        assertEquals("asked before every move, and not again after the first no", 4, asked)
    }
}
