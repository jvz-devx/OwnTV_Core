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

    /** How long until [due] may say yes again; at least one, for a wait that has to end. */
    fun left(now: Long): Long = if (begun && now >= last) (everyMs - (now - last)).coerceAtLeast(1) else 1
}
