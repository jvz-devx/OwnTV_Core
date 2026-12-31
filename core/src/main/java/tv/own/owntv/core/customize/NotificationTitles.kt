package tv.own.owntv.core.customize

/**
 * Keeps a progress notification from being posted again when it would say the same. The transfer reports
 * every few seconds for hours, and each post is a call to the system beside the reads for the lock.
 *
 * [hides] is the lock check of [LockedNotificationTitles]. Its answer is kept for at most [KEPT_NS]: a
 * category locked meanwhile takes its title out of the shade within that time. For one coroutine at a time.
 */
internal class NotificationTitles(
    private val nanoTime: () -> Long = System::nanoTime,
    private val hides: suspend (id: Long) -> Boolean,
) {
    private class Answer(val hidden: Boolean, val at: Long)

    private val answers = HashMap<Long, Answer>()
    private var posted: List<Any?>? = null
    private var postedAt = 0L

    suspend fun mayShow(id: Long): Boolean {
        val now = nanoTime()
        val kept = answers[id]?.takeIf { now - it.at < KEPT_NS } ?: Answer(hides(id), now).also { answers[id] = it }
        return !kept.hidden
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
