package tv.own.owntv.core.util

/**
 * Says yes at most once per [everyMs], and at once the first time. For work that hangs on a busy loop
 * and only has to be done now and then. A clock that was set back says yes too: waiting until it has
 * caught up could take hours. For one thread at a time.
 */
internal class Pace(private val everyMs: Long) {
    private var begun = false
    private var last = 0L

    fun due(now: Long): Boolean {
        if (begun && now >= last && now - last < everyMs) return false
        begun = true
        last = now
        return true
    }
}
