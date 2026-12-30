package tv.own.owntv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Steps left and right through a film, added up. A held key gives about twenty a second, and a player that
 * gets a new seek with each one throws away what it had just begun to load and shows nothing until the key
 * is let go. The first step seeks at once. Those after it only move the [target], which goes out when the
 * player has arrived at the last one, or once no step came for a moment.
 *
 * Main thread only.
 */
internal class SeekSteps(private val scope: CoroutineScope, private val seek: (Long) -> Unit) {

    /** Where the player was sent and has not arrived yet, and where it is to go after that; [NONE] when nowhere. */
    private var sent = NONE
    private var waiting = NONE
    private var timer: Job? = null

    /** Where the steps lead, to be shown instead of the player's own position; [NONE] when it has arrived. */
    val target: Long get() = if (waiting != NONE) waiting else sent

    /** [durationMs] is 0 or less when it is not known. */
    fun step(deltaMs: Long, positionMs: Long, durationMs: Long) {
        val from = if (target != NONE) target else positionMs
        var to = (from + deltaMs).coerceAtLeast(0)
        if (durationMs > 0) to = to.coerceAtMost(durationMs)
        if (sent == NONE) return send(to)
        waiting = to
        timer?.cancel()
        timer = scope.launch {
            delay(REST_MS)
            timer = null
            if (waiting != sent) send(waiting) else waiting = NONE
        }
    }

    /** The player plays, or stands still, where it was sent. True when it was sent on from there. */
    fun arrived(): Boolean {
        val next = waiting.takeIf { it != sent } ?: NONE
        clear()
        if (next == NONE) return false
        send(next)
        return true
    }

    /** Another film, or a jump to a chosen point: the steps no longer count. */
    fun clear() {
        timer?.cancel()
        timer = null
        sent = NONE
        waiting = NONE
    }

    private fun send(to: Long) {
        timer?.cancel()
        timer = null
        waiting = NONE
        sent = to
        seek(to)
    }

    companion object {
        const val NONE = -1L

        /** Longer than the time between two repeats of a held key. */
        const val REST_MS = 250L
    }
}
