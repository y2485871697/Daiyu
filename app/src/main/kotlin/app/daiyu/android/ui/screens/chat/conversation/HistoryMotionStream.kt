package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import kotlinx.coroutines.flow.collect

/** Main only. The list lends the dispatcher a motion predicate, not a message cache.
 * Only the detached cursor observes the new tail. The foreground projection must
 * still come from the normal, authoritative refresh, not from BackgroundTail. */
internal class HistoryMotionStream(val conversation: String, val editor: Long,
    private val bind: (HistoryMotionStream, Boolean) -> Unit,
) {
    private var reading: Reading? = null
    internal class Reading(val tail: ChatTurnUi.Assistant, val moving: () -> Boolean) {
        val mapper by lazy(LazyThreadSafetyMode.NONE) { ChatTurnMapper.BackgroundTail() }
        var accepted: Message? = null
        var latest by ReplayFrameProbe.tag(ReplayFrameProbe.Source.STREAM, mutableStateOf<ChatTurnUi.Assistant?>(null, referentialEqualityPolicy()))
    }
    fun start(next: Reading) {
        if (reading === next) return
        reading?.let(::end)
        reading = next
        bind(this, true)
    }
    fun end(prior: Reading) {
        if (reading !== prior) return
        reading = null
        bind(this, false)
        // Do not rewind the detached cursor to the old foreground snapshot in
        // the gap before the posted refresh. The slot dies with this exact tail.
    }
    fun reset() {
        reading?.let { it.accepted = null; it.latest = null }
    }
    fun offer(owner: String, generation: Long, shown: ChatTurnUi?, before: Message, next: Message): Boolean {
        val slot = reading ?: return false
        if (owner != conversation || generation != editor || shown !== slot.tail ||
            slot.tail.status != RunStatus.RUNNING || slot.tail.stopRequested || slot.tail.workflowPrefixSealed ||
            slot.tail.ownerMessageId != next.id.value || next.conversationId.value != conversation ||
            slot.tail.reconnectSource != null || slot.tail.cleanupUnconfirmed ||
            !slot.moving() || !historyTailProgress(slot.accepted ?: before, next)) return false
        // Only a previously accepted background mapping can lend its immutable prefix.
        // The foreground tail is an identity guard, not a background predecessor.
        val accepted = slot.accepted
        val previous = slot.latest
        val delta = if (accepted != null && previous != null) appendCheckedThought(accepted, next, previous) else null
        val projected = delta ?: slot.mapper.project(next) ?: return false
        if (projected.id != slot.tail.id || projected.segmentIndex != slot.tail.segmentIndex ||
            projected.listKey != slot.tail.listKey || projected.ownerMessageId != slot.tail.ownerMessageId ||
            projected.actionKey != slot.tail.actionKey || projected.sourceListKeys != slot.tail.sourceListKeys ||
            projected.sourceSegmentIndices != slot.tail.sourceSegmentIndices ||
            projected.status != RunStatus.RUNNING || projected.stopRequested || projected.workflowPrefixSealed) return false
        slot.accepted = next
        slot.latest = projected
        return true
    }
}

// A pure thought delta has exactly three display aliases. Reuse the immutable
// prefix, including tool headers and preceding rich text. Never chain projections:
// the new lists own their references. A joined segment may have a rebased offset;
// replace only the text, never copy a physical offset into the displayed workflow.
internal fun continuedThought(before: Message, next: Message, prior: ChatTurnUi.Assistant): ChatTurnUi.Assistant? {
    if (next.historySegments.lastOrNull()?.reportedReasoning?.lastOrNull()?.activeSinceNanos == null ||
        !historyTailProgress(before, next)) return null
    return appendCheckedThought(before, next, prior)
}

// Both callers already verified the full physical prefix, clock and ownership.
private fun appendCheckedThought(before: Message, next: Message, prior: ChatTurnUi.Assistant): ChatTurnUi.Assistant? {
    val a = before.historySegments.lastOrNull()?.reportedReasoning?.lastOrNull() ?: return null
    val b = next.historySegments.lastOrNull()?.reportedReasoning?.lastOrNull() ?: return null
    if (b.text.length <= a.text.length ||
        !prior.isStreaming || prior.ownerMessageId != before.id.value || prior.status != RunStatus.RUNNING ||
        prior.stopRequested || prior.workflowPrefixSealed || prior.cleanupUnconfirmed || prior.reconnectSource != null) return null
    val work = prior.workProcess ?: return null
    val end = work.segments.lastOrNull() ?: return null
    val shown = prior.reportedReasoning.lastOrNull() ?: return null
    if (shown.copy(blockOffset = a.blockOffset) != a || end.reasoning != shown || !work.running ||
        end.steps.isNotEmpty() || end.reasoningWindow != null || work.controlActivity != null) return null
    val appended = shown.copy(text = b.text)
    val content = if (prior.content.isEmpty()) prior.content else {
        val last = prior.content.lastOrNull() as? MessageContentUi.Reasoning ?: return null
        if (last.reported != shown || last.markdownWindow != null) return null
        prior.content.withLast(last.copy(reported = appended))
    }
    return prior.copy(content = content, reportedReasoning = prior.reportedReasoning.withLast(appended),
        workProcess = work.copy(segments = work.segments.withLast(end.copy(reasoning = appended))))
}

