package tv.own.owntv.core.metadata

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.catalog.ProviderCatalogMetadataParser
import java.io.File
import kotlin.random.Random

/** The title parsers give what their regular expressions gave, for titles put together from every piece a pattern looks at. */
class TitleParsersTest {

    private val pieces = (
        "EN FR DE en Fr SK UK US LAT SUB DUB MULTI VIP OSN OSN+ 4K-OSN+ AR-ST AR-EG FR-FHD X-MEN MAD MAX PREFIXTOOLONG A B AB-CD-EF-GH " +
            "8K 4K UHD 2160p 3840P FHD 1080p HD 720p SD hd 4k HEVC H.265 h265 x264 X265 HDR HDR10 HDR10+ hdr1 HDR1+ HDR10+A DV DoVi " +
            "DOLBY Dolby VISION vision ATMOS Atmos DolbyVision DOLBYATMOS DD DDP DDP5.1 DD+ AC3 AC-3 EAC3 5.1 7.1 5_1 7_0 2.0 2.1 5.0 5 1 2 0 7 " +
            "multi-sub Multi sub MultiSub dual-audio Dual Audio REMUX WEB-DL webdl web dl WEBRip BluRay BDRip DVDRip HDRip IMAX Extended UNCUT " +
            "Remastered VOSTFR vost VF Subbed dubbed DUBLADO Legendado castellano TrueFrench HDLight 10bit 8bit 60fps 50fps AAC DTS HDTC HDCAM CamRip " +
            "CAM TS HDTS TC PRE-DVD PREDVD Cam S05 s1 S123 S02E04 S01E12345 Season season 3 Saison Temporada Staffel E04 ep episode x 12 x3 1 20 " +
            "1999 2021 (2021) [1999] (2020 2049) 19999 20a1 2012 1917 (HD) [MULTI] {1080p} (a (b) c) ( ) [ ] { } Boss2 Apollos11 Ocean's 8 Se7en Spider-Man " +
            "Movie The Name été Pokémon ポケモン سونیای سرخ Красная ٢٠ 20٢١ 19٩٩ S٣ 𝟏𝟗 𝟒K 🇫🇷 🇬 🎬 ſD 4\u212A \u212AO e\u0301 ᴴᴰ _ __ . .. ' & ! ,"
        ).split(' ') +
        // The JVM and ICU do not agree about an accent without a letter; the code follows ICU, as on a device.
        if (RegexTitles.onDevice) listOf("\u0301", "\u200F", "\u09BE", "\u0BBE", "\uFF9E") else emptyList()
    private val joints = listOf(" ", " ", " ", " ", " ", "", "  ", " - ", " – ", "—", " — ", "-", ": ", ":", "| ", "|", " | ", "_", ".", "\u00A0", "\u202F-\u202F", "\u3000", "\t", "\n", " [", "] ", " (", ") ")

    private fun compare(title: String) {
        val old = RegexTitles.Catalog.parse(title, null)
        val new = ProviderCatalogMetadataParser.parse(title, null)
        val shown = title.map { if (it.code in 32..126) it.toString() else "\\u%04X".format(it.code) }.joinToString("")
        assertEquals(shown, old, new.run { RegexTitles.Parsed(canonicalTitle, titleSignature, parsedYear, language, qualityRank, capabilities) })
        assertEquals(shown, RegexTitles.Normalizer.normalize(title), TitleNormalizer.normalize(title))
    }

    @Test
    fun `titles put together at random read the same`() {
        val random = Random(20270102)
        repeat((System.getenv("OWNTV_TITLES") ?: "60000").toInt()) {
            compare(buildString {
                if (random.nextInt(8) == 0) append(joints.random(random))
                repeat(1 + random.nextInt(7)) { append(pieces.random(random)); append(joints.random(random)) }
                if (random.nextBoolean()) append(pieces.random(random))
            })
        }
    }

    @Test
    fun `every piece reads the same next to every other`() {
        for (a in pieces) for (b in pieces) { compare("$a $b"); compare("Film $a$b") }
    }

    @Test
    fun `a vowel mark without its letter belongs to the character before it`() {
        // Bengali and Tamil halves of a vowel, a halfwidth kana mark: to ICU there is no word boundary in front of them or behind.
        for (mark in listOf("\u09BE", "\u0BBE", "\uFF9E", "\uD834\uDD65")) {
            assertEquals(false, TitleScan.isBoundary("a$mark", 1))
            assertEquals(true, TitleScan.isBoundary(" ${mark}HD", 1 + mark.length))
            assertEquals(true, TitleScan.isBoundary("a$mark HD", 1 + mark.length))
        }
        // One that stands by itself, as an ordinary letter.
        assertEquals(false, TitleScan.isBoundary(" \u093EHD", 2))
    }

    /** OWNTV_TITLE_LIST=<file with one title on each line> compares a real catalogue. */
    @Test
    fun `the titles of a catalogue read the same`() {
        System.getenv("OWNTV_TITLE_LIST")?.let(::File)?.forEachLine(action = ::compare)
    }
}
