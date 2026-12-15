package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.TimelineAnchor

/** Ordered display evidence, never a replacement for a persisted message. */
data class ReconnectSourceUi(val owner: TimelineAnchor, val start: Long, val content: List<MessageContentUi>)

internal data class ReconnectPart(val turn: ChatTurnUi.Assistant, val after: List<ChatTimelineEntry.Reconnect>,
    val workflow: AssistantWorkflowContent)

private data class ReconnectContent(val item: MessageContentUi, val role: AssistantContentRole)
internal data class ReconnectParts(val parts: List<ReconnectPart>, val placedIds: Set<String>)

private fun MessageContentUi.units(): Long = when (this) {
    is MessageContentUi.Text -> (markdownWindow?.let { it.end - it.start } ?: text.length).toLong()
    is MessageContentUi.Reasoning -> (markdownWindow?.let { it.end - it.start } ?: reported.text.length).toLong()
    else -> 1L
}

/** Out-of-range coordinates are deliberately not consumed: the list renders their fallback. */
internal fun reconnectParts(turn: ChatTurnUi.Assistant, events: List<ChatTimelineEntry.Reconnect>): ReconnectParts {
    if (events.isEmpty()) return ReconnectParts(emptyList(), emptySet())
    val source = turn.reconnectSource ?: return ReconnectParts(emptyList(), emptySet())
    val end = source.start + source.content.sumOf { it.units() }
    val cuts = events.filter {
        it.anchor.conversationId == source.owner.conversationId && it.anchor.runId == source.owner.runId &&
            it.anchor.messageId == source.owner.messageId && it.position?.offset?.let { offset ->
                offset <= end && (offset > source.start || source.start == 0L && offset == 0L)
            } == true
    }.sortedWith(compareBy({ it.position!!.offset }, { it.created }, { it.id }))
    if (cuts.isEmpty()) return ReconnectParts(emptyList(), emptySet())
    // Classify before cutting: freezing a slice cannot turn an answer into process narration.
    val streamRunning = turn.status == RunStatus.RUNNING
    val running = turn.workProcess?.running ?: streamRunning
    val roles = source.content.assistantContentRoles(running)
    val pending = source.content.mapIndexed { index, item ->
        val windowed = when (item) {
            is MessageContentUi.Text -> {
                val window = (item.markdownWindow ?: app.daiyu.android.MarkdownSourceWindow(item.text, 0, item.text.length))
                    .copy(streaming = false)
                item.copy(text = window.displaySource(), markdownWindow = window)
            }
            is MessageContentUi.Reasoning -> item.copy(markdownWindow = app.daiyu.android.MarkdownSourceWindow(item.reported.text, 0, item.reported.text.length, streamRunning))
            else -> item
        }
        ReconnectContent(windowed, roles[index])
    }.toMutableList()
    var headIndex = 0
    var consumed = source.start
    val parts = mutableListOf<Pair<List<ReconnectContent>, List<ChatTimelineEntry.Reconnect>>>()
    for ((offset, lines) in cuts.groupBy { it.position!!.offset }) {
        val head = mutableListOf<ReconnectContent>()
        while (headIndex < pending.size) {
            val tagged = pending[headIndex]
            val item = tagged.item
            val length = item.units()
            if (consumed + length <= offset) {
                head += tagged
                headIndex++
                consumed += length
            } else {
                val count = (offset - consumed).coerceAtLeast(0L).toInt()
                // Keep the exact persisted UTF-16 window; the mapped parser owns indivisible glyphs.
                val safe = count
                if (safe > 0) {
                    when (item) {
                        is MessageContentUi.Text -> {
                            val window = checkNotNull(item.markdownWindow)
                            val before = window.copy(end = window.start + safe)
                            val after = window.copy(start = window.start + safe)
                            head += tagged.copy(item = item.copy(text = before.displaySource(), markdownWindow = before))
                            pending[headIndex] = tagged.copy(item = item.copy(text = after.displaySource(), markdownWindow = after))
                        }
                        is MessageContentUi.Reasoning -> {
                            val window = checkNotNull(item.markdownWindow)
                            val before = window.copy(end = window.start + safe)
                            val after = window.copy(start = window.start + safe)
                            head += tagged.copy(item = item.copy(reported = item.reported.copy(text = before.displaySource(), activeSinceNanos = null), markdownWindow = before))
                            pending[headIndex] = tagged.copy(item = item.copy(reported = item.reported.copy(text = after.displaySource()), markdownWindow = after))
                        }
                        else -> Unit
                    }
                    consumed += safe
                }
                break
            }
        }
        parts += head to lines
    }
    // Even an empty live tail owns control state and the original reply's bottom actions.
    parts += pending.subList(headIndex, pending.size).toList() to emptyList()
    return ReconnectParts(parts.mapIndexed { index, (content, lines) ->
        val live = index == parts.lastIndex
        val displayed = content.map { tagged ->
            val item = tagged.item
            if (!live && item is MessageContentUi.Reasoning)
                tagged.copy(item = item.copy(reported = item.reported.copy(activeSinceNanos = null))) else tagged
        }
        val items = displayed.map { it.item }
        val template = if (live) turn.workProcess else turn.workProcess?.copy(summary = "已完成", controlActivity = null)
        val workflow = orderedWorkflowContent(items, displayed.map { it.role }, template, running = live && running)
        val work = workflow.work
        val reasoning = displayed.map { it.item }.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported }
        ReconnectPart(turn.copy(
            listKey = "${turn.listKey}:reconnect-part:$index", finalText = "", finalContent = emptyList(), leadingContent = emptyList(), content = items,
            status = if (live) turn.status else RunStatus.COMPLETED,
            sourceListKeys = turn.sourceListKeys.ifEmpty { listOf(turn.listKey) },
            workProcess = work, reportedReasoning = reasoning,
            error = turn.error.takeIf { live }, isStreaming = live && turn.isStreaming,
            reconnectSource = null,
        ), lines, workflow)
    }, cuts.mapTo(hashSetOf()) { it.id })
}

