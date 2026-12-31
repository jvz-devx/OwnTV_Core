package tv.own.owntv.core.sync

import androidx.room.execSQL
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.computeContentHash
import tv.own.owntv.core.settings.GuideRetention
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import java.util.zip.GZIPOutputStream

/** Made-up playlists and guides, as untidy as real ones, and a digest of what an import stored of them. */
internal object ImportFixtures {
    private const val MINUTE = 60_000L
    private val WORDS = listOf(
        "News", "Morgen", "Film", "Über", "Krimi", "Live", "Sport", "Один", "Weather & more", "Quiz", "日本", "Show", "Café", "Nacht \uD83D\uDCFA",
    )

    private fun words(random: Random, count: Int) = (0 until count).joinToString(" ") { WORDS[random.nextInt(WORDS.size)] }

    private fun xml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")

    /**
     * Whether a programme's edge lies where a sync's answer depends on the minute it runs: around now, and
     * around the ends of the stored window. The fixtures have none there, so a digest holds all day.
     */
    private fun undecided(startMin: Int, stopMin: Int): Boolean {
        fun near(value: Int, hour: Int) = value > hour * 60 - 5 && value <= hour * 60 + 125
        return near(stopMin, 0) || near(stopMin, -6) || near(stopMin, -7 * 24) || near(startMin, GuideRetention.DEFAULT_DAYS * 24)
    }

    fun channelId(i: Int) = "ch$i.example"

    /** What the playlist calls guide channel [i]: some ask for a quality variant the guide does not name. */
    fun wantedId(i: Int) = if (i % 23 == 0) channelId(i) + "@hd" else channelId(i)

