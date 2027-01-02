package tv.own.owntv.core.parser

import tv.own.owntv.core.database.entity.programmeContentHash
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream

/**
 * Reads the well-formed part of an XMLTV feed from its bytes, without making an object for what is not asked
 * for. A guide sync reads hundreds of thousands of programmes and stores a few of them again; through a pull
 * parser every one of them cost a dozen strings.
 *
 * Only for a feed in UTF-8 without a DTD of its own, and only as far as it is well-formed. From the first thing
 * that is not, the lenient parser goes on with [prologue] and [rest].
 */
internal class XmltvScanner(private val input: InputStream) {

    private val xml = XmlBytes(ByteArray(BUFFER))
    private var pos = 0
    private var ended = false

    /** The start of the feed up to and including `<tv>`. */
    var prologue = ByteArray(0)
        private set

    // --- The element [next] found ---

    /** The channel's id as the feed writes it. */
    var channelId = ""
        private set
    var displayName: String? = null
        private set
    var iconUrl: String? = null
        private set
    val programme: XmltvProgramme get() = current

    enum class Found { CHANNEL, CHANNEL_AGAIN, PROGRAMME, PROGRAMME_UNWANTED, PROGRAMME_UNUSABLE, REST }

    /** Reads up to and including `<tv>`. False when this feed is not for this reader; [rest] then is all of it. */
    fun open(): Boolean {
        while (true) {
            val end = prologueEnd()
            if (end > 0) {
                prologue = xml.buf.copyOf(end)
                pos = end
                return true
            }
            if (end == XmlBytes.ODD || !fill()) return false
        }
    }

    /** Whether enough came in to tell the encoding, which is where the lenient parser begins to parse. */
    val encodingKnown: Boolean get() = xml.limit >= 4 && (!xml.startsWith(0, XML_START) || tagEnd(0) > 0)

    /**
     * The next channel or programme. A programme of a channel that is not [wanted] (null = all are) is passed
     * over, and so is a channel whose id is in [seen], which gets the others.
     */
    fun next(wanted: Set<String>?, seen: MutableSet<String>): Found {
        while (true) {
            val end = element(wanted, seen)
            if (end > 0) {
                pos = end
                return found
            }
            if (end == XmlBytes.ODD || !fill()) return Found.REST
        }
    }

    /** What was not read yet. */
    fun rest(): InputStream = SequenceInputStream(ByteArrayInputStream(xml.buf, pos, xml.limit - pos), input)

    /** More of the feed behind what is in the buffer. False when there is none, or an element is absurdly long. */
    private fun fill(): Boolean {
        if (ended) return false
        val kept = xml.limit - pos
        if (pos > 0) {
            xml.buf.copyInto(xml.buf, 0, pos, xml.limit)
            pos = 0
            xml.limit = kept
        } else if (kept == xml.buf.size) {
            if (kept >= LONGEST_ELEMENT) return false
            xml.buf = xml.buf.copyOf(kept * 2)
        }
        // The first four bytes by themselves: when the feed drops right behind them, they still came in.
        val n = input.read(xml.buf, kept, if (xml.limit == 0) 4 else xml.buf.size - kept)
        if (n < 0) ended = true else xml.limit += n
        return n >= 0
    }

    // --- Before the first element ---

    private fun prologueEnd(): Int {
        var p = if (xml.startsWith(0, BYTE_ORDER_MARK)) BYTE_ORDER_MARK.size else 0
        if (p + 5 >= xml.limit) return XmlBytes.MORE
        if (xml.startsWith(p, XML_DECLARATION)) {
            val end = tagEnd(p)
            if (end < 0) return end
            val match = DECLARATION_PATTERN.matchEntire(String(xml.buf, p, end - p, Charsets.ISO_8859_1)) ?: return XmlBytes.ODD
            // After a byte order mark the encoding is settled, whatever the declaration says.
            val encoding = match.groupValues[1] + match.groupValues[2]
            if (p == 0 && encoding.isNotEmpty() && UTF_8.none { it.equals(encoding, ignoreCase = true) }) return XmlBytes.ODD
            p = end
        } else if (xml.startsWith(p, XML_START)) return XmlBytes.ODD // the lenient parser takes it for a declaration as well
        while (true) {
            while (p < xml.limit && xml.buf[p].toInt().let { it == 0x20 || it in 0x09..0x0D }) p++
            if (p + 9 >= xml.limit) return XmlBytes.MORE
            if (xml.buf[p].toInt() != '<'.code) return XmlBytes.ODD
            when (xml.buf[p + 1].toInt()) {
                '!'.code -> if (xml.startsWith(p, DOCTYPE)) {
                    val end = tagEnd(p)
                    if (end < 0) return end
                    val match = DOCTYPE_PATTERN.matchEntire(String(xml.buf, p, end - p, Charsets.ISO_8859_1)) ?: return XmlBytes.ODD
                    xml.unknownEntitiesVanish = match.groupValues[1].isNotEmpty()
                    p = end
                } else {
                    p = xml.markup(p)
                    if (p < 0) return p
                }
                '?'.code -> {
                    p = xml.markup(p)
                    if (p < 0) return p
                }
                else -> {
                    p = xml.startTag(p)
                    return if (p < 0) p else if (xml.nameIs(TV) && !xml.selfClosed) p else XmlBytes.ODD
                }
            }
        }
    }

