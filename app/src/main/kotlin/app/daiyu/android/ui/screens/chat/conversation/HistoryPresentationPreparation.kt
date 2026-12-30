package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.MessageDisplayWindow
import app.daiyu.android.timeline.ChatTimelineRows

/** Only the matching physical owner can replace the stored row before segment expansion. */
internal fun Message.forHistoryPresentation(live: Message?): Message =
    if (live != null && conversationId == live.conversationId && id == live.id && runId == live.runId) live else this

/** A failed local save can leave a RUNNING checkpoint behind. The preview may reflect
 * the same owner's failure, never its uncommitted blocks or any runtime capabilities. */
internal fun MessageDisplayWindow.withTerminalPresentation(owner: Message?): MessageDisplayWindow {
    if (owner == null || owner.role != Message.ASSISTANT_ROLE || owner.status == RunStatus.RUNNING ||
        owner.error.isNullOrBlank()) return this
    val index = rows.indexOfLast { (_, row) ->
        row.role == Message.ASSISTANT_ROLE && row.status == RunStatus.RUNNING &&
            row.conversationId == owner.conversationId && row.runId == owner.runId && row.id == owner.id
    }
    if (index < 0) return this
    val (seq, row) = rows[index]
    val updated = rows.toMutableList()
    updated[index] = seq to row.copy(status = owner.status, error = owner.error)
    return copy(rows = updated)
}

/** Worker-owned until the host accepts the exact history request; contains no action capabilities. */
internal fun prepareHistoryPresentations(
    conversation: String,
    messages: List<Message>,
    display: MessageDisplayWindow? = null,
    presentations: ToolPresentationCache = ToolPresentationCache(),
    checkActive: () -> Unit = {},
): ToolPresentationCache {
    // Expand segments in physical order. The downstream sequence is consumed once.
    val blocks = display?.rows?.asSequence()?.flatMap { (_, row) ->
        if (row.segments.isEmpty()) row.blocks.asSequence()
        else row.segments.asSequence().flatMap { it.blocks.asSequence() }
    } ?: MessageHistory.expand(messages).asSequence().flatMap { it.blocks.asSequence() }
    return prepareHistoryBlocks(conversation, blocks, presentations, checkActive)
}

/** The timeline and optional card preparation share one validated expansion on the same worker. */
internal fun prepareHistoryPresentations(
    conversation: String, rows: ChatTimelineRows, presentations: ToolPresentationCache, checkActive: () -> Unit,
): ToolPresentationCache = prepareHistoryBlocks(conversation,
    rows.history.asSequence().flatMap { it.blocks.asSequence() }, presentations, checkActive)

private fun prepareHistoryBlocks(
    conversation: String, source: Sequence<MessageBlock>, presentations: ToolPresentationCache, checkActive: () -> Unit,
): ToolPresentationCache {
    presentations.scope(conversation)
    // Walk the input once to build the ordered work list. Identity sets are
    // unordered; replaying their keys would change the LRU and alias handling. Don't
    // start a parse until obsolete entries have been removed from this worker's seed.
    val tools = ArrayList<MessageBlock.Tool>()
    source.forEach { block ->
        checkActive()
        if (block is MessageBlock.Tool) tools.add(block)
    }
    val reused = presentations.matchRefresh(tools, checkActive)
    if (reused > 0) app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.let {
        it.prepared(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.REBOUND, presentations, reused.toLong())
    }
    val blocks = tools.asSequence()
    presentations.retainBlocks(blocks)
    for (tool in tools) {
        checkActive()
        presentations.present(tool)
    }
    checkActive()
    return presentations
}
