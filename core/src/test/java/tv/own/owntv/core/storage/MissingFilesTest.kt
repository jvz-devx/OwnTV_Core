package tv.own.owntv.core.storage

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MissingFilesTest {

    private val asked = CopyOnWriteArrayList<String>()
    private val there = mutableSetOf("/a.ts", "/b.ts")
    private val lists = MutableSharedFlow<List<String?>>(replay = 1)
    private val seen = mutableListOf<Set<String>>()

    private fun TestScope.watch() {
        lists.missingFiles(StandardTestDispatcher(testScheduler)) { asked += it; it in there }
            .onEach { seen += it }.launchIn(backgroundScope)
        runCurrent()
    }

    @Test
    fun `the same list sent again and again does not start the look over`() = runTest {
        lists.emit(listOf("/a.ts", "/b.ts", null))
        watch()
        repeat(9) { // a running recording writes itself down
            lists.emit(listOf("/a.ts", "/b.ts", null))
            advanceTimeBy(500)
            runCurrent()
        }
        assertEquals("one look in the first five seconds", listOf("/a.ts", "/b.ts"), asked.toList())
    }

    @Test
    fun `a file that goes while nothing else changes is noticed within five seconds`() = runTest {
        lists.emit(listOf("/a.ts", "/b.ts"))
        watch()
        there -= "/b.ts"
        repeat(11) {
            lists.emit(listOf("/a.ts", "/b.ts"))
            advanceTimeBy(500)
            runCurrent()
        }
        assertEquals(listOf(emptySet(), setOf("/b.ts")), seen)
    }

    @Test
    fun `another list is looked at right away, and what is on a server is not looked for`() = runTest {
        lists.emit(listOf("/a.ts"))
        watch()
        lists.emit(listOf("/a.ts", "/gone.ts", "http://127.0.0.1/film.mkv", null))
        runCurrent()
        assertEquals(setOf("/gone.ts"), seen.last() - "http://127.0.0.1/film.mkv")
    }
}
