package tv.own.owntv.core.customize

/**
 * Keeps a progress notification from being posted again when it would say the same. The transfer reports
 * every few seconds for hours, and each post is a call to the system beside the reads for the lock.
 *
 * [hides] is the lock check of [LockedNotificationTitles]. It is asked before every report that would show the
 * title, so a category locked meanwhile takes it out of the shade with the next one. Only a yes is kept, for at
 * most [KEPT_NS]: that a title comes back a little later does no harm. For one coroutine at a time.
 */
internal class NotificationTitles(
    private val nanoTime: () -> Long = System::nanoTime,
    private val hides: suspend (id: Long) -> Boolean,
) {
    /** When the lock last said that the title of this item stays hidden. */
    private val hiddenAt = HashMap<Long, Long>()
    private var posted: List<Any?>? = null
    private var postedAt = 0L

    suspend fun mayShow(id: Long): Boolean {
        val now = nanoTime()
        val known = hiddenAt[id]
        if (known != null && now - known < KEPT_NS) return false
        val hidden = hides(id)
        if (hidden) hiddenAt[id] = now
        return !hidden
    }

    /**
     * Posts when [says] is not what was posted last. A post that failed at once is tried again with the next
     * report. The system can also refuse one later, and a viewer can swipe one away, so the same words are
     * posted again after [KEPT_NS].
     */
    fun postIfNew(says: List<Any?>, post: () -> Unit) {
        val now = nanoTime()
        if (says == posted && now - postedAt < KEPT_NS) return
        posted = says.takeIf { runCatching(post).isSuccess }
        postedAt = now
    }

    private companion object {
        const val KEPT_NS = 60_000_000_000L
    }
}
