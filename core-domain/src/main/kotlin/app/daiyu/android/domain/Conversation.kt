package app.daiyu.android.domain

enum class RunStatus { RUNNING, COMPLETED, STOPPED, FAILED, INTERRUPTED }
data class Conversation(val id: ConversationId, val title: String, val draft: String, val updatedAt: Long, val folder: String = "", val pinned: Boolean = false, val assistantId: String? = null, val workspaceBinding: String? = null, val sidebarDateMillis: Long = updatedAt)
data class ToolInvocation(val id: ToolCallId, val name: String, val arguments: String)
sealed interface MessageBlock {
    data class Text(val itemId: String, val text: String) : MessageBlock
    data class Tool(val invocation: ToolInvocation, val result: String? = null) : MessageBlock
    /** Stable asset reference only; original bytes remain in the message asset store. */
    data class Image(val reference: MessageImageReference) : MessageBlock
    data class Video(val url: String, val mime: String, val bytes: Long, val sha256: String,
        val durationMs: Long, val width: Int, val height: Int) : MessageBlock
}

/** Public text actually reported by a provider (summary or native thinking), not hidden reasoning.
 * Signatures/encrypted/redacted data belong only to authoritative protocolItems. */
data class ReportedReasoning(
    val itemId: String,
    val text: String,
    val elapsedMillis: Long? = null,
    /** Process-local monotonic anchor; codecs persist only the sampled elapsed duration. */
    val activeSinceNanos: Long? = null,
    /** Number of preceding body blocks in this history segment; null for legacy histories. */
    val blockOffset: Int? = null
) {
    init {
        require(itemId.isNotBlank() && itemId.length <= 512 && text.length <= 2_000_000)
        require(elapsedMillis == null || elapsedMillis >= 0)
        require(blockOffset == null || blockOffset >= 0)
        require(activeSinceNanos == null || elapsedMillis != null)
    }

    fun elapsedAt(nowNanos: Long = System.nanoTime()): Long? = elapsedMillis?.let { elapsed ->
        val active = activeSinceNanos?.let { ((nowNanos - it).coerceAtLeast(0) / 1_000_000) } ?: 0
        elapsed + active.coerceAtMost(Long.MAX_VALUE - elapsed)
    }

    fun frozen(nowNanos: Long = System.nanoTime()): ReportedReasoning =
        if (activeSinceNanos == null) this else copy(elapsedMillis = elapsedAt(nowNanos), activeSinceNanos = null)
}

/** One ordered item in an assistant owner's persisted history. */
data class MessageHistorySegment(
    val messageId: MessageId,
    val role: String,
    val blocks: List<MessageBlock>,
    val protocolItems: List<String> = emptyList(),
    /** Epoch milliseconds recorded when this message was accepted; null means unknown. */
    val createdAt: Long? = null,
    val reportedReasoning: List<ReportedReasoning> = emptyList()
) {
    init { require(createdAt == null || createdAt >= 0) }
}

data class Message(
    val id: MessageId,
    val conversationId: ConversationId,
    val runId: RunId,
    val role: String,
    val blocks: List<MessageBlock>,
    val status: RunStatus,
    val error: String? = null,
    val protocolItems: List<String> = emptyList(),
    val historySegments: List<MessageHistorySegment> = emptyList(),
    /** 消息接收时记录一次的 epoch 毫秒时间；旧数据时间未知时填 null，保留原始时间。 */
    val createdAt: Long? = null,
    /** Expanded-history display projection only. Durable owners keep this in historySegments;
     * model request encoders must never turn this into user/assistant body text. */
    val reportedReasoning: List<ReportedReasoning> = emptyList()
) {
    init { require(createdAt == null || createdAt >= 0) }

    companion object {
        const val ASSISTANT_ROLE = "assistant"
        const val USER_ROLE = "user"
    }
}

