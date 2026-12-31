package tv.own.owntv.core.player

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** How hard the device is short of memory. */
enum class MemoryPressure { NONE, LOW, CRITICAL }

/**
 * The one source of "memory is short" for everything that can give some back: pictures, pages, the database.
 *
 * Android 14 and later no longer send the `RUNNING_*` trim levels, so listening to `onTrimMemory` hears
 * nothing there while the app is in front. The player side asks the system instead and raises the alarm
 * here, on every Android version alike.
 */
object MemoryAlarm {
    // Room for a few, so a slow listener never loses CRITICAL to a LOW that came right after it.
    private val _raised = MutableSharedFlow<MemoryPressure>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** [MemoryPressure.LOW] or [MemoryPressure.CRITICAL], once each time it gets worse. Nothing is replayed to a late listener. */
    val raised: SharedFlow<MemoryPressure> = _raised.asSharedFlow()

    fun raise(pressure: MemoryPressure) {
        if (pressure != MemoryPressure.NONE) _raised.tryEmit(pressure)
    }
}
