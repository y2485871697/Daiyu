package app.daiyu.android.ui.screens.chat.conversation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/** One immutable archive, including its near preview. The caller supplies the
 * absolute row position. Only requests queued BEFORE a read share that snapshot.
 * No retained results, independent scopes, or work after the last caller leaves. */
internal class ArchivedDetailBatch(
    private val read: suspend (Int, Set<String>) -> Map<String, WorkStepUi>,
) {
    private class Request(val position: Int, val key: String) {
        var done = false
        var step: WorkStepUi? = null
    }
    private val pending = LinkedHashSet<Request>()
    private val reader = Mutex()

    suspend fun load(position: Int, key: String): WorkStepUi? {
        val request = Request(position, key)
        synchronized(pending) { pending.add(request) }
        try {
            // Let sibling effects in this composition register before taking the snapshot.
            yield()
            return reader.withLock {
                currentCoroutineContext().ensureActive()
                if (!request.done) {
                    val group = synchronized(pending) { pending.filter { it.position == position && !it.done } }
                    val result = read(position, group.mapTo(linkedSetOf()) { it.key })
                    currentCoroutineContext().ensureActive()
                    // No waiter depends on a cancelled leader. If reading was interrupted,
                    // the next waiting caller can still perform its own validated read.
                    for (item in group) {
                        item.step = result[item.key]?.takeIf { it.renderKey == item.key }
                        item.done = true
                    }
                }
                request.step
            }
        } finally { synchronized(pending) { pending.remove(request) } }
    }
}
