package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.locks.LockSupport

/** Display receipt scoped to the current process. */
class ReplyAdmissionGate {
    data class Source(val id: MessageId, val role: String, val blocks: List<MessageBlock>,
        val reasoning: List<Pair<String, String>>)
    data class Target(val revision: Long, val conversation: ConversationId, val run: RunId,
        val message: MessageId, val sources: List<Source>, val closeWorkflow: Boolean = false) {
        fun matches(value: Message) = conversation == value.conversationId && run == value.runId &&
            message == value.id && sources == snapshotSources(value)
    }

    private val lock = Any()
    private var surface: Any? = null
    private var conversation: ConversationId? = null
    private var revision = 0L
    private var target: Target? = null
    private var completed = true
    private val waiters = CopyOnWriteArraySet<Thread>()

    fun surface(owner: Any, visibleConversation: ConversationId?) {
        synchronized(lock) {
            surface = owner
            conversation = visibleConversation
            if (target?.conversation != visibleConversation) completed = true
        }
        wake()
    }
    fun detach(owner: Any) {
        synchronized(lock) {
            if (surface !== owner) return
            surface = null; conversation = null; completed = true
        }
        wake()
    }
    /** Visibility is independent of whether the reply still needs a draw receipt. */
    fun isVisible(id: ConversationId): Boolean = synchronized(lock) { conversation == id }

    fun publish(message: Message): Long {
        val expected = synchronized(lock) {
            val sources = snapshotSources(message)
            target = Target(++revision, message.conversationId, message.runId, message.id, sources)
            completed = surface == null || conversation != message.conversationId ||
                sources.none { row -> row.blocks.any { it !is MessageBlock.Text || it.text.isNotBlank() } ||
                    row.reasoning.any { it.second.isNotBlank() } }
            revision
        }
        wake()
        return expected
    }

    // Opt-in aggregate only. A stale target never joins a sample, and a wait
    // cannot publish a draw. No callback, ID, message, clock history or UI handle.
    class ToolFrameTimes {
        private var count = 0L
        private var completed = 0L
        private var ns = 0L
        @Synchronized internal fun add(elapsed: Long, receipt: Boolean) {
            count++
            if (receipt) completed++
            ns += elapsed
        }
        @Synchronized fun snapshot() = longArrayOf(count, completed, ns)
    }
    @Volatile var toolFrameTimes: ToolFrameTimes? = null

    /** A tool waits only for its own revision. A timeout never manufactures a draw
     * or spends the independent receipt needed by a queued user. */
    fun awaitToolFrame(expected: Long, budgetMillis: Long = 1200L, cancelled: () -> Boolean): Boolean {
        val thread = Thread.currentThread()
        val start = System.nanoTime()
        val times = toolFrameTimes
        var current = false
        var receipt = false
        waiters.add(thread)
        try {
            while (!cancelled()) {
                if (thread.isInterrupted) throw InterruptedException()
                synchronized(lock) {
                    val frame = target ?: return false
                    if (frame.revision != expected || frame.conversation != conversation) return false
                    current = true
                    if (completed) { receipt = true; return true }
                }
                val left = budgetMillis * 1_000_000L - (System.nanoTime() - start)
                if (left <= 0L) return false
                LockSupport.parkNanos(minOf(left, 25_000_000L))
            }
            return false
        } finally {
            waiters.remove(thread)
            if (current && times != null) times.add(System.nanoTime() - start, receipt)
        }
    }
    /** A queued user needs the additional receipt for the closed card, even if normal ink was already drawn. */
    fun requireWorkflowClosure(message: Message): Boolean {
        synchronized(lock) {
            if (surface == null || conversation != message.conversationId) return false
            val prior = target
            if (prior?.closeWorkflow == true && prior.matches(message)) return false
            val sources = snapshotSources(message)
            val activeSources = sources.subList(sources.indexOfLast { it.role == Message.USER_ROLE } + 1, sources.size)
            if (activeSources.none { row -> row.reasoning.any { it.second.isNotBlank() } ||
                    row.blocks.any { it is MessageBlock.Tool } }) return false
            target = Target(++revision, message.conversationId, message.runId, message.id, sources, closeWorkflow = true)
            completed = false
        }
        wake()
        return true
    }

    fun supersede(owner: ConversationId? = null) {
        synchronized(lock) {
            if (owner != null && target?.conversation != owner) return
            completed = true; target = null
        }
        wake()
    }
    fun displayTarget(): Target? = synchronized(lock) { target }
    fun target(): Target? = synchronized(lock) { target.takeUnless { completed } }
    fun pending(owner: ConversationId? = null): Boolean = synchronized(lock) {
        !completed && target != null && (owner == null || target?.conversation == owner)
    }
    fun complete(expected: Long): Boolean {
        synchronized(lock) {
            if (target?.revision != expected || completed) return false
            completed = true
        }
        wake()
        return true
    }
    fun wake() { waiters.forEach(LockSupport::unpark) }

    /** No control/domain lock is held while waiting. Cancellation and queue withdrawal wake us. */
    fun awaitReady(owner: ConversationId? = null, cancelled: () -> Boolean,
        needed: () -> Boolean = { true }) {
        val thread = Thread.currentThread()
        waiters.add(thread)
        try {
            while (!cancelled() && needed() && pending(owner)) {
                if (thread.isInterrupted) throw InterruptedException()
                // Notifications are the fast path; bounded parking also observes cancellation
                // from preparation owners that do not hold a display-waiter reference.
                LockSupport.parkNanos(250_000_000L)
            }
        } finally { waiters.remove(thread) }
    }

    companion object {
        private fun snapshotSources(value: Message): List<Source> = MessageHistory.expand(listOf(value)).map { row ->
            Source(row.id, row.role, row.blocks.map { if (it is MessageBlock.Tool) it.copy(result = null) else it },
                row.reportedReasoning.map { it.itemId to it.text })
        }
    }
}
