package tv.own.owntv.player

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.player.MemoryPressure

/** Which `onTrimMemory` levels count as pressure. `UI_HIDDEN` on every Home press used to shrink
 *  mpv's cache for the rest of the session. */
@Suppress("DEPRECATION")
class PlaybackEnginesTest {

    @Test
    fun `hiding the UI is not memory pressure`() {
        assertEquals(MemoryPressure.NONE, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(MemoryPressure.NONE, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(MemoryPressure.NONE, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_MODERATE))
        assertEquals(MemoryPressure.NONE, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
    }

    @Test
    fun `running low trims, critical and complete go further`() {
        assertEquals(MemoryPressure.LOW, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertEquals(MemoryPressure.CRITICAL, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertEquals(MemoryPressure.CRITICAL, PlaybackEngines.pressureOf(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test
    fun `android 14 memory info maps to the same two steps`() {
        val t = 200L shl 20
        assertEquals(MemoryPressure.NONE, PlaybackEngines.pressureOf(lowMemory = false, availMem = t * 2 + 1, threshold = t))
        assertEquals(MemoryPressure.LOW, PlaybackEngines.pressureOf(lowMemory = false, availMem = t * 2, threshold = t))
        assertEquals(MemoryPressure.LOW, PlaybackEngines.pressureOf(lowMemory = false, availMem = t + 1, threshold = t))
        assertEquals(MemoryPressure.CRITICAL, PlaybackEngines.pressureOf(lowMemory = false, availMem = t, threshold = t))
        assertEquals(MemoryPressure.CRITICAL, PlaybackEngines.pressureOf(lowMemory = true, availMem = t * 4, threshold = t))
    }

    @Test
    fun `one shortage is told once, and again only when it gets worse`() {
        val episode = PressureEpisode(calmPolls = 3)
        assertFalse(episode.rises(MemoryPressure.NONE))
        assertTrue(episode.rises(MemoryPressure.LOW))
        assertFalse(episode.rises(MemoryPressure.LOW))
        assertTrue(episode.rises(MemoryPressure.CRITICAL))
        assertFalse(episode.rises(MemoryPressure.LOW))
        // Hovering around the limit is still the same shortage.
        repeat(4) {
            assertFalse(episode.rises(MemoryPressure.NONE))
            assertFalse(episode.rises(MemoryPressure.CRITICAL))
        }
        repeat(3) { assertFalse(episode.rises(MemoryPressure.NONE)) }
        assertTrue(episode.rises(MemoryPressure.LOW))
    }
}
