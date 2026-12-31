package tv.own.owntv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which box gets which buffers. */
class PlayerBudgetTest {
    private val gib = 1024L * 1024 * 1024
    private val mib = 1024 * 1024

    private fun budget(totalBytes: Long, lowRam: Boolean = false) = PlayerBudget.of(BoxMemory.of(totalBytes, lowRam), totalBytes)

    @Test
    fun `a box is judged by what the system reports, not by what is printed on it`() {
        assertEquals(BoxMemory.TINY, BoxMemory.of(980_000_000, false))
        assertEquals(BoxMemory.SMALL, BoxMemory.of(1_250_000_000, false))
        assertEquals(BoxMemory.SMALL, BoxMemory.of(1_480_000_000, false))
        assertEquals("a 2 GB television", BoxMemory.TV, BoxMemory.of(1_950_000_000, false))
        assertEquals(BoxMemory.TV, BoxMemory.of(3 * gib - 1, false))
        assertEquals(BoxMemory.ROOMY, BoxMemory.of(3 * gib, false))
        assertEquals("a system that does not say", BoxMemory.TV, BoxMemory.of(0, false))
        assertEquals("Android says so itself", BoxMemory.TINY, BoxMemory.of(2_000_000_000, true))
    }

    @Test
    fun `2 GB and more keep the buffers they had`() {
        assertEquals(PlayerBudget("48MiB", "16MiB", "10", "30", lowSpec = true, filmCeilingBytes = 96L * mib), budget(1_950_000_000))
        assertEquals(PlayerBudget("128MiB", "32MiB", "30", "60", lowSpec = false, filmCeilingBytes = 256L * mib), budget(3 * gib))
        assertEquals(PlayerBudget("256MiB", "64MiB", "60", "120", lowSpec = false, filmCeilingBytes = 512L * mib), budget(6 * gib))
        for (total in listOf(1_950_000_000, 3 * gib, 6 * gib)) budget(total).run {
            val live = if (lowSpec) 16 * mib else 24 * mib
            for (isMutedTile in listOf(false, true)) {
                assertEquals(live, liveBytes(isMutedTile, isPressed = false))
                assertEquals(16 * mib, liveBytes(isMutedTile, isPressed = true))
            }
            assertEquals("24MiB", trimDemuxerBytes)
            assertEquals("8MiB", trimBackBytes)
            assertTrue(donatesForwardCache)
        }
    }

    @Test
    fun `a weak box holds less, and pressure never takes what a channel lives on`() {
        for (total in listOf(980_000_000L, 1_480_000_000L)) budget(total).run {
            assertTrue(lowSpec)
            assertFalse(donatesForwardCache)
            assertTrue(liveBytes(isMutedTile = false, isPressed = false) < 16 * mib)
            assertTrue(liveBytes(isMutedTile = true, isPressed = false) < liveBytes)
            for (isMutedTile in listOf(false, true)) {
                assertEquals(liveBytes(isMutedTile, isPressed = false), liveBytes(isMutedTile, isPressed = true))
            }
            assertEquals(demuxerMaxBytes, trimDemuxerBytes)
        }
    }

    @Test
    fun `an ordinary channel still gets its full ten seconds on every box`() {
        for (total in listOf(980_000_000L, 1_480_000_000L)) {
            val seconds = budget(total).liveBytes * 8L / 8_000_000
            assertTrue("8 Mbit/s: $seconds s", seconds >= 10)
        }
    }
}
