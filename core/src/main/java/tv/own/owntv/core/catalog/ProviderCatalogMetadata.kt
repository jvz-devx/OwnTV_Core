package tv.own.owntv.core.catalog

import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.metadata.TitleNormalizer
import tv.own.owntv.core.metadata.TitleScan
import tv.own.owntv.core.metadata.WordList

/** Search/display metadata derived once from the provider's untouched raw title. */
data class ProviderCatalogMetadata(
    val canonicalTitle: String,
    val titleSignature: String,
    val parsedYear: Int?,
    val language: String?,
    val qualityRank: Int,
    val capabilities: String?,
)

/**
 * Runs once for every film and series a sync writes — 230,000 titles for one large playlist — so it
 * reads the characters itself. On a TV every regex call is a trip into ICU through JNI, and a dozen of
 * them for each title were a third of a film sync.
 */
object ProviderCatalogMetadataParser {
    fun parse(rawName: String, providerYear: Int?): ProviderCatalogMetadata {
        val normalized = TitleNormalizer.normalize(cleanForTitle(rawName))
        return ProviderCatalogMetadata(
            canonicalTitle = normalized.query,
            titleSignature = normalized.query.filter(Char::isLetterOrDigit).lowercase()
                .ifBlank { "__unmatchable_${rawName.hashCode().toUInt().toString(16)}" },
            parsedYear = providerYear ?: normalized.year,
            language = extractLanguage(rawName),
            qualityRank = extractQualityRank(rawName),
            capabilities = extractCapabilities(rawName),
        )
    }

    private fun cleanForTitle(raw: String): String {
        var s = TitleScan.replace(raw, " ", ::bracketedLanguageAt)
        val leading = leadingLanguageEnd(s)
        if (leading > 0) s = s.substring(leading)
        val trailing = trailingLanguageStart(s)
        if (trailing >= 0) s = s.substring(0, trailing)
        s = TitleScan.replace(s, " ", RESOLUTIONS::matchAt)
        s = TitleScan.replace(s, " ", ::hdr10PlusAt)
        s = TitleScan.replace(s, " ", ::pictureAt)
        return TitleScan.replace(s, " ", ::soundAt)
    }

    // --- Language: "|EN|", "[fr]", "EN - Title", "Title EN" ---

    private fun extractLanguage(raw: String): String? {
        for (i in raw.indices) if (bracketedLanguageAt(raw, i) > 0) return languageFrom(raw, TitleScan.skipSpaces(raw, i + 1))
        if (leadingLanguageEnd(raw) > 0) return languageFrom(raw, TitleScan.skipSpaces(raw, 0))
        val trailing = trailingLanguageStart(raw)
        return if (trailing < 0) null else languageFrom(raw, trailing + 1)
    }

    private fun languageFrom(s: String, at: Int): String = s.substring(at, at + 2).uppercase()

    /** A language code in any case between brackets or pipes. */
    private fun bracketedLanguageAt(s: String, i: Int): Int {
        val open = s[i]
        if (open != '|' && open != '[' && open != '(' && open != '{') return -1
        val code = TitleScan.skipSpaces(s, i + 1)
        if (code + 2 >= s.length || !isLanguage(TitleScan.fold(s[code]), TitleScan.fold(s[code + 1]))) return -1
        val end = TitleScan.skipSpaces(s, code + 2)
        return if (end < s.length && (s[end] == '|' || s[end] == ']' || s[end] == ')' || s[end] == '}')) end + 1 else -1
    }

    /** Where an upper-case code at the start ends, when a separator follows it. */
    private fun leadingLanguageEnd(s: String): Int {
        val code = TitleScan.skipSpaces(s, 0)
        if (code + 2 >= s.length || !isLanguage(s[code], s[code + 1])) return -1
        val next = TitleScan.skipSpaces(s, code + 2)
        return if (next < s.length && (s[next] == '|' || s[next] == ':' || s[next] == '_' || s[next] == '-')) code + 2 else -1
    }

