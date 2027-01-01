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
    // Keep the original large-leaf budget independent. A long run of tool outputs
    // below 64K must neither evict a screenshot nor create a process-wide cache.
    private var receipts: Array<String?>? = null
    private var receiptCount = 0
    private var receiptCursor = 0
    private val count get() = size + receiptCount
    private fun leaf(index: Int): String = if (index < size) leaves[index]!! else receipts!![index - size]!!
    private var remaining = 4096
    private val ownerReceipts: Int

    init {
        if (message != null) {
            // Do not walk checkpoint.history, decompress cold rows, or keep a message graph.
            visit(message.blocks, message.protocolItems, message.reportedReasoning)
            newest(message.historySegments) { visit(it.blocks, it.protocolItems, it.reportedReasoning) }
        }
        ownerReceipts = receiptCount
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
                is MessageBlock.Text -> seed(it.text)
                is MessageBlock.Tool -> { it.result?.let(::seed); seed(it.invocation.arguments) }
                else -> Unit
            }
        }
        newest(items) { seed(it) }
        newest(reasoning) { seed(it.text) }
    }

    // Traversal starts at the newest block. Keep the newest hints when full,
    // but continue looking for large leaves in their own independent budget.
    private fun seed(value: String) {
        if (receiptCount < RECEIPT_LIMIT || value.length >= CheckpointStringPool.MIN_CHARS) add(value)
    }

    // A miss early in the SQL stream must not evict a later, still unread
    // caller hint. Rotate decoded receipts only in the unused part of the
    // same array. Without an owner this remains the full rolling dictionary.
    fun rememberDecoded(value: String) {
        if (ownerReceipts > 0 && value.length in CheckpointStringPool.RECEIPT_MIN until CheckpointStringPool.MIN_CHARS) {
            if (ownerReceipts == RECEIPT_LIMIT) return
            if (receiptCursor < ownerReceipts) receiptCursor = ownerReceipts
        }
        add(value)
    }

    fun add(value: String) {
        if (value.length !in CheckpointStringPool.RECEIPT_MIN..MAX_CHARS) return
        if (value.length < CheckpointStringPool.MIN_CHARS) {
            val group = receipts ?: arrayOfNulls<String>(RECEIPT_LIMIT).also { receipts = it }
            for (i in 0 until receiptCount) if (group[i] === value) return
            group[receiptCursor] = value
            receiptCursor = (receiptCursor + 1) % group.size
            if (receiptCount < group.size) receiptCount++
            return
        }
        for (i in 0 until size) if (leaves[i] === value) return
        leaves[cursor] = value
        cursor = (cursor + 1) % leaves.size
        if (size < leaves.size) size++
    }

    // This is the first decoded slab, not JSON syntax. A cheap probe near
    // its end filters similar headers; decode still verifies every code unit.
    fun candidate(input: CharArray, at: Int, end: Int): String? {
        val length = end - at
        if (length == 0) return null
        val n = minOf(64, length)
        for (i in 0 until count) {
            val leaf = leaf(i)
            if (leaf.length < length || leaf[length - 1] != input[end - 1]) continue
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
        while (i < count && leaf(i) !== previous) i++
        while (++i < count) {
            val leaf = leaf(i)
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
        if (text.length !in CheckpointStringPool.RECEIPT_MIN..MAX_CHARS) return null
        for (i in 0 until count) {
            val leaf = leaf(i)
            if (leaf.length == text.length && leaf.last() == text.last() && leaf.contentEquals(text)) return leaf
        }
        return null
    }

    companion object {
        const val MAX_CHARS = 4 * 1024 * 1024
        private const val RECEIPT_LIMIT = 128
    }
}
