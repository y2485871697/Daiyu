package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.storage.MessageDisplayWindow
import app.daiyu.android.domain.RunStatus

/** Text/tool/reasoning updates already arrive through the live owner, not a DB reload. */
internal class StreamingHistoryRefresh {
    private data class Key(val conversation: String?, val run: String?, val message: String?, val status: RunStatus?,
        val data: Long, val editor: Long, val userSegments: List<String>)
    private var previous: Key? = null

    fun invalidate() { previous = null }

    fun needsRead(active: Message?, loaded: Boolean, data: Long, editor: Long, force: Boolean): Boolean {
        val key = active?.let {
            Key(it.conversationId.value, it.runId.value, it.id.value, it.status, data, editor,
                it.historySegments.filter { segment -> segment.role == Message.USER_ROLE }.map { segment -> segment.messageId.value })
        }
        val current = key ?: Key(null, null, null, null, data, editor, emptyList())
        val read = force || active != null && !loaded || current != previous
        previous = current
        return read
    }
}

/** An IO snapshot may lag only the exact live row; navigation and every other row stay fenced. */
internal fun canOverlayLiveHistory(
    before: List<Pair<Long, Message>>,
    after: List<Pair<Long, Message>>,
    active: Message?,
): Boolean {
    if (active == null || before.size != after.size) return false
    if (before === after) return true
    fun isOwner(message: Message) = message.id == active.id && message.runId == active.runId &&
        message.conversationId == active.conversationId
    return before.indices.all { index ->
        val old = before[index]
        val current = after[index]
        old === current || old.first == current.first &&
            (old.second === current.second || isOwner(old.second) && isOwner(current.second) || old.second == current.second)
    }
}

/** An exact physical tail read can run independently of the archive. This only
 * checks that the splice point stays put; the new rows must come from storage. */
internal fun MessageDisplayWindow.matchesRunningTail(live: Message?, rows: List<Pair<Long, Message>>? = null): Boolean {
    if (deferredRows <= 0 || this.rows.isEmpty() || live == null || live.role != Message.ASSISTANT_ROLE ||
        live.status != RunStatus.RUNNING) return false
    val tail = this.rows.last().second
    if (tail.conversationId != live.conversationId || tail.id != live.id || tail.runId != live.runId ||
        tail.role != live.role || tail.status != live.status) return false
    if (this.rows.any { it.second.conversationId != live.conversationId }) return false
    if (rows == null) return true
    if (rows.size != this.rows.size) return false
    return rows.indices.all { i ->
        val (seq, row) = rows[i]
        val (was, source) = this.rows[i]
        seq == was && row.conversationId == live.conversationId &&
            row.id == source.id && row.role == source.role && row.runId == source.runId && row.status == source.status
    }
}
