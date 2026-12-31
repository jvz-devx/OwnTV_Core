package tv.own.owntv.core.player

import android.app.ActivityManager
import android.content.Context

/**
 * Device-scaled memory budget for the player. The old fixed 256 MiB demuxer cache was tuned on the
 * Android Studio emulator (which borrows the host PC's RAM) and OOM-killed real TVs: a budget
 * 4K Google TV gives a foreground app only a few hundred MB before the low-memory killer fires
 * (observed: PSS 389–620 MB at death on a TCL G10, all reason=LOW_MEMORY).
 */
data class PlayerBudget(
    /** mpv demuxer-max-bytes (forward read-ahead cache). */
    val demuxerMaxBytes: String,
    /** mpv demuxer-max-back-bytes (kept-behind cache for small back-seeks). */
    val demuxerBackBytes: String,
    /** mpv demuxer-readahead-secs. */
    val readaheadSecs: String,
    /** mpv cache-secs. */
    val cacheSecs: String,
    /** True on TV-class / low-RAM devices: also use cheaper rgba8 framebuffers (a 4K rgba16f
     *  intermediate is ~64 MB each; rgba8 halves that, invisible on 8-bit panels). */
    val lowSpec: Boolean,
    /**
     * The most a film's forward buffer may hold when the user picked a Film buffer (Settings → Player
     * → Streaming), in either engine; ExoPlayer is held lower still, to a quarter of the Java heap, because it
     * buffers there rather than in native memory (`SmartBuffer.exoHeapCapBytes`). Auto never reaches it:
     * Auto keeps exactly [demuxerMaxBytes] on mpv and ExoPlayer's tier target. 0 (the default) means "no raise", so the tier's own bytes stay the ceiling
     * for any caller that doesn't set it. See `SmartBuffer` in player-core.
     */
    val filmCeilingBytes: Long = 0L,
    /** What the box has. Only [BoxMemory.isWeak] boxes get smaller buffers than a 2 GB television. */
    val box: BoxMemory = if (lowSpec) BoxMemory.TV else BoxMemory.ROOMY,
    /**
     * mpv's two caches while the OS is short of memory, until the next load. A weak box gives back the past
     * and a film's extra buffer, never what a channel needs to survive a hiccup: that is small already.
     */
    val trimDemuxerBytes: String = TRIM_DEMUXER_BYTES,
    val trimBackBytes: String = TRIM_BACK_BYTES,
    /** ExoPlayer's live buffer on the Java heap at the Balanced latency. */
    val liveBytes: Int = if (lowSpec) 16 * MIB_INT else 24 * MIB_INT,
    /** The most of it after critical memory pressure. Below 3 GB [liveBytes] is less already: what is left to
     *  give back is not worth a channel that stalls sooner. */
    val livePressedBytes: Int = 16 * MIB_INT,
    /** A tile of Multiview without the sound, of which there can be three. The one with it is what is watched. */
    val mutedTileBytes: Int = liveBytes,
    /** The silent preview on Home. */
    val previewBytes: Int = liveBytes,
) {
    /**
     * mpv lets its back cache use whatever the forward cache leaves free. A live channel is only seconds
     * ahead, so there the past fills nearly both caches; a weak box keeps the back cache to its own size.
     */
    val donatesForwardCache: Boolean get() = !box.isWeak

    /** The live buffer of an engine, before a chosen latency makes it deeper. */
    fun liveBytes(isMutedTile: Boolean, isPressed: Boolean): Int {
        val most = if (isPressed) minOf(liveBytes, livePressedBytes) else liveBytes
        return if (isMutedTile) minOf(mutedTileBytes, most) else most
    }

    companion object {
        /** Aggressive shrink target applied live when the OS signals critical memory pressure. */
        const val TRIM_DEMUXER_BYTES = "24MiB"
        const val TRIM_BACK_BYTES = "8MiB"

        private const val MIB = 1024L * 1024L
        private const val MIB_INT = 1024 * 1024

        /**
         * Film ceilings are twice each tier's mpv cache, the same 2x headroom the live buffer allows a
         * TV-class device (LiveBuffer.targetBufferBytes). On a 2 GB TV that keeps a film under ~100 MB of
         * buffer, still well inside the ~180 MB player budget described above.
         */
        const val TINY_FILM_CEILING_BYTES = 32 * MIB
        const val SMALL_FILM_CEILING_BYTES = 48 * MIB
        const val LOW_FILM_CEILING_BYTES = 96 * MIB
        const val MID_FILM_CEILING_BYTES = 256 * MIB
        const val HIGH_FILM_CEILING_BYTES = 512 * MIB

        // Total RAM never changes, so the answer is worked out once per process and shared by every
        // engine build, the diagnostics log and the settings repository.
        @Volatile private var cached: PlayerBudget? = null

        fun of(context: Context): PlayerBudget = cached ?: compute(context).also { cached = it }

        private fun compute(context: Context): PlayerBudget {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return of(BoxMemory.of(context), info.totalMem)
        }

        /**
         * The seconds are the same on every box below 3 GB: a channel of few bits costs few bytes, so only
         * the byte limits decide what a weak box holds, and only a high bitrate notices them.
         */
        fun of(box: BoxMemory, totalBytes: Long): PlayerBudget = when (box) {
            BoxMemory.TINY -> PlayerBudget(
                demuxerMaxBytes = "16MiB", demuxerBackBytes = "8MiB",
                readaheadSecs = "10", cacheSecs = "30", lowSpec = true,
                filmCeilingBytes = TINY_FILM_CEILING_BYTES,
                box = box,
                trimDemuxerBytes = "16MiB", trimBackBytes = "2MiB",
                liveBytes = 10 * MIB_INT, mutedTileBytes = 6 * MIB_INT,
                previewBytes = 6 * MIB_INT,
            )
            BoxMemory.SMALL -> PlayerBudget(
                demuxerMaxBytes = "24MiB", demuxerBackBytes = "12MiB",
                readaheadSecs = "10", cacheSecs = "30", lowSpec = true,
                filmCeilingBytes = SMALL_FILM_CEILING_BYTES,
                box = box,
                trimDemuxerBytes = "24MiB", trimBackBytes = "4MiB",
                liveBytes = 12 * MIB_INT, mutedTileBytes = 8 * MIB_INT,
                previewBytes = 8 * MIB_INT,
            )
            BoxMemory.TV -> PlayerBudget(
                // TV-class (2–2.5 GB total): keep the whole player well under ~180 MB PSS.
                demuxerMaxBytes = "48MiB", demuxerBackBytes = "16MiB",
                readaheadSecs = "10", cacheSecs = "30", lowSpec = true,
                filmCeilingBytes = LOW_FILM_CEILING_BYTES,
            )
            BoxMemory.ROOMY -> if (totalBytes < 6L * 1024 * MIB) PlayerBudget(
                demuxerMaxBytes = "128MiB", demuxerBackBytes = "32MiB",
                readaheadSecs = "30", cacheSecs = "60", lowSpec = false,
                filmCeilingBytes = MID_FILM_CEILING_BYTES,
            ) else PlayerBudget(
                // RAM-rich devices (emulators, high-end boxes) keep the deep 4K/8K read-ahead.
                demuxerMaxBytes = "256MiB", demuxerBackBytes = "64MiB",
                readaheadSecs = "60", cacheSecs = "120", lowSpec = false,
                filmCeilingBytes = HIGH_FILM_CEILING_BYTES,
            )
        }
    }
}
