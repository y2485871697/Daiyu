package app.daiyu.android.domain

/** One cumulative protocol snapshot per session; later partial blocks remain a raw-free tail. */
internal class RunnerHistorySegments(private val initial: Message, private val nanoTime: () -> Long = System::nanoTime) {
    private var sealed = initial.historySegments.toList()
    // The physical message keeps its original time. Only the first materialized
    // reply after accepted input starts a new clock; subsequent snapshots, forks
    // and context compactions must not stamp it again.
    private var replyTime = sealed.lastOrNull { it.role == Message.ASSISTANT_ROLE }?.createdAt ?: initial.createdAt
    private var awaitingReply = sealed.lastOrNull()?.role == Message.USER_ROLE

    private fun replyStartedAt(): Long? {
        if (awaitingReply) {
            awaitingReply = false
            val latest = sealed.asReversed().takeWhile { it.role == Message.USER_ROLE }.mapNotNull { it.createdAt }.maxOrNull()
            if (latest != null) replyTime = maxOf(System.currentTimeMillis(), latest, replyTime ?: 0L)
        }
        return replyTime
    }
    private var blockStart = if (sealed.isEmpty()) 0 else initial.blocks.size
    private var protocol = if (sealed.isEmpty()) initial.protocolItems.toList() else emptyList()
    private var protocolBlockEnd = initial.blocks.size
    private var protocolReasoning = emptySet<String>()
    private val reasoning = linkedMapOf<String, ReportedReasoning>()

    // A new item always freezes the previous timer. Fork length and clock ownership
    // together, so a rejected transport batch cannot spend its parent's budget/time.
    private var reasoningChars = 0L
    private var ticking: String? = null

    private fun freezeCurrent(now: Long) {
        val key = ticking ?: return
        reasoning[key] = reasoning.getValue(key).frozen(now)
        ticking = null
    }

    // Both absent is the first chunk. A previous request may still own a
    // longer segment under the same id; in that case append independently.
    fun sameReasoningBase(itemId: String, previous: String?): Boolean = reasoning[itemId]?.text === previous

    fun acceptReasoning(itemId: String, text: String, final: Boolean, blockOffset: Int? = null, replace: Boolean = final) {
        val previous = reasoning[itemId]
        val nextText = if (replace) text else previous?.text.orEmpty() + text
        ReportedReasoning(itemId, nextText)
        check(reasoning.size < 1024 || itemId in reasoning)
        val retainedChars = reasoningChars - (previous?.text?.length ?: 0)
        check(retainedChars + nextText.length <= 2_000_000)
        val now = nanoTime()
        val next = ReportedReasoning(itemId, nextText,
            elapsedMillis = previous?.elapsedMillis ?: if (final) null else 0L,
            activeSinceNanos = previous?.activeSinceNanos ?: if (final) null else now,
            blockOffset = if (previous == null) blockOffset else previous.blockOffset)
        val accepted = if (final) next.frozen(now) else next
        if (ticking != itemId) freezeCurrent(now)
        reasoning[itemId] = accepted
        reasoningChars = retainedChars + nextText.length
        ticking = if (accepted.activeSinceNanos != null) itemId else null
    }

    fun finishReasoning() = freezeCurrent(nanoTime())

    /** A rejected transport batch must not mutate the accepted timers or their anchors. */
    fun fork(): RunnerHistorySegments = RunnerHistorySegments(initial, nanoTime).also {
        it.sealed = sealed
        it.replyTime = replyTime
        it.awaitingReply = awaitingReply
        it.blockStart = blockStart
        it.protocol = protocol
        it.protocolBlockEnd = protocolBlockEnd
        it.protocolReasoning = protocolReasoning
        it.reasoning.putAll(reasoning)
        it.reasoningChars = reasoningChars
        it.ticking = ticking
    }

    /** Keep public reasoning segments while dropping only unconfirmed call blocks.
     * Do not seal body history here: the next cumulative protocol snapshot owns that prefix. */
    fun continueRequest(message: Message, discarded: Set<ToolCallId>, retainedProtocol: List<String>, retainedBlockEnd: Int): Message {
        finishReasoning()
        fun keep(block: MessageBlock) = block !is MessageBlock.Tool || block.invocation.id !in discarded
        // All anchors refer to the same original block coordinates. Build the
        // rank vector only for removals, never on a normal streaming checkpoint.
        val retained = retainedOffsets(message.blocks, discarded.isNotEmpty(), ::keep)
        fun offset(old: Int): Int {
            require(old >= 0)
            val boundary = minOf(old, message.blocks.size)
            return retained?.get(boundary) ?: boundary
        }
        reasoning.replaceAll { _, value -> value.copy(blockOffset = value.blockOffset?.let(::offset)) }
        blockStart = offset(blockStart)
        protocolBlockEnd = offset(retainedBlockEnd)
        protocol = retainedProtocol.toList()
        protocolReasoning = reasoning.filterValues { (it.blockOffset ?: blockStart) < protocolBlockEnd }.keys.toSet()
        return project(message.copy(blocks = message.blocks.filter(::keep), protocolItems = retainedProtocol))
    }

