package tv.own.owntv.core.metadata

/**
 * The title parsers as they were when regular expressions did the work, kept to compare the present
 * ones with. The patterns know all of Unicode here, as they do on a device; the JVM's own default is ASCII.
 */
internal object RegexTitles {
    data class Parsed(val canonicalTitle: String, val titleSignature: String, val parsedYear: Int?, val language: String?, val qualityRank: Int, val capabilities: String?)

    val onDevice = System.getProperty("java.vm.name") == "Dalvik"

    private fun device(pattern: String) = Regex(if (onDevice) pattern else "(?U)" + pattern.replace("(?i)", "(?iu)"))

    object Normalizer {


        // Leading provider/language tag ending in a pipe or colon, e.g. "EN|", "4K|", "AR:", "VIP:",
        // or hyphenated compound tags like "AR-ST:", "AR-EG:", "4K-AR:" (see [stripPipeTag]).
        // Applied repeatedly to peel stacked tags ("EN| 4K| Movie" → "Movie").
        private val PIPE_TAG = device("""^\s*([A-Z0-9+]{1,8}(?:-[A-Z0-9+]{1,8}){0,2})\s*[|:]\s*""")

        // Upper-case words a compound tag is made of besides two-letter codes and anything with a digit.
        private val TAG_WORDS = "HD SD FHD UHD HEVC VIP MULTI SUB DUB LAT".split(' ').toSet()

        // Leading provider/quality prefix that ends at a " - " separator, e.g. "4K-OSN+ - Title",
        // "VIP - 4K - Title", "OSN - Title". The captured prefix is all uppercase/digits/+/-, so a normal
        // Title-Case title ("Gangs of London", "Mission: Impossible") is never matched. To avoid eating a
        // genuinely upper-case multi-word title ("MAD MAX - Fury Road"), we only strip when the prefix looks
        // provider-ish: it contains a digit or '+', OR it is a single token (see [stripDashPrefix]).
        private val DASH_PREFIX = device("""^\s*([0-9A-Z][0-9A-Z+\-]*(?:\s+[0-9A-Z+\-]+)*)\s+[-–—]\s+""")

        // Bracketed / parenthesised tags: [HD], (MULTI-SUB), {1080p}. Years in parens are handled separately.
        private val BRACKET_TAG = device("""[\[{(][^\[\]{}()]*[\]})]""")

        // Standalone quality / release markers anywhere in the title.
        private val QUALITY_MARKER = device(
            "(?i)\\b(4k|uhd|fhd|hd|sd|hevc|h\\.?265|h\\.?264|x265|x264|hdr10?\\+?|dolby|atmos|" +
                "multi[- ]?sub|multisub|dual[- ]?audio|remux|web[- ]?dl|webrip|bluray|bdrip|dvdrip|hdrip|" +
                "imax|extended|uncut|remastered|vip|" +
                "vostfr|vost|vf|subbed|dubbed|dublado|legendado|castellano|truefrench|hdlight|" +
                // [257]\.1 needs the literal dot so "Area 51" / "Formula 51" are never touched.
                "10bit|8bit|60fps|50fps|aac|e?ac3|dts|ddp?|[257]\\.1|hdtc|hdcam|camrip)\\b"
        )

        // Trailing season/episode tail on a series name: "Breaking Bad S05", "Loki Season 2",
        // "Dark Staffel 1", "Casa Temporada 3 E04". The bare "s" form must sit directly against the
        // number (S05) so possessives ("Ocean's 8") and plural words are never eaten.
        private val SEASON_EPISODE_TAIL = device(
            "(?i)[\\s\\-–—:._]*(?:(?:season|saison|temporada|staffel)\\s*\\d{1,2}|s\\d{1,2})" +
                "(?:\\s*(?:e|ep|episode|x)\\s*\\d{1,4})?\\s*$"
        )

        // Trailing UPPERCASE language tag providers append ("Movie Name FR", "Show LAT").
        // Case-sensitive on purpose: a title-case word like "Fr"/"Sub" is never touched, and the risky
        // real-word codes (IT, US) are deliberately excluded.
        private val TRAILING_LANG_TAG = device("""\s+(?:FR|EN|DE|ES|PT|NL|PL|TR|AR|RU|LAT|SUB|DUB|MULTI)$""")

