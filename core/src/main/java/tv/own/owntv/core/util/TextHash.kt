package tv.own.owntv.core.util

/**
 * Text as 64 bits, for comparing hundreds of thousands of names in an import without keeping them: as text
 * they took most of its memory, and on a box with a small heap a large playlist did not fit. The chance that
 * two different names in a list of 200,000 get the same number is about one in a billion.
 */
internal object TextHash {
    /** The hash of no text yet, to [add] to. */
    const val START = -0x340d631b7bdddcdbL
    private const val FACTOR = -0x61c8864680b583ebL

    /** Never 0, so a table can use 0 for a free place. */
    fun of(text: String, end: Int = text.length): Long = finish(add(START, text, 0, end))

    /** The hash of `name[from, to) + between + rest`, without making that text. */
    fun ofJoined(name: String, from: Int, to: Int, between: Char, rest: String?): Long {
        val h = add(add(START, name, from, to), between)
        return finish(if (rest == null) h else add(h, rest, 0, rest.length))
    }

    private fun add(hash: Long, text: String, from: Int, to: Int): Long {
        var h = hash
        for (i in from until to) h = add(h, text[i])
        return h
    }

    private fun add(hash: Long, char: Char): Long = add(hash, char.code)

    /** One UTF-16 unit more, for text that is read as bytes. */
    fun add(hash: Long, char: Int): Long {
        val h = (hash xor char.toLong()) * FACTOR
        return h xor (h ushr 32)
    }

    fun finish(hash: Long): Long = if (hash == 0L) 1L else hash
}
