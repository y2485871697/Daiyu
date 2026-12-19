package app.daiyu.android.context

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import app.daiyu.android.domain.ModelRequestException
import java.util.ArrayDeque
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One progress window for all shards and merge layers. Reconnects release their lane before
 * cooling down; simultaneous failures reduce concurrency once per generation. */
internal class SummaryBatch(
    val deadline: SummaryRequestDeadline,
    private val parent: ContextPreparationCancellation,
    private val width: Int,
) : AutoCloseable {
    // A single lane still needs the throttle queue, but an independent format repair
    // starts its own idle budget. Parallel shards and merge layers always share one.
    val sharesDeadline: Boolean get() = width > 1
    val cancellation = ContextPreparationCancellation()
    private val link = parent.register(cancellation::cancel)
    private val gate = Object()
    private val queue = ArrayDeque<Any>()
    private var stopped: ModelRequestException? = null
    private var active = 0
    private var capacity = width
    private var lastLimited = 0
    private var cooledAt = System.nanoTime()
    private var generation = 0L
    private val first = AtomicBoolean(true)
    private val trace = RuntimeDiagnostics.begin(Stage.SUMMARY_BATCH, size = width.toLong())

    fun requests(bound: BoundSummaryModel, next: () -> BoundSummaryModel): DaiyuSummaryRequest {
        val model = if (first.compareAndSet(true, false)) bound else bound.replacement(next)
        return DaiyuSummaryRequest(model, cancellation, deadline, next, this)
    }

    private fun acquire(requestDeadline: SummaryRequestDeadline): Long = synchronized(gate) {
        val ticket = Any()
        queue.addLast(ticket)
        try {
            while (true) {
                cancellation.check()
                stopped?.let { throw it }
                val remaining = requestDeadline.remainingMillis()
                val cooling = cooledAt - System.nanoTime()
                if (queue.peekFirst() === ticket && active < capacity && cooling <= 0) break
                gate.wait(minOf(remaining, 100L, if (cooling <= 0) 100L else cooling / 1_000_000 + 1))
            }
            active++
            trace.mark(Code.SUMMARY_LANE_ADMITTED, count = active.toLong(), size = capacity.toLong())
            generation
        } finally {
            queue.remove(ticket)
            gate.notifyAll()
        }
    }

    fun <T> request(requestDeadline: SummaryRequestDeadline, requeue: () -> Boolean = { false },
        block: () -> T): T {
        check(!sharesDeadline || requestDeadline === deadline)
        val admittedAt = acquire(requestDeadline)
        var retry: ModelRequestException? = null
        var success = false
        try {
            return block().also { success = true }
        } catch (failure: ModelRequestException) {
            if (failure.reconnectableSummary()) retry = failure
            throw failure
        } finally {
            synchronized(gate) {
                active--
                val limited = retry
                if (limited != null && !requeue()) {
                    // No new POSTs on this route; already admitted peers can still finish.
                    stopped = stopped ?: limited
                } else if (limited != null && stopped == null) {
                    if (admittedAt == generation) {
                        generation++
                        capacity = maxOf(1, minOf(capacity / 2, active))
                        lastLimited = (lastLimited + 1).coerceAtMost(5)
                    }
                    trace.mark(Code.SUMMARY_LANE_REQUEUED, count = active.toLong(), size = capacity.toLong())
                    val backoff = 1_000L shl (lastLimited - 1).coerceAtLeast(0)
                    val delay = maxOf(backoff, limited.diagnostic?.retryAfterMillis ?: 0L)
                    val now = System.nanoTime()
                    cooledAt = now + maxOf(cooledAt - now, TimeUnit.MILLISECONDS.toNanos(delay))
                } else if (success && admittedAt == generation) {
                    lastLimited = 0
                    capacity = (capacity + 1).coerceAtMost(width)
                }
                gate.notifyAll()
            }
        }
    }

    fun <T, R : Any> map(items: List<T>, awaitPeers: Boolean = false, work: (T) -> R): List<R> {
        if (items.size == 1) return listOf(work(items.single()))
        val executor = Executors.newFixedThreadPool(items.size) { runnable -> Thread(runnable, "summary-shard") }
        val completion = ExecutorCompletionService<Pair<Int, R>>(executor)
        try {
            items.forEachIndexed { index, item -> completion.submit { index to work(item) } }
            val results = MutableList<R?>(items.size) { null }
            var deferred: ModelRequestException? = null
            var done = 0
            while (done < items.size) {
                cancellation.check()
                val remaining = deadline.remainingMillis()
                val result = completion.poll(minOf(remaining, 100L), TimeUnit.MILLISECONDS) ?: continue
                try {
                    val (index, value) = result.get()
                    results[index] = value
                } catch (failure: java.util.concurrent.ExecutionException) {
                    val cause = checkNotNull(failure.cause)
                    if (!awaitPeers || cause !is ModelRequestException || !cause.reconnectableSummary()) throw cause
                    cause.checkSummaryFailure()
                    deferred = deferred ?: cause
                }
                done++
            }
            cancellation.check()
            deadline.check()
            deferred?.let { throw it }
            return results.map { checkNotNull(it) }
        } catch (failure: Throwable) {
            cancellation.cancel()
            throw failure
        } finally {
            executor.shutdownNow()
            // Workers own transport and usage callbacks; don't return to archive/owner cleanup early.
            var interrupted = Thread.interrupted()
            try {
                while (!executor.isTerminated) try { executor.awaitTermination(1, TimeUnit.SECONDS) }
                    catch (_: InterruptedException) { interrupted = true }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }

    override fun close() { link.close(); trace.end() }
}
