package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ReportedReasoning

/** Candidates for ONE streamed SQL read. No identity, validation or authority is borrowed.
 * Store references, never copy/hash whole leaves to index them. Even a collision or a stale
 * caller can only cause a miss: the reader has to compare up to the actual closing quote.
 */
internal class CheckpointReadStrings(message: Message?, private val skipPacked: Boolean = false) {
    private val leaves = arrayOfNulls<String>(64)
    private var size = 0
    private var cursor = 0
    private var remaining = 4096

    init {
        if (message != null) {
            // Do not walk checkpoint.history, decompress cold rows, or keep a message graph.
            visit(message.blocks, message.protocolItems, message.reportedReasoning)
            newest(message.historySegments) { visit(it.blocks, it.protocolItems, it.reportedReasoning) }
        }
    }

    private inline fun <T> newest(rows: List<T>, action: (T) -> Unit) {
        if (rows is ColdHistoryList<*> || remaining == 0 || size == leaves.size) return
        // A mounted window can have compact receipt views. Expanding an old
        // receipt just to look for a candidate defeats the allocation bound.
        if (skipPacked && (rows is app.daiyu.android.context.SharedReceiptProtocol ||
                rows is app.daiyu.android.context.SharedReceiptProtocol.ToolList)) return
        for (i in rows.indices.reversed()) {
            if (remaining == 0 || size == leaves.size) break
            remaining--
            action(rows[i])
        }
    }

    private fun visit(blocks: List<MessageBlock>, items: List<String>, reasoning: List<ReportedReasoning>) {
        newest(blocks) {
            when (it) {
                is MessageBlock.Text -> add(it.text)
                is MessageBlock.Tool -> { it.result?.let(::add); add(it.invocation.arguments) }
                else -> Unit
            }
        }
        newest(items) { add(it) }
        newest(reasoning) { add(it.text) }
    }

    fun add(value: String) {
        if (value.length !in CheckpointStringPool.MIN_CHARS..MAX_CHARS) return
        for (i in 0 until size) if (leaves[i] === value) return
        leaves[cursor] = value
        cursor = (cursor + 1) % leaves.size
        if (size < leaves.size) size++
    }

    // The initial unescaped run is only a filter. tryPlain must still consume and verify it.
    fun candidate(input: CharArray, at: Int, end: Int): String? {
        if (size == 0) return null
        var n = 0
        while (n < 64 && at + n < end && input[at + n] != '\\' && input[at + n] != '"') n++
        for (i in 0 until size) {
            val leaf = leaves[i]!!
            var k = 0
            while (k < n && input[at + k] == leaf[k]) k++
            if (k == n) return leaf
        }
        return null
    }

    // A batch of tools can have the same header, or even identical content up to
    // the closing quote. The reader still owns the mismatch, including escapes.
    // Only move forward in the fixed candidate array: an earlier choice already
    // disagreed with the stream. Check the *entire* consumed prefix before the
    // new string can stand in for it. null denotes a physical closing quote.
    fun continuation(previous: String, consumed: Int, next: Char?): String? {
        var i = 0
        while (i < size && leaves[i] !== previous) i++
        while (++i < size) {
            val leaf = leaves[i]!!
            if (next == null) {
                if (leaf.length != consumed) continue
            } else if (consumed >= leaf.length || leaf[consumed] != next) continue
            if (leaf.regionMatches(0, previous, 0, consumed)) return leaf
        }
        return null
    }

    // Multiple tool results often have the very same header. On a filter collision
    // the ordinary collector holds the actual token; avoid another immutable copy.
    fun exact(text: StringBuilder): String? {
        if (text.length !in CheckpointStringPool.MIN_CHARS..MAX_CHARS) return null
        for (i in 0 until size) {
            val leaf = leaves[i]!!
            if (leaf.length == text.length && leaf.last() == text.last() && leaf.contentEquals(text)) return leaf
        }
        return null
    }

    companion object { const val MAX_CHARS = 4 * 1024 * 1024 }
}
