package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.CancellationException

/** Transaction-local. Both the release and instrumented paths must use it.
 * Encoded bytes bound one row's working space, not the sum of duplicated SQL
 * spellings. Charge the validated, compact representation for retention. */
internal class SendHistoryBudget(private val cancelled: () -> Boolean,
    private val budget: HistoryMemoryBudget = HistoryMemoryBudget.current()) {
    private val retained = RetainedHistory(budget.editRetainedBytes)
    private val rowLimit = minOf(budget.actionRowBytes, budget.mutationBytes)

    private var reading = false

    companion object {
        private const val MIB = 1024L * 1024
        private const val SOFT_WAIT_NS = 400_000_000L
        private const val MAX_WAIT_NS = 2_000_000_000L
        private fun ceiling(rt: Runtime) = minOf(350 * MIB, rt.maxMemory() - rt.maxMemory() / 8)
        private fun used(rt: Runtime) = rt.totalMemory() - rt.freeMemory()

        private fun record(code: Code, bytes: Long, limitOrMs: Long) = RuntimeDiagnostics.event(
            RuntimeDiagnostics.Stage.CONTEXT_PRESSURE, code, size = bytes, count = limitOrMs)

        internal fun reject(code: Code, bytes: Long, limit: Long): Nothing {
            record(code, bytes, limit)
            throw SendHistoryPressureException()
        }

        // Worker only, before taking the writer. Do not retry a transaction, trigger GC or
        // extend the normal wait for heaps already below the hard admission ceiling.
        fun awaitHeadroom(cancelled: () -> Boolean) {
            val rt = Runtime.getRuntime()
            val limit = ceiling(rt)
            val goal = limit - minOf(32 * MIB, rt.maxMemory() / 8)
            if (used(rt) < goal || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
            val start = System.nanoTime()
            while (true) {
                if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException()
                val bytes = used(rt)
                val elapsed = System.nanoTime() - start
                if (bytes < goal || (elapsed >= SOFT_WAIT_NS && bytes < limit)) {
                    record(Code.HISTORY_HEAP_RESUMED, bytes, elapsed / 1_000_000L)
                    return
                }
                if (elapsed >= MAX_WAIT_NS) {
                    // The transaction's existing check remains authoritative. Never admit
                    // a send using a stale reading taken here, or reject an edit on a send cap.
                    record(Code.HISTORY_HEAP_TIMEOUT, bytes, elapsed / 1_000_000L)
                    return
                }
                LockSupport.parkNanos(minOf(20_000_000L, MAX_WAIT_NS - elapsed))
            }
        }
    }

    fun checkSpace(extra: Long = 0) {
        if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException()
        val rt = Runtime.getRuntime()
        val limit = ceiling(rt)
        val bytes = used(rt)
        if (limit - bytes < extra) reject(if (reading) Code.HISTORY_HEAP_WORK else Code.HISTORY_HEAP_ENTRY,
            bytes + extra, limit)
        reading = true
    }

    fun before(bytes: Long) {
        if (bytes !in 1..rowLimit) reject(Code.HISTORY_ROW_LIMIT, bytes, rowLimit)
        if (retained.remaining < ChatHistoryPayload.ROW_OVERHEAD)
            reject(Code.HISTORY_RETAINED_LIMIT, budget.editRetainedBytes - retained.remaining +
                ChatHistoryPayload.ROW_OVERHEAD, budget.editRetainedBytes)
        // Allow room for decoded UTF-16, builder growth and a final copy.
        checkSpace(6 * bytes)
    }

    fun retain(row: Message): Message {
        checkSpace()
        val compact = retained.add(row)
        if (retained.remaining < 0) reject(Code.HISTORY_RETAINED_LIMIT,
            budget.editRetainedBytes - retained.remaining, budget.editRetainedBytes)
        checkSpace()
        return compact
    }
}
