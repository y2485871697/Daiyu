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

// Materialize only a final slice. Use the original source window for every cut:
// omissions and surrogate boundaries can change display length, never the cursor.
private fun ReconnectContent.slice(from: Int, until: Int?): ReconnectContent {
    fun part(window: app.daiyu.android.MarkdownSourceWindow) = if (from == 0 && until == null) window
        else window.copy(start = window.start + from, end = if (until == null) window.end else window.start + until)
    return when (val value = item) {
        is MessageContentUi.Text -> {
            val window = part(checkNotNull(value.markdownWindow))
            val text = window.displaySource()
            if (window === value.markdownWindow && text === value.text) this
            else copy(item = value.copy(text = text, markdownWindow = window))
        }
        is MessageContentUi.Reasoning -> {
            if (from == 0 && until == null) return this
            val window = part(checkNotNull(value.markdownWindow))
            copy(item = value.copy(reported = value.reported.copy(text = window.displaySource()), markdownWindow = window))
        }
        else -> this // An indivisible one-unit tool or media slot.
    }
}

/** Out-of-range coordinates are deliberately not consumed: the list renders their fallback. */
internal fun reconnectParts(turn: ChatTurnUi.Assistant, events: List<ChatTimelineEntry.Reconnect>): ReconnectParts {
    val parts = mutableListOf<ReconnectPart>()
    val tail = partitionReconnect(turn, events, parts) ?: return ReconnectParts(emptyList(), emptySet())
    parts.add(tail)
    val placed = hashSetOf<String>()
    for (part in parts) for (line in part.after) placed.add(line.id)
    return ReconnectParts(parts, placed)
}

/** A restore/background snapshot needs the live suffix, not the historical cards or receipts. */
internal fun reconnectTailPart(turn: ChatTurnUi.Assistant, events: List<ChatTimelineEntry.Reconnect>): ReconnectPart? =
    partitionReconnect(turn, events, history = null)

// The same rule is used by full rendering and by the publication worker.
// The boundary belongs to the previous source; only the first can own zero.
private fun ReconnectSourceUi.cuts(events: List<ChatTimelineEntry.Reconnect>): List<ChatTimelineEntry.Reconnect> {
    val end = start + content.sumOf { it.units() }
    return events.filter {
        it.anchor.conversationId == owner.conversationId && it.anchor.runId == owner.runId &&
            it.anchor.messageId == owner.messageId && it.position?.offset?.let { offset ->
                offset <= end && (offset > start || start == 0L && offset == 0L)
            } == true
    }
}

/** Resolve against ALL turns before slicing. Give a slot only its own events,
 * in original order. Never split text, build a workflow or retain a second
 * Markdown projection just to route a notice. Null keeps the original row. */
internal fun archiveTurnTimeline(turns: List<ChatTurnUi>, timeline: List<ChatTimelineEntry>,
    checkActive: () -> Unit): Map<String, List<ChatTimelineEntry>>? {
    val ids = HashSet<String>()
    for (entry in timeline) {
        checkActive()
        if (!ids.add(entry.id)) return null
        if (entry is ChatTimelineEntry.Reconnect && entry.status != "succeeded" &&
            entry.status != "failed" && entry.status != "stopped") return null
    }
    val owner = HashMap<String, String>()
    val events = timeline.filterIsInstance<ChatTimelineEntry.Reconnect>()
    if (events.isNotEmpty()) {
        // A positioned reconnect can land on a different occurrence from its
        // anchor. Preserve first-claim semantics, including hidden dividers.
        reconnectPartsForTurns(turns, events) { turn, available ->
            checkActive()
            val cuts = if (available.isEmpty()) emptyList() else turn.reconnectSource?.cuts(available).orEmpty()
            for (entry in cuts) owner[entry.id] = turn.listKey
            ReconnectParts(emptyList(), cuts.mapTo(HashSet()) { it.id })
        }
    }
    if (owner.size < timeline.size) {
        val after = reconnectFallbackEntriesForTurns(turns, timeline, owner.keys)
        for ((key, entries) in after) for (entry in entries) {
            checkActive()
            if (owner.put(entry.id, key) != null) return null
        }
    }
    if (owner.size != timeline.size) return null
    return timeline.groupBy { owner.getValue(it.id) }
}

