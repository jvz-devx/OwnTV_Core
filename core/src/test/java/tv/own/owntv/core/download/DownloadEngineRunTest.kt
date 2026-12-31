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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    /** Runs after the row was read and before the reader has it. */
    @Volatile private var onRead: () -> Unit = {}

    /** Runs while the queue has chosen the download and looks up its film. */
    @Volatile private var onChosen: () -> Unit = {}

    private val downloads = fake<DownloadDao> { name, args ->
        when (name) {
            "pending" -> listOf(row).filter { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING }
            "getById" -> row.also { onRead() }
            "upsert" -> { row = args[0] as DownloadEntity; 1L }
            "updateProgress" -> {
                if (args[1] == DownloadStatus.RUNNING) written += args[2] as Long
                row = row.copy(
                    status = args[1] as DownloadStatus, downloadedBytes = args[2] as Long, totalBytes = args[3] as Long,
                    reason = args[5] as DownloadReason?, httpCode = args[6] as Int?,
                )
                Unit
            }
            "updateBytesWhileRunning" -> {
                if (row.status == DownloadStatus.RUNNING) row = row.copy(downloadedBytes = args[1] as Long)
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
            movieDao = fake<MovieDao> { _, _ -> onChosen(); null },
            seriesDao = fake<SeriesDao> { _, _ -> null },
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            activityTracker = DownloadActivityTracker(),
            watchSession = WatchSession(),
            openStreams = OpenStreamRegistry(),
            settings = SettingsRepository(context, LocaleStore(preferences, null)),
            jellyfin = JellyfinClient(context, client),
            downloadServer = DownloadServer(client, DownloadServerProfileStore(context)),
            connectivity = ConnectivityObserver(context),
        ).apply { blockRoom = BlockRoom.PLENTY; rampIntervalMs = 300 }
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

    @Test
    fun `a pause while a download stopped by the system still writes down how far it got stays a pause`() = runBlocking {
        ranges = false
        film = Random(8).nextBytes(20_000_000)
        send = ::drip
        val work = scope.launch { engine.drainQueue {} }
        while (file.length() < 1_000_000) Thread.sleep(20)
        val reading = CountDownLatch(1)
        val paused = CountDownLatch(1)
        onRead = {
            reading.countDown()
            paused.await(1, TimeUnit.SECONDS)
        }
        work.cancel()
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        Thread.sleep(100) // the queue itself has ended by now
        // What DownloadManager does for a pause.
        engine.suspendTransfer(1)
        downloads.updateProgress(1, DownloadStatus.PAUSED, file.length(), row.totalBytes, 0, null, null)
        engine.release(1)
        paused.countDown()
        work.join()
        assertEquals(DownloadStatus.PAUSED, row.status)
    }

    @Test
    fun `a pause while the queue has just chosen the download stays a pause`() {
        film = Random(10).nextBytes(1_000_000)
        for (done in listOf(false, true)) {
            row = row.copy(status = DownloadStatus.QUEUED)
            onChosen = {
                onChosen = {}
                // What DownloadManager does for a pause: only begun, or done already.
                runBlocking {
                    engine.suspendTransfer(1)
                    if (done) {
                        downloads.updateProgress(1, DownloadStatus.PAUSED, 0, row.totalBytes, 0, null, null)
                        engine.release(1)
                    }
                }
            }
            run()
            assertEquals(if (done) DownloadStatus.PAUSED else DownloadStatus.QUEUED, row.status)
            assertEquals("connections", 0, asked.size)
            engine.release(1)
        }
    }

    @Test
    fun `a new worker waits until the one before it has let go of the file`() = runBlocking {
        ranges = false
        film = Random(9).nextBytes(2_000_000)
        val goOn = CountDownLatch(1)
        send = { from, until, out ->
            // The first connection falls silent halfway.
            if (asked.size == 1) {
                out.write(film, from, 1_000_000)
                out.flush()
                goOn.await(5, TimeUnit.SECONDS)
            } else {
                out.write(film, from, until - from)
            }
        }
        val work = scope.launch { engine.drainQueue {} }
        while (file.length() < 1_000_000) Thread.sleep(20)
        Thread.sleep(100) // now it waits for more
        work.cancel()
        val next = scope.launch { engine.drainQueue {} }
        Thread.sleep(500)
        assertEquals("connections", 1, asked.size)
        goOn.countDown()
        withTimeout(20_000) { next.join() }
        assertWhole()
    }

    @Test
    fun `a download in pieces that is stopped while it reports its progress ends`() = runBlocking {
        film = Random(7).nextBytes(50_000_000)
        val work = scope.launch {
            val drain = coroutineContext.job
            engine.drainQueue { drain.cancel() }
        }
        assertNotNull("still running", withTimeoutOrNull(10_000) { work.join() })
        assertTrue("${file.length()} bytes", file.length() < film.size)
    }

    /** Counts the requests that are open at the same time, beyond the first one that only asks for the size. */
    private class Open {
        private var now = 0
        var most = 0
            private set

        @Synchronized fun one() { now++; most = maxOf(most, now) }
        @Synchronized fun less() { now-- }
    }

    @Test
    fun `a file in pieces over several connections is the same file`() {
        film = Random(3).nextBytes(50_000_001)
        val open = Open()
        send = { from, until, out ->
            open.one()
            try { drip(from, until, out) } finally { open.less() }
        }
        run()
        assertWhole()
        assertTrue("${open.most} at once", open.most > 1)
    }

    @Test
    fun `a connection that breaks does not stop the ones that go on`() {
        film = Random(4).nextBytes(60_000_000)
        val broken = CopyOnWriteArrayList<Long>()
        send = { from, until, out ->
            // The third piece breaks halfway, the first time, once others are on their way.
            if (from == 3 * PIECE && broken.addIfAbsent(from.toLong())) {
                Thread.sleep(1_500)
                out.write(film, from, PIECE / 2)
                out.flush()
            } else {
                drip(from, until, out)
            }
        }
        run()
        assertWhole()
        assertEquals("fetched twice", 2, asked.count { it == 3L * PIECE })
    }

    @Test
    fun `a download that was stopped goes on where the file ends`() {
        film = Random(5).nextBytes(40_000_000)
        file.writeBytes(film.copyOf(7_000_001))
        run()
        assertWhole()
        assertTrue(asked.toString(), asked.all { it >= 7_000_001 })
    }

    @Test
    fun `a device short of memory opens no more than four connections`() {
        engine.blockRoom = BlockRoom.LITTLE
        film = Random(6).nextBytes(120_000_000)
        val open = Open()
        send = { from, until, out ->
            open.one()
            try { drip(from, until, out) } finally { open.less() }
        }
        run()
        assertWhole()
        assertTrue("${open.most} at once", open.most in 2..5) // the one that asked for the size may still be open
    }

    private companion object {
        const val PIECE = 4 * 1024 * 1024
    }
}
