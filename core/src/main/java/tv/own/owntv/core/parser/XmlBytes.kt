package tv.own.owntv.core.parser

import tv.own.owntv.core.util.TextHash
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Well-formed XML in UTF-8, read straight from its bytes. Every function takes a place in [buf] and returns the
 * place after what it read, [MORE] when that is not all in the buffer yet, or [ODD] for anything out of the
 * ordinary, which is left to the lenient parser. What is read here reads the same there.
 */
internal class XmlBytes(var buf: ByteArray) {
    var limit = 0

    /** An external DTD was named: an entity that is not known then reads as nothing. */
    var unknownEntitiesVanish = false

    // --- Names and attributes ---

    var nameFrom = 0
        private set
    var nameTo = 0
        private set
    var selfClosed = false
        private set
    private var attributes = IntArray(4 * 8)
    private var attributeCount = 0

    fun nameIs(name: ByteArray): Boolean = equal(nameFrom, nameTo, name)

    fun nameIsAnyOf(names: Array<ByteArray>): Boolean {
        for (name in names) if (nameIs(name)) return true
        return false
    }

    private fun equal(from: Int, to: Int, other: ByteArray): Boolean {
        if (to - from != other.size) return false
        for (i in other.indices) if (buf[from + i] != other[i]) return false
        return true
    }

    private fun nameEnd(from: Int): Int {
        var p = from
        while (p < limit && isNameByte(buf[p].toInt())) p++
        return if (p == limit) MORE else if (p == from) ODD else p
    }

    private fun skipSpace(from: Int): Int {
        var p = from
        while (p < limit && buf[p].toInt().let { it >= 0 && it <= 0x20 }) p++
        return if (p == limit) MORE else p
    }

    /** A start tag from its `<`: its name, its attributes and whether it closes itself. */
    fun startTag(from: Int): Int {
        nameFrom = from + 1
        var p = nameEnd(nameFrom)
        if (p < 0) return p
        nameTo = p
        attributeCount = 0
        while (true) {
            p = skipSpace(p)
            if (p < 0) return p
            when (buf[p].toInt()) {
                '>'.code -> { selfClosed = false; return p + 1 }
                '/'.code -> {
                    if (p + 1 == limit) return MORE
                    selfClosed = true
                    return if (buf[p + 1].toInt() == '>'.code) p + 2 else ODD
                }
            }
            val attributeFrom = p
            val attributeTo = nameEnd(p)
            if (attributeTo < 0) return attributeTo
            p = skipSpace(attributeTo)
            if (p < 0) return p
            if (buf[p].toInt() != '='.code) return ODD
            p = skipSpace(p + 1)
            if (p < 0) return p
            val quote = buf[p]
            if (quote.toInt() != '"'.code && quote.toInt() != '\''.code) return ODD
            val valueFrom = ++p
            var number = false
            while (true) {
                if (p == limit) return MORE
                val b = buf[p]
                if (b == quote) break
                if (b.toInt() == '#'.code && buf[p - 1].toInt() == '&'.code) number = true
                p++
            }
            if (number && decoded(valueFrom, p, true) == null) return ODD
            if (attributeCount * 4 == attributes.size) attributes = attributes.copyOf(attributes.size * 2)
            val at = attributeCount++ * 4
            attributes[at] = attributeFrom
            attributes[at + 1] = attributeTo
            attributes[at + 2] = valueFrom
            attributes[at + 3] = p
            p++
        }
    }

    /** Where the value of an attribute of the last [startTag] is, or -1. Named twice, the last one counts. */
    fun attribute(name: ByteArray): Int {
        for (i in attributeCount - 1 downTo 0) if (equal(attributes[i * 4], attributes[i * 4 + 1], name)) return i
        return -1
    }

    fun valueFrom(attribute: Int): Int = attributes[attribute * 4 + 2]
    fun valueTo(attribute: Int): Int = attributes[attribute * 4 + 3]
    fun value(name: ByteArray): String? = attribute(name).let { if (it < 0) null else checkNotNull(decoded(valueFrom(it), valueTo(it), true)) }

