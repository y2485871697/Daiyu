package app.daiyu.android.context

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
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

    private class Spelling(val result: String, val head: String, val tail: String,
        val escapes: IntArray, original: String) {
        private var materialized = WeakReference(original)
        @Synchronized fun text(): String = materialized.get() ?: rebuild().also { materialized = WeakReference(it) }
        fun rebuild(): String = buildString(head.length + result.length + escapes.size + tail.length) {
            append(head)
            var from = 0
            for (at in escapes) {
                append(result, from, at)
                append('\\')
                from = at
            }
            append(result, from, result.length)
            append(tail)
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
            val positions = IntArray(extra)
            var count = 0
            var j = first
            for (i in result.indices) {
                if (i % 8192 == 0 && Thread.currentThread().isInterrupted) throw CancellationException()
                if (j >= raw.length) return row
                val c = result[i]
                if (raw[j] == '\\' && j + 1 < raw.length && raw[j + 1] == c &&
                    (c == '"' || c == '\\' || c == '/')) {
                    if (count == extra) return row
                    positions[count++] = i
                    j++
                }
                if (raw[j++] != c) return row
            }
            if (raw.length - j !in 1..EDGE || raw[j] != '"') return row
            val value = Spelling(result, raw.substring(0, first), raw.substring(j), positions.copyOf(count), raw)
            val list = SharedReceiptProtocol(segment.protocolItems[0], value)
            return row.copy(protocolItems = list, historySegments = listOf(segment.copy(protocolItems = list.independentCopy())))
        }
    }
}
