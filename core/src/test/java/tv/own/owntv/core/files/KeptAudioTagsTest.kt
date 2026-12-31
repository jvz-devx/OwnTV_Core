package tv.own.owntv.core.files

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeptAudioTagsTest {

    private var now = 0L
    private val kept = KeptAudioTags(now = { now })

    private fun song(n: Int) = LocalFile("/music/$n.mp3", "$n.mp3", LocalFileKind.AUDIO)
    private fun tags(n: Int, cover: Bitmap?) = AudioTags("Song $n", "Band", "Record", 1_000L * n, cover)
    private fun cover(px: Int) = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)

    @Test
    fun `the last twelve large covers stay, their texts are all kept`() {
        val covers = List(20) { cover(720) } // 2 MB each
        covers.forEachIndexed { n, cover -> kept.put(song(n), 720, tags(n, cover)) }
        assertEquals((8 until 20).toList(), covers.indices.filter { kept.get(song(it), 720) != null })
        assertSame(covers[19], kept.get(song(19), 720)!!.artwork)
        covers.indices.forEach { assertEquals("Song $it", kept.get(song(it), 0)!!.title) }
        assertFalse("let go, not recycled", covers.any { it.isRecycled })
    }

    @Test
    fun `small covers stay up to eight megabytes`() {
        repeat(60) { kept.put(song(it), 200, tags(it, cover(200))) } // 160 kB each
        assertEquals(8 * 1024 * 1024 / 160_000, (0 until 60).count { kept.get(song(it), 200) != null })
    }

    @Test
    fun `a file that cannot be read is left alone for half a minute`() = runBlocking {
        var opened = 0
        suspend fun ask(answer: () -> AudioTags) = kept.read(song(1), 200) { opened++; answer() }
        repeat(3) { assertNull(ask { error("damaged") }.title) }
        assertEquals(1, opened)
        now += 30_000
        assertEquals("Song 1", ask { tags(1, null) }.title)
        assertEquals("Song 1", ask { error("not asked") }.title)
        assertEquals(2, opened)
    }

    @Test
    fun `a known song keeps its texts when the drive is gone`() = runBlocking {
        kept.put(song(1), 200, tags(1, cover(200)))
        kept.dropCovers()
        assertEquals("Song 1", kept.read(song(1), 200) { error("no drive") }.title)
        assertEquals("Song 1", kept.read(song(1), 200) { error("asked again") }.title)
    }

    @Test
    fun `two files are open at a time`() = runBlocking {
        val open = AtomicInteger()
        val most = AtomicInteger()
        withContext(Dispatchers.IO) {
            repeat(12) { n ->
                launch {
                    kept.read(song(n), 200) {
                        most.accumulateAndGet(open.incrementAndGet(), ::maxOf)
                        Thread.sleep(20)
                        open.decrementAndGet()
                        if (n == 3) error("damaged") else tags(n, null)
                    }
                }
            }
        }
        assertEquals(2, most.get())
    }

    @Test
    fun `a file without a cover is not opened again for one`() {
        kept.put(song(1), 200, tags(1, null))
        assertNotNull(kept.get(song(1), 720))
        // Read for its texts only: whether it has a cover is not known yet, and what was known stays known.
        kept.put(song(2), 0, tags(2, null))
        assertNull(kept.get(song(2), 200))
        kept.put(song(1), 0, tags(1, null))
        assertNotNull(kept.get(song(1), 200))
    }

    @Test
    fun `dropping the covers keeps the texts`() {
        val cover = cover(200)
        kept.put(song(1), 200, tags(1, cover))
        kept.putAlbumCover("Band", "Record", cover(500))
        kept.dropCovers()
        assertNull(kept.albumCover("Band", "Record"))
        assertNull(kept.get(song(1), 200))
        assertEquals("Song 1", kept.get(song(1), 0)!!.title)
        assertFalse(cover.isRecycled)
    }
}
