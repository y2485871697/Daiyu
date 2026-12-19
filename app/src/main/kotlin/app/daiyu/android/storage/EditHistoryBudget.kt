package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import java.util.IdentityHashMap

/** Transaction-local budget. SQL contains independent copies of the same history.
 * Decode and validate them all, but charge only actually shared strings once per row. */
internal class EditHistoryBudget(private val db: SQLiteDatabase, private val owner: ConversationId,
    private val cancelled: () -> Boolean, private val budget: HistoryMemoryBudget = HistoryMemoryBudget.current()) {
    private val retained = RetainedHistory(budget.editRetainedBytes)

    fun before(key: MessageId) {
        check(db.inTransaction())
        if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        val bytes = db.rawQuery("SELECT ${ChatHistoryPayload.RAW_BYTES_SQL} FROM messages WHERE conversation_id=? AND id=?",
            arrayOf(owner.value, key.value)).use { check(it.moveToFirst()); it.getLong(0) }
        val limit = minOf(budget.actionRowBytes, budget.mutationBytes, HistoryMemoryBudget.current().mutationBytes)
        require(bytes in 1..limit && retained.remaining >= ChatHistoryPayload.ROW_OVERHEAD) {
            "当前可用内存不足以安全核对历史消息；原消息未变更"
        }
    }

    fun retain(row: Message): Message = retained.add(row).also {
        require(retained.remaining >= 0) { "编辑所需历史超出安全内存预算；原消息未变更" }
    }
}

/** Shared accounting only: send and edit each own an independent traversal. */
internal class RetainedHistory(limit: Long) {
    var remaining = limit
        private set
    private val encoder by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }

    fun add(row: Message): Message {
        val compact = (row.protocolItems as? SharedReceiptProtocol)?.packed(row, encoder) ?: row
        val strings = IdentityHashMap<String, Boolean>()
        fun text(value: String?): Long = if (value == null || strings.put(value, true) != null) 0L
            else 48L + 2L * value.length
        fun payload(blocks: List<MessageBlock>, protocol: List<String>, reasoning: List<ReportedReasoning>): Long {
            // Never expand a packed receipt just to measure it. Its protocol owns the packed body.
            val bare = (blocks as? SharedReceiptProtocol.ToolList)?.invocationOnly()
            val content = if (bare == null) blocks else listOf(bare)
            val body = content.sumOf { block -> 128L + when (block) {
                is MessageBlock.Text -> text(block.itemId) + text(block.text)
                is MessageBlock.Tool -> text(block.invocation.id.value) + text(block.invocation.name) +
                    text(block.invocation.arguments) + text(block.result)
                is MessageBlock.Image -> 1536L
                is MessageBlock.Video -> text(block.url) + text(block.mime) + text(block.sha256)
            } }
            val wire = if (protocol is SharedReceiptProtocol) 256L + protocol.charge else protocol.sumOf { text(it) + 16L }
            return body + wire + reasoning.sumOf { 128L + text(it.itemId) + text(it.text) }
        }
        remaining -= 512L + text(compact.id.value) + text(compact.runId.value) + text(compact.error) +
            payload(compact.blocks, compact.protocolItems, compact.reportedReasoning) + compact.historySegments.sumOf {
                256L + text(it.messageId.value) + payload(it.blocks, it.protocolItems, it.reportedReasoning)
            }
        return compact
    }
}
