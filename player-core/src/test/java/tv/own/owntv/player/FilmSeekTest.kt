package tv.own.owntv.player

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlayerBudget
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Steps through a film that plays, on a real ExoPlayer: ten minutes of silence from a server on this machine. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FilmSeekTest {
    @get:Rule val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private val threads = Executors.newCachedThreadPool()
    private val seen = Seen()
    /** The next so many requests are hung up on. */
    private val refusals = AtomicInteger()
    private val requests = AtomicInteger()
    private lateinit var server: HttpServer
    private lateinit var engine: ExoSubtitleEngine

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { ex -> runCatching { answer(ex) }; ex.close() }
            start()
        }
        val app = RuntimeEnvironment.getApplication()
        engine = ExoSubtitleEngine(app, StreamingHttpClient(OkHttpClient()), PlayerBudget.of(app), seen, AudioDelayClock())
        engine.start("http://127.0.0.1:${server.address.port}/film.wav", 0, null, null, -1)
        engine.pause()
        until("ready") { seen.ready }
        engine.emitPositionDuration()
        assertEquals(FILM_MS, seen.duration)
    }

    @After
    fun tearDown() {
        engine.release()
        server.stop(0)
        threads.shutdownNow()
    }

    private fun answer(ex: HttpExchange) {
        requests.incrementAndGet()
        if (refusals.getAndUpdate { maxOf(0, it - 1) } > 0) return
        val from = ex.requestHeaders.getFirst("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
        val size = HEADER + DATA
        ex.responseHeaders.add("Content-Type", "audio/wav")
        ex.responseHeaders.add("Content-Range", "bytes $from-${size - 1}/$size")
        ex.sendResponseHeaders(206, (size - from).toLong())
        ex.responseBody.use { out ->
            if (from < HEADER) out.write(header(), from, HEADER - from)
            var left = size - maxOf(from, HEADER)
            val silence = ByteArray(64 * 1024)
            while (left > 0) {
                out.write(silence, 0, minOf(left, silence.size))
                left -= silence.size
            }
        }
    }

    private fun header(): ByteArray = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(HEADER - 8 + DATA).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(DATA).array()

    /** The player's clock goes slowly, so that its threads keep up with it on a busy machine. */
    private fun pass(ms: Long) = repeat(ms.toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        Thread.sleep(1)
    }

    private fun until(what: String, check: () -> Boolean) {
        val giveUp = System.nanoTime() + 30_000_000_000
        while (!check()) {
            assertTrue(what, System.nanoTime() < giveUp)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            Thread.sleep(3)
        }
    }

    private fun position(): Long {
        engine.emitPositionDuration()
        return seen.position
    }

    /** Before the wait of [SeekSteps] is over, so it was the player that sent the waiting step on. */
    private fun untilArrived() {
        val from = SystemClock.elapsedRealtime()
        seen.ready = false
        until("arrived") { seen.ready }
        assertTrue("arrived in time", SystemClock.elapsedRealtime() - from < SeekSteps.REST_MS)
    }

    @Test
    fun stepsGivenDuringASeekLeadToTheirSum() {
        repeat(5) { engine.seekBy(60_000) }
        assertEquals("shown at once", 300_000L, position())
        untilArrived()
        assertEquals("on its way to the sum, not where it arrived", 300_000L, position())
        pass(1_000)
        assertEquals(300_000.0, position().toDouble(), 100.0)
        assertEquals(0, seen.ended)
    }

    @Test
    fun aKeyHeldToTheEndEndsTheFilmOnce() {
        engine.play()
        var steps = 0
        while (seen.ended == 0) {
            assertTrue("the end", steps++ < 200)
            if (steps <= 20) engine.seekBy(60_000)
            pass(50)
        }
        pass(1_000)
        assertEquals(1, seen.ended)
    }

    @Test
    fun aStepBackOnTheWayToTheEndKeepsTheFilm() {
        engine.seekBy(FILM_MS)
        engine.seekBy(-60_000)
        untilArrived()
        pass(1_000)
        assertEquals("the next episode does not start", 0, seen.ended)
        assertEquals(FILM_MS - 60_000.0, position().toDouble(), 100.0)
    }

    /** A picture with no frame left has ended without being ready first. This sound always is, so the player is spoken for. */
    @Test
    fun anEndThatComesWhileAStepBackWaitsDoesNotCount() {
        val listener = ExoSubtitleEngine::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(engine) as Player.Listener
        engine.seekBy(FILM_MS)
        engine.seekBy(-60_000)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        assertEquals(0, seen.ended)
        pass(1_000)
        assertEquals(0, seen.ended)
        assertEquals(FILM_MS - 60_000.0, position().toDouble(), 100.0)
        engine.seekBy(FILM_MS)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        assertEquals("nothing waits: the film is over", 1, seen.ended)
    }

    @Test
    fun aConnectionLostWhileTheKeyIsHeldLosesNoSteps() {
        engine.seekBy(300_000) // past what is loaded
        val before = requests.get()
        refusals.set(4) // the player asks four times before it gives up, and the engine then opens the film again
        var steps = 0
        while (requests.get() - before < 5) {
            assertTrue("opened again", steps < 200)
            engine.seekBy(1_000)
            steps++
            pass(100)
        }
        engine.seekBy(1_000)
        steps++
        pass(1_000)
        until("ready") { seen.ready }
        assertEquals(0, seen.errors)
        assertEquals(0, seen.ended)
        assertEquals(300_000.0 + steps * 1_000, position().toDouble(), 100.0)
    }

    private class Seen : ExoSubtitleEngine.Callbacks {
        var position = 0L
        var duration = 0L
        var ready = false
        var ended = 0
        var errors = 0
        override fun onPlayingChanged(playing: Boolean) = Unit
        override fun onBuffering(buffering: Boolean) { ready = !buffering }
        override fun onVideoSize(width: Int, height: Int, pixelRatio: Float) = Unit
        override fun onPositionDuration(positionMs: Long, durationMs: Long, bufferedMs: Long) { position = positionMs; duration = durationMs }
        override fun onFirstFrame() = Unit
        override fun onCues(cues: List<Cue>) = Unit
        override fun onAudioTracks(tracks: List<TrackOption>) = Unit
        override fun onTextTracks(tracks: List<TrackOption>) = Unit
        override fun onVideoFps(fps: Float) = Unit
        override fun onError(failure: PlaybackFailure) { errors++ }
        override fun onEnded() { ended++ }
    }

    private companion object {
        const val FILM_MS = 600_000L
        const val RATE = 8_000
        const val HEADER = 44
        const val DATA = 600 * RATE * 2
    }
}
