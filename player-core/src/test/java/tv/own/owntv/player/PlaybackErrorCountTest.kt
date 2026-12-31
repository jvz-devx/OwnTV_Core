package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The number the Library shows is the length of the error log, without reading the log for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackErrorCountTest {
    private val app = RuntimeEnvironment.getApplication()
    private val file = File(app.filesDir, "playback_errors.json")

    private fun fail(times: Int) = repeat(times) {
        PlaybackErrorLog.event(app, "mpv", live = true, reason = PlayerFailureReason.NETWORK)
    }

    private fun assertCount(expected: Int) {
        assertEquals(expected, PlaybackErrorLog.count(app))
        assertEquals(expected, PlaybackErrorLog.read(app).size)
    }

    @Before fun empty() = PlaybackErrorLog.clear(app)

    @Test
    fun `the number follows the log`() {
        assertCount(0)
        fail(1)
        assertCount(1)
        fail(25)
        assertCount(25)
        PlaybackErrorLog.clear(app)
        assertCount(0)
    }

    @Test
    fun `a log from before the start is read once`() {
        file.writeText("""[{"engine":"mpv"},{"engine":"mpv"}]""")
        assertCount(2)
        file.delete()
        assertEquals(2, PlaybackErrorLog.count(app))
    }

    @Test
    fun `a damaged log counts as empty until the next failure`() {
        file.writeText("[{")
        assertCount(0)
        fail(1)
        assertCount(1)
    }
}
