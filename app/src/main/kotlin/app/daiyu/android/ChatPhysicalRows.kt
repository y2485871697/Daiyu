package app.daiyu.android

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.question.ASK_USER_TOOL_NAME
import app.daiyu.android.domain.runtime.ReplyAdmissionGate
import app.daiyu.android.timeline.ChatTimelineRows
import app.daiyu.android.timeline.RunSections
import app.daiyu.android.timeline.TimelinePrefix
import app.daiyu.android.ui.RetainedToolOutcomes

/** Lookup inputs only. In particular a suspended identity read must not keep the
 * published messages (including their protocol and tool results) alive. */
internal class ChatPhysicalOwners(rows: List<Pair<Long, Message>>) {
    data class Reply(val conversation: ConversationId, val run: RunId, val message: MessageId)

    val media: List<MessageId>
    val orderedReplies: List<Reply>
    val replies: Set<Reply>

    // Only a unique RUNNING -> RUNNING replacement shares this index. Group by
    // the physical conversation even for a mixed window. These are candidates,
    // never a read token, a visible segment or proof that the page is readable.
    private val completed = HashMap<ConversationId, MutableSet<Pair<String, String>>>()

    fun completedIn(conversation: ConversationId): Set<Pair<String, String>> =
        completed[conversation].orEmpty()

    init {
        val ids = ArrayList<MessageId>(rows.size)
        val ordered = ArrayList<Reply>()
        for ((_, message) in rows) {
            ids.add(message.id)
            if (message.role == Message.ASSISTANT_ROLE) {
                ordered.add(Reply(message.conversationId, message.runId, message.id))
                if (message.status == RunStatus.COMPLETED) {
                    completed.getOrPut(message.conversationId) { linkedSetOf() }
                        .add(message.id.value to message.runId.value)
                }
            }
        }
        media = ids
        orderedReplies = ordered
        replies = ordered.toCollection(linkedSetOf())
    }
}

/** Owned by a proven same-slot window, never by the receipt reader. These are
 * inputs only: no dispositions, question evidence, live state or permissions. */
internal class StreamingRunInputs(val timeline: TimelinePrefix) {
    // Source extraction is per physical owner, in order. Hand IO only the two
    // flat lists of sources, not a view back into this window or its messages.
    private val earlierSources by lazy(LazyThreadSafetyMode.NONE) {
        RetainedToolOutcomes.sources(timeline.rows.messages)
    }

    fun withEarlierSources(current: List<RetainedToolOutcomes.Source>): List<RetainedToolOutcomes.Source> = when {
        earlierSources.isEmpty() -> current
        current.isEmpty() -> earlierSources
        else -> RunSections(earlierSources, current)
    }

    // Questions use validated logical occurrences, not database slots. A row
    // that had no evidence on a previous pass must still be considered now.
    private val earlierQuestions by lazy(LazyThreadSafetyMode.NONE) {
        timeline.rows.history.filter { row ->
            row.role == Message.ASSISTANT_ROLE && row.blocks.any {
                it is MessageBlock.Tool && it.invocation.name == ASK_USER_TOOL_NAME
            }
        }
    }

    fun questionRows(history: List<Message>): List<Message> {
        if (history !is ChatTimelineRows.StreamHistory || history.prefix !== timeline) return history
        return if (earlierQuestions.isEmpty()) history.current else RunSections(earlierQuestions, history.current)
    }
}

/** One *physical* replacement, not a cut in logical history. A supplement can
 * follow the assistant, so the replaceable slot need not be the last row.
 * The fixed part owns its own flat array, excluding the entire old live pair.
 * No subList, previous window, UI projection or receipt survives via this slot. */
internal class StreamingMessageRows private constructor(
    private val fixed: List<Pair<Long, Message>>,
    private val slot: Int,
    private val live: Pair<Long, Message>,
) : AbstractList<Pair<Long, Message>>(), RandomAccess {
    override val size get() = fixed.size + 1
    override fun get(index: Int): Pair<Long, Message> = when {
        index == slot -> live
        index < slot -> fixed[index]
        else -> fixed[index - 1]
    }

    // The private constructor reuses fixed only on a unique same-owner replacement.
    fun sharesSlot(previous: List<Pair<Long, Message>>) = previous is StreamingMessageRows &&
        previous.fixed === fixed && previous.slot == slot

    fun containsLive(message: Message) = live.second === message

    // Only the live triple is known to be unique. A negative source comparison
    // for that triple is conclusive; all other targets still need the full window.
    // Never memoize the gate's verdict, even for a repeat draw of the same revision.
    fun matchesLive(target: ReplyAdmissionGate.Target): Boolean? {
        val row = live.second
        if (target.conversation != row.conversationId || target.run != row.runId || target.message != row.id) return null
        return target.matches(row)
    }

    val messages: List<Message> = object : AbstractList<Message>(), RandomAccess {
        override val size get() = this@StreamingMessageRows.size
        override fun get(index: Int) = this@StreamingMessageRows[index].second
    }

    companion object {
        // Ambiguous or non-live inputs go through the ordinary overlay. In particular
        // never replace just one of several matches, or transfer a role change.
        fun replace(rows: List<Pair<Long, Message>>, active: Message): StreamingMessageRows? {
            if (active.role != Message.ASSISTANT_ROLE || active.status != RunStatus.RUNNING) return null
            fun matches(row: Message) = row.conversationId == active.conversationId &&
                row.runId == active.runId && row.id == active.id
            if (rows is StreamingMessageRows && matches(rows.live.second)) {
                if (rows.live.second === active) return rows
                return StreamingMessageRows(rows.fixed, rows.slot, rows.live.first to active)
            }
            var slot = -1
            for (index in rows.indices) {
                val row = rows[index].second
                if (!matches(row)) continue
                if (slot >= 0 || row.role != Message.ASSISTANT_ROLE || row.status != RunStatus.RUNNING ||
                    row === active) return null
                slot = index
            }
            if (slot < 0) return null
            val fixed = List(rows.size - 1) { index -> rows[if (index < slot) index else index + 1] }
            return StreamingMessageRows(fixed, slot, rows[slot].first to active)
        }
    }
}