    /** An end tag from its `<`, which must be that of the element named in `buf[from, to)`. */
    fun endTag(at: Int, from: Int, to: Int): Int {
        val end = nameEnd(at + 2)
        if (end < 0) return end
        if (end - at - 2 != to - from) return ODD
        for (i in 0 until to - from) if (buf[at + 2 + i] != buf[from + i]) return ODD
        val p = skipSpace(end)
        return if (p < 0) p else if (buf[p].toInt() == '>'.code) p + 1 else ODD
    }

    /** Whether the end tag at [at] is that of a [name]. */
    fun isEndOf(at: Int, name: ByteArray): Boolean = nameEnd(at + 2).let { it > 0 && equal(at + 2, it, name) }

    // --- Text and what may stand in it ---

    /** Text that nobody reads, up to the next `<`. */
    fun skipText(from: Int): Int {
        var p = from
        var number = false
        while (true) {
            if (p == limit) return MORE
            val b = buf[p].toInt()
            if (b == '<'.code) break
            if (b == '#'.code && p > from && buf[p - 1].toInt() == '&'.code) number = true
            p++
        }
        return if (number && decoded(from, p, false) == null) ODD else p
    }

    /** A comment or an instruction from its `<`, or a CDATA section, whose text [cdataFrom] and [cdataTo] then hold. */
    fun markup(from: Int): Int {
        cdataFrom = -1
        if (from + 9 > limit) return MORE
        return when {
            startsWith(from, COMMENT) -> after(from + COMMENT.size, COMMENT_END)
            startsWith(from, CDATA) -> after(from + CDATA.size, CDATA_END).also { if (it > 0) { cdataFrom = from + CDATA.size; cdataTo = it - CDATA_END.size } }
            buf[from + 1].toInt() != '?'.code || isXmlDeclaration(from) -> ODD
            else -> after(from + 2, INSTRUCTION_END)
        }
    }

    private var cdataFrom = -1
    private var cdataTo = -1

    private fun isXmlDeclaration(at: Int) =
        (buf[at + 2].toInt() or 0x20) == 'x'.code && (buf[at + 3].toInt() or 0x20) == 'm'.code && (buf[at + 4].toInt() or 0x20) == 'l'.code

    fun startsWith(at: Int, text: ByteArray): Boolean {
        if (at + text.size > limit) return false
        for (i in text.indices) if (buf[at + i] != text[i]) return false
        return true
    }

    private fun after(from: Int, end: ByteArray): Int {
        for (p in from..limit - end.size) if (startsWith(p, end)) return p + end.size
        return MORE
    }

    /** The text [elementText] read. */
    var text = ""
        private set

    /** All text of an element that holds no other, from after its start tag, named in `buf[from, to)`, to after its end tag. */
    fun elementText(start: Int, from: Int, to: Int): Int {
        var parts: StringBuilder? = null
        text = ""
        var p = start
        while (true) {
            val end = skipText(p)
            if (end < 0) return end
            if (end > p) text = decoded(p, end, false) ?: return ODD
            if (end > p) parts?.append(text)
            if (end + 1 == limit) return MORE
            when (buf[end + 1].toInt()) {
                '/'.code -> {
                    if (parts != null) text = parts.toString()
                    return endTag(end, from, to)
                }
                '!'.code, '?'.code -> {
                    p = markup(end)
                    if (p < 0) return p
                    val all = parts ?: StringBuilder(text).also { parts = it }
                    // Carriage returns and ampersands stand for themselves in here.
                    if (cdataFrom >= 0) all.append(characters(cdataFrom, cdataTo))
                }
                else -> return ODD
            }
        }
    }

