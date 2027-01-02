package tv.own.owntv.core.metadata

/**
 * Cleans messy IPTV VOD titles into a searchable query + an extracted year. Providers ship
 * titles like `EN| The Movie Name (2021) [HD] (MULTI-SUB)` — prefixes, quality tags, country flags and
 * embedded years all confuse a TMDB search. This strips the noise; the shared matcher then searches TMDB.
 *
 * Pure and stateless so it's trivially unit-testable.
 */
object TitleNormalizer {

    data class Normalized(val query: String, val year: Int?)

    // Upper-case words a compound tag is made of besides two-letter codes and anything with a digit.
    private val TAG_WORDS = "HD SD FHD UHD HEVC VIP MULTI SUB DUB LAT".split(' ').toSet()

    // Standalone quality / release markers anywhere in the title. Where one marker starts with another,
    // the longer comes first.
    private val QUALITY_MARKERS = WordList(
        "4K|UHD|FHD|HD|SD|HEVC|H.265|H265|H.264|H264|X265|X264|HDR10+|HDR10|HDR1+|HDR1|DOLBY|ATMOS|" +
            "MULTI-SUB|MULTI SUB|MULTISUB|DUAL-AUDIO|DUAL AUDIO|DUALAUDIO|REMUX|WEB-DL|WEB DL|WEBDL|WEBRIP|" +
            "BLURAY|BDRIP|DVDRIP|HDRIP|IMAX|EXTENDED|UNCUT|REMASTERED|VIP|" +
            "VOSTFR|VOST|VF|SUBBED|DUBBED|DUBLADO|LEGENDADO|CASTELLANO|TRUEFRENCH|HDLIGHT|" +
            // The sound formats need the literal dot so "Area 51" / "Formula 51" are never touched.
            "10BIT|8BIT|60FPS|50FPS|AAC|EAC3|AC3|DTS|DDP|DD|2.1|5.1|7.1|HDTC|HDCAM|CAMRIP",
    )

    // Trailing UPPERCASE language tag providers append ("Movie Name FR", "Show LAT").
    // Case-sensitive on purpose: a title-case word like "Fr"/"Sub" is never touched, and the risky
    // real-word codes (IT, US) are deliberately excluded.
    private val TRAILING_LANG_TAGS = "FR|EN|DE|ES|PT|NL|PL|TR|AR|RU|LAT|SUB|DUB|MULTI".split('|')

    // Trailing upper-case cinema-recording tag after a dash ("Tum Mere Ho - CAM", "Film - HDTS"): a bare
    // "CAM" is not a quality marker because it is a real word ("Cam", "Cam Girl"), so only the
    // dash-separated, upper-case form at the very end is treated as a tag.
    private val TRAILING_RELEASE_TAGS = "CAM|TS|HDTS|TC|PREDVD|PRE-DVD".split('|')

    private val SEASON_WORDS = "SEASON|SAISON|TEMPORADA|STAFFEL|S".split('|')
    private val EPISODE_WORDS = "E|EP|EPISODE|X".split('|')

    fun normalize(raw: String): Normalized {
        if (raw.isBlank()) return Normalized("", null)
        // Some panels put a no-break space after "FR -"; the title keeps plain ones.
        var s = if (raw.indexOfAny(ODD_SPACES) < 0) raw else raw.map { if (it in ODD_SPACES) ' ' else it }.joinToString("")

        // 1. Extract a year (prefer the last 4-digit year — series often carry a leading channel number).
        val year = lastYear(s)

        // 2. Strip leading provider/language tags repeatedly: pipe/colon tags first ("EN| 4K| Movie"),
        //    then provider prefixes that end at a " - " separator ("4K-OSN+ - Gangs of London").
        var prev: String
        do { prev = s; s = stripPipeTag(s); s = stripDashPrefix(s) } while (s != prev)

        // 3. Remove bracketed tags, quality markers, flags, and any remaining year token.
        s = TitleScan.replace(s, " ", ::bracketTagAt)
        s = TitleScan.replace(s, " ", QUALITY_MARKERS::matchAt)
        s = TitleScan.replace(s, " ", ::yearAt)
        s = TitleScan.replace(s, " ", ::flagAt)

        // 3b. Peel trailing season/episode tails and language tags (repeatedly — "Show S01 FR"),
        //     but never down to an empty query (a title that IS just "S01E01" stays as-is).
        val beforeTails = s
        do {
            prev = s
            s = stripReleaseTag(stripLanguageTag(stripSeasonTail(s.trimEnd())))
        } while (s != prev)
        if (s.isBlank()) s = beforeTails

        // 3c. A translation after a Latin-script title ("Red Sonja سونیای سرخ") is not part of the
        //     title TMDB knows, and sent along it matches nothing. A title with no Latin letter at all
        //     is left whole.
        s = stripTrailingOtherScript(s)

        // 4. Collapse separators/whitespace and trim edge junk.
        s = TitleScan.replace(s.replace('_', ' ').replace('.', ' '), " ", ::spacesAt)
        s = trimJunk(s).trim()

        return Normalized(s, year)
    }

