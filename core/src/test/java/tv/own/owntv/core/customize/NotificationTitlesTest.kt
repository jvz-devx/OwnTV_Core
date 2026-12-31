package tv.own.owntv.core.customize

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTitlesTest {

    private var now = 5L
    private val locked = mutableSetOf<Long>()
    private val asked = mutableListOf<Long>()
    private val titles = NotificationTitles({ now }) { asked += it; it in locked }
    private val second = 1_000_000_000L

    @Test
    fun `the lock is asked once a minute, for each item on its own`() = runBlocking {
        repeat(12) {
            assertTrue(titles.mayShow(1))
            assertTrue(titles.mayShow(2))
            now += 5 * second
        }
        assertEquals(listOf(1L, 2L), asked)
        locked += 1
        assertFalse("a minute later the title is gone", titles.mayShow(1))
        assertTrue(titles.mayShow(2))
        assertEquals(listOf(1L, 2L, 1L, 2L), asked)
    }

    @Test
    fun `the same words are posted once, and again when the post failed`() {
        val posted = mutableListOf<List<Any?>>()
        fun say(vararg words: Any?, fails: Boolean = false) =
            titles.postIfNew(words.toList()) { if (fails) error("refused") else posted += words.toList() }
        say("Film", 1)
        say("Film", 1)
        say("Film", 2, fails = true)
        say("Film", 2)
        say(null, 2)
        assertEquals(listOf(listOf("Film", 1), listOf("Film", 2), listOf(null, 2)), posted)
    }

    @Test
    fun `the same words are posted again after a minute, for a post the system refused later`() {
        var posts = 0
        repeat(25) { // two minutes of a recording, which reports every five seconds
            titles.postIfNew(listOf("News")) { posts++ }
            now += 5 * second
        }
        assertEquals(3, posts)
    }
}
