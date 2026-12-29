package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.ChatTimelineEntry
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
        // A few turns can already hold many workflow cards. A short, plain
        // exchange still uses one item; never split a single displayed reply.
        private fun candidate(row: IndexedChatHistory.Content): Boolean = row.turns.size >= 8 ||
            row.turns.size > 1 && (row.timeline.isNotEmpty() || row.turns.any { turn ->
                turn is ChatTurnUi.Assistant && (turn.workProcess != null || turn.content.any { it is MessageContentUi.Tool })
            })

        fun prepare(index: ChatHistoryIndex, first: Int, rows: List<IndexedChatHistory.Content>,
            checkActive: () -> Unit): ArchiveTurnSlots? {
            if (rows.none(::candidate)) return null
            val starts = IntArray(rows.size + 1)
            val extraKeys = HashSet<String>()
            val timelines = HashMap<Int, Map<String, List<ChatTimelineEntry>>>()
            for (i in rows.indices) {
                checkActive()
                val row = index.rows[first + i]
                val content = rows[i]
                var split = eligible(index, row, content, checkActive)
                if (split && content.timeline.isNotEmpty()) {
                    val routed = archiveTurnTimeline(content.turns, content.timeline, checkActive)
                    if (routed == null) split = false else timelines[i] = routed
                }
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
                    if (size > 1) {
                        val turn = content.turns[j]
                        slices[from + j] = content.copy(turns = listOf(turn),
                            timeline = timelines[i]?.get(turn.listKey).orEmpty())
                    }
                }
            }
            return ArchiveTurnSlots(starts, owners, slices)
        }

        // A saved stop can retain an undispatched receipt. That is display evidence,
        // not an active dispatch or a confirmation that the tool ran.
        private fun WorkStepUi.savedUndispatchedStop() =
            state == WorkStepState.UNKNOWN && activity == ToolActivityUi.STOPPED ||
                state == WorkStepState.NOT_EXECUTED && activity == ToolActivityUi.NOT_EXECUTED

        private fun WorkStepUi.stillActive(stopped: Boolean) =
            (awaitingDispatch && !(stopped && savedUndispatchedStop())) || awaitingExecutionTarget ||
            waitStartedAtNanos != null || liveWaitElapsedMillis != null ||
            state == WorkStepState.PENDING || state == WorkStepState.AWAITING_EXIT || when (activity) {
                ToolActivityUi.SUCCESS, ToolActivityUi.OUTPUT_READ, ToolActivityUi.FAILED,
                ToolActivityUi.NOT_EXECUTED, ToolActivityUi.STOPPED, ToolActivityUi.INTERRUPTED,
                ToolActivityUi.UNKNOWN -> false
                else -> true
            }

        private fun MessageContentUi.liveSource(stopped: Boolean) = when (this) {
            is MessageContentUi.Reasoning -> reported.activeSinceNanos != null || markdownWindow?.streaming == true
            is MessageContentUi.Text -> markdownWindow?.streaming == true
            is MessageContentUi.Tool -> step.stillActive(stopped)
            else -> false
        }

        // Never infer success, strip a receipt or transfer an active wait.
        private fun ChatTurnUi.Assistant.inactiveTerminal(stopped: Boolean): Boolean =
            reportedReasoning.none { it.activeSinceNanos != null } &&
                content.none { it.liveSource(stopped) } && leadingContent.none { it.liveSource(stopped) } &&
                finalContent.none { it.liveSource(stopped) } &&
                reconnectSource?.content?.any { it.liveSource(stopped) } != true &&
                workProcess?.segments?.none { segment ->
                    segment.reasoning?.activeSinceNanos != null || segment.reasoningWindow?.streaming == true ||
                        segment.narrationWindow?.streaming == true || segment.steps.any { it.stillActive(stopped) }
                } != false

        private fun eligible(index: ChatHistoryIndex, row: ChatHistoryIndex.Row,
            content: IndexedChatHistory.Content, checkActive: () -> Unit): Boolean {
            val turns = content.turns
            if (turns.size < 2 || row.segments.size < turns.size || row.key != turns.first().listKey ||
                content.videos.isNotEmpty() || !candidate(content)) return false
            // The mapper projects the same physical status onto all assistant
            // occurrences. A failed reconnect may own the notice instead of error.
            val terminal = turns.firstNotNullOfOrNull { turn ->
                (turn as? ChatTurnUi.Assistant)?.status?.takeIf { it == RunStatus.FAILED || it == RunStatus.STOPPED }
            }
            if (terminal != null && row.role != Message.ASSISTANT_ROLE) return false
            val stopped = terminal == RunStatus.STOPPED
            if (stopped) {
                // withStoppedOwners supplies exactly one divider, at the last physical
                // occurrence (which can be the last source of an already joined reply).
                // Do not guess a position, or make another divider for a slice.
                val last = turns.last()
                val anchor = (last as? ChatTurnUi.Assistant)?.actionKey ?: last.listKey
                var found = false
                for (entry in content.timeline) {
                    checkActive()
                    if (entry is ChatTimelineEntry.Stopped) {
                        if (found || entry.anchor.listKey != anchor) return false
                        found = true
                    }
                }
                if (!found) return false
            }
            val ordinals = HashMap<String, Int>()
            var next = 0
            for (turn in turns) {
                checkActive()
                if (turn.ownerMessageId != row.id || turn.listKey.length !in 1..1024) return false
                val reply = turn as? ChatTurnUi.Assistant
                when (turn) {
                    is ChatTurnUi.User -> if (turn.status != RunStatus.COMPLETED || turn.pending || turn.editMedia != null || turn.draftMedia.isNotEmpty() ||
                        turn.content.any { it.isInlineMedia() }) return false
                    is ChatTurnUi.Assistant -> {
                        if (turn.stopRequested || turn.isStreaming || turn.cleanupUnconfirmed ||
                            turn.workProcess?.running == true || turn.workProcess?.controlActivity != null ||
                            turn.content.any { it.isInlineMedia() }) return false
                        if (terminal != null) {
                            if (turn.status != terminal || stopped && turn.error != null || !turn.inactiveTerminal(stopped)) return false
                        } else if (turn.status != RunStatus.COMPLETED || turn.error != null) return false
                    }
                }
                val source = reply?.reconnectSource
                if (source != null && (content.timeline.isEmpty() || source.owner.listKey != turn.listKey ||
                        source.start < 0 || source.content.any { it.isInlineMedia() })) return false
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
