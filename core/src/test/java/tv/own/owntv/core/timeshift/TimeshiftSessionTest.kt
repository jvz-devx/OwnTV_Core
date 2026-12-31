package tv.own.owntv.core.timeshift

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The buffer on disk: pieces, the wall clock, gaps, dropping, and readers that follow the edge. */
class TimeshiftSessionTest {

    private val dir: File = Files.createTempDirectory("timeshift-test").toFile()
    private val now = AtomicLong(1_000_000L)
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"), clock = { now.get() })

    @After
    fun cleanUp() {
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    private fun piece(bytes: ByteArray, durationMs: Long) {
        session.beginPiece()
        session.write(bytes, 0, bytes.size)
        session.flush()
        session.endPiece(durationMs)
    }

    @Test
    fun `pieces follow each other on the wall clock, re-anchored after a gap`() {
        piece(byteArrayOf(1), 2_000)
        now.addAndGet(500) // a burst: the second piece arrives early, but starts where the first ended
        piece(byteArrayOf(2), 2_000)
        session.markGap()
        now.set(1_060_000L) // a minute later
        piece(byteArrayOf(3), 2_000)

        assertEquals(1_000_000L, session.wallStartOf(0))
        assertEquals(1_002_000L, session.wallStartOf(1))
        assertEquals(1_060_000L, session.wallStartOf(2))
        assertEquals(listOf(1_004_000L until 1_060_000L), session.gaps())
        assertEquals(1L, session.pieceAt(1_003_000L))
        assertEquals(0L, session.pieceAt(0L)) // before the oldest: the oldest
    }

    @Test
    fun `a reader gets every piece in order, then waits at the live edge for more`() {
        piece(byteArrayOf(1, 2), 2_000)
        session.beginPiece()
        session.write(byteArrayOf(3), 0, 1)
        session.flush()
        val reader = session.open(0)
        val buf = ByteArray(16)
        val got = mutableListOf<Byte>()
        while (got.size < 3) {
            val n = reader.read(buf, 0, buf.size)
            (0 until n).forEach { got += buf[it] }
        }
        assertEquals(listOf<Byte>(1, 2, 3), got)
        assertEquals(1, session.readerCount)

        // The next bytes arrive while the reader is blocked.
        val writer = thread {
            Thread.sleep(100)
            session.write(byteArrayOf(4), 0, 1)
            session.flush()
        }
        val n = reader.read(buf, 0, buf.size)
        writer.join()
        assertEquals(1, n)
        assertEquals(4.toByte(), buf[0])
        reader.close()
        assertEquals(0, session.readerCount)
    }

    @Test
    fun `after a gap a live reader waits for the next piece instead of replaying the old one`() {
        piece(byteArrayOf(1), 2_000)
        session.markGap()
        now.set(1_060_000L) // the player comes back a minute later
        val reader = session.open(null)
        assertEquals(1_060_000L, session.readingFromWallMs)

        val writer = thread {
            Thread.sleep(100)
            session.beginPiece()
            session.write(byteArrayOf(2), 0, 1)
            session.flush()
        }
        val buf = ByteArray(4)
        val n = reader.read(buf, 0, buf.size)
        writer.join()
        assertEquals(1, n)
        assertEquals(2.toByte(), buf[0])
        reader.close()
    }

    @Test
    fun `a reader of a dropped piece starts at the oldest, and fragmented MP4 gets its init first`() {
        session.setContainer(TimeshiftSession.Container.FMP4, byteArrayOf(9, 9))
        repeat(6) { piece(byteArrayOf(it.toByte()), 60_000) }
        // Window of 2 min over six 1-minute pieces, plenty of space: three go (the newest three stay).
        assertEquals(3, session.trim(windowMs = 120_000, usableBytes = Long.MAX_VALUE))
        val reader = session.open(0)
        val buf = ByteArray(3)
        var read = 0
        while (read < 3) read += reader.read(buf, read, 3 - read)
        assertArrayEquals(byteArrayOf(9, 9, 3), buf)
        reader.close()
    }

    @Test
    fun `what is written comes back byte for byte, however it is cut up`() {
        val random = java.util.Random(1)
        val all = java.io.ByteArrayOutputStream()
        repeat(40) {
            session.beginPiece()
            repeat(1 + random.nextInt(6)) {
                val bytes = ByteArray(if (random.nextInt(4) == 0) 60_000 + random.nextInt(90_000) else random.nextInt(2_000)).also(random::nextBytes)
                val offset = random.nextInt(bytes.size + 1)
                session.write(bytes, offset, bytes.size - offset)
                all.write(bytes, offset, bytes.size - offset)
                if (random.nextBoolean()) session.flush()
                bytes.fill(0) // the downloader reads the next bytes into the same array
            }
            session.endPiece(2_000)
        }
        val back = ByteArray(all.size())
        var at = 0
        session.open(0).use { while (at < back.size) at += it.read(back, at, back.size - at) }
        assertArrayEquals(all.toByteArray(), back)
    }

    /** The buffer goes from piece to piece, and the copy can be dropped from another thread at any moment. */
    @Test
    fun `bytes of a dropped piece never land in the next one`() {
        val done = java.util.concurrent.atomic.AtomicBoolean()
        val dropper = thread { while (!done.get()) { session.discardSaved(); Thread.sleep(0, 200_000) } }
        val mixed = java.util.concurrent.atomic.AtomicInteger()
        var whole = 0
        repeat(3_000) { n ->
            val packet = ByteArray(188) { n.toByte() }
            session.beginPiece()
            val index = session.livePieceIndex()
            repeat(50) { session.write(packet, 0, packet.size) }
            session.endPiece(2_000)
            val bytes = index?.let { runCatching { File(dir, "s/${it.toString().padStart(10, '0')}.ts").readBytes() }.getOrNull() }
            if (bytes != null && bytes.any { it != n.toByte() }) mixed.incrementAndGet()
            if (bytes?.size == 50 * 188) whole++
        }
        done.set(true)
        dropper.join()
        assertEquals(0, mixed.get())
        assertTrue("some were not dropped", whole > 0)
    }

    @Test
    fun `an hour of pieces is kept without new buffers`() {
        val packet = ByteArray(188) { 1 }
        val allocated = tv.own.owntv.core.allocatedBy {
            repeat(1_800) {
                session.beginPiece()
                repeat(5) { session.write(packet, 0, packet.size) }
                session.flush()
                session.endPiece(2_000)
                session.trim(windowMs = 30 * 60_000L, usableBytes = Long.MAX_VALUE)
            }
        }
        assertTrue("$allocated", allocated < 1_800 * 4_000L)
    }

    @Test
    fun `closing ends every reader and deletes the folder`() {
        piece(byteArrayOf(1), 2_000)
        val reader = session.open(1) // not written yet: blocks
        val result = AtomicLong(0)
        val t = thread { result.set(reader.read(ByteArray(4), 0, 4).toLong()) }
        Thread.sleep(100)
        session.close()
        t.join(2_000)
        assertEquals(-1L, result.get())
        assertTrue(!File(dir, "s").exists())
        assertNull(session.livePieceIndex())
    }
}