private fun <T> List<T>.withLast(item: T): List<T> = List(size) { if (it == lastIndex) item else this[it] }

// Check the physical owner AND the projection consumed by MessageHistory.expand.
// RunnerHistorySegments mirrors text into its last segment. Requiring equality
// of the whole segment list would miss normal production appends. Compare each
// packet with the last accepted one so even an unpublished correction flushes.
internal fun historyTailProgress(before: Message, next: Message): Boolean {
    if (before.status != RunStatus.RUNNING || next.status != RunStatus.RUNNING ||
        before.id != next.id || before.runId != next.runId || before.conversationId != next.conversationId ||
        before.role != Message.ASSISTANT_ROLE || next.role != before.role || before.error != next.error ||
        before.createdAt != next.createdAt || before.protocolItems != next.protocolItems ||
        before.reportedReasoning != next.reportedReasoning ||
        before.historySegments.size != next.historySegments.size) return false
    if (before.historySegments.isEmpty()) return appendsText(before.blocks, next.blocks)
    val last = before.historySegments.lastIndex
    for (i in 0 until last) if (before.historySegments[i] != next.historySegments[i]) return false
    val a = before.historySegments[last]
    val b = next.historySegments[last]
    if (a.messageId != before.id || b.messageId != a.messageId || a.role != before.role || b.role != a.role ||
        a.createdAt != b.createdAt || a.protocolItems != b.protocolItems) return false
    // RunnerHistorySegments keeps public thought deltas only in the segment,
    // never in the physical message's body. A new step, final, correction,
    // moved block boundary or clock transition must still reach the page.
    if (a.reportedReasoning != b.reportedReasoning) {
        val old = a.reportedReasoning
        val now = b.reportedReasoning
        if (old.isEmpty() || old.size != now.size || before.blocks != next.blocks || a.blocks != b.blocks) return false
        for (i in 0 until old.lastIndex) if (old[i] != now[i]) return false
        val prior = old.last()
        val tail = now.last()
        return prior.blockOffset == a.blocks.size && tail.blockOffset == prior.blockOffset &&
            prior.itemId == tail.itemId && prior.activeSinceNanos != null &&
            prior.activeSinceNanos == tail.activeSinceNanos && prior.elapsedMillis == tail.elapsedMillis &&
            prior.text.isNotBlank() && tail.text.length > prior.text.length && tail.text.startsWith(prior.text)
    }
    return appendsText(before.blocks, next.blocks) && a.blocks.lastOrNull() == before.blocks.last() &&
        b.blocks.lastOrNull() == next.blocks.last() && appendsText(a.blocks, b.blocks)
}

private fun appendsText(before: List<MessageBlock>, next: List<MessageBlock>): Boolean {
    val tail = next.lastOrNull() as? MessageBlock.Text ?: return false
    // A new block can change the workflow boundary or start a new Markdown leaf.
    if (tail.text.isEmpty() || next.size != before.size) return false
    for (i in 0 until next.lastIndex) if (before[i] != next[i]) return false
    val prior = before.last() as? MessageBlock.Text ?: return false
    return tail.itemId == prior.itemId && tail.text.length > prior.text.length && tail.text.startsWith(prior.text)
}

internal val LocalHistoryMotionStream = compositionLocalOf<HistoryMotionStream?> { null }

@Composable
internal fun rememberHistoryReading(tail: ChatTurnUi.Assistant, moving: () -> Boolean): HistoryMotionStream.Reading? {
    val stream = LocalHistoryMotionStream.current ?: return null
    val eligible by rememberUpdatedState(moving)
    val slot = remember(stream, ReplySnapshotKey(tail)) { HistoryMotionStream.Reading(tail) { eligible() } }
    LaunchedEffect(stream, slot) {
        try {
            snapshotFlow { slot.moving() }.collect { if (it) stream.start(slot) else stream.end(slot) }
        } finally { stream.end(slot) }
    }
    return slot
}
