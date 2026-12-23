package app.daiyu.android.timeline

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.MessageDisplaySegment
import app.daiyu.android.storage.MessageDisplayWindow

/** Two flat parts, never a subList of the old window. Only the new publication
 * can see its suffix. Occurrence counts, supplements and timestamp fallback all
 * use (conversation, run, message); no such key can occur in both parts. */
internal open class RunSections<T>(private val earlier: List<T>, val current: List<T>) :
    AbstractList<T>(), RandomAccess {
    override val size = earlier.size + current.size
    override fun get(index: Int): T = if (index < earlier.size) earlier[index] else current[index - earlier.size]
}

/** Owned exclusively by the fixed part of a streaming window. This is a physical
 * order proof, NOT permission to reuse mapped turns, receipts or an active run.
 * Only an exact replacement in the same slot may carry it to the next publication. */
internal class TimelinePrefix private constructor(val rows: ChatTimelineRows, val liveIndex: Int) {
    val physicalSize get() = rows.messages.size
    val logicalSize get() = rows.history.size
    val tools: Set<MessageBlock.Tool> by lazy(LazyThreadSafetyMode.NONE) {
        val identities = java.util.IdentityHashMap<MessageBlock.Tool, Boolean>()
        for (row in rows.history) for (block in row.blocks) if (block is MessageBlock.Tool) identities[block] = true
        identities.keys
    }

    // IO receives just an immutable set of scalar keys. Keep at most one suffix
    // shape, with no reference from the combined set back to this prefix.
    private var suffixKeys: Set<String>? = null
    private var combined: Set<String>? = null
    fun anchors(suffix: Set<String>): Set<String> {
        combined?.takeIf { suffixKeys == suffix }?.let { return it }
        val keys = rows.anchorKeys() + suffix
        suffixKeys = suffix
        combined = keys
        return keys
    }

    // Every stopped physical owner is in rows. Only the identical immutable
    // timeline can reuse this projection; a new read (including changed reconnect
    // notices) must be applied even when the set of anchor keys is unchanged.
    private class StopProjection(input: List<ChatTimelineEntry>, output: List<ChatTimelineEntry>) {
        val source = java.lang.ref.WeakReference(input)
        val visible = java.lang.ref.WeakReference(output)
        var mapping: Mapping? = null
    }
    private var stops: StopProjection? = null
    fun withStoppedRuns(timeline: List<ChatTimelineEntry>): List<ChatTimelineEntry> {
        val previous = stops
        if (previous != null && previous.source.get() === timeline) previous.visible.get()?.let { return it }
        return rows.withStoppedRuns(timeline).also { stops = StopProjection(timeline, it) }
    }

    // Derived from the *visible* entries, including the stopped-owner rewrite.
    // No messages, earlier window, compression summaries or live notices here.
    // Keep the full reconnect order for deciding whether a run cut is valid.
    class Mapping(visible: List<ChatTimelineEntry>) {
        val boundaries = workflowBoundaries(visible)
        val reconnects = visible.filterIsInstance<ChatTimelineEntry.Reconnect>()
        private class Run(val conversation: String, val id: String, val entries: List<ChatTimelineEntry.Reconnect>)
        private var run: Run? = null

        fun forRun(live: Message): List<ChatTimelineEntry.Reconnect> {
            if (reconnects.isEmpty()) return reconnects
            val conversation = live.conversationId.value
            val id = live.runId.value
            run?.takeIf { it.conversation == conversation && it.id == id }?.let { return it.entries }
            val entries = reconnects.filter { it.anchor.conversationId == conversation && it.anchor.runId == id }
            run = Run(conversation, id, entries)
            return entries
        }
    }

    fun mappingFor(visible: List<ChatTimelineEntry>): Mapping? {
        val projection = stops?.takeIf { it.visible.get() === visible } ?: return null
        return projection.mapping ?: Mapping(visible).also { projection.mapping = it }
    }

