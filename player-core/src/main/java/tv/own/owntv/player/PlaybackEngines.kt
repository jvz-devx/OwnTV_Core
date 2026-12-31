package tv.own.owntv.player

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.os.Build
import android.util.Log
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.player.MemoryAlarm
import tv.own.owntv.core.player.MemoryPressure

/**
 * Every playback engine an app holds, so the app's lifecycle reaches all of them from one call
 * instead of a hand-kept list per app — the list that forgot the Multiview pool on Home, and that
 * never reached the ExoPlayer engines on memory pressure at all.
 *
 * - [onTrimMemory] is for every host: memory pressure means the same thing on a phone and a TV. Whatever
 *   counts as pressure here is also raised on [MemoryAlarm], for everything outside the player.
 * - [onAppBackgrounded] / [onAppForegrounded] are the **television's** policy — an IPTV box has no
 *   background playback, so Home or the screensaver frees every stream and brings it back after. A
 *   phone plays on with the screen off by design and keeps its own, finer policy; it must not call these.
 *
 * Main thread only, like the engines.
 */
@UnstableApi
class PlaybackEngines(
    private val player: OwnTVPlayer,
    private val livePreview: LivePreviewEngine,
    private val pool: LiveEnginePool,
    private val heroPreview: HeroPreviewEngine? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Between [onAppForegrounded] and [onAppBackgrounded]; stays false on a phone, which calls neither. */
    private val inFront = MutableStateFlow(false)

    init {
        // From Android 14 the RUNNING_* trim levels are no longer delivered, so the only pressure
        // signal left is asking. Older Android keeps the callback. Asked while something plays and, on a
        // television, while the app is in front: a sync over a page of posters runs short without a stream too.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            scope.launch {
                val playing = combine(player.isPlaying, livePreview.isPlaying, pool.inUse) { a, b, c -> a || b || c }
                combine(playing, inFront) { plays, front -> if (plays) Watch.ENGINES else if (front) Watch.APP else Watch.NOTHING }
                    .distinctUntilChanged()
                    .collectLatest { if (it != Watch.NOTHING) pollMemory(hasEngines = it == Watch.ENGINES) }
            }
        }
    }

    private enum class Watch { NOTHING, APP, ENGINES }

    /** Outlives each poll, so a zap in the middle of a shortage does not empty the pictures again. */
    private val appEpisode = PressureEpisode(calmPolls = APP_CALM_POLLS)

    private suspend fun pollMemory(hasEngines: Boolean) {
        val am = player.appContext.getSystemService(ActivityManager::class.java) ?: return
        val info = ActivityManager.MemoryInfo()
        val engineEpisode = PressureEpisode(calmPolls = 1)
        Log.i(TAG, "memory poll on")
        try {
            while (true) {
                // Off the main thread: a system that is short of memory can be slow to answer.
                withContext(Dispatchers.IO) { am.getMemoryInfo(info) }
                val pressure = pressureOf(info.lowMemory, info.availMem, info.threshold)
                val isNewForApp = appEpisode.rises(pressure)
                val isNewForEngines = hasEngines && engineEpisode.rises(pressure)
                if (isNewForApp || isNewForEngines) {
                    Log.i(TAG, "memory pressure $pressure avail=${info.availMem shr 20}MiB threshold=${info.threshold shr 20}MiB")
                }
                if (isNewForEngines) pressEngines(pressure)
                if (isNewForApp) pressApp(pressure)
                // Every time: the preview stays away for as long as the shortage lasts, and some minutes after.
                if (pressure == MemoryPressure.CRITICAL) heroPreview?.onMemoryPressure()
                delay(MEMORY_POLL_MS)
            }
        } finally {
            Log.i(TAG, "memory poll off")
        }
    }

    /** Forward `Application.onTrimMemory`. Levels that only mean "the UI is hidden" are ignored. */
    fun onTrimMemory(level: Int) {
        val pressure = pressureOf(level)
        if (pressure == MemoryPressure.NONE) return
        pressEngines(pressure)
        pressApp(pressure)
        if (pressure == MemoryPressure.CRITICAL) heroPreview?.onMemoryPressure()
    }

    private fun pressEngines(pressure: MemoryPressure) {
        player.onTrimMemory()
        if (pressure == MemoryPressure.CRITICAL) {
            // Here as well as in [pressApp]: the film may have been closed after the app was told.
            player.releaseIdleCore()
            livePreview.onMemoryPressure()
            pool.onMemoryPressure()
        }
    }

    /** What is not a stream: an mpv left over from a film, and whoever listens to [MemoryAlarm]. */
    private fun pressApp(pressure: MemoryPressure) {
        if (pressure == MemoryPressure.CRITICAL) player.releaseIdleCore()
        MemoryAlarm.raise(pressure)
    }

    /**
     * The television's live tuner, assigned by the screen that owns it and cleared when that goes. It hears
     * of Home here, in the same call that stops the engines, so a tune still opening cannot start one again
     * behind the launcher — and it brings back the full-screen channel it was driving.
     */
    var liveTuner: LiveTuneController? = null

    /** Television: Home / screensaver / another app. Every engine remembers what it had and frees it. */
    fun onAppBackgrounded() {
        inFront.value = false
        // First, so no ladder step is left to restart an engine stopped below.
        val tunerReturns = liveTuner?.onHidden() == true
        player.onAppBackgrounded()
        livePreview.onAppBackgrounded()
        // The tuner opens its channel again itself, through its ladder and its saved copy; the engine's own
        // restore would open it a second time, bare.
        if (tunerReturns) livePreview.discardBackgroundRestore()
        pool.onAppBackgrounded()
        heroPreview?.stop()
    }

    /** Television: back in front. Paired with [onAppBackgrounded]; a no-op on a fresh launch. */
    fun onAppForegrounded() {
        inFront.value = true
        player.onAppForegrounded()
        livePreview.onAppForegrounded()
        pool.onAppForegrounded()
        liveTuner?.onVisible()
    }

    /**
     * Television: forget what [onAppForegrounded] would bring back, in every engine — the profile gate is
     * about to take the screen, and nothing of the session before it may play again behind it.
     */
    fun discardBackgroundRestore() {
        player.discardBackgroundRestore()
        livePreview.discardBackgroundRestore()
        pool.discardBackgroundRestore()
        liveTuner?.discardBackgroundRestore()
    }

    companion object {
        /**
         * `RUNNING_LOW` shrinks mpv's cache; `RUNNING_CRITICAL` and `COMPLETE` also move the ExoPlayer
         * engines to the low-RAM buffer. `UI_HIDDEN` fires on every Home press and is deliberately
         * not pressure — it used to trim mpv's cache for the rest of the session. `BACKGROUND` and
         * `MODERATE` arrive while nothing is playing (the television frees its streams on Home).
         */
        @Suppress("DEPRECATION") // the RUNNING_* levels are still the only signal on older TV builds
        fun pressureOf(level: Int): MemoryPressure = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> MemoryPressure.CRITICAL
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressure.LOW
            else -> MemoryPressure.NONE
        }

        /**
         * The Android 14+ form, from `ActivityManager.MemoryInfo`: at or below the kill threshold
         * (`lowMemory`) is CRITICAL, within one more threshold of it is LOW — the same two steps the
         * trim levels gave.
         */
        fun pressureOf(lowMemory: Boolean, availMem: Long, threshold: Long): MemoryPressure = when {
            lowMemory || availMem <= threshold -> MemoryPressure.CRITICAL
            availMem <= threshold * 2 -> MemoryPressure.LOW
            else -> MemoryPressure.NONE
        }

        private const val MEMORY_POLL_MS = 5_000L

        /**
         * A minute without pressure before the app is told again. A box that hovers around the limit would
         * otherwise lose its posters every few seconds, and load them all again.
         */
        private const val APP_CALM_POLLS = 12
        private const val TAG = "OwnTV-Memory"
    }
}

/** One shortage of memory over many polls: worth acting on when it gets worse, and over after [calmPolls] polls without any. */
internal class PressureEpisode(private val calmPolls: Int) {
    private var told = MemoryPressure.NONE
    private var calm = 0

    /** True when [now] is worse than anything this episode has seen. */
    fun rises(now: MemoryPressure): Boolean {
        if (now == MemoryPressure.NONE) {
            if (++calm >= calmPolls) told = MemoryPressure.NONE
            return false
        }
        calm = 0
        if (now <= told) return false
        told = now
        return true
    }
}
