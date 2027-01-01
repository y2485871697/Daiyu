package app.daiyu.android.memory

import java.io.Closeable

/** One generation of a committed run. Never references a Controller, runner, message or
 * continuation. The controller publishes the owner under its monitor before submission;
 * only its last, physically drained cleanup retires it. Workers borrow the same block.
 * TASK covers run/index bookkeeping, not the text, cold backing or media themselves. */
internal class DmrRun : Closeable {
    val owner = Dmr.owner()
    private var held: DmrLease? = null

    fun install(rows: Int) {
        held = Dmr.track(DmrArea.TASK, indexBytes(rows), owner)
        mark(DmrReason.QUEUED)
    }

    // Scalar only: never index into a potentially cold List to compute a statistic.
    private fun indexBytes(rows: Int) = 256L + 8L * rows
    fun index(rows: Int) { held?.resize(indexBytes(rows)) }
    fun mark(reason: DmrReason) { held?.mark(reason) }

    fun <T> slice(work: () -> T): T = held?.share().use {
        Dmr.asOwner(owner, work)
    }

    override fun close() {
        held?.close()
        held = null
    }
}