    companion object {
        fun from(messages: List<Message>, live: Message): TimelinePrefix? {
            if (live.role != Message.ASSISTANT_ROLE || live.status != RunStatus.RUNNING) return null
            var start = -1
            var slot = -1
            for (index in messages.indices) {
                val row = messages[index]
                if (row.conversationId != live.conversationId) return null
                if (row.runId == live.runId) {
                    if (start < 0) start = index
                    // Stopped footers must all be in the earlier part, or use the full path.
                    if (row.status == RunStatus.STOPPED) return null
                    if (row.id == live.id) {
                        if (slot >= 0 || row !== live) return null
                        slot = index
                    }
                } else if (start >= 0) return null
                if (row !== live && row.status == RunStatus.RUNNING) return null
            }
            if (start <= 0 || slot < 0) return null
            return TimelinePrefix(ChatTimelineRows(List(start) { messages[it] }), slot)
        }
    }
}

/** A synchronous publication. A frozen, disjoint earlier run range can lend
 * its validated expansion and scalar order, never its predecessor's live row. */
internal class ChatTimelineRows(val messages: List<Message>, val prefix: TimelinePrefix? = null) {
    class StreamHistory(val prefix: TimelinePrefix, current: List<Message>) :
        RunSections<Message>(prefix.rows.history, current)

    private val suffix = prefix?.let { ChatTimelineRows(messages.subList(it.physicalSize, messages.size)) }
    val hasSegments: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        if (prefix == null) messages.any { it.historySegments.isNotEmpty() }
        else prefix.rows.hasSegments || checkNotNull(suffix).hasSegments
    }
    private val stoppedOwners = if (prefix != null) emptySet<Int>() else messages.indices.filterTo(hashSetOf()) {
        messages[it].role == Message.ASSISTANT_ROLE && messages[it].status == RunStatus.STOPPED
    }
    private val sources by lazy(LazyThreadSafetyMode.NONE) {
        if (stoppedOwners.isEmpty()) null else MessageHistory.expandWithSources(messages)
    }
    val history: List<Message> by lazy(LazyThreadSafetyMode.NONE) {
        if (prefix != null) StreamHistory(prefix, checkNotNull(suffix).history)
        else sources?.map { it.message } ?: MessageHistory.expand(messages)
    }

    open class RowKey(val segment: Int, val listKey: String)
    private val ordered = lazy<List<RowKey>>(LazyThreadSafetyMode.NONE) {
        if (prefix != null) RunSections(prefix.rows.orderedKeys(), checkNotNull(suffix).orderedKeys())
        else buildList<RowKey>(history.size) {
            TimelineAnchor.forEachExpandedKey(history) { segment, key -> add(RowKey(segment, key)) }
        }
    }
    private fun orderedKeys(): List<RowKey> = ordered.value
    val preparedKeys: List<RowKey>? get() = if (prefix != null || ordered.isInitialized()) ordered.value else null
    private val anchors by lazy(LazyThreadSafetyMode.NONE) {
        if (prefix != null) prefix.anchors(checkNotNull(suffix).anchorKeys())
        else ordered.value.mapTo(hashSetOf()) { it.listKey }
    }
    fun anchorKeys(): Set<String> = anchors

    fun withStoppedRuns(timeline: List<ChatTimelineEntry>): List<ChatTimelineEntry> {
        if (prefix != null) return prefix.withStoppedRuns(timeline)
        val expanded = sources ?: return timeline.withoutStops()
        val keys = ordered.value
        return timeline.withStoppedOwners(stoppedOwners, keys,
            sourceAt = { expanded[it].sourcePhysicalIndex },
            anchorAt = { index ->
                val message = history[index]
                TimelineAnchor(message.conversationId.value, message.runId.value, message.id.value, keys[index].segment)
            }, createdAt = { messages[it].createdAt })
    }
}

/** Inert window only. Keep the exact physical row and optional segment for each
 * logical occurrence, so a standalone supplement cannot acquire a second turn. */
internal class DisplayTimelineRows(val window: MessageDisplayWindow) {
    class Entry(val sourcePhysicalIndex: Int, val part: MessageDisplaySegment?, segment: Int, key: String) :
        ChatTimelineRows.RowKey(segment, key)