private fun partitionReconnect(turn: ChatTurnUi.Assistant, events: List<ChatTimelineEntry.Reconnect>,
    history: MutableList<ReconnectPart>?): ReconnectPart? {
    if (events.isEmpty()) return null
    val source = turn.reconnectSource ?: return null
    val cuts = source.cuts(events)
    if (cuts.isEmpty()) return null
    // Classify before cutting: freezing a slice cannot turn an answer into process narration.
    val streamRunning = turn.status == RunStatus.RUNNING
    val running = turn.workProcess?.running ?: streamRunning
    val roles = source.content.assistantContentRoles(running)
    // A detached reader walks the original coordinates to the last cut, but never
    // needs cards or Markdown windows for the skipped items. Even on a full split,
    // keep just the current item when several cuts land in the same document.
    var materializedIndex = -1
    var materialized: ReconnectContent? = null
    fun at(index: Int): ReconnectContent {
        if (index == materializedIndex) return checkNotNull(materialized)
        val item = source.content[index]
        val windowed = when (item) {
            is MessageContentUi.Text -> {
                val window = (item.markdownWindow ?: app.daiyu.android.MarkdownSourceWindow(item.text, 0, item.text.length))
                    .copy(streaming = false)
                item.copy(markdownWindow = window)
            }
            is MessageContentUi.Reasoning -> {
                // Raw offsets may span hidden text or a window starting mid-document.
                // Keep this same coordinate system for eligibility, walking and slicing.
                val window = item.markdownWindow?.copy(streaming = streamRunning)
                    ?: app.daiyu.android.MarkdownSourceWindow(item.reported.text, 0, item.reported.text.length, streamRunning)
                item.copy(markdownWindow = window)
            }
            else -> item
        }
        return ReconnectContent(windowed, roles[index]).also {
            materializedIndex = index
            materialized = it
        }
    }

    fun part(index: Int, content: List<ReconnectContent>, lines: List<ChatTimelineEntry.Reconnect>): ReconnectPart {
        val live = lines.isEmpty()
        val displayed = if (live) content else content.map { tagged ->
            val item = tagged.item
            if (item is MessageContentUi.Reasoning && item.reported.activeSinceNanos != null)
                tagged.copy(item = item.copy(reported = item.reported.copy(activeSinceNanos = null))) else tagged
        }
        val items = displayed.map { it.item }
        val template = if (live) turn.workProcess else turn.workProcess?.copy(summary = "已完成", controlActivity = null)
        val workflow = orderedWorkflowContent(items, displayed.map { it.role }, template, running = live && running)
        val reasoning = items.mapNotNull { (it as? MessageContentUi.Reasoning)?.reported }
        return ReconnectPart(turn.copy(
            listKey = "${turn.listKey}:reconnect-part:$index", finalText = "", finalContent = emptyList(), leadingContent = emptyList(), content = items,
            status = if (live) turn.status else RunStatus.COMPLETED,
            sourceListKeys = turn.sourceListKeys.ifEmpty { listOf(turn.listKey) },
            workProcess = workflow.work, reportedReasoning = reasoning,
            error = turn.error.takeIf { live }, isStreaming = live && turn.isStreaming,
            reconnectSource = null,
        ), lines, workflow)
    }

    // Advance in original UTF-16 units, including zero-length items at the cut.
    // A null output skips old content without ever materializing the skipped strings.
    var headIndex = 0
    var withinItem = 0
    var consumed = source.start
    fun advanceTo(offset: Long, output: MutableList<ReconnectContent>?) {
        while (headIndex < source.content.size) {
            val remaining = source.content[headIndex].units() - withinItem
            if (consumed + remaining <= offset) {
                output?.add(at(headIndex).slice(withinItem, null))
                headIndex++
                withinItem = 0
                consumed += remaining
            } else {
                val count = (offset - consumed).toInt()
                if (count > 0) {
                    output?.add(at(headIndex).slice(withinItem, withinItem + count))
                    withinItem += count
                    consumed = offset
                }
                break
            }
        }
    }
    val tailIndex = if (history == null) {
        // Equal positions share a divider. Keep the same key as a full split, even
        // for non-monotonic arrivals or a last cut exactly at the end of the reply.
        val offsets = cuts.mapTo(hashSetOf()) { it.position!!.offset }
        advanceTo(offsets.max(), null)
        offsets.size
    } else {
        val ordered = cuts.sortedWith(compareBy({ it.position!!.offset }, { it.created }, { it.id }))
        for ((offset, lines) in ordered.groupBy { it.position!!.offset }) {
            val head = mutableListOf<ReconnectContent>()
            advanceTo(offset, head)
            history.add(part(history.size, head, lines))
        }
        history.size
    }
    // Even an empty live tail owns control state and the original reply's bottom actions.
    val tail = ArrayList<ReconnectContent>(source.content.size - headIndex)
    while (headIndex < source.content.size) {
        tail.add(at(headIndex++).slice(withinItem, null))
        withinItem = 0
    }
    return part(tailIndex, tail, emptyList())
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

/** Only the mounted stream has a proven cut between runs. Archive rows, previews
 * and ordinary publications keep the whole-window placement rules below. */
internal class TimelinePlacement private constructor(
    val parts: Map<String, ReconnectParts>,
    val after: Map<String, List<ChatTimelineEntry>>,
) {
    // Consumers only look up a measured row. Do not flatten the earlier map on
    // each token. An empty list on a present key is a value, not a missing key.
    class Lookup<T : Any>(private val earlier: Map<String, T>?, private val current: Map<String, T>) {
        operator fun get(key: String): T? = current[key] ?: earlier?.get(key)
    }

    class Split(val earlier: TimelinePlacement, val current: List<ChatTimelineEntry>) {
        val reconnects = current.filterIsInstance<ChatTimelineEntry.Reconnect>()
    }

    companion object {
        val Empty = TimelinePlacement(emptyMap(), emptyMap())

        // A footer with no reconnect events depends only on the exact list key
        // and its ordered aliases. Never use this key for position/owner cuts.
        fun footerKeys(rows: List<ChatTurnUi>) = rows.map { row ->
            row.listKey to (row as? ChatTurnUi.Assistant)?.sourceListKeys.orEmpty()
        }

        // List keys, joined aliases and reconnect fallback owners all include
        // conversation and run. The only global coupling is a consumed event id:
        // even an unrelated footer with that id must observe the same suppression.
        fun split(stream: StreamingTurns, timeline: List<ChatTimelineEntry>): Split? {
            val owner = stream.runOwner
            val (current, earlier) = timeline.partition { entry ->
                entry.anchor.conversationId == owner.conversationId && entry.anchor.runId == owner.runId
            }
            if (current.isNotEmpty() && earlier.isNotEmpty()) {
                val ids = current.mapTo(hashSetOf()) { it.id }
                if (earlier.any { it.id in ids }) return null
            }
            val fixed = project(stream.earlierRows, earlier, earlier.filterIsInstance<ChatTimelineEntry.Reconnect>())
            return Split(fixed, current)
        }

        fun project(rows: List<ChatTurnUi>, timeline: List<ChatTimelineEntry>,
            reconnects: List<ChatTimelineEntry.Reconnect>, projection: ReconnectProjection? = null): TimelinePlacement {
            if (timeline.isEmpty()) return Empty
            val parts = if (reconnects.isEmpty()) emptyMap() else
                (projection ?: ReconnectProjection()).project(rows, reconnects)
            val placed = if (parts.isEmpty()) emptySet() else parts.values.flatMapTo(hashSetOf()) { it.placedIds }
            val after = if (timeline.all { it.id in placed }) emptyMap() else
                reconnectFallbackEntriesForTurns(rows, timeline, placed)
            return TimelinePlacement(parts, after)
        }
    }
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
