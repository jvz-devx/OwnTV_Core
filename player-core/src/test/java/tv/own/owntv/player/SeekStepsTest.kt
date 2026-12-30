package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeekStepsTest {

    private val seeks = ArrayList<Long>()
    private val hour = 3_600_000L

    private fun TestScope.steps() = SeekSteps(backgroundScope) { seeks += it }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `one press seeks at once`() = runTest {
        val steps = steps()
        steps.step(10_000, 60_000, hour)
        assertEquals(listOf(70_000L), seeks)
        assertFalse(steps.arrived())
        assertEquals(SeekSteps.NONE, steps.target)
        pass(1_000)
        assertEquals(1, seeks.size)
    }

    @Test
    fun `twenty quick steps add up, in at most three seeks`() = runTest {
        val steps = steps()
        repeat(20) { n ->
            steps.step(10_000, 60_000, hour)
            assertEquals("shown at once", 60_000L + 10_000 * (n + 1), steps.target)
            pass(50)
            if (n == 12) steps.arrived() // the player needs 600 ms for a seek
        }
        pass(1_000)
        assertEquals(260_000L, seeks.last())
        assertTrue(seeks.toString(), seeks.size <= 3)
        assertFalse(steps.arrived())
        assertEquals(3, seeks.size)
    }

    @Test
    fun `a player that does not arrive gets the last target once the key is let go`() = runTest {
        val steps = steps()
        repeat(20) {
            steps.step(-10_000, 600_000, hour)
            pass(50)
        }
        assertEquals(1, seeks.size)
        pass(250)
        assertEquals(listOf(590_000L, 400_000L), seeks)
        assertEquals(400_000L, steps.target)
    }

    @Test
    fun `steps stay inside the film`() = runTest {
        val steps = steps()
        repeat(3) { steps.step(-10_000, 15_000, hour) }
        assertEquals(0L, steps.target)
        steps.step(10_000, 15_000, hour)
        assertEquals("counted from the start, not from before it", 10_000L, steps.target)
        steps.clear()
        repeat(3) { steps.step(10_000, hour - 5_000, hour) }
        assertEquals(hour, steps.target)
        steps.clear()
        steps.step(10_000, hour - 5_000, 0)
        assertEquals("the length is not known", hour + 5_000, steps.target)
    }

    @Test
    fun `there and back again needs no second seek`() = runTest {
        val steps = steps()
        steps.step(10_000, 60_000, hour)
        steps.step(10_000, 60_000, hour)
        steps.step(-10_000, 60_000, hour)
        pass(300)
        assertEquals(listOf(70_000L), seeks)
        assertFalse(steps.arrived())
    }

    @Test
    fun `nothing is sent after a jump or another film`() = runTest {
        val steps = steps()
        repeat(2) { steps.step(10_000, 60_000, hour) }
        steps.clear()
        pass(1_000)
        assertEquals(1, seeks.size)
        assertFalse(steps.arrived())
    }
}
