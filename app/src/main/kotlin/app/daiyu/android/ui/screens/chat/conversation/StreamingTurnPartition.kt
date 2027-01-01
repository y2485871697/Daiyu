package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineRows
import java.util.IdentityHashMap

/** A cut in an already validated publication. No messages, tool blocks or row lists survive
 * in this descriptor. A physical row is not a logical occurrence or a rendered turn. */
internal class StreamingTurnPartition private constructor(
    private val owner: WorkStepOwnerUi,
    private val liveIndex: Int,
    private val physicalStart: Int,
    private val logicalStart: Int,
    private val firstKey: String,
    val hasRunTools: Boolean,
) {
    /** Synchronous only. Never publish a subList that pins the previous live suffix. */
    class Prefix internal constructor(val physicalStart: Int, val logicalStart: Int,
        private val previous: List<ChatTurnUi>, val size: Int, private val owner: WorkStepOwnerUi) {
        fun join(tail: List<ChatTurnUi>): List<ChatTurnUi> = StreamingTurns.join(previous, size, tail, owner)
    }

    // Host proves this is the unique replacement of the previous physical window, and
    // the supplied turns are still the ones committed for that window and its dependencies.
    fun prefixFrom(old: StreamingTurnPartition, previous: List<ChatTurnUi>): Prefix? {
        if (owner != old.owner || liveIndex != old.liveIndex || physicalStart != old.physicalStart ||
            logicalStart != old.logicalStart || firstKey != old.firstKey) return null
        // A run starts a fresh owner, so its first visible key cannot have joined the
        // preceding turn. Within the prefix, adjacent assistant segments may have joined.
        val start = previous.indexOfLast { it.listKey == firstKey }
        if (start <= 0) return null
        return Prefix(physicalStart, logicalStart, previous, start, owner)
    }

    companion object {
        fun from(publication: ChatTurnMapper.Publication, active: Message): StreamingTurnPartition? {
            if (active.role != Message.ASSISTANT_ROLE || active.status != RunStatus.RUNNING) return null
            val keys = publication.rowKeys ?: return null
            val rows = publication.messages
            val history = publication.history
            val fixed = (history as? ChatTimelineRows.StreamHistory)?.prefix
            val physical: Int
            val live: Int
            val logical: Int
            if (fixed != null) {
                // The host carried this cut only across an immutable same-slot
                // replacement. Still require this exact live object on this pass.
                physical = fixed.physicalSize
                live = fixed.liveIndex
                if (rows.getOrNull(live) !== active) return null
                logical = fixed.logicalSize
            } else {
                // The initial full publication can seed the very first overlay.
                physical = rows.indexOfFirst { it.runId == active.runId }
                if (physical <= 0) return null
                var slot = -1
                for (index in rows.indices) {
                    val row = rows[index]
                    if (row.conversationId != active.conversationId) return null
                    if (index >= physical) {
                        if (row.runId != active.runId) return null
                        if (row.id == active.id) {
                            if (slot >= 0 || row !== active) return null
                            slot = index
                        }
                    }
                    if (row !== active && row.status == RunStatus.RUNNING) return null
                }
                if (slot < 0) return null
                live = slot
                logical = history.indexOfFirst { it.runId == active.runId }
            }
            if (logical <= 0 || logical >= history.size) return null
            val first = history[logical]
            if (first.role != Message.USER_ROLE && first.role != Message.ASSISTANT_ROLE) return null
            // A later terminal_read may settle a command in an earlier run. Also, the
            // full mapper's identity index is last-wins even across owners. Check both
            // sides on each admission, including the snapshot that seeded the prefix.
            // The same-window path must never re-use a projected terminal label,
            // live receipt or clock. Check both the expanded run (including other
            // segments of this reply) and the raw owner used by control projection.
            var hasRunTools = active.historySegments.isNotEmpty() && active.blocks.any { it is MessageBlock.Tool }
            var tools: IdentityHashMap<MessageBlock.Tool, Boolean>? = null
            for (index in logical until history.size) {
                val row = history[index]
                if (row.runId != active.runId) return null
                for (block in row.blocks) if (block is MessageBlock.Tool) {
                    hasRunTools = true
                    if (block.invocation.name == "terminal_read") return null
                    if (fixed != null) {
                        if (block in fixed.tools) return null
                    } else {
                        val seen = tools ?: IdentityHashMap<MessageBlock.Tool, Boolean>().also { tools = it }
                        seen[block] = true
                    }
                }
            }
            val tailTools = tools
            if (tailTools != null) for (index in 0 until logical) {
                for (block in history[index].blocks) if (block is MessageBlock.Tool && tailTools.containsKey(block)) return null
            }
            return StreamingTurnPartition(WorkStepOwnerUi(active.conversationId.value, active.runId.value, active.id.value),
                live, physical, logical, keys[logical].listKey, hasRunTools)
        }
    }
}

/** A receipt for one successfully installed, immutable physical window. Never store
 * messages, rows, controller state or capabilities in it. Reference arguments are
 * opaque identity witnesses only; collecting a witness is a miss, not absence. */
internal class MappingInputs(
    val partition: StreamingTurnPartition, val window: Any,
    private val data: Long, private val editor: Long, private val zone: java.time.ZoneId?,
    loaded: Any, receipts: Any?, media: Any?, identities: Any, questions: Any,
    timeline: Any, messages: List<Message>, private val unfiltered: Boolean,
) {
    private class Identity(value: Any?) {
        private object Absent
        private val reference = java.lang.ref.WeakReference(value ?: Absent)
        fun same(other: Identity) = reference.get()?.let { it === other.reference.get() } == true
    }
    private val key = Identity(loaded)
    private val snapshot = Identity(receipts)
    private val videos = Identity(media)
    private val replies = Identity(identities)
    private val cards = Identity(questions)
    private val events = Identity(timeline)
    private val physical = Identity(messages)

    // A replacement can reuse the prefix only. Its host checks reconnect
    // positions and workflow boundaries; it always maps the current run.
    fun matches(previous: MappingInputs) = unfiltered && previous.unfiltered &&
        data == previous.data && editor == previous.editor &&
        zone == previous.zone && key.same(previous.key) && snapshot.same(previous.snapshot) &&
        videos.same(previous.videos) && replies.same(previous.replies) && cards.same(previous.cards)

    // More restrictive than prefix admission. A different tool execution can
    // have the very same durable read key. Only a tool-free current run makes
    // committedReader and live controller callbacks irrelevant: all earlier
    // rows are separated by run, so neither can resolve their active owner.
    fun unchangedRun(previous: MappedRun, turns: List<ChatTurnUi>): List<ChatTurnUi>? {
        val old = previous.inputs
        if (window !== old.window || previous.published.get() !== turns || !physical.same(old.physical) ||
            partition.hasRunTools || old.partition.hasRunTools || !events.same(old.events) || !matches(old)) return null
        return if (partition.prefixFrom(old.partition, turns) != null) turns else null
    }
}

internal class MappedRun(val inputs: MappingInputs, turns: List<ChatTurnUi>) {
    val published = java.lang.ref.WeakReference(turns)
}