    private fun tagEnd(from: Int): Int {
        for (i in from until xml.limit) if (xml.buf[i].toInt() == '>'.code) return i + 1
        return XmlBytes.MORE
    }

    // --- Channels and programmes ---

    private var found = Found.REST

    private fun element(wanted: Set<String>?, seen: MutableSet<String>): Int {
        var p = pos
        while (true) {
            while (p < xml.limit && xml.buf[p].toInt().let { it in 0..0x20 }) p++
            if (p + 1 >= xml.limit) return XmlBytes.MORE
            if (xml.buf[p].toInt() != '<'.code) return XmlBytes.ODD
            when (xml.buf[p + 1].toInt()) {
                '!'.code, '?'.code -> {
                    p = xml.markup(p)
                    if (p < 0) return p
                }
                // The end of the feed is judged by the lenient parser, as what follows it is.
                '/'.code -> return XmlBytes.ODD
                else -> {
                    val from = p
                    p = xml.startTag(p)
                    if (p < 0) return p
                    return if (xml.nameIs(PROGRAMME)) programme(from, p, wanted) else if (xml.nameIs(CHANNEL)) channel(from, p, seen) else XmlBytes.ODD
                }
            }
        }
    }

    private fun channel(from: Int, start: Int, seen: MutableSet<String>): Int {
        val nameFrom = xml.nameFrom
        val nameTo = xml.nameTo
        val id = xml.value(ID).orEmpty()
        val key = id.trim().lowercase()
        if (key.isNotEmpty() && key in seen) {
            found = Found.CHANNEL_AGAIN
            return xml.skipElement(from, CHANNEL_OR_PROGRAMME)
        }
        var name: String? = null
        var icon: String? = null
        var p = start
        if (!xml.selfClosed) while (true) {
            p = xml.skipText(p)
            if (p < 0) return p
            if (p + 1 == xml.limit) return XmlBytes.MORE
            val next = xml.buf[p + 1].toInt()
            if (next == '/'.code) {
                p = xml.endTag(p, nameFrom, nameTo)
                if (p < 0) return p
                break
            }
            if (next == '!'.code || next == '?'.code) {
                p = xml.markup(p)
                if (p < 0) return p
                continue
            }
            val child = p
            p = xml.startTag(p)
            if (p < 0) return p
            if (name == null && xml.nameIs(DISPLAY_NAME)) {
                if (!xml.selfClosed) {
                    p = xml.elementText(p, xml.nameFrom, xml.nameTo)
                    if (p < 0) return p
                    name = xml.text.trim().takeIf { it.isNotBlank() }
                }
            } else {
                if (icon == null && xml.nameIs(ICON)) {
                    icon = xml.value(SRC)?.trim()?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                }
                if (xml.nameIsAnyOf(CHANNEL_OR_PROGRAMME)) return XmlBytes.ODD
                p = xml.skipElement(child, INSIDE_CHANNEL)
                if (p < 0) return p
            }
        }
        if (key.isNotEmpty()) seen.add(key)
        channelId = id
        displayName = name
        iconUrl = icon
        found = Found.CHANNEL
        return p
    }

