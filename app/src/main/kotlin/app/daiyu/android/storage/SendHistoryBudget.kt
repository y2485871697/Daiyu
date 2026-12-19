package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import java.util.concurrent.CancellationException

/** Transaction-local. Both the release and instrumented paths must use it.
 * Encoded bytes bound one row's working space, not the sum of duplicated SQL
 * spellings. Charge the validated, compact representation for retention. */
internal class SendHistoryBudget(private val cancelled: () -> Boolean,
    private val budget: HistoryMemoryBudget = HistoryMemoryBudget.current()) {
    private val retained = RetainedHistory(budget.editRetainedBytes)
    private val rowLimit = minOf(budget.actionRowBytes, budget.mutationBytes)

    fun checkSpace(extra: Long = 0) {
        if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException()
        val rt = Runtime.getRuntime()
        val ceiling = minOf(350L * 1024 * 1024, rt.maxMemory() - rt.maxMemory() / 8)
        if (ceiling - (rt.totalMemory() - rt.freeMemory()) < extra) throw SendHistoryPressureException()
    }

    fun before(bytes: Long) {
        if (bytes !in 1..rowLimit || retained.remaining < ChatHistoryPayload.ROW_OVERHEAD)
            throw SendHistoryPressureException()
        // Allow room for decoded UTF-16, builder growth and a final copy.
        checkSpace(6 * bytes)
    }

    fun retain(row: Message): Message {
        checkSpace()
        val compact = retained.add(row)
        if (retained.remaining < 0) throw SendHistoryPressureException()
        checkSpace()
        return compact
    }
}
