package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PaceTest {
    private val pace = Pace(500)
    private fun due(vararg times: Long) = times.filter(pace::due)

    @Test
    fun `the first is at once, the others at least that far apart`() {
        assertEquals(listOf(1_000L, 1_500L, 2_300L), due(1_000, 1_001, 1_499, 1_500, 1_999, 2_300, 2_799))
    }

    @Test
    fun `a clock that was set back does not hold it up`() {
        assertEquals(listOf(9_000L, 100L, 600L), due(9_000, 100, 200, 600))
    }
}
