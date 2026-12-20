package app.daiyu.android.storage

import java.util.concurrent.CountDownLatch

/** Backpressure at the calling thread, not an executor with a second payload queue.
 * Only the head of each owner may prepare. Slots cover work AND plans waiting to
 * commit, including failures. Only one initial history frame may be in flight. */
internal class CheckpointPreparation(private val limit: Int = 3) {
    init { require(limit > 0) }
    private class Ticket(val owner: String, val initial: Boolean) {
        val ready = CountDownLatch(1)
    }
    private val waiting = ArrayList<Ticket>()
    private val active = HashSet<String>()
    private var framing = false

    private fun advance() {
        if (active.size == limit) return
        val blocked = HashSet<String>()
        val iterator = waiting.iterator()
        while (iterator.hasNext() && active.size < limit) {
            val next = iterator.next()
            if (!blocked.add(next.owner) || next.owner in active || (next.initial && framing)) continue
            iterator.remove()
            active.add(next.owner)
            if (next.initial) framing = true
            next.ready.countDown()
        }
    }

    @Synchronized internal fun queued() = waiting.size

    fun <T> run(owner: String, initial: Boolean, work: () -> T): T {
        val ticket = Ticket(owner, initial)
        synchronized(this) { waiting.add(ticket); advance() }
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
