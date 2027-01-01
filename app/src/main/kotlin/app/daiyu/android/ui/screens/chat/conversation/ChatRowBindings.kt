package app.daiyu.android.ui.screens.chat.conversation

// A prepared archive slot and a live row can occupy the same numeric position.
// Use only scalar destination identity across suspensions, never a row or its list.
internal data class ScrollSlot(val index: Int, val key: String, val owner: String, val live: Boolean,
    val assistant: Boolean, val offset: Int)

internal fun scrollSlot(index: Int, history: IndexedChatHistory?, prefix: Int, turns: List<ChatTurnUi>,
    offset: Int = 0): ScrollSlot? {
    if (index < 0) return null
    if (index < prefix) return history?.slotKey(index)?.let {
        ScrollSlot(index, it, history.slotOwner(index) ?: return null, live = false, assistant = false, offset = offset)
    }
    return turns.getOrNull(index - prefix)?.let {
        ScrollSlot(index, it.listKey, it.ownerMessageId, live = true, assistant = it is ChatTurnUi.Assistant, offset = offset)
    }
}

// Kept by the visit, never by a lazy item. Only the applied structure may lend
// viewports and scopes to a later publication. Nothing here keeps the turns list.
internal class AppliedChatRows {
    var basis: ChatWindowRows.Basis? = null
        private set
    var admissions: WorkflowVisualAdmissions? = null
        private set
    private var viewports: Map<String, StreamingTailViewport> = emptyMap()

    fun prepareViewports(rows: ChatWindowRows, create: (ChatTurnUi.Assistant) -> StreamingTailViewport) =
        buildMap<String, StreamingTailViewport>(rows.structure.positions.size) {
            rows.forEachAssistant { turn ->
                put(turn.listKey, viewports[turn.listKey] ?: create(turn))
            }
        }

    fun commit(order: ChatWindowRows.Basis, members: Map<String, StreamingTailViewport>,
        scopes: WorkflowVisualAdmissions) {
        basis = order
        viewports = members
        admissions = scopes
    }
}