    val ordered: List<Entry> by lazy(LazyThreadSafetyMode.NONE) {
        val supplements = buildSet {
            for ((_, row) in window.rows) for (part in row.segments) if (part.role == Message.USER_ROLE)
                add(Triple(row.conversationId, row.runId, part.messageId))
        }
        val counts = hashMapOf<Triple<String, String, String>, Int>()
        val result = ArrayList<Entry>(window.rows.size)
        window.rows.forEachIndexed { index, (_, row) ->
            fun appendPart(part: MessageDisplaySegment?) {
                val id = part?.messageId ?: row.id
                val owner = Triple(row.conversationId.value, row.runId.value, id.value)
                val segment = counts[owner] ?: 0
                counts[owner] = segment + 1
                result.add(Entry(index, part, segment, app.daiyu.android.references.MessageQuote.turnKey(
                    owner.first, owner.second, owner.third, segment)))
            }
            if (row.segments.isNotEmpty()) {
                for (part in row.segments) appendPart(part)
            } else if (Triple(row.conversationId, row.runId, row.id) !in supplements) appendPart(null)
        }
        result
    }
    private val anchors by lazy(LazyThreadSafetyMode.NONE) { ordered.mapTo(hashSetOf()) { it.listKey } }
    fun anchorKeys(): Set<String> = anchors

    // Query the same logical owners as anchorKeys, including a user supplement whose
    // physical row is absent. Never parse a list key or infer ownership from row order.
    fun archiveMessageIds(): Set<String> = ordered.mapTo(hashSetOf()) { entry ->
        (entry.part?.messageId ?: window.rows[entry.sourcePhysicalIndex].second.id).value
    }

    fun withStoppedRuns(timeline: List<ChatTimelineEntry>): List<ChatTimelineEntry> {
        val stopped = window.rows.indices.filterTo(hashSetOf()) {
            val row = window.rows[it].second
            row.role == Message.ASSISTANT_ROLE && row.status == RunStatus.STOPPED
        }
        if (stopped.isEmpty()) return timeline.withoutStops()
        val entries = ordered
        return timeline.withStoppedOwners(stopped, entries,
            sourceAt = { entries[it].sourcePhysicalIndex },
            anchorAt = { index ->
                val entry = entries[index]
                val row = window.rows[entry.sourcePhysicalIndex].second
                TimelineAnchor(row.conversationId.value, row.runId.value, (entry.part?.messageId ?: row.id).value,
                    entry.segment)
            }, createdAt = { window.rows[it].second.createdAt })
    }
}

private fun List<ChatTimelineEntry>.withoutStops(): List<ChatTimelineEntry> =
    if (none { it is ChatTimelineEntry.Stopped }) this else filterNot { it is ChatTimelineEntry.Stopped }

/** Only the final occurrence of a stopped physical owner gets a footer. Never
 * discard a positioned reconnect cut or persist a derived display flag. */
private inline fun List<ChatTimelineEntry>.withStoppedOwners(
    stoppedOwners: Set<Int>, keys: List<ChatTimelineRows.RowKey>, sourceAt: (Int) -> Int,
    anchorAt: (Int) -> TimelineAnchor, createdAt: (Int) -> Long?,
): List<ChatTimelineEntry> {
    val ownerByAnchor = hashMapOf<String, Int>()
    val lastByOwner = hashMapOf<Int, Int>()
    for (index in keys.indices) {
        val owner = sourceAt(index)
        if (owner in stoppedOwners) {
            ownerByAnchor[keys[index].listKey] = owner
            lastByOwner[owner] = index
        }
    }
    val result = ArrayList<ChatTimelineEntry>(size + stoppedOwners.size)
    for (entry in this) {
        when {
            entry is ChatTimelineEntry.Stopped -> continue
            entry is ChatTimelineEntry.Reconnect && (entry.status == "running" || entry.status == "stopped") &&
                ownerByAnchor[entry.anchor.listKey] in stoppedOwners -> {
                if (entry.position != null) result.add(entry.copy(status = "stopped", noticeVisible = false))
            }
            else -> result.add(entry)
        }
    }
    for (owner in stoppedOwners) {
        val index = lastByOwner[owner] ?: continue
        result.add(ChatTimelineEntry.Stopped("stopped:${keys[index].listKey}", anchorAt(index), createdAt(owner) ?: 0L))
    }
    return result
}

internal fun withStoppedRuns(messages: List<Message>, timeline: List<ChatTimelineEntry>): List<ChatTimelineEntry> =
    ChatTimelineRows(messages).withStoppedRuns(timeline)

internal fun displayTimelineAnchors(window: MessageDisplayWindow): Set<String> = DisplayTimelineRows(window).anchorKeys()

internal fun withStoppedDisplayRows(window: MessageDisplayWindow, timeline: List<ChatTimelineEntry>): List<ChatTimelineEntry> =
    DisplayTimelineRows(window).withStoppedRuns(timeline)
