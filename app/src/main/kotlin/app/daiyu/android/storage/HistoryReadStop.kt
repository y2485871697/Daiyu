package app.daiyu.android.storage

import kotlinx.coroutines.Job
import java.util.concurrent.CancellationException

/** A blocking call may consume the one interrupt sent by runInterruptible.
 * Keep the selection's cancellation level-triggered until the worker unwinds.
 * Never retain a Job in a published archive, a connection or an idle IO thread. */
internal object HistoryReadStop {
    private val owner = ThreadLocal<Job>()

    fun <T> during(job: Job, read: () -> T): T {
        val previous = owner.get()
        owner.set(job)
        try {
            checkActive()
            return read()
        } finally {
            if (previous == null) owner.remove() else owner.set(previous)
        }
    }

    fun visitCancelled() = owner.get()?.isCancelled == true
    fun cancelled() = Thread.currentThread().isInterrupted || visitCancelled()
    fun checkActive() {
        if (cancelled()) throw CancellationException()
    }
}
