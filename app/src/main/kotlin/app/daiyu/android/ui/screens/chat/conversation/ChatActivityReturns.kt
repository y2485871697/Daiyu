package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus

internal class ReplyReturn(val revision: Long, val snapshot: ChatTurnUi.Assistant?)

/** Main-thread only. A retained measured child need not observe either Activity edge.
 * Never hold a page, its history or its callbacks across the stop. */
internal class ChatActivityReturns {
    private data class Target(val conversation: String, val row: String?, val owner: String, val control: String?,
                              val sealedPrefix: Boolean = false, val failed: Boolean = false) {
        // Compression seals a display row, not the underlying running message.
        // Only the stop -> publish edge may change rows, never publish -> bind.
        fun continues(previous: Target): Boolean = conversation == previous.conversation && owner == previous.owner &&
            (if (failed) !previous.sealedPrefix && row == previous.row && owner.isNotBlank() &&
                (previous.control == null || previous.control == owner)
             else if (row == previous.row) !previous.sealedPrefix && control == previous.control
             else owner.isNotBlank() && control == owner && previous.control == owner)
    }
    private class Ticket(val target: Target, val entry: ReplyReturn)
    private var stopped: Target? = null
    private var pending by mutableStateOf<Ticket?>(null)

    fun clear() {
        stopped = null
        pending = null
    }

    private fun target(page: ChatScreenState, reply: ChatTurnUi.Assistant?): Target? {
        val conversation = page.conversationKey ?: return null
        if (page.submissionPreview != null || page.composer.phase != ComposerPhase.RUNNING ||
            reply == null || reply.status != RunStatus.RUNNING || reply.stopRequested || reply.workflowPrefixSealed) return null
        return Target(conversation, reply.listKey, reply.ownerMessageId, page.composer.controlOwnerKey)
    }

    // A retained child can miss the entire interval from RUNNING to FAILED.
    // Idle releases the composer owner, not the identity of the saved reply.
    // Never use a failure as a stop origin, or infer a cross-row continuation.
    private fun destination(page: ChatScreenState, reply: ChatTurnUi.Assistant?): Target? {
        if (page.composer.phase != ComposerPhase.IDLE) return target(page, reply)
        val conversation = page.conversationKey ?: return null
        if (page.submissionPreview != null || reply == null || reply.status != RunStatus.FAILED ||
            reply.isStreaming || reply.stopRequested || reply.workflowPrefixSealed ||
            page.composer.controlOwnerKey?.let { it != reply.ownerMessageId } == true) return null
        return Target(conversation, reply.listKey, reply.ownerMessageId, page.composer.controlOwnerKey, failed = true)
    }

    // A divider can already be the last visible item *before* stop. Its sealed
    // prefix is never a presentation target. Use it only as an identity witness
    // for the next segment, even on a freshly mounted page with no prior binding.
    private fun origin(page: ChatScreenState, reply: ChatTurnUi.Assistant?): Target? {
        if (page.composer.phase != ComposerPhase.RUNNING) return null
        val conversation = page.conversationKey ?: return null
        // A send receipt can publish the new live control before accepted history
        // replaces the previous completed assistant. Never use the preview key,
        // previous row or draft as the new reply's identity. The destination still
        // requires a committed row, no preview, and the identical running control.
        val preview = page.submissionPreview
        if (preview != null) {
            val owner = page.composer.controlOwnerKey?.takeIf { it.isNotBlank() } ?: return null
            if (preview.replaceFromKey != null || preview.settledAssistantId != owner) return null
            if (reply?.ownerMessageId == owner) {
                if (reply.stopRequested || reply.status != RunStatus.RUNNING) return null
            } else if (reply?.status == RunStatus.RUNNING) return null
            return Target(conversation, null, owner, owner)
        }
        if (reply != null) return target(page, reply)
        val owner = page.composer.controlOwnerKey?.takeIf { it.isNotBlank() } ?: return null
        if (page.turns.isEmpty()) return Target(conversation, null, owner, owner)
        val prefix = page.turns.lastOrNull() as? ChatTurnUi.Assistant ?: return null
        if (!prefix.workflowPrefixSealed || prefix.status != RunStatus.RUNNING || prefix.stopRequested ||
            prefix.ownerMessageId != owner) return null
        return Target(conversation, prefix.listKey, owner, owner, sealedPrefix = true)
    }

    fun stop(page: ChatScreenState) {
        clear()
        stopped = origin(page, presentationReply(page.turns))
        trace("stop", page, stopped != null, sealedOrigin = stopped?.sealedPrefix == true)
    }

    // Called after MainActivity has synchronously overlaid the current live rows.
    // A pause alone has no matching stop and must not reset live playback.
    fun resumed(page: ChatScreenState) {
        val saved = stopped ?: return
        stopped = null
        val tail = presentationReply(page.turns)
        val current = destination(page, tail)?.takeIf { it.continues(saved) }
        if (current != null) pending = Ticket(current, ReplyReturn(page.contentRevision, tail.takeIf { page.historyReady }))
        trace("publish", page, current != null, current != null && saved.row != current.row, saved.sealedPrefix)
    }

    // Read pending inside the scroll observer, not just during recomposition:
    // ON_RESUME can wake the observer while the measured page is still old.
    fun placementGuard(page: ChatScreenState, reply: ChatTurnUi.Assistant?): (() -> Boolean)? {
        val owner = origin(page, reply) ?: return null
        val revision = page.contentRevision
        return {
            val ticket = pending
            ticket != null && ticket.entry.revision > revision && ticket.target.continues(owner)
        }
    }

    @Composable
    fun bind(page: ChatScreenState, reply: ChatTurnUi.Assistant?, ready: Boolean): ReplyReturn? {
        val ticket = pending ?: return null
        if (!ready || page.contentRevision < ticket.entry.revision) return null
        val same = ticket.target == destination(page, reply)
        // Drop an invalidated owner only once a current, authorized page commits.
        SideEffect {
            if (pending === ticket) {
                pending = null
                trace("bind", page, same)
            }
        }
        return ticket.entry.takeIf { same }
    }

    private fun trace(phase: String, page: ChatScreenState, matched: Boolean, changedRow: Boolean = false,
                      sealedOrigin: Boolean = false) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("reply_activity_return",
            "phase" to phase, "matched" to matched, "sealed_origin" to sealedOrigin, "continued_on_new_row" to changedRow, "content_revision" to page.contentRevision,
            "history_ready" to page.historyReady, "runtime_phase" to page.composer.phase.name)
    }
}
