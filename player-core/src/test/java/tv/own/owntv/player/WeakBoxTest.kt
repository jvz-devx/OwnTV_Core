package tv.own.owntv.player

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.BoxMemory
import tv.own.owntv.core.player.MemoryAlarm
import tv.own.owntv.core.player.MemoryPressure
import tv.own.owntv.core.player.PlaybackPrefsStore
import tv.own.owntv.core.player.PlayerBudget

/** What the engines hold on a box with little memory, and what they give back when it runs short. */
@UnstableApi
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WeakBoxTest {
    private val mib = 1024 * 1024
    private val tiny = PlayerBudget.of(BoxMemory.TINY, 0)
    private val tv = PlayerBudget.of(BoxMemory.TV, 0)

    private val h = MpvHarness(attachInitially = false)
    private val players = mutableListOf<ExoPlayer>()
    private val live = engine()
    private val hero = HeroPreviewEngine(h.app, StreamingHttpClient(OkHttpClient()))
    private val pool = LiveEnginePool { engine().also { it.playerBudget = live.playerBudget } }
    private val engines = PlaybackEngines(h.player, live, pool, hero)
    private val raised = mutableListOf<MemoryPressure>()
    private val listening = CoroutineScope(Dispatchers.Unconfined).also { it.launch { MemoryAlarm.raised.collect { p -> raised += p } } }

    private fun engine() = LivePreviewEngine(
        h.app, StreamingHttpClient(OkHttpClient()), PlayerDiagnostics(), h.settings,
        ConnectivityObserver(h.app), PlaybackPrefsStore(inert(), h.settings, inert()),
    ).also { it.playerFactory = { builder -> builder.build().also { p -> players += p } } }

    private fun box(budget: PlayerBudget) {
        memory(availMib = 500) // Robolectric's own answer is none at all, which is a shortage
        h.player.playerBudget = budget
        live.playerBudget = budget
        hero.playerBudget = budget
    }

    private fun critical() { engines.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL); h.settle() }

    // Port 1 answers nobody: enough to have a player built and asked to play.
    private fun tune(engine: LivePreviewEngine, channel: Int, muted: Boolean = true) { engine.play("http://127.0.0.1:1/$channel", muted); h.idle() }

    private fun memory(availMib: Long) {
        val info = ActivityManager.MemoryInfo().apply { availMem = availMib shl 20; threshold = 100L shl 20; totalMem = 1L shl 30 }
        shadowOf(h.app.getSystemService(ActivityManager::class.java)).setMemoryInfo(info)
    }

    @After
    fun tearDown() {
        listening.cancel()
        engines.onAppBackgrounded()
        pool.releaseAll()
        live.release()
        hero.release()
        h.player.release()
    }

    // --- mpv ---

    @Test
    fun `mpv keeps its past to its own small cache on a weak box only`() {
        box(tiny)
        h.recreateSurface()
        assertEquals("16MiB", h.core.props["demuxer-max-bytes"])
        assertEquals("8MiB", h.core.props["demuxer-max-back-bytes"])
        assertEquals("no", h.core.props["demuxer-donate-buffer"])
        engines.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW); h.settle()
        assertEquals("what is ahead stays", "16MiB", h.core.props["demuxer-max-bytes"])
        assertEquals("2MiB", h.core.props["demuxer-max-back-bytes"])
        h.playFilm("http://h/1.mkv")
        assertEquals("16MiB", h.core.props["demuxer-max-bytes"])
        assertEquals("8MiB", h.core.props["demuxer-max-back-bytes"])
    }

    @Test
    fun `a 2 GB television sets mpv up as before`() {
        box(tv)
        h.recreateSurface()
        assertEquals("48MiB", h.core.props["demuxer-max-bytes"])
        assertNull(h.core.props["demuxer-donate-buffer"])
        h.player.detachSurface(); h.settle()
        critical()
        assertFalse(h.core.destroyed)
        assertEquals("24MiB", h.core.props["demuxer-max-bytes"])
        assertEquals("8MiB", h.core.props["demuxer-max-back-bytes"])
    }

    @Test
    fun `an idle mpv goes under critical pressure and the next film gets a new one`() {
        box(tiny)
        h.recreateSurface()
        h.playFilm("http://h/1.mkv"); h.opened()
        critical()
        assertFalse("it plays", h.core.destroyed)
        h.player.stop(); h.settle()
        critical()
        assertFalse("its picture is on the screen", h.core.destroyed)
        h.player.detachSurface(); h.settle()
        val token = h.player.surfaceResetToken.value
        val first = h.core
        critical()
        assertTrue(first.destroyed)
        assertEquals("no new surface is asked for", token, h.player.surfaceResetToken.value)
        h.recreateSurface()
        h.playFilm("http://h/2.mkv"); h.opened()
        assertNotSame(first, h.core)
        assertEquals(listOf("http://h/2.mkv"), h.core.loads)
        assertTrue(h.player.isPlaying.value)
    }

    /** A film was closed, so mpv is warm and idle, and nothing is on the screen. */
    private fun idleCore(): FakeMpvCore {
        h.recreateSurface()
        h.playFilm("http://h/1.mkv"); h.opened()
        h.player.stop(); h.settle()
        h.player.detachSurface(); h.settle()
        return h.core
    }

    @Test
    fun `an episode whose link is still being fetched survives critical pressure`() {
        box(tiny)
        idleCore()
        val link = CompletableDeferred<String>()
        h.player.playEpisodes(listOf(PlaylistItem("", MediaMeta(title = "1"), resolveUrl = { link.await() })), 0)
        h.settle()
        critical()
        assertTrue(h.player.buffering.value)
        link.complete("http://h/episode.mkv")
        h.settle()
        h.recreateSurface()
        assertEquals("http://h/episode.mkv", h.core.loads.last())
        h.opened()
        assertFalse(h.player.buffering.value)
        assertTrue(h.player.isPlaying.value)
    }

    @Test
    fun `an idle mpv goes while the user only browses, on Android 14 and later`() {
        box(tiny)
        val core = idleCore()
        engines.onAppForegrounded()
        h.advance(6_000)
        assertFalse(core.destroyed)
        memory(availMib = 90)
        h.advance(6_000)
        assertTrue(core.destroyed)
    }

    @Test
    fun `an mpv whose film is closed during a shortage goes too, on Android 14 and later`() {
        box(tiny)
        h.recreateSurface()
        memory(availMib = 90)
        engines.onAppForegrounded(); h.settle()
        h.playFilm("http://h/1.mkv"); h.opened()
        val core = h.core
        assertFalse("it plays", core.destroyed)
        h.player.stop(); h.settle()
        h.player.detachSurface(); h.settle()
        h.advance(6_000)
        assertTrue(core.destroyed)
    }

    // --- ExoPlayer live ---

    @Test
    fun `a channel keeps its buffer and its player through every kind of pressure`() {
        for ((budget, bytes) in listOf(tiny to 10 * mib, tv to 16 * mib)) {
            players.clear()
            box(budget)
            tune(live, 1)
            critical()
            engines.onAppBackgrounded()
            engines.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
            engines.onAppForegrounded()
            tune(live, 2)
            assertEquals(bytes, live.builtLiveBytes)
            assertEquals(1, players.size)
        }
    }

    @Test
    fun `a tile of Multiview without the sound gets a share`() {
        box(tiny)
        pool.engineFor(0)
        pool.giveSoundTo(0)
        repeat(4) { tune(pool.engineFor(it), it, muted = it != 0) }
        assertEquals(listOf(10 * mib, 6 * mib, 6 * mib, 6 * mib), List(4) { pool.peek(it)!!.builtLiveBytes })
        pool.giveSoundTo(2)
        assertEquals("moving the sound rebuilds nothing", 4, players.size)
        tune(pool.engineFor(2), 9, muted = false)
        assertEquals("the next channel in that tile has the full buffer", 10 * mib, pool.peek(2)!!.builtLiveBytes)
    }

    // --- the preview on Home ---

    @Test
    fun `the preview's player goes when it has been idle for a while`() {
        box(tiny)
        hero.setSurface(Surface(SurfaceTexture(0)))
        hero.play("http://127.0.0.1:1/a.mp4"); h.idle()
        val first = hero.player
        assertNotNull(first)
        assertEquals(1080, first!!.trackSelectionParameters.maxVideoHeight)
        hero.stop()
        h.advance(5_000)
        hero.play("http://127.0.0.1:1/b.mp4"); h.idle()
        assertSame("the next title uses it again", first, hero.player)
        hero.stop()
        h.advance(HeroPreviewEngine.IDLE_RELEASE_MS + 200)
        assertNull(hero.player)
        hero.play("http://127.0.0.1:1/c.mp4"); h.idle()
        critical()
        assertNull(hero.player)
        assertEquals(HeroPreviewEngine.State.IDLE, hero.state.value)
        hero.play("http://127.0.0.1:1/d.mp4"); h.idle()
        assertNull("the next title does not build it again", hero.player)
        h.advance(HeroPreviewEngine.PRESSURE_REST_MS)
        hero.play("http://127.0.0.1:1/d.mp4"); h.idle()
        assertNotNull("the shortage is over", hero.player)
    }

    @Test
    fun `a preview that failed gives its player back like one that was stopped`() {
        box(tiny)
        hero.play("http://127.0.0.1:1/a.mp4"); h.idle()
        hero.listener.onPlayerError(PlaybackException("refused", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertEquals(HeroPreviewEngine.State.ERROR, hero.state.value)
        assertNotNull("the next title can still use it", hero.player)
        h.advance(HeroPreviewEngine.IDLE_RELEASE_MS + 200)
        assertNull(hero.player)
        assertEquals("the still picture stays", HeroPreviewEngine.State.ERROR, hero.state.value)
    }

    @Test
    fun `the preview stays away as long as an Android 14 box is short`() {
        box(tiny)
        engines.onAppForegrounded()
        memory(availMib = 90)
        h.advance(HeroPreviewEngine.PRESSURE_REST_MS + 60_000)
        hero.play("http://127.0.0.1:1/a.mp4"); h.idle()
        assertNull(hero.player)
    }

    @Test
    fun `a 2 GB television keeps the preview's player`() {
        box(tv)
        hero.play("http://127.0.0.1:1/a.mp4"); h.idle()
        assertEquals(Int.MAX_VALUE, hero.player!!.trackSelectionParameters.maxVideoHeight)
        critical()
        hero.stop()
        h.advance(HeroPreviewEngine.IDLE_RELEASE_MS + 200)
        assertNotNull(hero.player)
    }

    // --- the source of pressure from Android 14 ---

    @Test
    fun `the app hears of a shortage while it is in front, once`() {
        box(tiny)
        engines.onAppForegrounded()
        h.advance(6_000)
        assertEquals(emptyList<MemoryPressure>(), raised)
        memory(availMib = 150)
        h.advance(12_000)
        assertEquals(listOf(MemoryPressure.LOW), raised)
        memory(availMib = 90)
        h.advance(6_000)
        memory(availMib = 500)
        h.advance(12_000)
        memory(availMib = 90)
        h.advance(12_000)
        assertEquals(listOf(MemoryPressure.LOW, MemoryPressure.CRITICAL), raised)
        engines.onAppBackgrounded()
        memory(availMib = 500)
        h.advance(70_000)
        memory(availMib = 90)
        h.advance(12_000)
        assertEquals("nobody asks behind the launcher", 2, raised.size)
    }

    @Test
    fun `an older Android's own signal reaches the app too`() {
        box(tiny)
        engines.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        engines.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        critical()
        assertEquals(listOf(MemoryPressure.LOW, MemoryPressure.CRITICAL), raised)
    }
}