        // Trailing upper-case cinema-recording tag after a dash ("Tum Mere Ho - CAM", "Film - HDTS"): a bare
        // "CAM" is not a QUALITY_MARKER because it is a real word ("Cam", "Cam Girl"), so only the
        // dash-separated, upper-case form at the very end is treated as a tag.
        private val TRAILING_RELEASE_TAG = device("""\s+[-–—]\s+(?:CAM|TS|HDTS|TC|PRE-?DVD)$""")

        // A 4-digit year, optionally in parens/brackets: (2021), [1999], 2015.
        private val YEAR = device("""[\[(]?\b(19\d{2}|20\d{2})\b[\])]?""")

        // Trailing junk separators/flags left after stripping.
        private val EMOJI_FLAG = device("""[🇦-🇿]""")
        private val MULTI_SPACE = device("""\s{2,}""")
        private val EDGE_JUNK = device("""^[\s\-–—|:._]+|[\s\-–—|:._]+$""")

        fun normalize(raw: String): TitleNormalizer.Normalized {
            if (raw.isBlank()) return TitleNormalizer.Normalized("", null)
            // A no-break space is not `\s` to these patterns, and some panels put one after "FR -".
            var s = if (raw.indexOfAny(ODD_SPACES) < 0) raw else raw.map { if (it in ODD_SPACES) ' ' else it }.joinToString("")

            // 1. Extract a year (prefer the last 4-digit year — series often carry a leading channel number).
            val year = YEAR.findAll(s).mapNotNull { it.groupValues[1].toIntOrNull() }
                .lastOrNull()?.takeIf { it in 1900..2099 }

            // 2. Strip leading provider/language tags repeatedly: pipe/colon tags first ("EN| 4K| Movie"),
            //    then provider prefixes that end at a " - " separator ("4K-OSN+ - Gangs of London").
            var prev: String
            do { prev = s; s = stripPipeTag(s); s = stripDashPrefix(s) } while (s != prev)

            // 3. Remove bracketed tags, quality markers, flags, and any remaining year token.
            s = s.replace(BRACKET_TAG, " ")
                .replace(QUALITY_MARKER, " ")
                .replace(YEAR, " ")
                .replace(EMOJI_FLAG, " ")

            // 3b. Peel trailing season/episode tails and language tags (repeatedly — "Show S01 FR"),
            //     but never down to an empty query (a title that IS just "S01E01" stays as-is).
            val beforeTails = s
            do {
                prev = s
                s = stripReleaseTag(s.trimEnd().replace(SEASON_EPISODE_TAIL, "").replace(TRAILING_LANG_TAG, ""))
            } while (s != prev)
            if (s.isBlank()) s = beforeTails

            // 3c. A translation after a Latin-script title ("Red Sonja سونیای سرخ") is not part of the
            //     title TMDB knows, and sent along it matches nothing. A title with no Latin letter at all
            //     is left whole.
            s = stripTrailingOtherScript(s)

            // 4. Collapse separators/whitespace and trim edge junk.
            s = s.replace('_', ' ').replace('.', ' ')
                .replace(MULTI_SPACE, " ")
                .replace(EDGE_JUNK, "")
                .trim()

            return TitleNormalizer.Normalized(s, year)
        }

        /**
         * The release-tag pattern needs a dash, and most titles have none. This runs for every
         * title a sync writes (through the catalogue parser), and every regex call is a trip into ICU, so
         * the cheap scan decides first.
         */
        private fun stripReleaseTag(s: String): String =
            if (s.indexOfAny(DASHES) < 0) s else s.replace(TRAILING_RELEASE_TAG, "")

        private val DASHES = charArrayOf('-', '–', '—')

        /** Cuts what follows the last Latin-script word when that tail holds letters of another script. */
        private fun stripTrailingOtherScript(s: String): String {
            val last = s.indexOfLast { it.isLetter() && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }
            if (last < 0) return s
            var end = last + 1
            while (end < s.length && !s[end].isWhitespace()) end++
            val other = s.substring(end).indexOfFirst { it.isLetter() }
            return if (other < 0) s else s.substring(0, end + other).trimEnd()
        }

        private val ODD_SPACES = charArrayOf('\u00A0', '\u2007', '\u202F')

        /**
         * Strip one leading "TAG|" or "TAG:". A tag joined by hyphens ("AR-ST:", "4K-OSN+:") counts only
         * when every part looks like a tag — a two-letter code, a quality word, or something with a digit
         * or '+' — so an upper-case title such as "X-MEN: Apocalypse" keeps its name.
         */
        private fun stripPipeTag(s: String): String {
            val m = PIPE_TAG.find(s) ?: return s
            val parts = m.groupValues[1].split('-')
            val tag = parts.size == 1 || parts.all { part ->
                part.length == 2 || part in TAG_WORDS || part.any { it.isDigit() || it == '+' }
            }
            return if (tag) s.substring(m.value.length) else s
        }

