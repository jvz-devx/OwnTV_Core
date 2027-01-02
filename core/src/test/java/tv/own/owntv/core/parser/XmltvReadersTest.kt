package tv.own.owntv.core.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import tv.own.owntv.core.database.entity.programmeContentHash
import tv.own.owntv.core.util.TextHash
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

/** A guide read from its bytes gives what the lenient parser gives for it, whatever the feed looks like. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XmltvReadersTest {

    /** Hands out a few bytes at a time, and fails at the end when [cut]. */
    private class Trickle(bytes: ByteArray, private val random: Random, private val cut: Boolean, private val most: Int = 900) : FilterInputStream(ByteArrayInputStream(bytes)) {
        override fun available() = if (most == 1) 0 else super.available()
        override fun read(): Int = super.read().also { if (it < 0 && cut) throw IOException("cut") }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, if (len == 0) 0 else 1 + random.nextInt(minOf(len, most))).also { if (it < 0 && cut) throw IOException("cut") }
    }

    private fun read(input: InputStream, filter: Set<String>?, leniently: Boolean): List<String> = runBlocking {
        val seen = ArrayList<String>()
        val end = runCatching {
            XmltvParser.parse(
                input,
                onChannel = { id, name, icon -> seen += "channel ${listOf(id, name, icon)}" },
                onProgramme = { p ->
                    val title = p.title
                    assertEquals(title, TextHash.of(title), p.titleHash)
                    assertEquals(title, programmeContentHash(title.hashCode(), p.description.hashCode(), p.stopMs, p.details), p.contentHash)
                    seen += "programme ${listOf(p.channelKey, p.startMs, p.stopMs, title, p.description, p.details)}"
                },
                channelFilter = filter,
                leniently = leniently,
            )
        }
        if (end.exceptionOrNull() is AssertionError) throw end.exceptionOrNull()!!
        seen + end.fold({ it.toString() }, { "failed: ${it.javaClass.simpleName}" })
    }

    /** [plain] is [feed] with the closing tags that only look like one, before its first element, made something else. */
    private fun compare(feed: ByteArray, random: Random, cut: Boolean = false, plain: ByteArray = feed) {
        ShadowLog.reset() // it keeps every line
        // What is before the first element says nothing about how the feed ends, once the elements are being read.
        val begun = XmltvScanner(ByteArrayInputStream(feed)).open()
        val judged = if (begun) plain else feed
        for (filter in listOf(null, setOf("a.tv", "b.tv", "é"))) {
            val expected = read(Trickle(feed, random, cut), filter, leniently = true).dropLast(1) + read(Trickle(judged, random, cut), filter, leniently = true).last()
            val actual = read(Trickle(feed, random, cut), filter, leniently = false)
            if (expected == actual) continue
            // Where the lenient parser gives up, whether it had seen the closing tag by then depends on how much it was given at a time.
            val byteByByte = read(Trickle(judged, random, cut, most = 1), filter, leniently = true)
            if (byteByByte == actual) continue
            if (expected.dropLast(1) == actual.dropLast(1)) {
                // Given up before the first element: nothing is read, so nothing is kept or removed by it.
                if (!begun && expected.last().replace("complete=true", "complete=false") == actual.last().replace("complete=true", "complete=false") && "programmes=0" in actual.last()) continue
                // Given up just before the connection dropped, or not: incomplete both ways.
                if (cut && "complete=false" in expected.last() && actual.last() == "failed: IOException") continue
            }
            assertEquals(String(feed), expected.joinToString("\n"), actual.joinToString("\n"))
        }
    }

    // --- Feeds put together at random. [odd] = how often something that is not XML. ---

    private class Feeds(private val r: Random, private val odd: Double) {
        private fun one(vararg of: String) = of[r.nextInt(of.size)]

        private fun words(): String = buildString {
            repeat(r.nextInt(7)) {
                append(
                    one(
                        "News", "The", "Über", "Один", "日本", "📺", "a", "1", " ", "  ", "\t", "\n", "\r\n", "\r", "\u00A0", "\u3000", "\\n", "\\r\\n", "\\", "]]&gt;", "]", "#", ";",
                        "&amp;", "&lt;b&gt;", "&#39;", "&#x1F4FA;", "&quot;", "&apos;", "&nbsp;", "&eacute;", "& ", "&", "&amp", "&#160;", "AT&T;", "%", ">", "'", "\"", "=",
                    ),
                )
                if (r.nextInt(3) > 0) append(' ')
            }
            if (r.nextDouble() < odd) append(one("&#xZZ;", "&#;", "&#99999999999;", "<", "<br>", "<b>x</b>", "</", "<br/>", "]]>"))
        }

        private fun text(): String = when (r.nextInt(12)) {
            0 -> "<![CDATA[${words().replace("]]>", "")}]]>"
            1 -> words() + "<!-- ${words().replace("--", "")} -->" + words()
            2 -> words() + "<![CDATA[x < y & z]]>" + words() + "<?pi x?>"
            else -> words()
        }

        private fun space() = one("", "", "", " ", "\n", "\n  ")

        private fun attributes(vararg all: Pair<String, String>): String = buildString {
            for ((name, value) in all.toList().shuffled(r)) {
                if (r.nextInt(25) == 0) continue
                val quote = one("\"", "\"", "\"", "'")
                append(one(" ", " ", " ", "  ", "\n")).append(name).append(one("=", "=", "=", " = ")).append(quote).append(value.replace(quote, "")).append(quote)
                if (r.nextInt(30) == 0) append(" $name=\"again\"")
                if (r.nextDouble() < odd) append(one(" x", " x=1", " x='&#xZ;'", " =", "/", " x=\"<\""))
            }
            append(one("", "", "", " "))
        }

        private fun element(name: String, text: String = text(), vararg attributes: Pair<String, String>): String {
            val start = "<$name" + attributes(*attributes)
            if (r.nextInt(20) == 0) return "$start/>"
            val end = if (r.nextDouble() < odd) one("", "</$name", "</${name.uppercase()}>", "</x>", "</ $name>", "</$name x>") else "</$name${one("", "", "", " ")}>"
            return "$start>$text$end"
        }

        private fun id() = one("a.tv", "a.tv", "A.tv", " b.tv ", "b.tv", "c.tv", "é", "&#97;.tv", "a&amp;b", "", "d\u00A0")

        private fun time(hour: Int) = "202701%02d%02d0000".format(1 + hour / 24, hour % 24) + one(" +0000", " +0000", " +0200", "", "+0100", " -0330", " +00", "x", " UTC")

        private fun channel(): String = element(
            "channel",
            buildString {
                repeat(r.nextInt(4)) {
                    append(space())
                    append(
                        when (r.nextInt(5)) {
                            0 -> element("icon", "", "src" to one("http://x/${r.nextInt(9)}.png", "HTTPS://x/a?b=1&amp;c=2", "logo.png", " http://x "))
                            1 -> element("url", "http://x")
                            else -> element("display-name", text(), "lang" to "nl")
                        },
                    )
                }
                append(space())
            },
            "id" to id(),
        )

        private fun detail(): String = when (r.nextInt(14)) {
            0, 1 -> element("category", attributes = arrayOf("lang" to "en"))
            2 -> element("category", one("Series", "Film", "series", " Film "))
            3 -> element("date", one("2024", "20240101", "x", " 1999 ", "18"))
            4 -> element("rating", space() + one("", "", element("rating-extra", "x"), element("ratings", "18"), "<rating.x/>") + element("value", one("16", "TV-MA", " 12+ ", "")) + space() + one("", "<icon src=\"x\"/>", "<icon src='x'></icon>") + one("", element("value", "18")), "system" to one("FSK", "", "MPAA &amp; x"))
            5 -> element("star-rating", element("value", "3/5"))
            6 -> element("length", one("95", "x", " 7200 ", "-1"), "units" to one("minutes", "seconds", "hours", "Hours "))
            7 -> element("episode-num", one("0.2.0/1", "1 . 4 .", "S1E3", "..", ".5."), "system" to one("xmltv_ns", "onscreen", "XMLTV_NS", "other"))
            8 -> element("credits", space() + element("actor") + space() + element("director"))
            9 -> element("sub-title")
            10 -> element("previously-shown", "", "start" to "2020")
            11 -> "<!-- <title>no</title> -->"
            12 -> element("desc")
            else -> if (r.nextDouble() < odd * 3) one(element("title", element("b")), element("credits", element("title")), element("rating", element("category")), "text", "&#xZ;", "<?xml version='1.0'?>", "<!DOCTYPE x>", "<title>") else element("title")
        }

        private fun programme(): String {
            val hour = r.nextInt(200)
            val children = ArrayList<String>()
            if (r.nextInt(15) > 0) children += element("title", attributes = arrayOf("lang" to "de"))
            if (r.nextInt(4) > 0) children += element("desc", attributes = arrayOf("lang" to "de"))
            repeat(r.nextInt(5)) { children += detail() }
            if (r.nextInt(6) == 0) children.shuffle(r)
            return element("programme", children.joinToString("") { space() + it } + space(), "start" to time(hour), "stop" to time(hour + r.nextInt(-1, 4)), "channel" to id(), "x" to "y")
        }

        /** What looks like the end of a feed and is not. The star tells it from a real one. */
        private fun decoy(): String = if (r.nextInt(3) > 0) "" else one("<!-- closes </tv>* -->", "<!-- <tv/>* -->", "<?pi </tv>* ?>", "<!-- <tv></tv>* -->\n")

        private fun prologue(): String = one("", "", "", "\uFEFF") +
            one("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n", "<?xml version=\"1.0\" encoding='utf-8' ?>", "<?xml version=\"1.0\"?>", "", "\n", if (r.nextDouble() < odd) "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>" else "") +
            one("", "", "<!DOCTYPE tv SYSTEM \"xmltv.dtd\">\n", "<!DOCTYPE tv>", "<!-- made by x -->", "<!DOCTYPE tv PUBLIC \"a\" \"b\">", "<!DOCTYPE tv SYSTEM \"</tv>*\">", if (r.nextDouble() < odd * 3) "<!DOCTYPE tv [<!ENTITY nbsp \"N\">]>" else "") + decoy() +
            (if (r.nextDouble() < odd) one("<TV>", "<x>", "text<tv>", "<tv/>") else "<tv" + attributes("generator-info-name" to one("x", "x", "x", "makes </tv>* files")) + ">")

        fun next(): String = buildString {
            append(prologue())
            repeat(r.nextInt(6)) { append(space()).append(channel()) }
            if (r.nextInt(3) == 0) append(element("programme", "<title>long</title><desc>${"Words. ".repeat(200)}</desc>", "start" to time(1), "stop" to time(3), "channel" to "a.tv"))
            repeat(r.nextInt(14)) { append(space()).append(if (r.nextInt(12) == 0) channel() else programme()) }
            if (r.nextDouble() < odd) append(one("text", "&amp;", "&#xZ;", "<other><programme/></other>"))
            append(space()).append(one("</tv>", "</tv>", "</tv>\n", "</tv ><!-- end -->", "", "</TV>", "</tv><tv><channel id=\"late\"/></tv>"))
        }
    }

    private val times = (System.getenv("OWNTV_FEEDS") ?: "3000").toInt()

    @Test
    fun `well-formed feeds`() {
        val random = Random(1)
        val feeds = Feeds(random, odd = 0.0)
        repeat(times) { feeds.next().let { compare(it.toByteArray(), random, plain = plain(it)) } }
    }

    private fun plain(feed: String): ByteArray = feed.replace("</tv>*", "</xx>*").replace("<tv/>*", "<xx/>*").toByteArray()

    @Test
    fun `feeds with things in them that are not XML`() {
        val random = Random(2)
        for (odd in listOf(0.005, 0.05)) Feeds(random, odd).let { feeds -> repeat(times) { feeds.next().let { compare(it.toByteArray(), random, plain = plain(it)) } } }
    }

    @Test
    fun `feeds that stop anywhere`() {
        val random = Random(3)
        val feeds = Feeds(random, odd = 0.002)
        // Cut behind the name of an attribute, the lenient parser gives it the value of an attribute it read earlier.
        val inAttribute = Regex("<[^<>]*\\s[\\w-]+\\s*=?\\s*$")
        repeat(times) {
            val whole = feeds.next()
            val feed = whole.toByteArray()
            val end = random.nextInt(feed.size + 1)
            val part = feed.copyOf(end)
            if (!inAttribute.containsMatchIn(String(part))) compare(part, random, cut = feed.size % 2 == 0, plain = plain(whole).copyOf(end))
        }
    }

    /** A feed that stops halfway must not count as whole because something before its first element looks like the end. */
    @Test
    fun `a feed cut at any place is as whole as its end says`() {
        val body = (1..12).joinToString("\n", "<channel id=\"a.tv\"><display-name>A</display-name></channel>\n") {
            "<programme start=\"202701${10 + it}200000\" stop=\"202701${10 + it}210000\" channel=\"a.tv\"><title>Show $it</title><desc>${"Some words. ".repeat(8)}</desc></programme>"
        } + "\n</tv>\n"
        for (prologue in listOf(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE tv SYSTEM \"xmltv.dtd\">\n<tv>", "<!-- plain --><tv generator-info-name=\"x\">",
            "<!-- closes </tv>* example --><tv>", "<!-- <tv/>* --><tv>", "<!-- template: <tv><programme/></tv>* -->\n<tv>", "<?made by=\"</tv>*\"?><tv>",
            "<!DOCTYPE tv SYSTEM \"</tv>*\"><tv>", "<tv generator-info-name=\"makes </tv>* files\">",
        )) {
            val feed = (prologue + body).toByteArray()
            val plain = plain(prologue + body)
            for (end in prologue.length..feed.size) {
                val old = read(ByteArrayInputStream(feed, 0, end), null, leniently = true)
                // Right behind the first tag the scanner has not begun yet, and nothing was read that could be lost.
                val begun = XmltvScanner(ByteArrayInputStream(feed, 0, end)).open()
                // It leaves a name with a tag in it to the lenient parser altogether.
                assertTrue("$prologue cut at $end", begun || end < prologue.length + 9 || "SYSTEM \"</" in prologue)
                val expected = if (begun) read(ByteArrayInputStream(plain, 0, end), null, leniently = true) else old
                val actual = read(ByteArrayInputStream(feed, 0, end), null, leniently = false)
                // The programmes as the lenient parser reads them, and the end as it judges it without the lookalike.
                if (old.dropLast(1) + expected.last() != actual) assertEquals("$prologue cut at $end", (old.dropLast(1) + expected.last()).joinToString("\n"), actual.joinToString("\n"))
            }
            ShadowLog.reset()
        }
    }

    @Test
    fun `a tag that begins like another one is another one`() {
        fun details(inside: String) = read(ByteArrayInputStream("<tv><programme start=\"20270101000000\" stop=\"20270101010000\" channel=\"a.tv\"><title>x</title>$inside</programme></tv>".toByteArray()), null, leniently = false).first()
        assertTrue(details("<rating system=\"FSK\"><rating-extra>x</rating-extra><value>16</value></rating>"), "FSK 16" in details("<rating system=\"FSK\"><rating-extra>x</rating-extra><value>16</value></rating>"))
        for (inside in listOf("<rating><ratings/><value>16</value></rating >", "<rating><rating.a></rating.a><value>16</value></rating>", "<categoryx>a</categoryx><category>b</category>", "<dates>1999</dates>", "<title-x>y</title-x>", "<descr>y</descr>", "<lengthy>9</lengthy>")) {
            val feed = "<tv><programmes/><channels id=\"q\"/><programme start=\"20270101000000\" stop=\"20270101010000\" channel=\"a.tv\"><title>x</title>$inside</programme></tv>".toByteArray()
            assertEquals(inside, read(ByteArrayInputStream(feed), null, leniently = true), read(ByteArrayInputStream(feed), null, leniently = false))
        }
    }

    @Test
    fun `feeds with damaged bytes`() {
        val random = Random(4)
        val feeds = Feeds(random, odd = 0.0)
        repeat(times) {
            val whole = feeds.next()
            val feed = whole.toByteArray()
            val plain = plain(whole)
            repeat(1 + random.nextInt(3)) {
                val at = random.nextInt(feed.size)
                feed[at] = if (random.nextBoolean()) random.nextInt(256).toByte() else "<>&\"'/= ;#".random(random).code.toByte()
                plain[at] = feed[at]
            }
            // An id that became a<tv"/> looks like the end to a search for it, though only until it has been read.
            if (!Regex("<tv[\"']\\s*/>").containsMatchIn(String(feed))) compare(feed, random, plain = plain)
        }
    }

    @Test
    fun `an element longer than the buffer`() {
        val long = "Long words. ".repeat(12_000)
        val programme = "<programme start=\"20270101000000\" stop=\"20270101010000\" channel=\"a.tv\"><title>x</title><desc>$long</desc></programme>"
        val feed = "<tv>$programme${programme.replace("words", "wörds")}<programme channel=\"a.tv\" start=\"${"9".repeat(1_500_000)}\"/>$programme</tv>".toByteArray()
        assertEquals(read(ByteArrayInputStream(feed), null, leniently = true), read(ByteArrayInputStream(feed), null, leniently = false))
    }

    /** The point of it: what is stored already costs no memory to read. */
    @Test
    fun `programmes nobody asks the text of leave no garbage`() = runBlocking {
        val feed = buildString {
            append("<tv>")
            repeat(20_000) { append("<programme start=\"20270101000000 +0000\" stop=\"20270101010000 +0000\" channel=\"ch${it / 100}.tv\"><title lang=\"en\">Title number $it</title><desc lang=\"en\">Some fifty words of this programme, number $it.</desc><category>Series</category></programme>\n") }
            append("</tv>")
        }.toByteArray()
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        var sum = 0L
        suspend fun run() = XmltvParser.parse(ByteArrayInputStream(feed), { _, _, _ -> }, { sum += it.contentHash + it.titleHash })
        // The least of a few runs: until it is compiled, the code around the reader makes garbage of its own.
        val each = (1..6).minOf {
            val before = threads.currentThreadAllocatedBytes
            assertEquals(20_000, run().programmes)
            (threads.currentThreadAllocatedBytes - before) / 20_000
        }
        assertTrue("$each bytes for each programme", each < 60)
    }

    /** OWNTV_GUIDE=<file> compares a whole guide. */
    @Test
    fun `a real guide`() {
        val guide = System.getenv("OWNTV_GUIDE")?.let(::File) ?: return
        assertEquals(digest(guide, leniently = true), digest(guide, leniently = false))
    }

    private fun digest(guide: File, leniently: Boolean): String = runBlocking {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val feed = guide.inputStream().use { input ->
            XmltvParser.parse(
                input,
                onChannel = { id, name, icon -> sha.update("$id|$name|$icon\n".toByteArray()) },
                onProgramme = { p -> sha.update("${p.channelKey}|${p.startMs}|${p.stopMs}|${p.title}|${p.description}|${p.details}|${p.contentHash}|${p.titleHash}\n".toByteArray()) },
                channelFilter = null,
                leniently = leniently,
            )
        }
        feed.toString() + sha.digest().joinToString("") { "%02x".format(it) }
    }
}