    /** Past a whole element from the `<` of its start tag. An element of [notInside] in it is odd. */
    fun skipElement(from: Int, notInside: Array<ByteArray>): Int {
        var depth = 0
        var p = from
        while (true) {
            if (p + 1 >= limit) return MORE
            when (buf[p + 1].toInt()) {
                '/'.code -> {
                    depth--
                    p = endTag(p, open[depth * 2], open[depth * 2 + 1])
                }
                '!'.code, '?'.code -> p = markup(p)
                else -> {
                    p = startTag(p)
                    if (p < 0) return p
                    if (depth > 0 && nameIsAnyOf(notInside)) return ODD
                    if (!selfClosed) {
                        if (depth * 2 == open.size) open = open.copyOf(open.size * 2)
                        open[depth * 2] = nameFrom
                        open[depth * 2 + 1] = nameTo
                        depth++
                    }
                }
            }
            if (p < 0 || depth == 0) return p
            p = skipText(p)
            if (p < 0) return p
        }
    }

    private var open = IntArray(16)

    // --- Text that is compared and mostly never made ---

    /**
     * The text of one element as the numbers it is compared by. Made into a String only when asked, which has
     * to be while the buffer still holds it.
     */
    inner class Text {
        private var from = 0
        private var to = 0
        private var made: String? = null
        var isEmpty = true
            private set

        /** [String.hashCode] of the text. */
        var hash = 0
            private set

        /** [TextHash] of the text, kept for [withLongHash] only. */
        var longHash = 0L
            private set

        override fun toString(): String = made ?: String(buf, from, to - from, Charsets.UTF_8).also { made = it }

        fun set(text: String) {
            made = text
            hash = text.hashCode()
            longHash = TextHash.of(text)
            isEmpty = text.isEmpty()
        }

        /**
         * Reads the element whose start tag ended at [start] and has its name in `buf[nameFrom, nameTo)`, without
         * the spaces around the text. Anything but plain words on one line goes through [tidy] as a String.
         */
        fun read(start: Int, nameFrom: Int, nameTo: Int, withLongHash: Boolean, tidy: (String) -> String): Int {
            val end = words(start, withLongHash)
            if (end == MORE) return MORE
            if (end > 0) {
                if (end + 1 == limit) return MORE
                if (buf[end + 1].toInt() == '/'.code) return endTag(end, nameFrom, nameTo)
            }
            return elementText(start, nameFrom, nameTo).also { if (it > 0) set(tidy(text)) }
        }

        /** The place of the `<` after plain words, else [ODD]. */
        private fun words(start: Int, withLongHash: Boolean): Int {
            val bytes = buf
            val end = limit
            var p = start
            while (p < end && bytes[p].toInt() == ' '.code) p++
            val first = p
            var h = 0
            var hBefore = 0
            var long = TextHash.START
            var longBefore = long
            var last = 0
            while (true) {
                if (p >= end) return MORE
                val b = bytes[p].toInt()
                if (b == '<'.code) break
                if (b >= ' '.code) {
                    if (b == '&'.code || b == '\\'.code || b == ' '.code && last == b) return ODD
                    hBefore = h
                    h = 31 * h + b
                    if (withLongHash) { longBefore = long; long = TextHash.add(long, b) }
                    last = b
                    p++
                    continue
                }
                if (b >= 0) return ODD // a tab, a line break
                val length = if (b and 0x20 == 0) 2 else if (b and 0x10 == 0) 3 else 4
                if (p + length >= end) return MORE
                val c = character(p, length)
                if (c < 0 || (p == first || last == ' '.code || bytes[p + length].let { it.toInt() == ' '.code || it.toInt() == '<'.code }) && c < 0x10000 && c.toChar().isWhitespace()) return ODD
                if (c < 0x10000) {
                    h = 31 * h + c
                    if (withLongHash) long = TextHash.add(long, c)
                } else {
                    val high = Character.highSurrogate(c).code
                    val low = Character.lowSurrogate(c).code
                    h = 31 * (31 * h + high) + low
                    if (withLongHash) long = TextHash.add(TextHash.add(long, high), low)
                }
                last = c
                p += length
            }
            val trailing = last == ' '.code
            from = first
            to = if (trailing) p - 1 else p
            made = null
            isEmpty = to == first
            hash = if (trailing) hBefore else h
            longHash = TextHash.finish(if (trailing) longBefore else long)
            return p
        }

        /** The character of [length] bytes at [p], or -1 when those are not UTF-8. */
        private fun character(p: Int, length: Int): Int {
            val a = buf[p].toInt()
            val b = buf[p + 1].toInt()
            if (b and 0xC0 != 0x80) return -1
            if (length == 2) return ((a and 0x1F) shl 6 or (b and 0x3F)).let { if (a and 0x40 != 0 && it >= 0x80) it else -1 }
            val c = buf[p + 2].toInt()
            if (c and 0xC0 != 0x80) return -1
            if (length == 3) return ((a and 0x0F) shl 12 or ((b and 0x3F) shl 6) or (c and 0x3F)).let { if (a and 0x40 != 0 && it >= 0x800 && it !in 0xD800..0xDFFF) it else -1 }
            val d = buf[p + 3].toInt()
            if (d and 0xC0 != 0x80 || a and 0x48 != 0x40) return -1
            return ((a and 0x07) shl 18 or ((b and 0x3F) shl 12) or ((c and 0x3F) shl 6) or (d and 0x3F)).let { if (it in 0x10000..0x10FFFF) it else -1 }
        }
    }