private fun TimelineAnchor.reconnectOwnerKey(): Triple<String, String, String> =
    Triple(conversationId, runId, messageId)

/** Only keep the last projection's candidate rows. A preceding slice can claim an event,
 * so compare the actual remaining cuts, not just the owner's list key or number of events. */
internal class ReconnectProjection {
    private class Entry(val turn: ChatTurnUi.Assistant, val cuts: List<ChatTimelineEntry.Reconnect>, val result: ReconnectParts)
    private var previous: Map<String, Entry> = emptyMap()

    fun project(turns: List<ChatTurnUi>, events: List<ChatTimelineEntry.Reconnect>): Map<String, ReconnectParts> {
        val next = mutableMapOf<String, Entry>()
        val result = reconnectPartsForTurns(turns, events) { turn, available ->
            if (available.isEmpty()) return@reconnectPartsForTurns emptyParts
            val entry = previous[turn.listKey]?.takeIf { it.turn === turn && it.cuts == available }
                ?: Entry(turn, available, reconnectParts(turn, available))
            next[turn.listKey] = entry
            entry.result
        }
        previous = next
        return result
    }

    private val emptyParts = ReconnectParts(emptyList(), emptySet())
}

internal fun reconnectPartsForTurns(
    turns: List<ChatTurnUi>, events: List<ChatTimelineEntry.Reconnect>,
    split: (ChatTurnUi.Assistant, List<ChatTimelineEntry.Reconnect>) -> ReconnectParts = ::reconnectParts,
): Map<String, ReconnectParts> {
    val eventsByOwner = events.groupBy { it.anchor.reconnectOwnerKey() }
    val placed = hashSetOf<String>()
    val result = LinkedHashMap<String, ReconnectParts>(turns.size)
    for (row in turns) {
        val turn = row as? ChatTurnUi.Assistant ?: continue
        val candidates = turn.reconnectSource?.owner?.let { eventsByOwner[it.reconnectOwnerKey()] }.orEmpty()
        val available = if (placed.isEmpty()) candidates else candidates.filterNot { it.id in placed }
        val parts = split(turn, available)
        placed += parts.placedIds
        result[turn.listKey] = parts
    }
    return result
}