    /**
     * A gzipped XMLTV guide around [base] (a whole hour). [edition] changes titles, drops channels and moves
     * programmes. It holds case variants of one id, copies a minute apart, two titles at one start, broken
     * and far-off dates, details, and now and then a tag that is never closed.
     */
    fun guide(file: File, base: Long, channels: Int, hours: IntRange, seed: Int, edition: Int = 0, byTime: Boolean = false, shiftMin: Int = 0): File {
        val format = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun at(min: Int, zone: Int): String {
            val offset = listOf(0, 60, 330, -120)[zone]
            val text = format.format(Date(base + (min + offset) * MINUTE))
            return if (zone == 0) text + (if (min % 2 == 0) " +0000" else "") else
                text + " " + (if (offset < 0) "-" else "+") + "%02d%02d".format(Math.abs(offset) / 60, Math.abs(offset) % 60)
        }
        GZIPOutputStream(file.outputStream().buffered(1 shl 16), 1 shl 16).bufferedWriter().use { out ->
            out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv generator-info-name=\"test\">\n")
            val listed = (0 until channels).filter { edition == 0 || it % 19 != 0 }
            for (c in listed) {
                out.write("<channel id=\"${channelId(c)}\"><display-name>${xml("Kanal $c ÄÖ")}</display-name>")
                if (c % 3 == 0) out.write("<icon src=\"http://example.invalid/logo/$c.png\"/>")
                out.write("</channel>\n")
                if (c % 17 == 0) out.write("<channel id=\" ${channelId(c).uppercase()}\"><display-name>twice $c</display-name></channel>\n")
            }
            fun programme(id: String, startMin: Int, stopMin: Int, title: String, random: Random) {
                if (undecided(startMin, stopMin)) return
                val zone = random.nextInt(4)
                out.write("<programme start=\"${at(startMin, zone)}\" stop=\"${at(stopMin, zone)}\" channel=\"$id\"><title>${xml(title)}</title>")
                if (random.nextInt(4) != 0) out.write("<desc>${xml(words(random, 8 + random.nextInt(40)))}</desc>")
                if (random.nextInt(5) == 0) {
                    out.write("<category>${xml(words(random, 1))}</category><category lang=\"de\">Serie</category><date>${1950 + random.nextInt(75)}</date>")
                    out.write("<episode-num system=\"xmltv_ns\">${random.nextInt(9)}.${random.nextInt(20)}.</episode-num>")
                    out.write("<rating system=\"FSK\"><value>${random.nextInt(18)}</value></rating><length units=\"minutes\">${20 + random.nextInt(90)}</length>")
                }
                // The parser drops what follows until it finds its feet again, so once, near the end.
                if (startMin / 60 != hours.last - 9 || id != channelId(channels - 9)) out.write("</programme>\n") else out.write("<sub-title>never closed</programme>\n")
            }
            fun hour(c: Int, h: Int) {
                val random = Random(seed * 1_000_003L + c * 7919L + h)
                val id = if (c % 13 == 0 && h % 2 == 0) channelId(c).uppercase() else channelId(c)
                val start = h * 60 + shiftMin + random.nextInt(3)
                val changed = edition != 0 && random.nextInt(12) == 0
                val title = words(random, 1 + random.nextInt(4)) + (if (changed) " (neu)" else "")
                programme(id, start, start + 57, title, random)
                when (random.nextInt(40)) {
                    0 -> programme(id.uppercase(), start + 1, start + 59, title, random) // the same programme under another spelling
                    1 -> programme(id, start, start + 40, "Live: $title", random) // another title at the same start
                    2 -> programme(id, start + 20, start + 90, title, random) // the same title, overlapping
                    3 -> programme(id, start + 57, start + 60, title, random) // the same title right after: a real repeat
                    4 -> out.write("<programme start=\"2026\" stop=\"soon\" channel=\"$id\"><title>no date</title></programme>\n")
                    5 -> out.write("<programme start=\"${at(start + 30, 0)}\" stop=\"${at(start, 0)}\" channel=\"$id\"><title>backwards</title></programme>\n")
                    6 -> if (!undecided(start + 31, start + 9_000)) out.write("<programme start=\"${at(start + 31, 0)}\" stop=\"99991399235959 +0000\" channel=\"$id\"><title>for ever $h</title></programme>\n")
                    7 -> programme("stranger${random.nextInt(500)}.example", start, start + 30, title, random)
                }
            }
            if (byTime) for (h in hours) for (c in listed) hour(c, h) else for (c in listed) for (h in hours) hour(c, h)
            out.write("</tv>\n")
        }
        return file
    }

    /**
     * An M3U playlist of [entries] channels, films and episodes: the same name twice in one group, commas in
     * names, headers, DRM, numbers on some. [edition] drops, adds, moves, renames and retypes entries.
     */
    fun playlist(file: File, entries: Int, edition: Int = 0, vodOnly: Boolean = false): File {
        file.bufferedWriter(bufferSize = 1 shl 16).use { out ->
            out.write("\uFEFF#EXTM3U url-tvg=\"http://example.invalid/guide.xml\" catchup-correction=\"-1.5\"\n")
            for (n in 0 until entries) {
                // The second edition starts with some of the last entries and leaves others out.
                val i = if (edition == 0) n else (n + entries - 7) % entries
                val random = Random(i * 31L + 5)
                if (edition != 0 && random.nextInt(50) == 0) continue
                val renamed = if (edition != 0 && random.nextInt(60) == 0) " HD" else ""
                val kind = if (vodOnly) 6 + random.nextInt(4) else random.nextInt(10)
                val group = "Group, ${i / 200 % 40}"
                val id = i % (entries / 3 * 2 + 1) // every third name comes twice
                when {
                    kind < 6 -> {
                        val vodNow = edition != 0 && random.nextInt(80) == 0
                        val name = if (i % 9 == 0) "Live, Love, Kanal $id" else if (i % 101 == 0) "Doppel" else "Kanal $id Ä$renamed"
                        out.write("#EXTINF:-1 tvg-id=\"k$id.example\" tvg-name=\" Kanal $id \" tvg-logo=\"http://example.invalid/logo/$id.png\" group-title=\"$group\"")
                        if (edition != 0 && i % 7 == 0) out.write(" tvg-chno=\"$i\"")
                        if (i % 5 == 0) out.write(" catchup=\"append\" catchup-days=\"${i % 9}\" catchup-source=\"?utc=\${start}&x=a,b\"")
                        if (i % 33 == 0) out.write(" timeshift=\"3\" type=\"\"")
                        if (vodNow) out.write(" tvg-type=\"movie\"")
                        out.write(if (i % 57 == 0) ",\n" else ",$name\n")
                        if (i % 11 == 0) out.write("#EXTVLCOPT:http-user-agent=Agent $id\n#EXTGRP:ignored\n")
                        if (i % 77 == 0) out.write("#KODIPROP:inputstream.adaptive.license_type=clearkey\n#KODIPROP:inputstream.adaptive.license_key=0123456789abcdef0123456789abcdef:0123456789abcdef0123456789abcdef\n#KODIPROP:inputstream.adaptive.manifest_type=mpd\n")
                        out.write("http://example.invalid/live/$i.ts${if (i % 13 == 0) "|Referer=http%3A%2F%2Fexample.invalid%2F" else ""}\n")
                    }
                    kind < 9 -> {
                        val name = if (i % 4 == 0) "Movie $id, The (19${50 + i % 50})" else "Film $id Один (20${10 + i % 15})$renamed"
                        val tag = if (i % 2 == 0) "" else " tvg-type=\"movie\""
                        out.write("#EXTINF:-1$tag tvg-logo=\"http://example.invalid/poster/$id.jpg\" group-title=\"Films ${i / 300 % 30}\",$name\n")
                        out.write("http://example.invalid/movie/$i.${if (i % 2 == 0) "mp4" else "bin"}\n")
                    }
                    else -> {
                        val show = i / 60
                        out.write("#EXTINF:-1 type=\"series\" tvg-logo=\"http://example.invalid/show/$show.jpg\" group-title=\"Shows\",Show, $show S0${1 + i % 3}E${"%02d".format(i % 60)}$renamed\n")
                        out.write("http://example.invalid/series/$i.mkv\n")
                    }
                }
            }
        }
        return file
    }

    /** The answer of an Xtream panel to [action], with repeated ids and items in no or an unknown category. */
    fun panel(file: File, action: String?, items: Int, edition: Int): File {
        if (action == null) {
            file.writeText("{\"user_info\":{\"auth\":1,\"status\":\"Active\",\"max_connections\":\"2\"},\"server_info\":{\"timezone\":\"Europe/Berlin\"}}")
            return file
        }
        if (action.endsWith("_categories")) {
            val folders = (0 until 40).filter { edition == 0 || it != 5 }.map { JSONObject().put("category_id", "$it").put("category_name", "Folder $it") }
            file.writeText(JSONArray(folders).toString())
            return file
        }
        file.bufferedWriter(bufferSize = 1 shl 16).use { out ->
            out.write("[")
            var first = true
            for (n in 0 until items) {
                val i = if (edition == 0) n else (n + items - 3) % items
                val random = Random(i * 17L + 3)
                if (edition != 0 && random.nextInt(50) == 0) continue
                val id = if (random.nextInt(30) == 0) maxOf(0, i - 40) else i
                val name = "${words(random, 2)} $id${if (edition != 0 && random.nextInt(70) == 0) " neu" else ""}"
                val item = JSONObject().put("num", i).put("name", name)
                    .put("category_id", if (random.nextInt(90) == 0) "" else "${i.toLong() * 40 / items}")
                when (action) {
                    "get_live_streams" -> item.put("stream_id", id).put("stream_icon", "http://example.invalid/$id.png").put("epg_channel_id", "k$id.example").put("tv_archive", i % 2).put("tv_archive_duration", 7)
                    "get_vod_streams" -> item.put("stream_id", id).put("stream_icon", "http://example.invalid/$id.jpg").put("rating", "${i % 10}.5").put("added", "${1_700_000_000L + i}").put("container_extension", "mkv")
                    else -> item.put("series_id", id).put("cover", "http://example.invalid/$id.jpg").put("plot", words(random, 12)).put("rating", "${i % 10}").put("last_modified", "${1_700_000_000L + i}")
                }
                if (first) first = false else out.write(",")
                out.write(item.toString())
            }
            out.write("]")
        }
        return file
    }

    private val TABLES = linkedMapOf(
        "categories" to "id,sourceId,mediaType,name,remoteId,sortOrder",
        "channels" to "id,sourceId,categoryId,name,logoUrl,streamUrl,epgChannelId,number,remoteId,sortOrder,catchup,catchupDays,catchupSource,catchupType,httpHeaders,drmConfig,manifestType,directSource,contentHash,catchupCorrectionMin,providerName,nameKey",
        "movies" to "id,sourceId,categoryId,name,posterUrl,year,rating,plot,streamUrl,containerExt,remoteId,addedAt,sortOrder,httpHeaders,drmConfig,manifestType,contentHash,canonicalTitle,titleSignature,parsedYear,nameKey",
        "series" to "id,sourceId,categoryId,name,posterUrl,year,rating,plot,remoteId,sortOrder,contentHash,addedAt,canonicalTitle,titleSignature,parsedYear,nameKey",
        "seasons" to "id,seriesId,seasonNumber,name",
        "episodes" to "id,seriesId,seasonId,seasonNumber,episodeNumber,name,streamUrl,httpHeaders,drmConfig,manifestType,imageUrl",
    )

    /**
     * Every stored playlist row, column by column, as "rows:digest" per table. Without [categoryIds] a category
     * is known by its kind and name: its row id depends on how many entries were read before it was written.
     */
    fun catalogDigest(db: OwnTVDatabase, categoryIds: Boolean = true): String = TABLES.entries.joinToString(" ") { (table, columns) ->
        val wanted = if (categoryIds) columns else columns.split(",").filter { it != "contentHash" && (it != "id" || table != "categories") }.joinToString(",") {
            if (it == "categoryId") "(SELECT c.mediaType || c.remoteId FROM categories c WHERE c.id = categoryId)" else it
        }
        digest(db, "SELECT $wanted FROM $table ORDER BY ${if (categoryIds || table != "categories") "id" else "sourceId,mediaType,remoteId"}")
    }

    /** Every stored guide row; times count from [base], and a row's own hash is checked instead of printed. */
    fun guideDigest(db: OwnTVDatabase, base: Long, ids: Boolean = true): String = runBlocking {
        db.useReaderConnection { connection ->
            val sha = MessageDigest.getInstance("SHA-256")
            var rows = 0
            connection.usePrepared(
                "SELECT id,sourceId,epgChannelId,startMs,stopMs,title,description,categories,year,rating,lengthMin,episode,contentHash FROM epg_programmes " +
                    if (ids) "ORDER BY id" else "ORDER BY sourceId,epgChannelId,startMs",
            ) { s ->
                fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
                fun int(i: Int) = if (s.isNull(i)) null else s.getLong(i).toInt()
                while (s.step()) {
                    val row = EpgProgrammeEntity(
                        s.getLong(0), s.getLong(1), s.getText(2), s.getLong(3), s.getLong(4), s.getText(5), text(6), s.getLong(12).toInt(),
                        text(7), int(8), text(9), int(10), text(11),
                    )
                    // 0 is how a row topped up from the saved feed is stored: the next sync writes it once more.
                    check(row.contentHash == row.computeContentHash() || row.contentHash == 0) { row }
                    sha.update(row.copy(id = if (ids) row.id else 0, startMs = row.startMs - base, stopMs = if (row.stopMs > base * 2) -1 else row.stopMs - base, contentHash = if (row.contentHash == 0) 0 else 1).toString().toByteArray())
                    rows++
                }
            }
            "$rows:${hex(sha)}"
        }
    } + " " + digest(db, "SELECT ${if (ids) "id," else ""}sourceId,epgChannelId,displayName,iconUrl,normName,normId FROM epg_channels ORDER BY sourceId,epgChannelId")

    private fun digest(db: OwnTVDatabase, sql: String): String = runBlocking {
        db.useReaderConnection { connection ->
            val sha = MessageDigest.getInstance("SHA-256")
            var rows = 0
            connection.usePrepared(sql) { s ->
                while (s.step()) {
                    for (i in 0 until s.getColumnCount()) sha.update((if (s.isNull(i)) "\u0000" else s.getText(i) + "\u0001").toByteArray())
                    rows++
                }
            }
            "$rows:${hex(sha)}"
        }
    }

    private fun hex(sha: MessageDigest) = sha.digest().take(8).joinToString("") { "%02x".format(it) }

    fun exec(db: OwnTVDatabase, vararg sql: String) = runBlocking { db.useWriterConnection { c -> sql.forEach { c.execSQL(it) } } }
}

/** An HTTP client whose every answer is the file [answer] gives for the address. Nothing leaves this machine. */
internal fun answeringClient(answer: (url: String) -> File): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
    val file = answer(chain.request().url.toString())
    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(file.source().buffer().asResponseBody(null, file.length())).build()
}.build()
