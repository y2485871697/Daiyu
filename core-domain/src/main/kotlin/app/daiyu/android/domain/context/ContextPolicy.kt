package app.daiyu.android.domain.context

import app.daiyu.android.domain.*
import java.security.MessageDigest

/** A revision includes content and protocol, not just IDs: corrections invalidate summaries. */
object ContextRevision {
    /** Immutable, lossless leaf. Only the UTF-8 length prefix is derived on packing.
     * Every traversal emits the entire spelling anew; malformed input uses invoke()
     * and the original platform chunk/replacement rules. No row or digest cache. */
    abstract class PagedText(original: String) : () -> String {
        internal val utf8Bytes = wellFormedSize(original)
        abstract fun emitRevision(sink: PageSink)
    }

    /** One private scratch area per digest. A high surrogate at either the page or
     * encoder boundary must meet its actual low surrogate, never a replacement. */
    class PageSink internal constructor(private val hash: MessageDigest) {
        private val input = java.nio.CharBuffer.allocate(8192)
        private val chars = input.array()
        private val output = java.nio.ByteBuffer.allocate(3 * input.capacity())
        private val encoder = Charsets.UTF_8.newEncoder()
        private var used = 0
        private var written = 0L
        private var scratch = ByteArray(0)
        fun scratch(bytes: Int): ByteArray {
            require(bytes in 1..(320 * 1024))
            if (bytes > scratch.size) scratch = ByteArray(maxOf(bytes, (scratch.size * 2).coerceAtMost(320 * 1024)))
            return scratch
        }
        fun ascii(page: ByteArray, count: Int) {
            check(used == 0 && count in 0..page.size)
            hash.update(page, 0, count)
            written += count
        }
        fun put(c: Char) {
            if (used == chars.size) flush(false)
            chars[used++] = c
        }
        private fun flush(last: Boolean) {
            if (used == 0) return
            val keep = !last && chars[used - 1].isHighSurrogate()
            input.clear(); input.limit(if (keep) used - 1 else used)
            output.clear(); encoder.reset()
            check(encoder.encode(input, output, true).isUnderflow && !input.hasRemaining())
            check(encoder.flush(output).isUnderflow)
            hash.update(output.array(), 0, output.position())
            written += output.position()
            if (keep) chars[0] = chars[used - 1]
            used = if (keep) 1 else 0
        }
        internal fun update(text: PagedText) {
            written = 0L
            text.emitRevision(this)
            flush(true)
            check(written == text.utf8Bytes)
        }
    }

    fun digest(messages: List<Message>): String = digest(messages.asSequence())

    fun digest(messages: Sequence<Message>): String = digestRows(messages, null)