        /**
         * Strip one leading "PROVIDER - " prefix when it looks provider-ish. Only strips if the matched prefix
         * contains a digit or '+' (e.g. "4K-OSN+", "1080P VIP") or is a single token (e.g. "OSN", "EN") — so a
         * genuine upper-case multi-word title like "MAD MAX - Fury Road" is preserved.
         */
        private fun stripDashPrefix(s: String): String {
            val m = DASH_PREFIX.find(s) ?: return s
            val prefix = m.groupValues[1].trim()
            val provider = prefix.any { it.isDigit() || it == '+' } || !prefix.contains(' ')
            return if (provider) s.substring(m.value.length) else s
        }
    }

    object Catalog {
        fun parse(rawName: String, providerYear: Int?): Parsed {
            val t = Title(rawName)
            val normalized = Normalizer.normalize(cleanForTitle(t))
            return Parsed(
                canonicalTitle = normalized.query,
                titleSignature = normalized.query.filter(Char::isLetterOrDigit).lowercase()
                    .ifBlank { "__unmatchable_${rawName.hashCode().toUInt().toString(16)}" },
                parsedYear = providerYear ?: normalized.year,
                language = extractLanguage(t),
                qualityRank = extractQualityRank(t),
                capabilities = extractCapabilities(t).takeIf { it.isNotEmpty() }?.joinToString(" • "),
            )
        }

        /**
         * A title plus what the gates test: [folded] is the title upper-cased the way a case-insensitive
         * pattern compares it. The Kelvin sign and the long s are the only characters outside ASCII that
         * fold onto an ASCII letter (k, s), so they become K and S here; everything else that is not ASCII
         * matches no letter in these patterns.
         */
        private class Title(val raw: String) {
            val folded: String = buildString(raw.length) {
                for (c in raw) append(
                    when (c) {
                        in 'a'..'z' -> c - 32
                        'K' -> 'K'
                        'ſ' -> 'S'
                        else -> c
                    },
                )
            }

            fun has(vararg texts: String): Boolean = texts.any { folded.contains(it) }

            /** The case-sensitive language patterns need one of their separator characters. */
            val mayHaveExplicitLanguage = raw.any { it == '|' || it == '[' || it == '(' || it == '{' }
            val mayHaveLeadingLanguage = raw.any { it == '|' || it == ':' || it == '_' || it == '-' }

            val mayHaveResolution = has("8K", "4K", "UHD", "2160P", "3840P", "FHD", "1080P", "HD", "720P", "SD")
            val mayHaveCapability = has("DOLBY", "DOVI", "DV", "HDR")
            val mayHaveAtmos = has("ATMOS")
            val mayHave71 = has("7.1", "7_1", "7 1")
            val mayHave51 = has("5.1", "5_1", "5 1")
            val mayHave20 = has("2.0", "2_0", "2 0")
            val mayHaveAudio = mayHaveAtmos || mayHave71 || mayHave51 || mayHave20 || has("5.0", "5_0", "5 0", "7.0", "7_0", "7 0")
        }

        private fun extractLanguage(t: Title): String? {
            if (t.mayHaveExplicitLanguage) EXPLICIT_LANGUAGE.find(t.raw)?.groupValues?.get(1)?.let { return it.uppercase() }
            if (t.mayHaveLeadingLanguage) LEADING_LANGUAGE.find(t.raw)?.groupValues?.get(1)?.let { return it.uppercase() }
            return TRAILING_LANGUAGE.find(t.raw)?.groupValues?.get(1)?.uppercase()
        }

        private fun cleanForTitle(t: Title): String {
            var s = t.raw
            if (t.mayHaveExplicitLanguage) s = s.replace(EXPLICIT_LANGUAGE, " ")
            if (t.mayHaveLeadingLanguage) s = s.replace(LEADING_LANGUAGE, "")
            s = s.replace(TRAILING_LANGUAGE, "")
            if (t.mayHaveResolution) s = s.replace(ALL_RESOLUTION_MARKERS, " ")
            if (t.has("HDR10+")) s = s.replace(HDR10_PLUS, " ")
            if (t.mayHaveCapability) s = s.replace(ALL_CAPABILITY_MARKERS, " ")
            if (t.mayHaveAudio) s = s.replace(ALL_AUDIO_MARKERS, " ")
            return s
        }

