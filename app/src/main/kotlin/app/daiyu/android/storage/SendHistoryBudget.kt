package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.util.concurrent.CancellationException

/** Per traversal. No time-based admission, estimated history cap or reservation
 * based on SQL size. A fixed sample is only supplied by the isolated pressure probe. */
internal class SendHistoryBudget(private val cancelled: () -> Boolean,
    private val budget: HistoryMemoryBudget? = null) {
    private val retained = RetainedHistory()

    companion object {
        // Same emergency reserve at read and commit. Dead objects are not live demand:
        // only request collection at the emergency boundary, and resample before failing.
        // No sleep, transaction restart, finalizer drain or request replay.
        internal fun guardLiveHeap() {
            val runtime = Runtime.getRuntime()
            val max = runtime.maxMemory()
            val reserve = minOf(16L * 1024 * 1024, max / 16)
            val remaining = max - (runtime.totalMemory() - runtime.freeMemory())
            if (remaining >= reserve) return
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) System.gc()
            val now = max - (runtime.totalMemory() - runtime.freeMemory())
            if (Thread.currentThread().isInterrupted) throw CancellationException()
            if (now < reserve) {
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_PRESSURE, Code.HISTORY_HEAP_RESERVE,
                    size = now.coerceAtLeast(0), count = reserve)
                throw SendHistoryPressureException()
            }
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_PRESSURE, Code.HISTORY_HEAP_RECOVERED,
                size = now, count = reserve)
        }
    }

    fun checkSpace() {
        if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException()
        if (budget != null && budget.remainingHeap < budget.emergencyReserve) throw SendHistoryPressureException()
        guardLiveHeap()
    }

    fun retain(row: Message): Message {
        checkSpace()
        val compact = retained.add(row)
        checkSpace()
        return compact
    }
}
