package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import java.util.concurrent.CancellationException

/** Retain compact rows and honour cancellation. Only the isolated pressure
 * probe supplies a fixed sample; never infer send eligibility from ART usage. */
internal class SendHistoryBudget(private val cancelled: () -> Boolean,
    private val budget: HistoryMemoryBudget? = null) {
    private val retained = RetainedHistory(::checkSpace)

    fun checkSpace() {
        if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException()
        if (budget != null && budget.remainingHeap < budget.emergencyReserve) throw SendHistoryPressureException()
    }

    fun retain(row: Message): Message {
        checkSpace()
        val compact = retained.add(row)
        checkSpace()
        return compact
    }
}
