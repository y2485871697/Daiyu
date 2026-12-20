package app.daiyu.android.context

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.storage.PackedSqlBytes
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException

/** A lossless representation of an already validated row. This is not a SQL
 * witness or a protocol parser. Keep the original prefix, suffix and every extra
 * backslash; never synthesize a field or normalize the provider's spelling. */
internal class SharedReceiptProtocol private constructor(
    private val call: String,
    private val output: Spelling,
) : AbstractList<String>(), java.util.RandomAccess {
    override val size: Int get() = 2
    override fun get(index: Int): String = when (index) {
        0 -> call
        1 -> output.text()
        else -> throw IndexOutOfBoundsException()
    }

    internal fun independentCopy() = SharedReceiptProtocol(call, output)
    internal fun reconstructed() = output.rebuild()

    /** Do not keep an extra expanded tool body alive for a compact, immutable
     * history projection. Construction proves a lossless UTF-8 round trip. */
    internal class Body private constructor(private val packed: PackedSqlBytes, original: String) {
        internal val units = original.length
        private var current = WeakReference(original)
        val charge get() = packed.charge
        // make() has already checked the UTF-8 round trip. On that domain
        // each non-ASCII code point strictly increases the byte count over
        // UTF-16 units, so equality proves single-byte ASCII (including NUL).
        private val ascii = packed.size == original.length
        // A protocol-only read should not have to materialize a second large
        // UTF-16 string for the tool result. Keep the two weak memos independent.
        fun asciiOutput(head: String, tail: String, escapes: ByteArray, length: Int): String? {
            if (!ascii || head.any { it.code > 127 } || tail.any { it.code > 127 }) return null
            return HistoryReceiptEvidence.restoreAsciiOutput(packed, head, tail, escapes, length)
        }
        @Synchronized fun holds(text: String) = current.get() === text
        @Synchronized fun value(): String = current.get() ?: HistoryReceiptEvidence.restoreBody(packed, ascii)
            .also { current = WeakReference(it) }
        companion object {
            fun make(text: String, encoder: PackedSqlBytes.Encoder): Body? {
                if (text.length !in 524288..2097152) return null
                val data = HistoryReceiptEvidence.packBody(text, encoder) ?: return null
                return Body(data, text)
            }
        }
    }
    internal class ToolList(private val tool: MessageBlock.Tool, private val body: Body) : AbstractList<MessageBlock.Tool>() {
        init { require(tool.result == null) }
        // Do not inflate the body to count or remove it.
        internal fun invocationOnly() = tool
        internal val bodyUnits get() = body.units
        override val size get() = 1
        override fun get(index: Int): MessageBlock.Tool {
            if (index != 0) throw IndexOutOfBoundsException()
            return tool.copy(result = body.value())
        }
    }
    internal val outputLength get() = output.length
    internal val escapeIndexBytes get() = output.escapes.size
    internal fun originalIndexBytes(result: String): Int =
        if (result === output.original) 4 * (output.length - output.head.length - output.tail.length - result.length) else 0
    internal val charge get() = call.length * 2 + output.charge
    internal fun sharesPackedBody(other: SharedReceiptProtocol) = output.body != null && output.body === other.output.body
    internal fun sharesPackedOutput(other: SharedReceiptProtocol) = output.body != null && output === other.output

    internal fun packed(row: Message, encoder: PackedSqlBytes.Encoder, preceding: Message? = null): Message? {
        val segment = row.historySegments.singleOrNull() ?: return null
        val tool = row.blocks.singleOrNull() as? MessageBlock.Tool ?: return null
        if (tool != segment.blocks.singleOrNull() || segment.reportedReasoning.isNotEmpty() ||
            row.reportedReasoning.isNotEmpty() || call.length > EDGE || tool.invocation.arguments.length > EDGE ||
            tool.result !== output.original || row.protocolItems !== this) return null
        // The ordered decoder may already have proved identical long Strings. Preserve
        // *only* those leaf aliases across packing. No lookup by message/call id, hash,
        // length or value. In particular a changed envelope cannot borrow a weak memo
        // from another spelling of the same result. Once reclaimed, a miss is final.
        val result = tool.result ?: return null
        val prior = if (preceding != null && preceding.conversationId == row.conversationId)
            (preceding.protocolItems as? SharedReceiptProtocol)?.output else null
        val body = prior?.body?.takeIf { it.holds(result) } ?: Body.make(result, encoder) ?: return null
        val spelling = if (prior != null && prior.body === body && prior.holds(output.text())) prior else output.packed(body)
        // The call, invocation, lists and proof bindings always belong to this row.
        val view = SharedReceiptProtocol(call, spelling)
        val bare = tool.copy(result = null)
        return row.copy(blocks = ToolList(bare, body), protocolItems = view,
            historySegments = listOf(segment.copy(blocks = ToolList(bare, body), protocolItems = view.independentCopy())))
    }
    private class Spelling(val original: String?, val head: String, val tail: String,
        val escapes: ByteArray, raw: String, val body: Body? = null) {
        val length = raw.length
        val charge get() = (body?.charge ?: 0) + (head.length + tail.length) * 2 + escapes.size
        fun packed(value: Body) = Spelling(null, head, tail, escapes, text(), value)
        private var materialized = WeakReference(raw)
        @Synchronized fun holds(text: String) = materialized.get() === text
        @Synchronized fun text(): String = materialized.get() ?: rebuild().also { materialized = WeakReference(it) }
        fun rebuild(): String {
            body?.asciiOutput(head, tail, escapes, length)?.let { return it }
            val result = original ?: checkNotNull(body).value()
            return buildString(length) {
                append(head)
                var from = 0
                var at = 0
                var shift = 0
                for (byte in escapes) {
                    at += (byte.toInt() and 127) shl shift
                    if (byte < 0) { shift += 7; continue }
                    shift = 0
                    append(result, from, at)
                    append('\\')
                    from = at
                }
                append(result, from, result.length)
                append(tail)
            }
        }
    }

    companion object {
        private const val MARK = "\"output\":\""
        private const val MIN = 256 * 1024
        private const val EDGE = 4096

        // Retain no mutable lists. The original output and result have already
        // been independently checked, including the platform image receipt.
        internal fun compact(row: Message): Message {
            val segment = row.historySegments.singleOrNull() ?: return row
            if (segment.protocolItems.size != 2 || row.protocolItems.size != 2 ||
                segment.role != Message.ASSISTANT_ROLE || segment.messageId != row.id ||
                segment.protocolItems is SharedReceiptProtocol) return row
            val result = (segment.blocks.singleOrNull() as? MessageBlock.Tool)?.result ?: return row
            if (result.length < MIN || result.length > 4 * 1024 * 1024 ||
                (row.blocks.singleOrNull() as? MessageBlock.Tool)?.result !== result) return row
            val raw = segment.protocolItems[1]
            if (raw.length < result.length || row.protocolItems[1] !== raw ||
                row.protocolItems[0] != segment.protocolItems[0]) return row
            val mark = raw.indexOf(MARK)
            if (mark !in 0..EDGE) return row
            val first = mark + MARK.length
            val extra = raw.length - first - result.length
            if (extra !in 1..(result.length / 16)) return row
            // Variable-length unsigned gaps. Even the largest supported receipt needs
            // at most four bytes per escape. Each continuation consumes at least 128
            // units of total gap, so dense tables need only one small temporary buffer.
            val positions = ByteArray(minOf(4 * extra, extra + result.length / 128))
            var count = 0
            var used = 0
            var previous = 0
            var j = first
            for (i in result.indices) {
                if (i % 8192 == 0 && app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw CancellationException()
                if (j >= raw.length) return row
                val c = result[i]
                if (raw[j] == '\\' && j + 1 < raw.length && raw[j + 1] == c &&
                    (c == '"' || c == '\\' || c == '/')) {
                    if (count == extra) return row
                    var gap = i - previous
                    while (gap >= 128) {
                        positions[used++] = (gap or 128).toByte()
                        gap = gap ushr 7
                    }
                    positions[used++] = gap.toByte()
                    previous = i
                    count++
                    j++
                }
                if (raw[j++] != c) return row
            }
            if (raw.length - j !in 1..EDGE || raw[j] != '"') return row
            val value = Spelling(result, raw.substring(0, first), raw.substring(j), positions.copyOf(used), raw)
            val list = SharedReceiptProtocol(segment.protocolItems[0], value)
            return row.copy(protocolItems = list, historySegments = listOf(segment.copy(protocolItems = list.independentCopy())))
        }
    }
}
