package tv.own.owntv.core.download

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.live.WatchSession
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.DownloadStatus
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver

/** Whole downloads from a server on this machine. */
class DownloadEngineRunTest {

    private val dir = Files.createTempDirectory("downloads").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = ServerSocket(0)
    @Volatile private var film = ByteArray(0)
    @Volatile private var ranges = true
    /** The first byte of every range asked for, in order. */
    private val asked = CopyOnWriteArrayList<Long>()
    /** Sends the bytes from the first to before the second; a test gives its own to be slow or to fail. */
    @Volatile private var send: (Int, Int, OutputStream) -> Unit = { from, until, out -> out.write(film, from, until - from) }

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        val request = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        val range = request.first { it.startsWith("Range: ") }.substringAfter("bytes=")
                        val from = if (ranges) range.substringBefore('-').toInt() else 0
                        val until = range.substringAfter('-').toIntOrNull()?.plus(1)?.takeIf { ranges } ?: film.size
                        asked += from.toLong()
                        socket.getOutputStream().apply {
                            val head = if (ranges) "206 Partial Content\r\nContent-Range: bytes $from-${until - 1}/${film.size}" else "200 OK"
                            write("HTTP/1.1 $head\r\nContent-Length: ${until - from}\r\nConnection: close\r\n\r\n".toByteArray())
                            send(from, until, this)
                            flush()
                        }
                    }
                    socket.close()
                }
            }
        }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        server.close()
        dir.deleteRecursively()
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args -> answer(method.name, args ?: emptyArray()) } as T

    private val preferences = fake<SharedPreferences> { name, args -> if (name == "getString") args[1] else null }
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = dir
        override fun getCacheDir() = dir
        override fun getSystemService(name: String): Any? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }

    private val file = File(dir, "Film.mkv")
    @Volatile private var row = DownloadEntity(
        id = 1, profileId = 1, mediaType = MediaType.MOVIE, itemId = 7, title = "Film",
        streamUrl = "http://127.0.0.1:${server.localPort}/film", filePath = file.absolutePath, status = DownloadStatus.QUEUED,
    )
    /** The byte counts written down while it runs. */
    private val written = CopyOnWriteArrayList<Long>()

    private val downloads = fake<DownloadDao> { name, args ->
        when (name) {
            "pending" -> listOf(row).filter { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING }
            "getById" -> row
            "upsert" -> { row = args[0] as DownloadEntity; 1L }
            "updateProgress" -> {
                if (args[1] == DownloadStatus.RUNNING) written += args[2] as Long
                row = row.copy(
                    status = args[1] as DownloadStatus, downloadedBytes = args[2] as Long, totalBytes = args[3] as Long,
                    reason = args[5] as DownloadReason?, httpCode = args[6] as Int?,
                )
                Unit
            }
            else -> error("not expected: $name")
        }
    }

    private val engine: DownloadEngine by lazy {
        val client = OkHttpClient()
        val stalker = StalkerClient(client)
        DownloadEngine(
            context = context,
            downloadDao = downloads,
            client = client,
            sourceDao = fake<SourceDao> { _, _ -> null },
            movieDao = fake<MovieDao> { _, _ -> null },
            seriesDao = fake<SeriesDao> { _, _ -> null },
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            activityTracker = DownloadActivityTracker(),
            watchSession = WatchSession(),
            openStreams = OpenStreamRegistry(),
            settings = SettingsRepository(context, LocaleStore(preferences, null)),
            jellyfin = JellyfinClient(context, client),
            downloadServer = DownloadServer(client, DownloadServerProfileStore(context)),
            connectivity = ConnectivityObserver(context),
        )
    }

    private fun run(seconds: Long = 60, onProgress: (DownloadProgress) -> Unit = {}) =
        runBlocking { withTimeout(seconds * 1_000) { engine.drainQueue(onProgress) } }

    private fun assertWhole() {
        assertEquals(DownloadStatus.COMPLETED, row.status)
        assertEquals(film.size.toLong(), row.downloadedBytes)
        assertArrayEquals(film, file.readBytes())
    }

    /** In pieces of a twentieth of a second each. */
    private fun drip(from: Int, until: Int, out: OutputStream) {
        for (at in from until until step 100_000) {
            Thread.sleep(50)
            out.write(film, at, minOf(100_000, until - at))
            out.flush()
        }
    }

    @Test
    fun `the pill hears of every half second, the table of the beginning and the end`() {
        ranges = false
        film = Random(1).nextBytes(6_000_000)
        send = ::drip
        val told = CopyOnWriteArrayList<Long>()
        run { told += it.downloadedBytes }
        assertWhole()
        assertTrue("told ${told.size} times", told.size >= 6)
        assertTrue("written ${written.size} times", written.size <= 3)
    }

    @Test
    fun `stopping writes down how far the file got`() = runBlocking {
        ranges = false
        film = Random(2).nextBytes(20_000_000)
        send = ::drip
        val work = scope.launch { engine.drainQueue {} }
        while (file.length() < 3_000_000) Thread.sleep(20)
        engine.suspendTransfer(1)
        assertEquals(DownloadStatus.RUNNING, row.status)
        assertEquals(file.length(), row.downloadedBytes)
        work.cancel()
    }
}