    /** Multiple historical checkpoints share a prefix. Stream each owner once where the
     * provider supports digest snapshots. A non-cloneable provider replays the same frozen rows. */
    fun prefixDigests(cuts: Set<Int>, rows: () -> Sequence<Message>): Map<Int, String> {
        val last = cuts.maxOrNull() ?: return emptyMap()
        require(cuts.all { it > 0 })
        val result = mutableMapOf<Int, String>()
        var count = 0
        result[last] = digestRows(rows().take(last)) { state ->
            count++
            if (count != last && count in cuts) {
                val copy = try { state.clone() as MessageDigest } catch (_: CloneNotSupportedException) { null }
                result[count] = copy?.hex() ?: digest(rows().take(count))
            }
        }
        check(count == last)
        return result
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun digestRows(messages: Sequence<Message>, afterRow: ((MessageDigest) -> Unit)?): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val lengthPrefix = java.nio.ByteBuffer.allocate(4)
        // Local to one revision: no content keyed cache or retained buffers between sends.
        var scratch: RevisionUtf8? = null
        fun field(value: String) {
            if (value.length < 1024) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                hash.update(lengthPrefix.putInt(0, bytes.size).array()); hash.update(bytes)
                return
            }
            val length = wellFormedSize(value)
            if (length < 0L) {
                // Preserve the platform's replacement bytes and legacy chunk boundaries.
                val bytes = legacyByteCount(value)
                require(bytes <= Int.MAX_VALUE)
                hash.update(lengthPrefix.putInt(0, bytes.toInt()).array())
                visitUtf8Chunks(value) { hash.update(it) }
                return
            }
            require(length <= Int.MAX_VALUE)
            hash.update(lengthPrefix.putInt(0, length.toInt()).array())
            val writer = scratch ?: RevisionUtf8().also { scratch = it }
            writer.update(hash, value, length.toInt())
        }
        var pages: PageSink? = null
        fun leaf(source: () -> String) {
            if (source !is PagedText || source.utf8Bytes !in 0L..Int.MAX_VALUE.toLong()) {
                field(source()); return
            }
            hash.update(lengthPrefix.putInt(0, source.utf8Bytes.toInt()).array())
            (pages ?: PageSink(hash).also { pages = it }).update(source)
        }
        fun protocol(values: List<String>) {
            field(values.size.toString())
            val cold = values as? HistoryLeafList<*>
            if (cold == null) { values.forEach(::field); return }
            for (i in values.indices) {
                val slot = cold.revisionLeaf(i)
                if (slot is PagedText) leaf(slot) else field(values[i])
            }
        }
        fun blocks(values: List<MessageBlock>) {
            field(values.size.toString())
            fun ordinary(b: MessageBlock) { when (b) {
                is MessageBlock.Text -> { field("text"); field(b.itemId); field(b.text) }
                is MessageBlock.Image -> {
                    val reference = b.reference
                    field("image-v1"); field(reference.owner.conversationId); field(reference.owner.messageId)
                    field(reference.id); field(reference.mime); field(reference.bytes.toString())
                    field(reference.sha256); field(reference.width.toString()); field(reference.height.toString())
                }
                is MessageBlock.Video -> {
                    field("video-v1"); field(b.url); field(b.mime); field(b.bytes.toString()); field(b.sha256)
                    field(b.durationMs.toString()); field(b.width.toString()); field(b.height.toString())
                }
                is MessageBlock.Tool -> { field("tool"); field(b.invocation.id.value); field(b.invocation.name)
                    field(b.invocation.arguments); field(if (b.result == null) "null" else "result"); field(b.result.orEmpty()) }
            } }
            val cold = values as? HistoryLeafList<*>
            if (cold == null) { values.forEach(::ordinary); return }
            for (i in values.indices) when (val slot = cold.revisionLeaf(i)) {
                is HistoryLeafList.PackedText -> { field("text"); field(slot.id); leaf(slot.body) }
                is HistoryLeafList.PackedTool -> {
                    val call = slot.base.invocation
                    field("tool"); field(call.id.value); field(call.name)
                    if (slot.args == null) field(call.arguments) else leaf(slot.args)
                    field(if (slot.output == null && slot.base.result == null) "null" else "result")
                    if (slot.output == null) field(slot.base.result.orEmpty()) else leaf(slot.output)
                }
                else -> ordinary(values[i])
            }
        }
        messages.forEach { m ->
            field(m.id.value); field(m.conversationId.value); field(m.runId.value); field(m.role)
            field(m.status.name); field(if (m.error == null) "null" else "error"); field(m.error.orEmpty())
            blocks(m.blocks)
            protocol(m.protocolItems)
            // Do not append even a zero count for legacy rows: persisted archive revisions
            // with empty segments must remain byte-for-byte compatible.
            if (m.historySegments.isNotEmpty()) {
                field("history_segments-v1"); field(m.historySegments.size.toString())
                m.historySegments.forEach { segment ->
                    field(segment.messageId.value); field(segment.role); blocks(segment.blocks)
                    protocol(segment.protocolItems)
                    if (segment.reportedReasoning.isNotEmpty()) {
                        field("reported_reasoning-v1"); field(segment.reportedReasoning.size.toString())
                        segment.reportedReasoning.forEach { field(it.itemId); field(it.text) }
                    }
                }
            }
            afterRow?.invoke(hash)
        }
        return hash.hex()
    }
}

data class CompressionPolicy(val enabled: Boolean = false, val contextTokens: Long? = null,
    val triggerPercent: Int = 80, val reserveTokens: Long = 4096, val keepTurns: Int = 4,
    val tokenTail: Boolean = false, val routedOutputTokens: Long? = null) {
    init { require(contextTokens == null || contextTokens in 1024..10_000_000)
        require(triggerPercent in 10..95 && reserveTokens >= 0 && keepTurns in 1..100)
        require(contextTokens == null || reserveTokens < contextTokens)
        require(routedOutputTokens == null || routedOutputTokens >= 0) }
    /** Automatic compression requires a known context window. */
    val outputReservationTokens: Long get() = routedOutputTokens ?: reserveTokens
    val compactSpec: HarnessContextPolicy.Spec? get() = contextTokens?.let { window ->
        runCatching { HarnessContextPolicy.resolve(window, outputReservationTokens, triggerPercent) }.getOrNull()
    }
    fun shouldCompress(estimatedTokens: Long): Boolean = enabled && contextTokens != null &&
        if (tokenTail) CodexContextPolicy.autoCompactLimit(contextTokens, triggerPercent)
            ?.let { estimatedTokens >= it } == true
        else estimatedTokens >= (contextTokens - reserveTokens) * triggerPercent / 100

    /** Sending capacity is independent of automatic compression. Unknown stays unknown. */
    val sendBudgetTokens: Long? get() = contextTokens?.minus(if (tokenTail) outputReservationTokens else reserveTokens)
    fun fitsSendBudget(estimatedTokens: Long): Boolean {
        require(estimatedTokens >= 0)
        return sendBudgetTokens?.let { estimatedTokens <= it } ?: true
    }
}