/** Checkpoints carry stable durations, never a process-local live clock. */
internal fun Message.frozenReasoning(nowNanos: Long = System.nanoTime()): Message {
    if (reportedReasoning.none { it.activeSinceNanos != null } &&
        historySegments.all { segment -> segment.reportedReasoning.none { it.activeSinceNanos != null } }) return this
    return copy(
        reportedReasoning = reportedReasoning.map { it.frozen(nowNanos) },
        historySegments = historySegments.map { segment ->
            if (segment.reportedReasoning.none { it.activeSinceNanos != null }) segment else
                segment.copy(reportedReasoning = segment.reportedReasoning.map { it.frozen(nowNanos) })
        }
    )
}

/** Expands persisted owner segments while retaining the original history order. */
object MessageHistory {
    /**
     * Expands every non-empty history owner in [history]. Empty histories are legacy data and
     * are returned unchanged. User segments may refer to standalone user rows by
     * conversation/run/id; when such a row is present it is validated and omitted from the
     * output because the segment supplies its position in the owner's authoritative order.
     */
    data class ExpandedEntry(val message: Message, val sourcePhysicalIndex: Int)

    fun expand(history: List<Message>): List<Message> =
        if (history.none { it.historySegments.isNotEmpty() }) {
            history.forEach(MessageImages::validate)
            history
        } else expandInto(history) { row, _ -> row }

    /** The source is the durable owner, never a duplicate standalone supplement. */
    fun expandWithSources(history: List<Message>): List<ExpandedEntry> = expandInto(history, ::ExpandedEntry)

    // The ordinary model path needs no per-row source wrappers or intermediate
    // segment lists. Keep exactly one expansion and validation implementation.
    private inline fun <T> expandInto(history: List<Message>, output: (Message, Int) -> T): List<T> {
        history.forEach(MessageImages::validate)
        if (history.none { it.historySegments.isNotEmpty() }) return history.mapIndexed { index, message -> output(message, index) }
        val supplements = validatedSupplements(history)

        val expanded = ArrayList<T>(history.size)
        history.forEachIndexed { source, row ->
            if (row.historySegments.isNotEmpty()) {
                row.historySegments.forEach { segment ->
                    expanded.add(output(row.copy(
                        id = segment.messageId,
                        role = segment.role,
                        blocks = segment.blocks,
                        protocolItems = segment.protocolItems,
                        reportedReasoning = segment.reportedReasoning,
                        historySegments = emptyList(),
                        // A supplement must never inherit its assistant owner's time.
                        createdAt = segment.createdAt ?: if (segment.role == Message.ASSISTANT_ROLE)
                            row.createdAt else supplements[Key(row.conversationId, row.runId, segment.messageId)]?.createdAt,
                        status = if (segment.role == Message.USER_ROLE) RunStatus.COMPLETED else row.status,
                        error = if (segment.role == Message.USER_ROLE) null else row.error
                    ), source))
                }
            } else if (supplements.isEmpty() || row.key() !in supplements) {
                expanded.add(output(row, source))
            }
        }
        return expanded
    }

    fun validate(history: List<Message>) {
        history.forEach(MessageImages::validate)
        validatedSupplements(history)
    }

    /** Both the durable and display readers accept legacy repeats of the owner
     * time. A distinct reply time needs a preceding dated supplement, and cannot
     * change while splitting one reply into protocol and partial segments. */
    class SegmentTimes(private val owner: Long?) {
        private var minimum = owner ?: 0L
        private var accepted: Long? = null
        private var start: Long? = null
        fun accept(role: String, time: Long?) {
            if (time == null) return
            if (role == Message.USER_ROLE) {
                minimum = maxOf(minimum, time)
                accepted = minimum
                start = null
            } else if (owner != null && time != owner) {
                val floor = requireNotNull(accepted) { "Assistant history time must match its owner before a supplement" }
                require(time >= floor && (start == null || start == time)) { "Invalid continuation time" }
                start = time
                minimum = time
            }
        }
    }

    fun validateOwner(owner: Message) {
        MessageImages.validate(owner)
        if (owner.historySegments.isEmpty()) return
        identity(owner.id.value); identity(owner.conversationId.value); identity(owner.runId.value)
        require(owner.role == Message.ASSISTANT_ROLE)
        var users: HashSet<MessageId>? = null
        val times = SegmentTimes(owner.createdAt)
        owner.historySegments.forEach { segment ->
            validateSegment(segment)
            times.accept(segment.role, segment.createdAt)
            if (segment.role == Message.ASSISTANT_ROLE) {
                require(segment.messageId == owner.id)
            } else {
                val ids = users ?: HashSet<MessageId>().also { users = it }
                require(segment.messageId != owner.id && ids.add(segment.messageId))
            }
        }
    }