    /** Where the space before an upper-case code at the very end stands. */
    private fun trailingLanguageStart(s: String): Int {
        val end = TitleScan.spacesBefore(s, s.length)
        return if (end >= 3 && isLanguage(s[end - 2], s[end - 1]) && TitleScan.isSpace(s[end - 3])) end - 3 else -1
    }

    private fun isLanguage(a: Char, b: Char) = a in 'A'..'Z' && b in 'A'..'Z' && LANGUAGES[(a - 'A') * 26 + (b - 'A')]

    private val LANGUAGES = BooleanArray(26 * 26).also { table ->
        "DE|EN|FR|ES|PT|AR|NL|PL|TR|RU|BG|ZH|HR|CS|DA|ET|FI|EL|HE|HI|HU|ID|JA|KO|LV|LT|MS|NO|FA|RO|SR|SK|SL|SV|TH|UK|VI"
            .split('|').forEach { table[(it[0] - 'A') * 26 + (it[1] - 'A')] = true }
    }

    // --- Resolution ---

    private val RESOLUTIONS = WordList("8K|4K|UHD|2160P|3840P|FHD|1080P|HD|720P|SD")

    private fun extractQualityRank(raw: String): Int {
        var best = 0
        for (i in raw.indices) {
            val rank = when (RESOLUTIONS.at(raw, i)) {
                null -> continue
                "8K" -> 5
                "4K", "UHD", "2160P", "3840P" -> 4
                "FHD", "1080P" -> 3
                "HD", "720P" -> 2
                else -> 1
            }
            if (rank > best) best = rank
        }
        return best
    }

    // --- Picture and sound. The best picture format and the best sound format are listed. ---

    private fun extractCapabilities(raw: String): String? {
        var picture = 0
        var sound = 0
        for (i in raw.indices) {
            val c = TitleScan.fold(raw[i])
            if (c != 'D' && c != 'H' && c != 'A' && c != '7' && c != '5' && c != '2') continue
            if (!TitleScan.isBoundary(raw, i)) continue
            picture = maxOf(picture, pictureRank(raw, i))
            sound = maxOf(sound, soundRank(raw, i))
        }
        return when {
            picture == 0 && sound == 0 -> null
            sound == 0 -> PICTURES[picture]
            picture == 0 -> SOUNDS[sound]
            else -> PICTURES[picture] + " • " + SOUNDS[sound]
        }
    }

    private val PICTURES = arrayOf("", "HDR", "HDR10", "HDR10+", "Dolby Vision")
    private val HDR = WordList("HDR10+|HDR10|HDR")
    private val DOLBY_VISION_SHORT = WordList("DOVI|DV")
    private val SOUNDS = arrayOf("", "2.0 Audio", "5.1 Audio", "7.1 Audio", "Dolby Atmos")

    private fun pictureRank(s: String, i: Int): Int = when {
        dolbyVisionEnd(s, i) > 0 -> 4
        hdr10PlusAt(s, i) > 0 -> 3
        else -> when (HDR.at(s, i)) {
            null -> 0
            "HDR" -> 1
            else -> 2
        }
    }

    private fun soundRank(s: String, i: Int): Int {
        if (atmosEnd(s, i) > 0) return 4
        val channels = if (s[i] in '0'..'9') i else channelsAfterCodec(s, i)
        if (channels < 0 || channelsEnd(s, channels) < 0) return 0
        return when {
            s[channels] == '7' && s[channels + 2] == '1' -> 3
            s[channels] == '5' && s[channels + 2] == '1' -> 2
            s[channels] == '2' && s[channels + 2] == '0' -> 1
            else -> 0
        }
    }

    /** "HDR10+" when no letter or digit follows the plus. */
    private fun hdr10PlusAt(s: String, i: Int): Int = when {
        !TitleScan.hasAt(s, i, "HDR10+") || !TitleScan.isBoundary(s, i) -> -1
        i + 6 < s.length && TitleScan.isWord(s.codePointAt(i + 6)) -> -1
        else -> i + 6
    }

