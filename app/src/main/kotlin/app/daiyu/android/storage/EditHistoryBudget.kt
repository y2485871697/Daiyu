package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import app.daiyu.android.diagnostics.RuntimeDiagnostics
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
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_READ, RuntimeDiagnostics.Code.REJECTED,
                size = bytes, count = limit)
            "当前可用内存不足以安全核对历史消息；原消息未变更"
        }
    }

    fun retain(row: Message): Message = retained.add(row).also {
        require(retained.remaining >= 0) {
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_PRESSURE, RuntimeDiagnostics.Code.REJECTED,
                size = budget.editRetainedBytes - retained.remaining, count = budget.editRetainedBytes)
            "编辑所需历史超出安全内存预算；原消息未变更"
        }
    }
}

/** Shared accounting only: send and edit each own an independent traversal. */
internal class RetainedHistory(limit: Long) {
    var remaining = limit
        private set
    private val encoder by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }

    fun add(row: Message): Message {
        val candidate = SharedReceiptProtocol.compact(row)
        val shared = (candidate.protocolItems as? SharedReceiptProtocol)?.packed(candidate, encoder)
        val strings = IdentityHashMap<String, Boolean>()
        // A SharedReceiptProtocol can itself hold the expanded result. Only keep
        // that pair when the specialised pack succeeded; otherwise fold the ordinary
        // decoded row, so neither the outer nor the segment list pins the old body.
        val packed = HashSet<String>()
        val compact = shared ?: ColdHistoryList.pack(row, encoder) { value, bytes ->
            packed.add(value); remaining -= bytes
        }
        val measured = shared ?: if (packed.isEmpty()) candidate else row
        fun text(value: String?): Long = if (value == null || strings.put(value, true) != null) 0L
            else 48L + 2L * value.length
        fun field(value: String?): Long = if (value != null && packed.isNotEmpty() && value in packed) 128L else text(value)
        fun payload(blocks: List<MessageBlock>, protocol: List<String>, reasoning: List<ReportedReasoning>): Long {
            // Never expand a packed receipt just to measure it. Its protocol owns the packed body.
            val bare = (blocks as? SharedReceiptProtocol.ToolList)?.invocationOnly()
            val content = if (bare == null) blocks else listOf(bare)
            val body = content.sumOf { block -> 128L + when (block) {
                is MessageBlock.Text -> text(block.itemId) + field(block.text)
                is MessageBlock.Tool -> text(block.invocation.id.value) + text(block.invocation.name) +
                    field(block.invocation.arguments) + field(block.result)
                is MessageBlock.Image -> 1536L
                is MessageBlock.Video -> text(block.url) + text(block.mime) + text(block.sha256)
            } }
            val wire = if (protocol is SharedReceiptProtocol) 256L + protocol.charge else protocol.sumOf { field(it) + 16L }
            return body + wire + reasoning.sumOf { 128L + text(it.itemId) + field(it.text) }
        }
        remaining -= 512L + text(compact.id.value) + text(compact.runId.value) + text(compact.error) +
            payload(measured.blocks, measured.protocolItems, measured.reportedReasoning) + measured.historySegments.sumOf {
                256L + text(it.messageId.value) + payload(it.blocks, it.protocolItems, it.reportedReasoning)
            }
        return if (packed.isEmpty()) measured else compact
    }
}
