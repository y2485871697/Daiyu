package app.daiyu.android.ui.actions

import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.runtime.SupplementAdmission

internal class ConversationExportSelection(restoredConversationIds: List<String>? = null) {
    var pendingConversationIds: List<String>? = restoredConversationIds?.let(::snapshot)
        private set

    fun begin(conversationIds: List<String>) {
        check(pendingConversationIds == null)
        pendingConversationIds = snapshot(conversationIds)
    }

    fun take(): List<String>? = pendingConversationIds.also { pendingConversationIds = null }

    private fun snapshot(ids: List<String>): List<String> {
        require(ids.isNotEmpty() && ids.size <= 1000 && ids.all { it.isNotBlank() })
        return ids.distinct()
    }
}

internal data class SupplementEditor(
    val conversationId: String?,
    val generation: Long,
    val revision: Long,
    val text: String,
)

internal class PausedSupplementDraft {
    class Ticket internal constructor(val messageId: MessageId, val editor: SupplementEditor)

    var pending: Ticket? = null
        private set

    var queuedReceipt: Pair<Ticket, Boolean>? = null
        private set

    fun receiveQueued(messageId: MessageId, queued: Boolean) {
        val ticket = pending ?: return
        if (ticket.messageId == messageId && queuedReceipt == null) queuedReceipt = ticket to queued
    }

    fun finishQueued(ticket: Ticket) {
        if (pending !== ticket) return
        pending = null
        queuedReceipt = null
    }

    var receipt: Pair<Ticket, SupplementAdmission>? = null
        private set

    fun receive(result: SupplementAdmission) {
        val ticket = pending ?: return
        if (result.messageId == ticket.messageId && receipt == null) receipt = ticket to result
    }

    fun begin(messageId: MessageId, editor: SupplementEditor, allowEmpty: Boolean = false): Ticket? {
        if (pending != null || editor.conversationId == null || !allowEmpty && editor.text.isBlank()) return null
        return Ticket(messageId, editor).also { pending = it }
    }

    fun finish(ticket: Ticket, result: SupplementAdmission, current: SupplementEditor): Boolean {
        if (pending !== ticket || result.messageId != ticket.messageId) return false
        pending = null
        receipt = null
        return result is SupplementAdmission.Accepted && ticket.editor == current
    }
}
