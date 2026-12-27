package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.TimelineAnchor

/** Presentation offsets for *already mapped* turns, built by the publication worker.
 * Never manufacture a DB row, re-number an occurrence or split a joined reply.
 * The physical prefix still owns receipts, media, the index, and detail reads. */
internal class ArchiveTurnSlots private constructor(
    private val starts: IntArray,
    private val owners: IntArray,
    private val slices: Array<IndexedChatHistory.Content?>,
) {
    fun count(prefix: Int) = starts[prefix]
    fun row(slot: Int): Int = owners.getOrNull(slot) ?: -1
    fun slice(slot: Int) = slices.getOrNull(slot)
    fun continues(slot: Int) = slot in owners.indices && slot + 1 < starts[owners[slot] + 1]
    fun endRow(prefix: Int): Int = when {
        prefix == 0 -> 0
        prefix == owners.size -> starts.lastIndex
        else -> owners[prefix]
    }

    companion object {
        private const val MIN_TURNS = 8
        fun prepare(index: ChatHistoryIndex, first: Int, rows: List<IndexedChatHistory.Content>,
            checkActive: () -> Unit): ArchiveTurnSlots? {
            if (rows.none { it.turns.size >= MIN_TURNS }) return null
            val starts = IntArray(rows.size + 1)
            val extraKeys = HashSet<String>()
            for (i in rows.indices) {
                checkActive()
                val row = index.rows[first + i]
                val content = rows[i]
                val split = eligible(index, row, content, checkActive)
                val size = if (split) content.turns.size else 1
                if (starts[i] > Int.MAX_VALUE - size) return null
                starts[i + 1] = starts[i] + size
                for (k in 1 until size) {
                    checkActive()
                    if (!extraKeys.add(content.turns[k].listKey)) return null
                }
            }
            if (extraKeys.isEmpty()) return null
            // Reject ambiguous keys even if the other owner is outside the prepared prefix.
            for (row in index.rows) {
                checkActive()
                if (row.key in extraKeys) return null
            }
            val owners = IntArray(starts.last())
            val slices = arrayOfNulls<IndexedChatHistory.Content>(owners.size)
            for (i in rows.indices) {
                checkActive()
                val content = rows[i]
                val from = starts[i]
                val size = starts[i + 1] - from
                for (j in 0 until size) {
                    checkActive()
                    owners[from + j] = i
                    // Same immutable turn and prepared document. Never keep a second body.
                    // Charge the original bytes for lookahead rather than underestimating
                    // the largest turn by dividing the charge evenly.
                    if (size > 1) slices[from + j] = content.copy(turns = listOf(content.turns[j]))
                }
            }
            return ArchiveTurnSlots(starts, owners, slices)
        }

        private fun eligible(index: ChatHistoryIndex, row: ChatHistoryIndex.Row,
            content: IndexedChatHistory.Content, checkActive: () -> Unit): Boolean {
            val turns = content.turns
            if (turns.size < MIN_TURNS || row.segments.size < turns.size || row.key != turns.first().listKey ||
                content.timeline.isNotEmpty() || content.videos.isNotEmpty()) return false
            val ordinals = HashMap<String, Int>()
            var next = 0
            for (turn in turns) {
                checkActive()
                if (turn.ownerMessageId != row.id || turn.listKey.length !in 1..1024) return false
                val reply = turn as? ChatTurnUi.Assistant
                when (turn) {
                    is ChatTurnUi.User -> if (turn.status != RunStatus.COMPLETED || turn.pending || turn.editMedia != null || turn.draftMedia.isNotEmpty() ||
                        turn.content.any { it.isInlineMedia() }) return false
                    is ChatTurnUi.Assistant -> if (turn.status != RunStatus.COMPLETED || turn.stopRequested ||
                        turn.isStreaming || turn.cleanupUnconfirmed || turn.error != null || turn.reconnectSource != null ||
                        turn.workProcess?.running == true || turn.workProcess?.controlActivity != null ||
                        turn.content.any { it.isInlineMedia() }) return false
                }
                val keys = reply?.sourceListKeys.orEmpty()
                val segments = reply?.sourceSegmentIndices.orEmpty()
                if (keys.size != segments.size || keys.isNotEmpty() && keys.first() != turn.listKey) return false
                for (k in 0 until maxOf(1, keys.size)) {
                    checkActive()
                    if (row.segments.getOrNull(next++) != turn.id) return false
                    val ordinal = ordinals.getOrDefault(turn.id, 0)
                    val key = TimelineAnchor(index.conversation.value, row.run, turn.id, ordinal).listKey
                    if (k == 0 && (ordinal != turn.segmentIndex || key != turn.listKey) ||
                        keys.isNotEmpty() && (segments[k] != ordinal || keys[k] != key)) return false
                    ordinals[turn.id] = ordinal + 1
                }
            }
            return next == row.segments.size
        }
    }
}
