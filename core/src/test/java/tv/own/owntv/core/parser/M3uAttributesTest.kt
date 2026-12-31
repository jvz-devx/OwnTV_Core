package tv.own.owntv.core.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/**
 * The attributes of an `#EXTINF` line, against the map of all of them that the parser used to build for every
 * line. The lines are put together at random from what playlists get wrong: keys twice, blank values, other
 * keys around the known ones, quotes that never close.
 */
class M3uAttributesTest {

    private val keys = listOf(
        "tvg-id", "tvg-name", "tvg-logo", "tvg-chno", "group-title", "type", "tvg-type", "catchup", "catchup-type", "catchup-source",
        "catchup-days", "catchup-correction", "timeshift", "TVG-ID", "xtype", "tvg_id", "tvg-", "", "ä-type", "tvg-idx",
    )
    private val values = listOf("", " ", "a", "7", " 7 ", "a,b", "x=y", "movie", "live", "Группа", "http://example.invalid/?a=b&c", "-1.5")

    private fun attributes(line: String): Map<String, String> {
        val map = HashMap<String, String>()
        var eq = line.indexOf("=\"")
        while (eq >= 0) {
            val valueEnd = line.indexOf('"', eq + 2)
            if (valueEnd < 0) break
            var keyStart = eq
            while (keyStart > 0 && (line[keyStart - 1].isLetterOrDigit() || line[keyStart - 1] in "-_")) keyStart--
            if (keyStart < eq) map[line.substring(keyStart, eq)] = line.substring(eq + 2, valueEnd)
            eq = line.indexOf("=\"", valueEnd + 1)
        }
        return map.filterValues { it.isNotBlank() }
    }

    @Test
    fun `each entry has the attributes of its own line`() = runBlocking {
        val random = Random(5)
        fun <T> List<T>.any() = get(random.nextInt(size))
        val lines = List(20_000) {
            (0..random.nextInt(9)).joinToString("", prefix = "#EXTINF:-1", postfix = ",Name $it") {
                listOf(" ", " ", " ", "", ";", " =").any() + keys.any() + "=\"" + values.any() + (if (random.nextInt(60) == 0) "" else "\"")
            }
        }
        val entries = ArrayList<M3uEntry>()
        M3uParser().parse(lines.joinToString("\n", prefix = "#EXTM3U\n") { "$it\nhttp://example.invalid/1" }.byteInputStream()) { entries += it }

        assertEquals(lines.size, entries.size)
        for ((line, entry) in lines.zip(entries)) {
            val attrs = attributes(line)
            val catchup = attrs["catchup"] ?: attrs["catchup-type"]
            val timeshift = attrs["timeshift"]?.toIntOrNull()?.takeIf { catchup == null && it > 0 }
            assertEquals(
                line,
                M3uEntry(
                    name = entry.name,
                    streamUrl = "http://example.invalid/1",
                    logo = attrs["tvg-logo"],
                    groupTitle = attrs["group-title"],
                    tvgId = attrs["tvg-id"],
                    tvgChno = attrs["tvg-chno"]?.toIntOrNull(),
                    type = attrs["type"],
                    tvgType = attrs["tvg-type"],
                    catchup = catchup ?: timeshift?.let { "shift" },
                    catchupSource = attrs["catchup-source"],
                    catchupDays = attrs["catchup-days"]?.toIntOrNull() ?: timeshift,
                    catchupCorrectionMin = attrs["catchup-correction"]?.trim()?.toDoubleOrNull()?.let { Math.round(it * 60).toInt() } ?: 0,
                ),
                entry,
            )
        }
    }
}
