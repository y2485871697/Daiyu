package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.ui.media.ChatMediaPreviewItem

/** A preparation row is not a saved message and grants no message actions. */
data class ChatSubmissionPreview(
    val key: String,
    val text: String? = null,
    val replaceFromKey: String? = null,
    val settledAssistantId: String? = null,
    val settledUserId: String? = null,
    val editMedia: ChatEditPreviewMedia? = null,
    val attachmentLabel: String? = null,
    val draftMedia: List<ChatDraftMediaTile> = emptyList(),
) {
    internal val isEdit get() = replaceFromKey != null && text != null
}

/** The read-only local preview never creates a message-owned reference. */
data class ChatDraftMediaTile(
    val slotKey: String,
    val sourceKey: String?,
    val video: Boolean,
    val cached: androidx.compose.ui.graphics.ImageBitmap?,
    val preview: ChatDraftMediaPreview? = null,
    val load: suspend () -> androidx.compose.ui.graphics.ImageBitmap?,
)

data class ChatDraftMediaPreview(val item: ChatMediaPreviewItem, val available: () -> Boolean)

/** Read-only upload previews; no message-owned identity is created for a draft image. */
data class ChatEditPreviewMedia(
    val originals: List<MessageContentUi>,
    val addedImages: List<app.daiyu.android.media.ImageAttachment>,
    val loadAddedImage: app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentPreviewLoader,
    val preparedAddedImages: Map<app.daiyu.android.media.ImageAttachment, androidx.compose.ui.graphics.ImageBitmap> = emptyMap(),
)

/** An uncommitted user bubble never transfers or resets the previous reply's playback. */
internal fun presentationReply(turns: List<ChatTurnUi>): ChatTurnUi.Assistant? =
    (turns.lastOrNull { it !is ChatTurnUi.User || !it.pending } as? ChatTurnUi.Assistant)
        ?.takeUnless { it.workflowPrefixSealed }

// A draft belongs to the display, not to the active run. Keep the run intact
// for point reads and expose only its immutable prefix proof to ChatWindowRows.
// Multiple accepted previews share one base, never a chain of previous views.
internal class PendingSubmissionRows(
    val stream: StreamingTurns,
    val drafts: List<ChatTurnUi.User>,
) : AbstractList<ChatTurnUi>(), RandomAccess {
    override val size = stream.size + drafts.size
    override fun get(index: Int): ChatTurnUi =
        if (index < stream.size) stream[index] else drafts[index - stream.size]
}

private fun List<ChatTurnUi>.containsSubmissionId(id: String): Boolean = when (this) {
    is StreamingTurns -> containsRowId(id)
    is PendingSubmissionRows -> drafts.any { it.id == id } || stream.containsRowId(id)
    else -> any { it.id == id }
}

internal fun submissionTurns(turns: List<ChatTurnUi>, preview: ChatSubmissionPreview?): List<ChatTurnUi> {
    if (preview == null) return turns
    val text = preview.text.orEmpty()
    fun pending() = ChatTurnUi.User(preview.key, text, pending = true, editMedia = preview.editMedia,
        attachmentLabel = preview.attachmentLabel, draftMedia = preview.draftMedia)
    val settledId = preview.settledUserId ?: preview.settledAssistantId
    val settledUser = preview.replaceFromKey != null && preview.settledUserId?.let { id -> turns.any {
        it is ChatTurnUi.User && it.id == id && it.listKey != preview.replaceFromKey
    } } == true
    val settledAssistant = preview.replaceFromKey != null && preview.settledAssistantId?.let { id -> turns.any { it.id == id } } == true
    if (preview.replaceFromKey == null && settledId != null && turns.containsSubmissionId(settledId)) return turns
    if (preview.replaceFromKey != null && settledAssistant && (preview.text == null || settledUser)) return turns
    preview.replaceFromKey?.let { key ->
        val index = turns.indexOfFirst { it.matchesKey(key) }
        if (index >= 0) return turns.take(index) +
            if (preview.text != null) listOf(pending()) else emptyList()
        if (preview.text == null || settledUser) return turns
    }
    val pending = pending()
    // With just the assistant receipt, the settlement check already ruled out
    // that id. With two different receipts the assistant can precede the user.
    if (preview.replaceFromKey == null && (preview.settledAssistantId == null || preview.settledAssistantId == settledId)) {
        return when (turns) {
            is StreamingTurns -> PendingSubmissionRows(turns, listOf(pending))
            is PendingSubmissionRows -> PendingSubmissionRows(turns.stream, turns.drafts + pending)
            else -> turns + pending
        }
    }
    val assistantIndex = preview.settledAssistantId?.let { id -> turns.indexOfFirst { it.id == id } } ?: -1
    return if (assistantIndex < 0) turns + pending else turns.take(assistantIndex) + pending + turns.drop(assistantIndex)
}

/** Keep the removed tail's reading extent, not its text or actions, during replacement. */
internal class RegenerationTailSpace {
    private var previous: List<ChatTurnUi> = emptyList()
    private var previewKey: String? = null
    private var replacedKey: String? = null
    private var releasedEditKey by mutableStateOf<String?>(null)
    private var anchorId: String? = null
    var placeholderKey: String? = null
        private set
    private var extent = 0
    private var gesture = 0L
    private var navigation: Long? = null
    var anchorKey: String? = null
        private set
    var anchorOffset: Int? = null
        private set
    var anchorMessageId: String? = null
        private set
    fun captureAnchor(key: String?, offset: Int?) {
        anchorKey = key; anchorOffset = offset
        anchorMessageId = previous.firstOrNull { it.listKey == key }?.id
    }
    fun clearAnchor() { anchorKey = null; anchorOffset = null; anchorMessageId = null }
    var holding: Boolean = false
        private set

    fun editReleased(key: String) = releasedEditKey == key

    fun releaseEdit(key: String): Boolean {
        if (previewKey != key || editReleased(key)) return false
        clearAnchor()
        releasedEditKey = key
        return true
    }

    fun record(turns: List<ChatTurnUi>) { previous = turns }
    fun retainedBefore(key: String): List<ChatTurnUi> {
        val index = previous.indexOfFirst { it.matchesKey(key) }
        return if (index < 0) emptyList() else previous.take(index)
    }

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
        if (previewKey?.let(::editReleased) == true) extent = 0
        if (touchEpoch != gesture || scrollSerial != navigation) { extent = 0; clearAnchor() }
        // With no replacement there is no anchor to seek. In particular a null
        // anchorId used to search the entire list for an impossible null row id.
        if (extent != 0 && preview == null && replacedKey?.let { key -> turns.any { it.matchesKey(key) } } == true) extent = 0
        val anchor = if (extent == 0 || anchorId == null) -1 else turns.indexOfLast { it.id == anchorId }
        if (anchor < 0 && anchorId != null) extent = 0
        var filled = 0
        if (extent != 0) for (index in anchor + 1 until turns.size) {
            filled += (heights[turns[index].listKey] ?: 0) + spacing
        }
        val remaining = (extent - filled - pendingGap).coerceAtLeast(0)
        holding = remaining > 0
        placeholderKey = replacedKey?.takeIf { holding && turns.none { row -> row.listKey == it } }
        return remaining
    }
}
