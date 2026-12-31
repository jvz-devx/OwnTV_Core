package tv.own.owntv.core.player

import android.app.ActivityManager
import android.content.Context
import android.util.Log

/**
 * How much memory the whole box has. The one place that decides it, so stream buffers, the database and the
 * pictures of the app never judge the same box differently.
 */
enum class BoxMemory {
    /** 1 GB, and whatever Android itself calls a low-memory device. */
    TINY,
    /** 1.5 GB, and a 2 GB box that keeps a lot of it for the video chip. */
    SMALL,
    /** 2 GB: most televisions. */
    TV,
    /** 3 GB and more. */
    ROOMY,
    ;

    /** Too little for what a 2 GB television gets. */
    val isWeak: Boolean get() = this <= SMALL

    companion object {
        /**
         * Decimal, as the box is sold; the system reports less, because the kernel and the video chip keep a part.
         * How much less has not been read on a real box: [read] writes it to the log.
         */
        private const val TINY_MAX_BYTES = 1_250_000_000L
        private const val SMALL_MAX_BYTES = 1_850_000_000L
        private const val TV_MAX_BYTES = 3L * 1024 * 1024 * 1024

        private const val TAG = "OwnTV-Memory"

        // Total memory never changes, so it is asked once per process.
        @Volatile private var cached: BoxMemory? = null

        fun of(context: Context): BoxMemory = cached ?: read(context).also { cached = it }

        private fun read(context: Context): BoxMemory {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return of(info.totalMem, am.isLowRamDevice).also {
                Log.i(TAG, "box $it total=${info.totalMem / 1_000_000}MB lowRam=${am.isLowRamDevice}")
            }
        }

        fun of(totalBytes: Long, lowRamDevice: Boolean): BoxMemory = when {
            lowRamDevice -> TINY
            totalBytes <= 0 -> TV // no answer: what everybody below 3 GB had before there were smaller sizes
            totalBytes < TINY_MAX_BYTES -> TINY
            totalBytes < SMALL_MAX_BYTES -> SMALL
            totalBytes < TV_MAX_BYTES -> TV
            else -> ROOMY
        }
    }
}