    /** A 4-digit year, optionally in parens/brackets: (2021), [1999], 2015. */
    private fun yearAt(s: String, i: Int): Int {
        val c = s[i]
        if (c != '1' && c != '2' && c != '(' && c != '[') return -1
        val end = yearDigitsEnd(s, if (c == '(' || c == '[') i + 1 else i)
        return if (end < 0) -1 else if (end < s.length && (s[end] == ')' || s[end] == ']')) end + 1 else end
    }

    /** 19xx or 20xx standing on its own at [at]. */
    private fun yearDigitsEnd(s: String, at: Int): Int {
        if (at + 4 > s.length || !(s[at] == '1' && s[at + 1] == '9' || s[at] == '2' && s[at + 1] == '0')) return -1
        val third = TitleScan.digitAt(s, at + 2)
        if (third == 0) return -1
        val fourth = TitleScan.digitAt(s, at + 2 + third)
        val end = at + 2 + third + fourth
        return if (fourth != 0 && TitleScan.isBoundary(s, at) && TitleScan.isBoundary(s, end)) end else -1
    }

    private fun lastYear(s: String): Int? {
        for (i in s.length - 4 downTo 0) {
            if (s[i] != '1' && s[i] != '2') continue
            val end = yearDigitsEnd(s, i)
            if (end > 0) s.substring(i, end).toIntOrNull()?.let { return it }
        }
        return null
    }

    /** Bracketed / parenthesised tags: [HD], (MULTI-SUB), {1080p}. */
    private fun bracketTagAt(s: String, i: Int): Int {
        if (s[i] != '[' && s[i] != '(' && s[i] != '{') return -1
        for (k in i + 1 until s.length) when (s[k]) {
            ']', ')', '}' -> return k + 1
            '[', '(', '{' -> return -1
        }
        return -1
    }

    /** One half of a country flag emoji. */
    private fun flagAt(s: String, i: Int): Int =
        if (s[i] == '\uD83C' && i + 1 < s.length && s[i + 1] in '\uDDE6'..'\uDDFF') i + 2 else -1

    /** Two or more spaces. */
    private fun spacesAt(s: String, i: Int): Int {
        if (!TitleScan.isSpace(s[i])) return -1
        val end = TitleScan.skipSpaces(s, i)
        return if (end > i + 1) end else -1
    }

