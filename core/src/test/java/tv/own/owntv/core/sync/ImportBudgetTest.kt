package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.player.BoxMemory

class ImportBudgetTest {

    @Test
    fun `a television of 2 GB and more imports as it always did`() {
        for (box in listOf(BoxMemory.TV, BoxMemory.ROOMY)) {
            assertEquals(ImportBudget(BulkInsertHelper.CHUNK_FRESH, BulkInsertHelper.CHUNK, phases = 3), ImportBudget.of(box))
        }
    }

    @Test
    fun `the less memory, the fewer rows are held`() {
        fun rows(box: BoxMemory) = ImportBudget.of(box).run { listOf(freshChunk, chunk).map { it * phases } }
        for ((weaker, stronger) in BoxMemory.entries.zipWithNext()) {
            assertTrue("$weaker", rows(weaker).zip(rows(stronger)).all { (a, b) -> a <= b })
        }
        assertEquals(listOf(2_500, 1_500), rows(BoxMemory.TINY))
    }
}
