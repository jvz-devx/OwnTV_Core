package tv.own.owntv.core.metadata

/**
 * The small pieces the title parsers match with, in place of regular expressions. A sync reads every
 * film and series title, and on a TV each regular expression is a trip into ICU for each title, which
 * was a third of a film sync. These give ICU's answer: `\b`, `\s` and `\d` know all of
 * Unicode, and ignoring case also takes the Kelvin sign for a K and the long s for an S.
 *
 * A "match at" function returns where its match ends, or -1.
 */
internal object TitleScan {

    /** `\s` */
    fun isSpace(c: Char): Boolean = when {
        c <= ' ' -> c == ' ' || c in '\t'..'\r'
        c < '\u0085' -> false
        else -> c == '\u0085' || (c.code < 0xD800 || c.code > 0xDFFF) && Character.isSpaceChar(c)
    }

    fun skipSpaces(s: String, from: Int): Int {
        var i = from
        while (i < s.length && isSpace(s[i])) i++
        return i
    }

    /** Where the run of spaces that ends before [end] begins. */
    fun spacesBefore(s: String, end: Int): Int {
        var i = end
        while (i > 0 && isSpace(s[i - 1])) i--
        return i
    }

    /** `\d`: how many chars the digit at [i] takes, 0 when there is none. */
    fun digitAt(s: String, i: Int): Int {
        if (i >= s.length) return 0
        val c = s[i]
        if (c < '\u0080') return if (c in '0'..'9') 1 else 0
        val cp = s.codePointAt(i)
        return if (Character.isDigit(cp)) Character.charCount(cp) else 0
    }

    /** `\w` */
    fun isWord(cp: Int): Boolean {
        if (cp < 0x80) return ASCII_WORD[cp]
        if (Character.isAlphabetic(cp) || cp == 0x200C || cp == 0x200D) return true
        return when (Character.getType(cp).toByte()) {
            Character.DECIMAL_DIGIT_NUMBER, Character.CONNECTOR_PUNCTUATION,
            Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> true
            else -> false
        }
    }

    /** `\b`: an accent or an invisible formatting character belongs to the character before it. */
    fun isBoundary(s: String, i: Int): Boolean {
        var here = false
        if (i < s.length) {
            val cp = s.codePointAt(i)
            if (isAttached(cp)) return false
            here = isWord(cp)
        }
        var at = i
        while (at > 0) {
            val cp = s.codePointBefore(at)
            if (!isAttached(cp)) return here != isWord(cp)
            at -= Character.charCount(cp)
        }
        return here
    }

    private fun isAttached(cp: Int): Boolean {
        if (cp < 0x80) return false
        return when (Character.getType(cp).toByte()) {
            Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> true
            Character.COMBINING_SPACING_MARK, Character.MODIFIER_LETTER -> ATTACHED.binarySearch(cp) >= 0
            else -> false
        }
    }

    /** Upper case as a pattern that ignores case compares it. Only two characters outside ASCII fold onto a letter. */
    fun fold(c: Char): Char = when (c) {
        in 'a'..'z' -> c - 32
        '\u212A' -> 'K'
        '\u017F' -> 'S'
        else -> c
    }

    /** Whether upper-case [word] stands at [i], in any case. */
    fun hasAt(s: String, i: Int, word: String): Boolean {
        if (i + word.length > s.length) return false
        for (k in word.indices) if (fold(s[i + k]) != word[k]) return false
        return true
    }

    /** [s] with every match replaced, the same String when there is none. No match may be empty. */
    inline fun replace(s: String, with: String, matchAt: (String, Int) -> Int): String {
        var out: StringBuilder? = null
        var copied = 0
        var i = 0
        while (i < s.length) {
            val end = matchAt(s, i)
            if (end < 0) { i++; continue }
            val to = out ?: StringBuilder(s.length).also { out = it }
            to.append(s, copied, i).append(with)
            copied = end
            i = end
        }
        return out?.append(s, copied, s.length)?.toString() ?: s
    }

    /**
     * The other characters Unicode counts as part of the one before (Grapheme_Extend), such as the second half of a
     * Bengali or Tamil vowel. As of Unicode 17; before 16 about half of them were not.
     */
    private val ATTACHED = intArrayOf(
        0x9BE, 0x9D7, 0xB3E, 0xB57, 0xBBE, 0xBD7, 0xCC0, 0xCC2, 0xCC7, 0xCC8, 0xCCA, 0xCCB, 0xCD5, 0xCD6, 0xD3E, 0xD57, 0xDCF, 0xDDF,
        0x1715, 0x1734, 0x1B35, 0x1B3B, 0x1B3D, 0x1B43, 0x1B44, 0x1BAA, 0x1BF2, 0x1BF3, 0x302E, 0x302F, 0xA953, 0xA9C0, 0xFF9E, 0xFF9F,
        0x111C0, 0x11235, 0x1133E, 0x1134D, 0x11357, 0x113B8, 0x113C2, 0x113C5, 0x113C7, 0x113C8, 0x113C9, 0x113CF, 0x114B0, 0x114BD, 0x115AF,
        0x116B6, 0x11930, 0x1193D, 0x11F41, 0x16FF0, 0x16FF1, 0x1D165, 0x1D166, 0x1D16D, 0x1D16E, 0x1D16F, 0x1D170, 0x1D171, 0x1D172,
    )

    private val ASCII_WORD = BooleanArray(0x80) { it.toChar().let { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' } }
}

/** `(?i)\b(?:word|word|...)\b`: the first of the upper-case [words], parted by `|`, that fits wins. */
internal class WordList(words: String) {
    private val byFirst = arrayOfNulls<Array<String>>(0x80).also { table ->
        words.split('|').groupBy { it[0].code }.forEach { (first, those) -> table[first] = those.toTypedArray() }
    }

    fun at(s: String, i: Int): String? {
        val first = TitleScan.fold(s[i])
        val words = (if (first < '\u0080') byFirst[first.code] else null) ?: return null
        if (!TitleScan.isBoundary(s, i)) return null
        for (word in words) if (TitleScan.hasAt(s, i, word) && TitleScan.isBoundary(s, i + word.length)) return word
        return null
    }

    fun matchAt(s: String, i: Int): Int = at(s, i)?.let { i + it.length } ?: -1
}
