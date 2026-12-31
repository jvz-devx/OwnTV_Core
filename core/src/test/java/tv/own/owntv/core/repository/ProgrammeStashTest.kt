package tv.own.owntv.core.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.io.File
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProgrammeStashTest {

    @get:Rule val folder = TemporaryFolder()

    private val texts = listOf("", "News", "Größe — 日本 \uD83D\uDCFA", "half a pair \uD83D", "nul \u0000 inside", "x".repeat(70_000), "Ü\uD83D\uDCFA".repeat(40_000))

    private fun programmes(count: Int, byTime: Boolean): List<EpgProgrammeEntity> {
        val random = Random(4)
        fun text() = texts[if (random.nextInt(50) == 0) random.nextInt(texts.size) else random.nextInt(4)]
        return List(count) { i ->
            EpgProgrammeEntity(
                sourceId = -1L - random.nextInt(2),
                epgChannelId = "c${if (byTime) i % 17 else i / 97}",
                startMs = i * 60_000L,
                stopMs = if (random.nextInt(30) == 0) Long.MAX_VALUE else i * 60_000L + random.nextInt(99),
                title = text(),
                description = if (random.nextInt(3) == 0) null else text(),
                categories = if (random.nextBoolean()) null else text(),
                year = if (random.nextBoolean()) null else random.nextInt(),
                rating = if (random.nextBoolean()) null else text(),
                lengthMin = if (random.nextBoolean()) null else random.nextInt(),
                episode = if (random.nextBoolean()) null else text(),
            )
        }
    }

    private fun assertKept(rows: List<EpgProgrammeEntity>, dir: File, limit: Int) = ProgrammeStash(dir, limit).use { stash ->
        rows.forEach(stash::add)
        // The channels come in the order of the plain map this replaced: it decides the ids of the rows.
        val plain = HashMap<String, MutableList<EpgProgrammeEntity>>()
        rows.forEach { plain.getOrPut(it.epgChannelId) { ArrayList() }.add(it) }
        assertEquals(plain.keys.toList(), stash.channels.toList())
        for ((channel, own) in plain) assertEquals(own, stash.rows(channel))
    }

    @Test
    fun `programmes come back as they were, from memory and from the file`() {
        for (byTime in listOf(false, true)) for (limit in listOf(1, 7, 100, 5_000)) assertKept(programmes(2_000, byTime), folder.root, limit)
        assertTrue("no file is left behind", folder.root.list()!!.isEmpty())
    }

    @Test
    fun `without room for a file they stay in memory`() = assertKept(programmes(500, byTime = true), File(folder.root, "missing"), limit = 50)
}
