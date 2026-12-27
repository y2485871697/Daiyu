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
    private data class Target(val conversation: String, val row: String, val owner: String)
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
        return Target(conversation, reply.listKey, reply.ownerMessageId)
    }

    fun stop(page: ChatScreenState) {
        clear()
        stopped = target(page, presentationReply(page.turns))
        trace("stop", page, stopped != null)
    }

    // Called after MainActivity has synchronously overlaid the current live rows.
    // A pause alone has no matching stop and must not reset live playback.
    fun resumed(page: ChatScreenState) {
        val saved = stopped ?: return
        stopped = null
        val tail = presentationReply(page.turns)
        val same = saved == target(page, tail)
        if (same) pending = Ticket(saved, ReplyReturn(page.contentRevision, tail.takeIf { page.historyReady }))
        trace("publish", page, same)
    }

    // Read pending inside the scroll observer, not just during recomposition:
    // ON_RESUME can wake the observer while the measured page is still old.
    fun placementGuard(page: ChatScreenState, reply: ChatTurnUi.Assistant?): (() -> Boolean)? {
        val owner = target(page, reply) ?: return null
        val revision = page.contentRevision
        return {
            val ticket = pending
            ticket != null && ticket.target == owner && ticket.entry.revision > revision
        }
    }

    @Composable
    fun bind(page: ChatScreenState, reply: ChatTurnUi.Assistant?, ready: Boolean): ReplyReturn? {
        val ticket = pending ?: return null
        if (!ready || page.contentRevision < ticket.entry.revision) return null
        val same = ticket.target == target(page, reply)
        // Drop an invalidated owner only once a current, authorized page commits.
        SideEffect {
            if (pending === ticket) {
                pending = null
                trace("bind", page, same)
            }
        }
        return ticket.entry.takeIf { same }
    }

    private fun trace(phase: String, page: ChatScreenState, matched: Boolean) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("reply_activity_return",
            "phase" to phase, "matched" to matched, "content_revision" to page.contentRevision,
            "history_ready" to page.historyReady, "runtime_phase" to page.composer.phase.name)
    }
}
