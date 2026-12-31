package tv.own.owntv.core.parser

/**
 * Guide text as a feed should have sent it. Some providers double-escape their synopses, so the words
 * arrive with a literal backslash-r-backslash-n between them ("England\r\nAt 29-9-2026") and the guide
 * showed the escape codes. Those become real line breaks (a tab a space), runs of spaces collapse, and
 * blank lines at the ends go.
 */
object EpgText {
    private val lineBreaks = Regex("""(\\r\\n|\\n|\\r)+""")
    private val spaces = Regex("""[ \t]{2,}""")

    fun clean(text: String?): String? = text
        ?.let { if (isTidy(it)) it else tidied(it) }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /** One line, no escape code, no run of spaces: nearly every text of a guide, and there are 100,000 of them. */
    private fun isTidy(text: String): Boolean {
        var wasSpace = false
        for (c in text) {
            if (c == '\\' || c == '\n' || c == '\r') return false
            val isSpace = c == ' ' || c == '\t'
            if (isSpace && wasSpace) return false
            wasSpace = isSpace
        }
        return true
    }

    private fun tidied(text: String): String = text
        .replace(lineBreaks, "\n")
        .replace("\\t", " ")
        .replace(spaces, " ")
        .lines().joinToString("\n") { it.trim() }
}