    private fun programme(from: Int, start: Int, wanted: Set<String>?): Int {
        val nameFrom = xml.nameFrom
        val nameTo = xml.nameTo
        val channel = channelOf(wanted)
        if (!channel.wanted) {
            found = Found.PROGRAMME_UNWANTED
            return xml.skipElement(from, CHANNEL_OR_PROGRAMME)
        }
        val c = current
        c.startMs = time(START)
        c.stopMs = time(STOP)
        c.titleText.set("")
        c.descriptionText.set("")
        detailXml.limit = 0
        var p = start
        if (!xml.selfClosed) while (true) {
            p = xml.skipText(p)
            if (p < 0) return p
            if (p + 1 == xml.limit) return XmlBytes.MORE
            val next = xml.buf[p + 1].toInt()
            if (next == '/'.code) {
                p = xml.endTag(p, nameFrom, nameTo)
                if (p < 0) return p
                break
            }
            if (next == '!'.code || next == '?'.code) {
                p = xml.markup(p)
                if (p < 0) return p
                continue
            }
            val child = p
            p = xml.startTag(p)
            if (p < 0) return p
            when {
                xml.nameIs(TITLE) -> if (!xml.selfClosed) {
                    p = if (c.titleText.isEmpty) c.titleText.read(p, xml.nameFrom, xml.nameTo, true, TRIMMED) else xml.elementText(p, xml.nameFrom, xml.nameTo)
                }
                xml.nameIs(DESC) -> if (!xml.selfClosed) {
                    p = if (c.descriptionText.isEmpty) c.descriptionText.read(p, xml.nameFrom, xml.nameTo, false, CLEANED) else xml.elementText(p, xml.nameFrom, xml.nameTo)
                }
                else -> {
                    if (xml.nameIsAnyOf(CHANNEL_OR_PROGRAMME)) return XmlBytes.ODD
                    val isDetail = xml.nameIsAnyOf(DETAILS)
                    p = xml.skipElement(child, INSIDE_PROGRAMME)
                    if (p > 0 && isDetail) keepDetail(child, p)
                }
            }
            if (p < 0) return p
        }
        if (c.titleText.isEmpty) c.titleText.set(NO_TITLE)
        c.details = detailsRead() ?: return XmlBytes.ODD
        c.channelKey = channel.key
        found = if (channel.key.isNotEmpty() && c.startMs > 0 && c.stopMs > c.startMs) Found.PROGRAMME else Found.PROGRAMME_UNUSABLE
        return p
    }

    private val current = Current()

    private inner class Current : XmltvProgramme() {
        override var channelKey = ""
        override var startMs = 0L
        override var stopMs = 0L
        override var details = EpgDetails.NONE
        val titleText = xml.Text()
        val descriptionText = xml.Text()
        override val title get() = titleText.toString()
        override val description get() = if (descriptionText.isEmpty) null else descriptionText.toString()
        override val titleHash get() = titleText.longHash
        override val contentHash get() = programmeContentHash(titleText.hash, descriptionText.hash, stopMs, details)
    }

    // --- The same few values over and over: channel ids, times, details ---

    private class Channel(val written: ByteArray, val key: String, val wanted: Boolean)

    private val channels = arrayOfNulls<Channel>(1 shl 12)

    private fun channelOf(wanted: Set<String>?): Channel {
        val at = xml.attribute(CHANNEL)
        if (at < 0) return Channel(ByteArray(0), "", wanted == null || "" in wanted)
        val from = xml.valueFrom(at)
        val to = xml.valueTo(at)
        val place = hash(xml.buf, from, to) and channels.size - 1
        channels[place]?.let { if (same(it.written, xml.buf, from, to)) return it }
        val key = xml.value(CHANNEL).orEmpty().trim().lowercase()
        return Channel(xml.buf.copyOfRange(from, to), key, wanted == null || key in wanted).also { channels[place] = it }
    }

    private fun time(name: ByteArray): Long {
        val at = xml.attribute(name)
        if (at < 0) return 0
        return xmltvTime(xml.buf, xml.valueFrom(at), xml.valueTo(at)).let { if (it == NO_TIME) parseXmltvTime(xml.value(name)) else it }
    }

    /** The elements of a programme that make its details, one after another. */
    private val detailXml = XmlBytes(ByteArray(1024))
    private val known = arrayOfNulls<Pair<ByteArray, EpgDetails>>(1 shl 8)

    private fun keepDetail(from: Int, to: Int) {
        val end = detailXml.limit + to - from
        if (end > detailXml.buf.size) detailXml.buf = detailXml.buf.copyOf(end * 2)
        xml.buf.copyInto(detailXml.buf, detailXml.limit, from, to)
        detailXml.limit = end
    }

