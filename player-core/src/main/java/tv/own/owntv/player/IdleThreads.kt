package tv.own.owntv.player

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Longer than the pause between two channel changes, so zapping keeps its threads. */
private const val IDLE_MS = 30_000L

/**
 * One background thread for work that comes now and then. Tasks run one at a time, in order, as on
 * `newSingleThreadExecutor`; but after [idleMs] without work the thread goes, and the next task brings a new
 * one. A thread that waits for good costs memory for the rest of the session.
 */
internal fun oneThread(name: String, idleMs: Long = IDLE_MS): ExecutorService =
    ThreadPoolExecutor(1, 1, idleMs, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { daemon(it, name) }
        .apply { allowCoreThreadTimeOut(true) }

/**
 * [oneThread] for work at a later moment. The thread stays while anything is due, however far away. A
 * cancelled task is dropped at once: by default it is kept, with all it refers to, until its time comes,
 * and wakes the thread then.
 */
internal fun oneTimer(name: String, idleMs: Long = IDLE_MS): ScheduledThreadPoolExecutor =
    ScheduledThreadPoolExecutor(1) { daemon(it, name) }.apply {
        setKeepAliveTime(idleMs, TimeUnit.MILLISECONDS)
        allowCoreThreadTimeOut(true)
        removeOnCancelPolicy = true
    }

private fun daemon(task: Runnable, name: String) = Thread(task, name).apply { isDaemon = true }