    // --- Bytes to text ---

    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)

    /** `buf[from, to)` as it stands. Never at the end of the buffer: what follows tells where a broken character ends. */
    fun characters(from: Int, to: Int): String {
        for (i in from until to) if (buf[i] < 0) return decoder.decode(ByteBuffer.wrap(buf, from, to + 1 - from)).let { it.subSequence(0, it.length - 1).toString() }
        return String(buf, from, to - from, Charsets.ISO_8859_1)
    }

    /** `buf[from, to)` with its entities resolved and its line ends made one, or null for a character number that is none. */
    private fun decoded(from: Int, to: Int, attribute: Boolean): String? {
        val raw = characters(from, to)
        if (raw.none { it == '&' || it == '\r' || attribute && it == '\n' }) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            when {
                c == '\r' -> {
                    if (i < raw.length && raw[i] == '\n') i++
                    out.append(if (attribute) ' ' else '\n')
                }
                c == '\n' && attribute -> out.append(' ')
                c == '&' -> {
                    val nameFrom = i
                    while (i < raw.length && isEntityCharacter(raw[i])) i++
                    // A lone ampersand stands for itself.
                    if (i == raw.length || raw[i] != ';') { out.append(raw, nameFrom - 1, i); continue }
                    val name = raw.substring(nameFrom, i++)
                    when {
                        name.startsWith('#') -> try {
                            out.appendCodePoint(if (name.startsWith("#x")) name.substring(2).toInt(16) else name.substring(1).toInt())
                        } catch (_: IllegalArgumentException) {
                            return null
                        }
                        name in ENTITIES -> out.append(ENTITIES[name])
                        !unknownEntitiesVanish -> out.append(raw, nameFrom - 1, i)
                    }
                }
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    private fun isEntityCharacter(c: Char) =
        c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '-' || c == '#' || c.code >= 128

    companion object {
        const val MORE = -1
        const val ODD = -2

        private val COMMENT = "<!--".toByteArray()
        private val COMMENT_END = "-->".toByteArray()
        private val CDATA = "<![CDATA[".toByteArray()
        private val CDATA_END = "]]>".toByteArray()
        private val INSTRUCTION_END = "?>".toByteArray()
        private val ENTITIES = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "apos" to "'", "quot" to "\"")

        private fun isNameByte(b: Int) =
            b in 'a'.code..'z'.code || b in 'A'.code..'Z'.code || b in '0'.code..'9'.code || b == '_'.code || b == '-'.code || b == ':'.code || b == '.'.code
    }
}
