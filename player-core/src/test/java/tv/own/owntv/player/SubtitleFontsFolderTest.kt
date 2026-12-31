package tv.own.owntv.player

import android.os.Looper
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.theme.AppFontFamily
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The fonts for styled subtitles are copied off the main thread, and are there before the first file opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubtitleFontsFolderTest {

    @After fun reset() { SubtitleFontAssets.resourceOf = { 0 } }

    private fun FakeMpvCore.opened() = commands.any { it.first() == "loadfile" }

    @Test
    fun `the first file waits for the fonts and the main thread does not`() {
        val h = MpvHarness(attachInitially = false)
        val mayCopy = CountDownLatch(1)
        val copiers = java.util.Collections.synchronizedSet(mutableSetOf<Thread>())
        SubtitleFontAssets.resourceOf = { font ->
            copiers += Thread.currentThread()
            mayCopy.await(20, TimeUnit.SECONDS)
            if (font == AppFontFamily.LORA) tv.own.owntv.core.R.font.lora_variable else 0
        }
        h.recreateSurface() // builds the core
        h.playLive("http://panel.example/live/u/p/1.ts") // returns while the copy is held up
        val folder = File(h.core.props["sub-fonts-dir"] as String)
        assertFalse("a file was opened before the fonts were there", h.core.opened())
        assertFalse(File(folder, "lora.ttf").exists())

        mayCopy.countDown()
        repeat(50) { if (!h.core.opened()) h.settle() }
        assertTrue(h.core.opened())
        assertFalse(Looper.getMainLooper().thread in copiers)
        val wanted = h.app.resources.openRawResource(tv.own.owntv.core.R.font.lora_variable).use { it.readBytes() }
        assertArrayEquals(wanted, File(folder, "lora.ttf").readBytes())
        assertEquals(listOf("lora.ttf"), folder.list()!!.toList())
        assertFalse("a half-written copy was left", File(h.app.cacheDir, "lora.ttf").exists())
    }
}
