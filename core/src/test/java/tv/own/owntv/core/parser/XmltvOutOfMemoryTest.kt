package tv.own.owntv.core.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream

/** An XZ guide on a box without the memory to unpack it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XmltvOutOfMemoryTest {

    /** What was read of [xz] before the memory ran out at byte [end], and how the parser ended. */
    private fun parse(xz: ByteArray, end: Int): Pair<Int, Throwable?> = runBlocking {
        val input = object : FilterInputStream(ByteArrayInputStream(xz)) {
            private var left = end
            override fun read(): Int = room(1).let { super.read().also { left-- } }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, room(len)).also { left -= it }
            private fun room(wanted: Int): Int = if (left > 0) minOf(left, wanted) else throw OutOfMemoryError()
        }
        var channels = 0
        val failure = runCatching {
            XmltvParser.parse(input, onChannel = { _, _, _ -> channels++ }, onProgramme = { _, _, _, _, _, _ -> })
        }.exceptionOrNull()
        channels to failure
    }

    @Test
    fun `it is an error of the feed, at its start and after a part of it`() {
        val out = ByteArrayOutputStream()
        val secondBlock: Int
        XZOutputStream(out, LZMA2Options()).use { xz ->
            xz.write("<tv>".toByteArray())
            repeat(2_000) { xz.write("<channel id=\"c$it\"><display-name>Channel $it</display-name></channel>".toByteArray()) }
            xz.endBlock()
            secondBlock = out.size()
            xz.write("</tv>".toByteArray())
        }

        val (none, atStart) = parse(out.toByteArray(), end = STREAM_HEADER)
        assertEquals(0, none)
        assertTrue("$atStart", atStart is XmltvParser.GuideTooLargeException)

        val (some, halfway) = parse(out.toByteArray(), end = secondBlock)
        assertTrue("$some", some > 1_000)
        assertTrue("$halfway", halfway is XmltvParser.GuideTooLargeException)
    }

    private companion object {
        /** The unpacker asks for its memory once it has read these. */
        const val STREAM_HEADER = 12
    }
}
