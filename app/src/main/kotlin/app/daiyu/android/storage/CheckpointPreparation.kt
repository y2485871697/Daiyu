package app.daiyu.android.storage

import java.util.concurrent.CountDownLatch
import app.daiyu.android.diagnostics.CheckpointPressure.EventClock.TicketTimes

/** Backpressure at the calling thread, not an executor with a second payload queue.
 * Only the head of each owner may prepare. Slots cover work AND plans waiting to
 * commit, including failures. Only one initial history frame may be in flight. */
internal class CheckpointPreparation(private val limit: Int = 3) {
    init { require(limit > 0) }
    private class Ticket(val owner: String, val initial: Boolean, val visible: Boolean, val timing: TicketTimes?) {
        val ready = CountDownLatch(1)
    }
    private val waiting = ArrayList<Ticket>()
    private val active = HashSet<String>()
    private var framing = false

    private var oweOldest = false

    // The writer can only prioritize a ticket once it has a preparation slot.
    // Admit a visible stream here, too, but pay every bypass with one oldest
    // *eligible* head. A later ticket cannot overtake a blocked initial frame.
    // Visibility is sampled before enqueue; no UI or database lock in this loop.
    private fun nextIndex(): Int {
        var oldest = -1
        for (i in waiting.indices) {
            val t = waiting[i]
            if (t.owner in active || t.initial && framing) continue
            if (oldest < 0 || t.visible) {
                if ((0 until i).any { waiting[it].owner == t.owner }) continue
                if (oldest < 0) oldest = i
                if (oweOldest || t.visible) {
                    oweOldest = i != oldest
                    return i
                }
            }
        }
        if (oldest >= 0) oweOldest = false
        return oldest
    }

    private fun advance() {
        while (waiting.isNotEmpty() && active.size < limit) {
            val index = nextIndex()
            if (index < 0) return
            val next = waiting.removeAt(index)
            active.add(next.owner)
            if (next.initial) framing = true
            next.timing?.granted = System.nanoTime()
            next.ready.countDown()
        }
    }

    @Synchronized internal fun queued() = waiting.size

    fun <T> run(owner: String, initial: Boolean, timing: TicketTimes? = null,
        visible: Boolean = false, work: () -> T): T {
        val ticket = Ticket(owner, initial, visible && !initial, timing)
        synchronized(this) {
            waiting.add(ticket)
            timing?.queued = System.nanoTime()
            advance()
        }
        var interrupted = false
        while (true) {
            try { ticket.ready.await(); break }
            catch (_: InterruptedException) { interrupted = true }
        }
        try {
            if (interrupted) Thread.currentThread().interrupt()
            return work()
        } finally {
            synchronized(this) {
                active.remove(owner)
                if (initial) framing = false
                advance()
            }
        }
    }
}
