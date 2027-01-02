package tv.own.owntv.core.database

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.entity.programmeContentHash
import tv.own.owntv.core.parser.EpgDetails
import java.util.Objects

/** The hash is stored with every programme: another answer would write the whole guide again on the next sync. */
class ProgrammeContentHashTest {
    @Test
    fun `it is Objects hash of the fields`() {
        val texts = listOf(null, "", "News", "Größe — 日本")
        for (text in texts) for (number in listOf(null, 0, 1984, -1)) for (stop in listOf(0L, 1_767_225_600_000L, Long.MAX_VALUE)) {
            assertEquals(
                Objects.hash("Title", text, stop, text, number, "FSK 12", number, text),
                programmeContentHash("Title".hashCode(), text.hashCode(), stop, EpgDetails(text, number, "FSK 12", number, text)),
            )
        }
    }
}