// Do not split surrogate pairs or change the platform's encoding of malformed input.
private fun utf8ChunkEnd(value: String, start: Int): Int {
    val end = start + minOf(8192, value.length - start)
    return if (end < value.length && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end - 1 else end
}

private inline fun visitUtf8Chunks(value: String, consume: (ByteArray) -> Unit) {
    var start = 0
    while (start < value.length) {
        val end = utf8ChunkEnd(value, start)
        consume(value.substring(start, end).toByteArray(Charsets.UTF_8))
        start = end
    }
}

private fun legacyByteCount(value: String): Long {
    var bytes = 0L
    visitUtf8Chunks(value) { bytes += it.size }
    return bytes
}

// UTF-8 length without creating substrings or a byte array per chunk. A lone
// surrogate must take the original path, not a guessed replacement length.
private fun wellFormedSize(value: String): Long {
    var units = 0
    var bytes = value.length.toLong()
    while (units < value.length) {
        val c = value[units++]
        when {
            c.code < 128 -> continue
            c.code < 2048 -> bytes++
            c.isHighSurrogate() -> {
                if (units == value.length || !value[units].isLowSurrogate()) return -1
                units++
                bytes += 2
            }
            c.isLowSurrogate() -> return -1
            else -> bytes += 2
        }
    }
    return bytes
}

private fun utf8ByteCount(value: String): Long {
    val count = wellFormedSize(value)
    return if (count >= 0L) count else legacyByteCount(value)
}

/** One bounded buffer pair per digest, never one per row, segment or chunk. */
private class RevisionUtf8 {
    private val input = java.nio.CharBuffer.allocate(8192)
    private val output = java.nio.ByteBuffer.allocate(input.capacity() * 3)
    private val encoder = Charsets.UTF_8.newEncoder()

    fun update(hash: MessageDigest, value: String, expected: Int) {
        var start = 0
        var written = 0L
        while (start < value.length) {
            val end = utf8ChunkEnd(value, start)
            value.toCharArray(input.array(), 0, start, end)
            input.clear()
            input.limit(end - start)
            output.clear()
            encoder.reset()
            check(encoder.encode(input, output, true).isUnderflow && !input.hasRemaining())
            check(encoder.flush(output).isUnderflow)
            hash.update(output.array(), 0, output.position())
            written += output.position()
            start = end
        }
        check(written == expected.toLong())
    }
}

/** 按 UTF-8 字节数保守估算上下文大小，显示时与供应商用量区分。 */
fun estimateTokens(messages: List<Message>): Long = MessageHistory.expand(ModelHistory.project(messages)).sumOf { m ->
    16L + m.blocks.sumOf { b -> when (b) {
        is MessageBlock.Text -> utf8ByteCount(b.text)
        // A byte-count heuristic only, not provider image usage; never count just the tiny reference.
        is MessageBlock.Image -> b.reference.bytes.toLong()
        is MessageBlock.Video -> 0L // Accounted for by the video context budget.
        is MessageBlock.Tool -> utf8ByteCount(b.invocation.arguments) +
            (b.result?.let(::utf8ByteCount) ?: 0L) + utf8ByteCount(b.invocation.name) + 24L
    } } + m.protocolItems.sumOf(::utf8ByteCount)
}

/** Physical cuts must keep an owner and every present standalone supplement together.
 * Missing standalone rows are legal in 03; their content remains in the owner's segments. */
fun isHistoryClosedPrefix(messages: List<Message>, count: Int): Boolean {
    require(count in 0..messages.size)
    MessageHistory.expand(messages) // fail closed on conflicting identities/content
    val positions = messages.withIndex().associate { (i, m) -> Triple(m.conversationId, m.runId, m.id) to i }
    return messages.withIndex().all { (index, owner) ->
        owner.historySegments.filter { it.role == Message.USER_ROLE }.all { segment ->
            val row = positions[Triple(owner.conversationId, owner.runId, segment.messageId)]
            row == null || (index < count) == (row < count)
        }
    }
}

/** Revalidate persisted/injected physical cuts, not just cuts chosen by this policy. */
fun isCompleteContextPrefix(messages: List<Message>, count: Int): Boolean {
    if (!isHistoryClosedPrefix(messages, count)) return false
    val prefix = messages.take(count)
    return prefix.all { it.status == RunStatus.COMPLETED } &&
        prefix.map { it.runId }.toSet().intersect(messages.drop(count).map { it.runId }.toSet()).isEmpty() &&
        MessageHistory.expand(prefix).all { m -> m.blocks.none { it is MessageBlock.Tool && it.result == null } }
}

/** Only complete user/assistant turns; never split a call from its result or compress a live run. */
fun compressiblePrefix(messages: List<Message>, keepTurns: Int): Int {
    require(keepTurns >= 1)
    if (messages.any { it.historySegments.isNotEmpty() }) return segmentedPrefix(messages, keepTurns)
    val ends = mutableListOf<Int>()
    val atomicEnds = mutableListOf<Int>()
    val lastRunIndexes = messages.withIndex().associate { it.value.runId to it.index }
    var furthestRunIndex = -1
    var i = 0
    while (i + 1 < messages.size) {
        val user = messages[i]; val assistant = messages[i + 1]
        if (user.role != "user" || user.status != RunStatus.COMPLETED || assistant.role != "assistant" ||
            assistant.status != RunStatus.COMPLETED || user.runId != assistant.runId ||
            user.blocks.any { it is MessageBlock.Tool && it.result == null } ||
            assistant.blocks.any { it is MessageBlock.Tool && it.result == null }) break
        i += 2; ends.add(i)
        // A completed pair is not a complete run if more of that run remains in the tail.
        furthestRunIndex = maxOf(furthestRunIndex, lastRunIndexes.getValue(user.runId))
        if (furthestRunIndex < i) atomicEnds.add(i)
    }
    val tailBoundary = if (ends.size > keepTurns) ends[ends.size - keepTurns - 1] else 0
    return atomicEnds.lastOrNull { it <= tailBoundary } ?: 0
}

/** Segment continuations need not form physical user/assistant pairs. Treat a whole
 * contiguous run as atomic, retaining at least keepTurns complete runs (conservative). */
private fun segmentedPrefix(messages: List<Message>, keepTurns: Int): Int {
    MessageHistory.expand(messages)
    val ends = mutableListOf<Int>()
    var start = 0
    while (start < messages.size) {
        val run = messages[start].runId
        var end = start + 1
        while (end < messages.size && messages[end].runId == run) end++
        val group = messages.subList(start, end)
        if (group.first().role != Message.USER_ROLE || group.none { it.role == Message.ASSISTANT_ROLE } ||
            group.any { it.status != RunStatus.COMPLETED } ||
            MessageHistory.expand(group).any { m -> m.blocks.any { it is MessageBlock.Tool && it.result == null } }) break
        ends.add(end)
        start = end
    }
    val limit = if (ends.size > keepTurns) ends[ends.size - keepTurns - 1] else 0
    return ends.lastOrNull { end -> end <= limit && isHistoryClosedPrefix(messages, end) &&
        messages.take(end).map { it.runId }.toSet().intersect(messages.drop(end).map { it.runId }.toSet()).isEmpty()
    } ?: 0
}

data class UsageRecord(val requestId: String, val runId: String, val branchId: String,
    val inputTokens: Long?, val outputTokens: Long?, val cachedTokens: Long? = null,
    val reasoningTokens: Long? = null) {
    init {
        require(requestId.isNotBlank() && requestId.length <= 200 && runId.isNotBlank() && runId.length <= 200)
        require(branchId.isNotBlank() && branchId.length <= 200)
        listOf(inputTokens, outputTokens, cachedTokens, reasoningTokens).forEach { require(it == null || it in 0..1_000_000_000_000) }
        require(cachedTokens == null || inputTokens != null && cachedTokens <= inputTokens)
        require(reasoningTokens == null || outputTokens != null && reasoningTokens <= outputTokens)
    }
}
data class UsageTotals(val requests: Long, val reportedRequests: Long, val inputTokens: Long,
    val outputTokens: Long, val cachedTokens: Long, val reasoningTokens: Long) {
    val totalTokens: Long get() = Math.addExact(inputTokens, outputTokens)
    val incomplete: Boolean get() = reportedRequests != requests
}
fun aggregateUsage(records: List<UsageRecord>): UsageTotals {
    val unique = records.groupBy { it.requestId }.map { (_, values) ->
        require(values.distinct().size == 1) { "Conflicting usage receipt" }; values.first()
    }
    fun sum(value: (UsageRecord) -> Long?) = unique.fold(0L) { total, row -> Math.addExact(total, value(row) ?: 0) }
    return UsageTotals(unique.size.toLong(), unique.count { it.inputTokens != null && it.outputTokens != null }.toLong(),
        sum { it.inputTokens }, sum { it.outputTokens }, sum { it.cachedTokens }, sum { it.reasoningTokens })
}