    /** Any picture format. "HDR10+" keeps its plus here unless a letter or digit follows it. */
    private fun pictureAt(s: String, i: Int): Int {
        val c = TitleScan.fold(s[i])
        if (c != 'D' && c != 'H' || !TitleScan.isBoundary(s, i)) return -1
        return if (c == 'D') dolbyVisionEnd(s, i) else HDR.matchAt(s, i)
    }

    /** Any sound format. */
    private fun soundAt(s: String, i: Int): Int {
        val c = TitleScan.fold(s[i])
        if (c != 'D' && c != 'A' && c != '7' && c != '5' && c != '2' || !TitleScan.isBoundary(s, i)) return -1
        if (c == '7' || c == '5' || c == '2') return channelsEnd(s, i)
        val atmos = atmosEnd(s, i)
        if (atmos > 0) return atmos
        val channels = channelsAfterCodec(s, i)
        // After a codec only surround sound counts: "DD 2.0" keeps its "DD".
        return if (channels < 0 || s[channels + 2] != '1') -1 else channelsEnd(s, channels)
    }

    // The functions below expect a word to begin at [i].

    private fun wordEnd(s: String, i: Int, word: String): Int =
        if (TitleScan.hasAt(s, i, word) && TitleScan.isBoundary(s, i + word.length)) i + word.length else -1

    private fun dolbyVisionEnd(s: String, i: Int): Int = when {
        TitleScan.hasAt(s, i, "DOLBY") -> wordEnd(s, TitleScan.skipSpaces(s, i + 5), "VISION")
        else -> DOLBY_VISION_SHORT.matchAt(s, i)
    }

    private fun atmosEnd(s: String, i: Int): Int =
        wordEnd(s, if (TitleScan.hasAt(s, i, "DOLBY")) TitleScan.skipSpaces(s, i + 5) else i, "ATMOS")

    /** Where the channel count after "DD", "DDP", "AC3" or "AC-3" begins: a 7 or 5, and only a 5 after AC3. */
    private fun channelsAfterCodec(s: String, i: Int): Int {
        val end = when {
            TitleScan.hasAt(s, i, "DDP") -> i + 3
            TitleScan.hasAt(s, i, "DD") -> i + 2
            TitleScan.hasAt(s, i, "AC3") -> i + 3
            TitleScan.hasAt(s, i, "AC-3") -> i + 4
            else -> return -1
        }
        val at = TitleScan.skipSpaces(s, end)
        if (at + 2 >= s.length) return -1
        return if (s[at] == '5' || s[at] == '7' && TitleScan.fold(s[i]) == 'D') at else -1
    }

    /** The end of "7.1", "5_1", "2 0" and the like, on its own. */
    private fun channelsEnd(s: String, i: Int): Int {
        if (i + 2 >= s.length || s[i + 1] != '.' && s[i + 1] != '_' && s[i + 1] != ' ') return -1
        val known = s[i + 2] == '0' || s[i + 2] == '1' && s[i] != '2'
        return if (known && TitleScan.isBoundary(s, i + 3)) i + 3 else -1
    }
}

fun MovieEntity.withProviderCatalogMetadata(): MovieEntity {
    val parsed = ProviderCatalogMetadataParser.parse(name, year)
    return copy(
        canonicalTitle = parsed.canonicalTitle,
        titleSignature = parsed.titleSignature,
        parsedYear = parsed.parsedYear,
        providerLanguage = parsed.language,
        qualityRank = parsed.qualityRank,
        advertisedCapabilities = parsed.capabilities,
    )
}

fun SeriesEntity.withProviderCatalogMetadata(): SeriesEntity {
    val parsed = ProviderCatalogMetadataParser.parse(name, year)
    return copy(
        canonicalTitle = parsed.canonicalTitle,
        titleSignature = parsed.titleSignature,
        parsedYear = parsed.parsedYear,
        providerLanguage = parsed.language,
        qualityRank = parsed.qualityRank,
        advertisedCapabilities = parsed.capabilities,
    )
}