    fun replaceSessionProtocol(message: Message, items: List<String>) {
        protocol = items.toList()
        protocolBlockEnd = message.blocks.size
        protocolReasoning = reasoning.keys.toSet()
    }
    fun project(message: Message): Message = message.copy(historySegments = sealed + active(message, false))

    fun sealSession(message: Message, users: List<Message>): Message {
        finishReasoning()
        val segments = users.map { user ->
            require(user.role == Message.USER_ROLE && user.status == RunStatus.COMPLETED && user.error == null &&
                user.conversationId == message.conversationId && user.runId == message.runId &&
                user.id != message.id && user.historySegments.isEmpty())
            MessageHistorySegment(user.id, Message.USER_ROLE, user.blocks.toList(), user.protocolItems.toList(),
                createdAt = user.createdAt)
        }
        sealed = sealed + active(message, true) + segments
        if (users.isNotEmpty()) awaitingReply = true
        blockStart = message.blocks.size
        protocolBlockEnd = blockStart
        protocol = emptyList()
        protocolReasoning = emptySet()
        reasoning.clear()
        reasoningChars = 0L
        return project(message)
    }
    private inline fun retainedOffsets(blocks: List<MessageBlock>, filtering: Boolean,
        keep: (MessageBlock) -> Boolean): IntArray? {
        if (!filtering) return null
        val ranks = IntArray(blocks.size + 1)
        for (index in blocks.indices) ranks[index + 1] = ranks[index] + if (keep(blocks[index])) 1 else 0
        return ranks
    }

    private fun active(message: Message, reportedToolsOnly: Boolean): List<MessageHistorySegment> {
        val assigned = if (protocol.isEmpty() || reasoning.isEmpty()) null else mutableSetOf<String>()
        fun segment(start: Int, end: Int, items: List<String>, last: Boolean): MessageHistorySegment? {
            val blocks = message.blocks.subList(start, end)
            // A result means reported, not confirmed: UNKNOWN reports must survive too.
            fun keep(block: MessageBlock) = !reportedToolsOnly || block !is MessageBlock.Tool || block.result != null
            val retained = retainedOffsets(blocks, reportedToolsOnly && reasoning.isNotEmpty(), ::keep)
            val reported: List<ReportedReasoning> = if (reasoning.isEmpty()) emptyList() else buildList {
                for (value in reasoning.values) {
                    val offset = value.blockOffset
                    val belongs = if (offset == null) start == blockStart
                        else offset >= start && (offset < end || offset == end && (last || value.itemId in protocolReasoning))
                    if (!belongs || assigned?.add(value.itemId) == false) continue
                    val local = offset?.let { retained?.get(it - start) ?: (it - start) }
                    add(if (local == offset) value else value.copy(blockOffset = local))
                }
            }
            val kept = if (reportedToolsOnly) blocks.filter(::keep) else blocks.toList()
            if (kept.isEmpty() && items.isEmpty() && reported.isEmpty()) return null
            // Interrupted batches cannot replay protocol calls whose tools were never executed.
            val safeItems = if (reportedToolsOnly && blocks.any { it is MessageBlock.Tool && it.result == null }) emptyList() else items
            return MessageHistorySegment(message.id, Message.ASSISTANT_ROLE, kept, safeItems.toList(),
                createdAt = replyStartedAt(), reportedReasoning = reported)
        }
        check(reasoning.values.all { it.blockOffset == null || it.blockOffset in blockStart..message.blocks.size })
        if (protocol.isEmpty()) return listOfNotNull(segment(blockStart, message.blocks.size, emptyList(), true))
        check(protocolBlockEnd in blockStart..message.blocks.size)
        return listOfNotNull(segment(blockStart, protocolBlockEnd, protocol, false),
            segment(protocolBlockEnd, message.blocks.size, emptyList(), true))
    }
}
