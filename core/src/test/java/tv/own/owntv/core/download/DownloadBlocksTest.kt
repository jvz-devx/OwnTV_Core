package tv.own.owntv.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.player.BoxMemory

class DownloadBlocksTest {

    @Test
    fun `only a box under two gigabytes gets fewer connections, a television only fewer waiting pieces`() {
        assertEquals(BlockRoom.LITTLE, BlockRoom.ofLowSpec(BoxMemory.of(1_000_000_000, lowRamDevice = false)))
        assertEquals(BlockRoom.LITTLE, BlockRoom.ofLowSpec(BoxMemory.of(1_950_000_000, lowRamDevice = true)))
        val television = BlockRoom.ofLowSpec(BoxMemory.of(1_950_000_000, lowRamDevice = false))
        assertEquals(BlockRoom.LESS, television)
        assertEquals(8, television.connections)
        assertEquals("40 MB", 10, television.blocks(8))
        assertEquals("24 MB", 6, BlockRoom.LITTLE.blocks(BlockRoom.LITTLE.connections))
        assertEquals("68 MB, as before", 17, BlockRoom.PLENTY.blocks(8))
        for (room in BlockRoom.entries) assertEquals("one connection", 3, room.blocks(1))
    }

    @Test
    fun `an array is used again once its piece is written`() {
        val blocks = DownloadBlocks(from = 0, total = 1_000, blockBytes = 10)
        var at = 0L
        while (at < 1_000) {
            val block = blocks.take(limit = 3)!!
            blocks.loaded(block)
            assertSame(block, blocks.next(at))
            at += block.length
            blocks.written(block)
        }
        assertEquals(1, blocks.made)
        assertFalse(blocks.moreToFetch)
        assertNull(blocks.take(limit = 3))
    }

    @Test
    fun `the last piece is as long as what is left`() {
        val blocks = DownloadBlocks(from = 5, total = 28, blockBytes = 10)
        assertEquals(listOf(5L to 10, 15L to 10, 25L to 3), List(3) { blocks.take(limit = 9)!!.let { it.start to it.length } })
        assertFalse(blocks.moreToFetch)
    }

    @Test
    fun `no more pieces than allowed, those still coming in counted too`() {
        val blocks = DownloadBlocks(from = 0, total = 1_000, blockBytes = 10)
        val first = blocks.take(limit = 2)!!
        val second = blocks.take(limit = 2)!!
        blocks.loaded(second)
        assertNull(blocks.take(limit = 2))
        assertTrue(blocks.moreToFetch)
        blocks.loaded(first)
        blocks.written(blocks.next(0)!!)
        assertNotNull(blocks.take(limit = 2))
    }

    @Test
    fun `a piece that failed is fetched again, before all others and also when memory is full`() {
        val blocks = DownloadBlocks(from = 0, total = 1_000, blockBytes = 10)
        val front = blocks.take(limit = 2)!!
        blocks.loaded(blocks.take(limit = 2)!!)
        blocks.failed(front)
        blocks.loaded(blocks.take(limit = 1)!!.also { assertEquals(0L, it.start) })
        assertSame("its array came back", front.bytes, blocks.next(0)!!.bytes)
        assertEquals(2, blocks.made)
    }
}