    /** Trailing junk separators left after stripping. */
    private fun trimJunk(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && (isSeparator(s[start]) || s[start] == '|')) start++
        while (end > start && (isSeparator(s[end - 1]) || s[end - 1] == '|')) end--
        return s.substring(start, end)
    }

    private fun isDash(c: Char) = c == '-' || c == '–' || c == '—'

    private fun isSeparator(c: Char) = isDash(c) || c == ':' || c == '.' || c == '_' || TitleScan.isSpace(c)

    /**
     * Cuts a trailing season/episode tail on a series name: "Breaking Bad S05", "Loki Season 2",
     * "Dark Staffel 1", "Casa Temporada 3 E04". The bare "s" form must sit directly against the
     * number (S05) so possessives ("Ocean's 8") and plural words are never eaten.
     */
    private fun stripSeasonTail(s: String): String {
        val last = TitleScan.spacesBefore(s, s.length)
        // The tail ends in a digit, and most titles do not.
        if (last == 0 || !Character.isDigit(s.codePointBefore(last))) return s
        for (i in 0 until last) {
            if (!seasonTailAt(s, i)) continue
            var start = i
            while (start > 0 && isSeparator(s[start - 1])) start--
            return s.substring(0, start)
        }
        return s
    }

    /** Whether everything from [i] on is a season, and perhaps an episode. */
    private fun seasonTailAt(s: String, i: Int): Boolean {
        for (word in SEASON_WORDS) {
            if (!TitleScan.hasAt(s, i, word)) continue
            val number = if (word.length == 1) i + 1 else TitleScan.skipSpaces(s, i + word.length)
            if (numberThen(s, number, 2) { isEnd(s, it) || episodeTailAt(s, it) }) return true
        }
        return false
    }

    private fun episodeTailAt(s: String, i: Int): Boolean {
        val at = TitleScan.skipSpaces(s, i)
        return EPISODE_WORDS.any { word ->
            TitleScan.hasAt(s, at, word) && numberThen(s, TitleScan.skipSpaces(s, at + word.length), 4) { isEnd(s, it) }
        }
    }

    /** Whether one to [most] digits stand at [i] with [rest] right after them. */
    private inline fun numberThen(s: String, i: Int, most: Int, rest: (Int) -> Boolean): Boolean {
        var end = i
        repeat(most) {
            val digit = TitleScan.digitAt(s, end)
            if (digit == 0) return false
            end += digit
            if (rest(end)) return true
        }
        return false
    }

    private fun isEnd(s: String, i: Int) = TitleScan.skipSpaces(s, i) == s.length

    private fun stripLanguageTag(s: String): String {
        for (tag in TRAILING_LANG_TAGS) {
            if (!s.endsWith(tag)) continue
            val at = s.length - tag.length
            val start = TitleScan.spacesBefore(s, at)
            if (start < at) return s.substring(0, start)
        }
        return s
    }

    private fun stripReleaseTag(s: String): String {
        for (tag in TRAILING_RELEASE_TAGS) {
            if (!s.endsWith(tag)) continue
            val at = s.length - tag.length
            val dash = TitleScan.spacesBefore(s, at) - 1
            if (dash < 1 || dash == at - 1 || !isDash(s[dash])) continue
            val start = TitleScan.spacesBefore(s, dash)
            if (start < dash) return s.substring(0, start)
        }
        return s
    }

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
     * Strip one leading provider/language tag ending in a pipe or colon: "EN|", "4K|", "AR:", "VIP:".
     * Up to three parts of at most eight characters can be joined by hyphens ("AR-ST:", "4K-OSN+:");
     * such a tag counts only when every part looks like one — a two-letter code, a quality word, or
     * something with a digit or '+' — so an upper-case title such as "X-MEN: Apocalypse" keeps its name.
     */
    private fun stripPipeTag(s: String): String {
        var at = TitleScan.skipSpaces(s, 0)
        var parts = 0
        var allTags = true
        while (true) {
            val start = at
            while (at < s.length && (isCapitalOrDigit(s[at]) || s[at] == '+')) at++
            if (at == start || at - start > 8 || ++parts > 3) return s
            allTags = allTags && isTagPart(s, start, at)
            if (at < s.length && s[at] == '-') at++ else break
        }
        at = TitleScan.skipSpaces(s, at)
        if (at == s.length || s[at] != '|' && s[at] != ':') return s
        return if (parts == 1 || allTags) s.substring(TitleScan.skipSpaces(s, at + 1)) else s
    }

    private fun isTagPart(s: String, start: Int, end: Int): Boolean {
        if (end - start == 2) return true
        for (i in start until end) if (s[i] == '+' || s[i] in '0'..'9') return true
        return s.substring(start, end) in TAG_WORDS
    }

    private fun isCapitalOrDigit(c: Char) = c in 'A'..'Z' || c in '0'..'9'

    /**
     * Strip one leading "PROVIDER - " prefix: upper-case words, digits, '+' and '-' up to the last
     * " - " that follows them ("4K-OSN+ - Title", "VIP - 4K - Title", "OSN - Title"). Only strips if the
     * prefix contains a digit or '+' (e.g. "4K-OSN+", "1080P VIP") or is a single token (e.g. "OSN",
     * "EN") — so a genuine upper-case multi-word title like "MAD MAX - Fury Road" is preserved.
     */
    private fun stripDashPrefix(s: String): String {
        val start = TitleScan.skipSpaces(s, 0)
        if (start == s.length || !isCapitalOrDigit(s[start])) return s
        var at = start
        var prefixEnd = -1
        var titleStart = -1
        while (true) {
            val word = at
            while (at < s.length && (isCapitalOrDigit(s[at]) || s[at] == '+' || s[at] == '-')) at++
            val next = TitleScan.skipSpaces(s, at)
            if (at == word || next == at || next == s.length) break
            if (isDash(s[next])) {
                val title = TitleScan.skipSpaces(s, next + 1)
                if (title > next + 1) { prefixEnd = at; titleStart = title }
            }
            at = next
        }
        if (prefixEnd < 0) return s
        var provider = true
        for (i in start until prefixEnd) {
            if (s[i] == '+' || s[i] in '0'..'9') { provider = true; break }
            if (s[i] == ' ') provider = false
        }
        return if (provider) s.substring(titleStart) else s
    }
}
