package tv.own.owntv.core.files

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeptAudioTagsTest {

    private val kept = KeptAudioTags()

    private fun song(n: Int) = LocalFile("/music/$n.mp3", "$n.mp3", LocalFileKind.AUDIO)
    private fun tags(n: Int, cover: Bitmap?) = AudioTags("Song $n", "Band", "Record", 1_000L * n, cover)
    private fun cover(px: Int) = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)

    @Test
    fun `large covers stay under eight megabytes, their texts are all kept`() {
        val covers = List(12) { cover(720) } // 2 MB each
        covers.forEachIndexed { n, cover -> kept.put(song(n), 720, tags(n, cover)) }
        assertEquals(4, covers.indices.count { kept.get(song(it), 720) != null })
        assertSame(covers[11], kept.get(song(11), 720)!!.artwork)
        covers.indices.forEach { assertEquals("Song $it", kept.get(song(it), 0)!!.title) }
        assertFalse("let go, not recycled", covers.any { it.isRecycled })
    }

    @Test
    fun `a page of small covers fits`() {
        repeat(50) { kept.put(song(it), 200, tags(it, cover(200))) }
        assertTrue((0 until 50).all { kept.get(song(it), 200)?.artwork != null })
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
