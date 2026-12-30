package tv.own.owntv.core.player

import android.app.ActivityManager
import android.content.Context

/**
 * How much memory the whole box has. The one place that decides it, so stream buffers, the database and the
 * pictures of the app never judge the same box differently.
 */
enum class BoxMemory {
    /** 1 GB, and whatever Android itself calls a low-memory device. */
    TINY,
    /** 1.5 GB. Most of these do not call themselves low on memory. */
    SMALL,
    /** 2 GB: most televisions. */
    TV,
    /** 3 GB and more. */
    ROOMY,
    ;

    /** Too little for what a 2 GB television gets. */
    val isWeak: Boolean get() = this <= SMALL

    companion object {
        /** Decimal, as the box is sold. A 2 GB television reports about 1.9 of these: the kernel keeps the rest. */
        private const val TINY_MAX_BYTES = 1_250_000_000L
        private const val SMALL_MAX_BYTES = 1_850_000_000L
        private const val TV_MAX_BYTES = 3L * 1024 * 1024 * 1024

        // Total memory never changes, so it is asked once per process.
        @Volatile private var cached: BoxMemory? = null

        fun of(context: Context): BoxMemory = cached ?: read(context).also { cached = it }

        private fun read(context: Context): BoxMemory {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return of(info.totalMem, am.isLowRamDevice)
        }

        fun of(totalBytes: Long, lowRamDevice: Boolean): BoxMemory = when {
            lowRamDevice || totalBytes < TINY_MAX_BYTES -> TINY
            totalBytes < SMALL_MAX_BYTES -> SMALL
            totalBytes < TV_MAX_BYTES -> TV
            else -> ROOMY
        }
    }
}