internal fun compressionNoticesForTurns(turns: List<ChatTurnUi>,
    activities: List<app.daiyu.android.timeline.CompressionActivity>, timeline: List<ChatTimelineEntry>,
): Map<String?, List<app.daiyu.android.timeline.CompressionActivity>> {
    val byAnchor = app.daiyu.android.timeline.compressionActivitiesByAnchor(activities, timeline)
    // A long running reply consumes drags inside its own viewport. A separate lazy
    // footer would stand still until that viewport hands the gesture to the list.
    // Only use this fallback for live notices, never for persisted receipts.
    val liveTailKey = presentationReply(turns)?.takeIf { it.status == RunStatus.RUNNING }?.listKey
    return buildMap<String?, MutableList<app.daiyu.android.timeline.CompressionActivity>> {
        for ((sourceKey, notices) in byAnchor) {
            val rowKey = sourceKey?.let { key -> turns.lastOrNull { it.matchesKey(key) }?.listKey }
                ?: liveTailKey
            getOrPut(rowKey) { ArrayList() }.addAll(notices)
        }
    }
}

internal fun reconnectFallbackEntriesForTurns(turns: List<ChatTurnUi>, timeline: List<ChatTimelineEntry>,
    placedIds: Set<String>): Map<String, List<ChatTimelineEntry>> {
    val rowsBySourceKey = hashMapOf<String, MutableList<Int>>()
    val rowsByListKey = hashMapOf<String, MutableList<Int>>()
    val lastListKeyByOwner = hashMapOf<Triple<String, String, String>, String>()
    val after = arrayOfNulls<MutableList<ChatTimelineEntry>>(turns.size)
    for ((index, turn) in turns.withIndex()) {
        rowsByListKey.getOrPut(turn.listKey) { ArrayList() }.add(index)
        val assistant = turn as? ChatTurnUi.Assistant
        val sourceKeys = assistant?.sourceListKeys?.takeIf { it.isNotEmpty() } ?: listOf(turn.listKey)
        for (sourceKey in sourceKeys.toSet()) rowsBySourceKey.getOrPut(sourceKey) { ArrayList() }.add(index)
        assistant?.reconnectSource?.owner?.let { lastListKeyByOwner[it.reconnectOwnerKey()] = turn.listKey }
    }
    for (entry in timeline) {
        if (entry.id in placedIds) continue
        val rows = rowsBySourceKey[entry.anchor.listKey]
            ?: if (entry is ChatTimelineEntry.Reconnect && entry.position != null) {
                lastListKeyByOwner[entry.anchor.reconnectOwnerKey()]?.let { rowsByListKey[it] }
            } else null
        if (rows != null) for (index in rows) {
            val entries = after[index] ?: ArrayList<ChatTimelineEntry>().also { after[index] = it }
            entries.add(entry)
        }
    }
    val result = LinkedHashMap<String, List<ChatTimelineEntry>>(turns.size)
    for ((index, turn) in turns.withIndex()) result[turn.listKey] = after[index].orEmpty()
    return result
}

internal fun reconnectFallbackEntries(turn: ChatTurnUi, timeline: List<ChatTimelineEntry>, placedIds: Set<String>,
    turns: List<ChatTurnUi> = listOf(turn)): List<ChatTimelineEntry> {
    fun keys(row: ChatTurnUi) = (row as? ChatTurnUi.Assistant)?.sourceListKeys?.takeIf { it.isNotEmpty() } ?: listOf(row.listKey)
    fun sameOwner(row: ChatTurnUi, entry: ChatTimelineEntry): Boolean {
        val owner = (row as? ChatTurnUi.Assistant)?.reconnectSource?.owner ?: return false
        return owner.conversationId == entry.anchor.conversationId && owner.runId == entry.anchor.runId &&
            owner.messageId == entry.anchor.messageId
    }
    return timeline.filter { entry ->
        entry.id !in placedIds && (entry.anchor.listKey in keys(turn) ||
            entry is ChatTimelineEntry.Reconnect && entry.position != null &&
                turns.none { entry.anchor.listKey in keys(it) } &&
                turns.lastOrNull { sameOwner(it, entry) }?.listKey == turn.listKey)
    }
}