    fun validateSegment(segment: MessageHistorySegment) {
        identity(segment.messageId.value)
        require(segment.role == Message.USER_ROLE || segment.role == Message.ASSISTANT_ROLE)
        MessageImages.validateSegment(segment)
        require(segment.reportedReasoning.isEmpty() || segment.role == Message.ASSISTANT_ROLE)
        val reports = segment.reportedReasoning
        require(reports.size <= 1024)
        if (reports.isNotEmpty()) {
            // Check every item, but avoid map + distinct + two more list walks.
            val ids = if (reports.size > 1) HashSet<String>(reports.size) else null
            var units = 0L
            reports.forEach { report ->
                require(ids == null || ids.add(report.itemId))
                units += report.text.length
                require(units <= 2_000_000)
                require(report.blockOffset == null || report.blockOffset <= segment.blocks.size)
            }
        }
        var calls: HashSet<ToolCallId>? = null
        segment.blocks.visitStructure(::identity, { id, name ->
            require(segment.role == Message.ASSISTANT_ROLE)
            identity(id.value); identity(name)
            val seen = calls ?: HashSet<ToolCallId>().also { calls = it }
            require(seen.add(id))
        }) { block ->
            if (block is MessageBlock.Video) require(segment.role == Message.USER_ROLE)
        }
    }

    private fun identity(value: String) { require(value.isNotBlank() && value.length <= 200) }

    // The map contains every embedded user identity, including absent standalone
    // rows (null). Its values supply only the validated fallback timestamp.
    private fun validatedSupplements(history: List<Message>): Map<Key, Message?> {
        if (history.none { it.historySegments.isNotEmpty() }) return emptyMap()
        // A single owner has no peer rows. validateOwner still checks user IDs,
        // segment times, block identities, media ownership and every nested row.
        if (history.size == 1) {
            validateOwner(history.single())
            return emptyMap()
        }
        // Missing and ambiguous are different. A third occurrence must not undo
        // the duplicate marker. Unrelated legacy duplicates are still legal.
        val physical = HashMap<Key, Message?>(history.size)
        history.forEach { row ->
            val key = row.key()
            physical[key] = if (key in physical) null else row
        }
        var supplements: HashMap<Key, Message?>? = null
        for (owner in history) {
            if (owner.historySegments.isEmpty()) continue
            validateOwner(owner)
            require(physical[owner.key()] != null) { "History owner identities must have exactly one row" }
            for (segment in owner.historySegments) {
                if (segment.role == Message.ASSISTANT_ROLE) {
                    require(segment.messageId == owner.id) { "Assistant history segment identity must match its owner" }
                    continue
                }
                require(segment.role == Message.USER_ROLE)
                val key = Key(owner.conversationId, owner.runId, segment.messageId)
                val pending = supplements ?: HashMap<Key, Message?>().also { supplements = it }
                require(key !in pending) { "User history segment identities must be unique" }
                val row = physical[key]
                require(row != null || key !in physical) {
                    "History supplement identity must have at most one standalone row"
                }
                pending[key] = row
                if (row == null) continue
                require(row.historySegments.isEmpty()) { "User history segment identity must not match an owner" }
                require(row.role == Message.USER_ROLE) { "History supplement row must be a plain user message" }
                require(row.status == RunStatus.COMPLETED && row.error == null) {
                    "History supplement row must be completed without an error"
                }
                require(row.blocks == segment.blocks && row.protocolItems == segment.protocolItems) {
                    "History supplement row does not match its history segment"
                }
                require(segment.createdAt == null || row.createdAt == null || segment.createdAt == row.createdAt) {
                    "History supplement time does not match its row"
                }
            }
        }
        return supplements ?: emptyMap()
    }

    private data class Key(val conversationId: ConversationId, val runId: RunId, val messageId: MessageId)

    private fun Message.key() = Key(conversationId, runId, id)
}
