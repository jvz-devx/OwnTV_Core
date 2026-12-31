package tv.own.owntv.core.player

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.dao.PlaybackQuirkDao
import tv.own.owntv.core.database.jvmTestDatabase

/** A tune asks for the pin of its own channel and does not read those of all the others. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EnginePinOfATuneTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val dao = db.playbackQuirkDao()

    private class WithoutTheLists(real: PlaybackQuirkDao) : PlaybackQuirkDao by real {
        override fun observePinned(pin: String, live: Boolean): Flow<List<String>> = error("reads every pinned channel")
    }

    private val store = ForceMpvStore(RuntimeEnvironment.getApplication(), WithoutTheLists(dao))

    @After
    fun close() = db.close()

    @Test
    fun `a tune reads the pin of its own channel only`() = runBlocking {
        dao.setEnginePin("1:LIVE:mpv", 1, "LIVE", ForceMpvStore.MPV)
        dao.setEnginePin("1:LIVE:exo", 1, "LIVE", ForceMpvStore.EXO)
        dao.setEnginePin("http://h/both", -1, "LIVE", ForceMpvStore.EXO)
        dao.setEnginePin("http://h/film", -1, "MOVIE", ForceMpvStore.MPV)
        dao.setAudioOnly("1:LIVE:radio", 1, "LIVE", true)

        assertEquals(true, store.pinFor("1:LIVE:mpv", "http://h/1"))
        assertEquals(false, store.pinFor("1:LIVE:exo", "http://h/2"))
        assertEquals("the stable key goes before the old address", true, store.pinFor("1:LIVE:mpv", "http://h/both"))
        assertEquals("a film's pin is not a channel's", null, store.pinFor(null, "http://h/film"))
        assertEquals("a remembered sound-only channel is not pinned", null, store.pinFor("1:LIVE:radio", "http://h/3"))
        assertEquals(null, store.pinFor("1:LIVE:none", "http://h/4"))

        // One statement for two keys and one for a channel that has only its address.
        val plans = driver.plans.filterKeys { "enginePin IS NOT NULL" in it }
        assertTrue("$plans", plans.isNotEmpty() && plans.values.all { plan -> plan.any { "contentKey=?" in it } && plan.none { it.startsWith("SCAN") } })
    }

    @Test
    fun `a pin under the old address still moves to the stable key`() = runBlocking {
        dao.setEnginePin("http://h/old", -1, "LIVE", ForceMpvStore.EXO)
        assertEquals(false, store.pinFor("7:LIVE:old", "http://h/old"))
        assertEquals(null, dao.get("http://h/old"))
        assertEquals("EXO" to 7L, dao.get("7:LIVE:old")?.let { it.enginePin to it.sourceId })
        assertEquals("and is found there", false, store.pinFor("7:LIVE:old", "http://h/elsewhere"))
    }
}