    private fun detailsRead(): EpgDetails? {
        val length = detailXml.limit
        if (length == 0) return EpgDetails.NONE
        val place = hash(detailXml.buf, 0, length) and known.size - 1
        known[place]?.let { (written, details) -> if (same(written, detailXml.buf, 0, length)) return details }
        return details()?.also { known[place] = detailXml.buf.copyOf(length) to it }
    }

    private fun details(): EpgDetails? {
        val d = detailXml
        d.unknownEntitiesVanish = xml.unknownEntitiesVanish
        // An end tag is looked at with what follows it, and after the last one that is nothing.
        keepDetail(0, 1)
        val reader = XmltvDetailReader()
        var p = 0
        while (p < d.limit - 1) {
            p = d.skipText(p)
            if (p < 0) return null
            if (p == d.limit - 1) break
            when (d.buf[p + 1].toInt()) {
                '/'.code -> {
                    if (d.isEndOf(p, RATING)) reader.inRating = false
                    p++
                }
                '!'.code, '?'.code -> p = d.markup(p)
                else -> {
                    p = d.startTag(p)
                    if (p < 0) return null
                    val name = String(d.buf, d.nameFrom, d.nameTo - d.nameFrom, Charsets.ISO_8859_1)
                    val selfClosed = d.selfClosed
                    val hasText = !selfClosed && name in XmltvDetailReader.WITH_TEXT
                    if (hasText) p = d.elementText(p, d.nameFrom, d.nameTo)
                    if (p < 0) return null
                    reader.start(name, { d.value(it.toByteArray()) }) { if (hasText) d.text else "" }
                    if (selfClosed && name == "rating") reader.inRating = false
                }
            }
            if (p < 0) return null
        }
        return reader.result()
    }

    private fun hash(bytes: ByteArray, from: Int, to: Int): Int {
        var h = 0
        for (i in from until to) h = 31 * h + bytes[i]
        return h xor (h ushr 15)
    }

    private fun same(a: ByteArray, b: ByteArray, from: Int, to: Int): Boolean {
        if (a.size != to - from) return false
        for (i in a.indices) if (a[i] != b[from + i]) return false
        return true
    }

    private companion object {
        const val BUFFER = 64 * 1024
        const val LONGEST_ELEMENT = 1024 * 1024
        const val NO_TITLE = "—"

        val BYTE_ORDER_MARK = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val XML_START = "<?xm".toByteArray()
        val XML_DECLARATION = "<?xml ".toByteArray()
        val DECLARATION_PATTERN = Regex("<\\?xml\\s+version=(?:\"1.0\"|'1.0')(?:\\s+encoding=(?:\"([\\w-]+)\"|'([\\w-]+)'))?(?:\\s+standalone=(?:\"(?:yes|no)\"|'(?:yes|no)'))?\\s*\\?>")
        val UTF_8 = listOf("utf-8", "utf8")
        val DOCTYPE = "<!DOCTYPE".toByteArray()
        val DOCTYPE_PATTERN = Regex("<!DOCTYPE\\s+\\w+(\\s+SYSTEM\\s+\"[^\"]*\"|\\s+PUBLIC\\s+\"[^\"]*\"\\s+\"[^\"]*\")?\\s*>")

        val TV = "tv".toByteArray()
        val CHANNEL = "channel".toByteArray()
        val PROGRAMME = "programme".toByteArray()
        val ID = "id".toByteArray()
        val SRC = "src".toByteArray()
        val START = "start".toByteArray()
        val STOP = "stop".toByteArray()
        val DISPLAY_NAME = "display-name".toByteArray()
        val ICON = "icon".toByteArray()
        val TITLE = "title".toByteArray()
        val DESC = "desc".toByteArray()

        val RATING = "rating".toByteArray()
        val DETAILS = XmltvDetailReader.ELEMENTS.map { it.toByteArray() }.toTypedArray()

        /** What the lenient parser would act on wherever it stands, so it must not be passed over inside something else. */
        val CHANNEL_OR_PROGRAMME = arrayOf(CHANNEL, PROGRAMME)
        val INSIDE_CHANNEL = arrayOf(CHANNEL, PROGRAMME, DISPLAY_NAME, ICON)
        val INSIDE_PROGRAMME = arrayOf(CHANNEL, PROGRAMME, TITLE, DESC) + DETAILS

        val TRIMMED: (String) -> String = { it.trim() }
        val CLEANED: (String) -> String = { EpgText.clean(it).orEmpty() }
    }
}