        private fun extractQualityRank(t: Title): Int = when {
            !t.mayHaveResolution -> 0
            t.has("8K") && EIGHT_K.containsMatchIn(t.raw) -> 5
            t.has("4K", "UHD", "2160P", "3840P") && UHD.containsMatchIn(t.raw) -> 4
            t.has("FHD", "1080P") && FHD.containsMatchIn(t.raw) -> 3
            t.has("HD", "720P") && HD.containsMatchIn(t.raw) -> 2
            t.has("SD") && SD.containsMatchIn(t.raw) -> 1
            else -> 0
        }

        private fun extractCapabilities(t: Title): List<String> = buildList {
            if (t.mayHaveCapability) when {
                t.has("DOLBY", "DOVI", "DV") && DOLBY_VISION.containsMatchIn(t.raw) -> add("Dolby Vision")
                t.has("HDR10+") && HDR10_PLUS.containsMatchIn(t.raw) -> add("HDR10+")
                t.has("HDR10") && HDR10.containsMatchIn(t.raw) -> add("HDR10")
                t.has("HDR") && HDR.containsMatchIn(t.raw) -> add("HDR")
            }
            if (t.mayHaveAudio) when {
                t.mayHaveAtmos && ATMOS.containsMatchIn(t.raw) -> add("Dolby Atmos")
                t.mayHave71 && SURROUND_7_1.containsMatchIn(t.raw) -> add("7.1 Audio")
                t.mayHave51 && SURROUND_5_1.containsMatchIn(t.raw) -> add("5.1 Audio")
                t.mayHave20 && STEREO_2_0.containsMatchIn(t.raw) -> add("2.0 Audio")
            }
        }

        private const val LANGUAGE_CODES = "DE|EN|FR|ES|PT|AR|NL|PL|TR|RU|BG|ZH|HR|CS|DA|ET|FI|EL|HE|HI|HU|ID|JA|KO|LV|LT|MS|NO|FA|RO|SR|SK|SL|SV|TH|UK|VI"
        private val EXPLICIT_LANGUAGE = device("""(?i)[|\[({]\s*($LANGUAGE_CODES)\s*[|\])}]""")
        private val LEADING_LANGUAGE = device("""^\s*($LANGUAGE_CODES)(?=\s*[|:_-])""")
        private val TRAILING_LANGUAGE = device("""\s($LANGUAGE_CODES)\s*$""")
        private val EIGHT_K = device("""(?i)\b8K\b""")
        private val UHD = device("""(?i)\b(?:4K|UHD|2160P|3840P)\b""")
        private val FHD = device("""(?i)\b(?:FHD|1080P)\b""")
        private val HD = device("""(?i)\b(?:HD|720P)\b""")
        private val SD = device("""(?i)\bSD\b""")
        private val ALL_RESOLUTION_MARKERS = device("""(?i)\b(?:8K|4K|UHD|2160P|3840P|FHD|1080P|HD|720P|SD)\b""")
        private val DOLBY_VISION = device("""(?i)\b(?:DOLBY\s*VISION|DOVI|DV)\b""")
        private val HDR10_PLUS = device("""(?i)\bHDR10\+(?!\w)""")
        private val HDR10 = device("""(?i)\bHDR10\b""")
        private val HDR = device("""(?i)\bHDR\b""")
        private val ALL_CAPABILITY_MARKERS = device("""(?i)\b(?:DOLBY\s*VISION|DOVI|DV|HDR10\+?|HDR)\b""")
        private val ATMOS = device("""(?i)\b(?:DOLBY\s*)?ATMOS\b""")
        private val SURROUND_7_1 = device("""(?i)(?:\b7[._ ]1\b|\bDDP?\s*7[._ ]1\b)""")
        private val SURROUND_5_1 = device("""(?i)(?:\b5[._ ]1\b|\bDDP?\s*5[._ ]1\b|\bAC-?3\s*5[._ ]1\b)""")
        private val STEREO_2_0 = device("""(?i)\b2[._ ]0\b""")
        private val ALL_AUDIO_MARKERS = device("""(?i)\b(?:(?:DOLBY\s*)?ATMOS|DDP?\s*[57][._ ]1|AC-?3\s*5[._ ]1|[257][._ ]0|[57][._ ]1)\b""")
    }
}
