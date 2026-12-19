package app.daiyu.android.storage

/** A transport stop can interrupt the writer while a durable checkpoint is being
 * validated. Defer only the thread flag, not cancellation signals, SQL errors or
 * failed receipts. Never retry a transaction whose outcome may already be final. */
internal object CheckpointInterrupt {
    private class Scope(var pending: Boolean)
    private val active = ThreadLocal<Scope>()

    fun <T> protect(write: () -> T): T {
        if (active.get() != null) return write()
        val scope = Scope(Thread.interrupted())
        active.set(scope)
        try {
            return write()
        } finally {
            active.remove()
            if (scope.pending) Thread.currentThread().interrupt()
        }
    }

    fun shouldCancel(): Boolean {
        if (!Thread.currentThread().isInterrupted) return false
        val scope = active.get() ?: return true
        if (Thread.interrupted()) scope.pending = true
        return false
    }
}
