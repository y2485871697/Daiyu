package app.daiyu.android.ui.screens.chat.conversation

/** Display only. A preparation preview is neither a saved message nor an action target. */
data class ChatSubmissionPreview(
    val key: String,
    val text: String? = null,
    val replaceFromKey: String? = null,
    val settledAssistantId: String? = null,
    val settledUserId: String? = null,
)

internal fun submissionTurns(turns: List<ChatTurnUi>, preview: ChatSubmissionPreview?): List<ChatTurnUi> {
    if (preview == null) return turns
    val settledId = preview.settledUserId ?: preview.settledAssistantId
    if (settledId != null && turns.any { it.id == settledId }) return turns
    preview.replaceFromKey?.let { key ->
        val index = turns.indexOfFirst { it.matchesKey(key) }
        return if (index < 0) turns else turns.take(index)
    }
    val text = preview.text.orEmpty()
    val pending = ChatTurnUi.User(preview.key, text, pending = true)
    val assistantIndex = preview.settledAssistantId?.let { id -> turns.indexOfFirst { it.id == id } } ?: -1
    return if (assistantIndex < 0) turns + pending else turns.take(assistantIndex) + pending + turns.drop(assistantIndex)
}

/** Keep the removed tail's reading extent, not its text or actions, during replacement. */
internal class RegenerationTailSpace {
    private var previous: List<ChatTurnUi> = emptyList()
    private var previewKey: String? = null
    private var replacedKey: String? = null
    private var anchorId: String? = null
    private var extent = 0
    private var gesture = 0L
    private var navigation: Long? = null
    var holding: Boolean = false
        private set

    fun record(turns: List<ChatTurnUi>) { previous = turns }

    fun clearance(turns: List<ChatTurnUi>, preview: ChatSubmissionPreview?, heights: Map<String, Int>,
        spacing: Int, pendingGap: Int, viewportHeight: Int, touchEpoch: Long, scrollSerial: Long?): Int {
        if (preview?.replaceFromKey != null && previewKey != preview.key) {
            previewKey = preview.key
            replacedKey = preview.replaceFromKey
            val index = previous.indexOfFirst { it.matchesKey(preview.replaceFromKey) }
            anchorId = previous.getOrNull(index - 1)?.id
            val removed = if (index < 0) emptyList() else previous.drop(index)
            val measured = removed.sumOf { (heights[it.listKey] ?: 0) + spacing }
            extent = if (removed.any { it.listKey !in heights }) maxOf(measured, viewportHeight) else measured
            gesture = touchEpoch
            navigation = scrollSerial
        }
        if (touchEpoch != gesture || scrollSerial != navigation ||
            preview == null && replacedKey?.let { key -> turns.any { it.matchesKey(key) } } == true) extent = 0
        val anchor = turns.indexOfLast { it.id == anchorId }
        if (anchor < 0) extent = 0
        val filled = if (extent == 0) 0 else turns.drop(anchor + 1).sumOf { (heights[it.listKey] ?: 0) + spacing }
        val remaining = (extent - filled - pendingGap).coerceAtLeast(0)
        holding = remaining > 0
        return remaining
    }
}
