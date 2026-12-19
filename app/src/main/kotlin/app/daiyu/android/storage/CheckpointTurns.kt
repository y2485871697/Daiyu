package app.daiyu.android.storage

import java.util.concurrent.CountDownLatch

/** Admission only, never the transaction lock. No UI, SQL or callback under this
 * queue's monitor. Every bypass owes a FIFO turn, even if visibility changes. */
internal class CheckpointTurns {
    private class Ticket(val conversation: String, val visible: Boolean) {
        val ready = CountDownLatch(1)
    }
    private val pending = ArrayList<Ticket>()
    private var busy = false
    private var oweOldest = false

    fun enter(conversation: String, visible: Boolean) {
        val ticket = synchronized(this) {
            if (!busy) { busy = true; return }
            Ticket(conversation, visible).also { pending.add(it) }
        }
        // Monitor entry was uninterruptible. Preserve that contract and the flag.
        var interrupted = false
        while (true) {
            try { ticket.ready.await(); break }
            catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    @Synchronized fun leave() {
        if (pending.isEmpty()) { busy = false; oweOldest = false; return }
        val visible = if (oweOldest) null else pending.firstOrNull { it.visible }
        // A visibility switch must not reorder tickets of the same conversation.
        val index = if (visible == null) 0 else pending.indexOfFirst { it.conversation == visible.conversation }
        oweOldest = index > 0
        pending.removeAt(index).ready.countDown()
    }

    @Synchronized internal fun queued() = pending.size
}
