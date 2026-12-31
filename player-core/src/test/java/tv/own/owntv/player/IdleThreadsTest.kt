package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A thread that has nothing to do goes, and nothing that was asked of it is lost or out of order. */
class IdleThreadsTest {

    private fun gone(thread: Thread): Boolean {
        thread.join(20_000)
        return !thread.isAlive
    }

    @Test
    fun `tasks run in order on one thread that goes when idle and comes back`() {
        val worker = oneThread("idle-test", idleMs = 1_000)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val threads = Collections.synchronizedSet(mutableSetOf<Thread>())
        repeat(50) { i -> worker.execute { threads += Thread.currentThread(); order += i } }
        val first = worker.submit(Callable { Thread.currentThread() }).get(5, TimeUnit.SECONDS)
        assertEquals((0 until 50).toList(), order.toList())
        assertEquals(setOf(first), threads.toSet())
        assertTrue("the idle thread stayed", gone(first))

        val second = worker.submit(Callable { Thread.currentThread() }).get(5, TimeUnit.SECONDS)
        assertNotSame(first, second)
        assertEquals("idle-test", second.name)
        assertTrue(second.isDaemon)
    }

    @Test
    fun `a timer keeps its thread for work that is due later than the idle time`() {
        // Long enough that a busy build machine does not let the thread go before the task is planned.
        val timer = oneTimer("idle-test", idleMs = 1_000)
        val starter = timer.submit(Callable { Thread.currentThread() }).get(5, TimeUnit.SECONDS)
        val ran = CountDownLatch(1)
        var on: Thread? = null
        timer.schedule({ on = Thread.currentThread(); ran.countDown() }, 2_000, TimeUnit.MILLISECONDS)
        assertTrue("the task did not run", ran.await(20, TimeUnit.SECONDS))
        assertSame(starter, on)
        assertTrue("the idle thread stayed", gone(starter))
    }

    @Test
    fun `a cancelled task is let go at once`() {
        val timer = oneTimer("idle-test", idleMs = 50)
        val task = timer.schedule({}, 1, TimeUnit.HOURS)
        assertEquals(1, timer.queue.size)
        task.cancel(false)
        assertEquals(0, timer.queue.size)
    }
}
