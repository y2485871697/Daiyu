package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*

/** Budget the encoded inputs before decoding. A row limit alone does not bound protocol history. */
internal object ChatHistoryPayload {
    private val reads = java.util.concurrent.locks.ReentrantLock(true)
    fun <T> readOne(block: () -> T): T {
        try { reads.lockInterruptibly() } catch (_: InterruptedException) { throw java.util.concurrent.CancellationException() }
        try { return block() } finally { reads.unlock() }
    }

    const val MAX_ROWS = 200
    const val PAGE_BYTES = 16L * 1024 * 1024
    val pageBudget: Long get() = HistoryMemoryBudget.current().pageBytes
    internal const val ROW_OVERHEAD = 256L
    const val DISPLAY_BYTES_SQL = "length(CAST(blocks AS BLOB)) + length(CAST(history_segments AS BLOB)) + " +
        "coalesce(length(CAST(error AS BLOB)),0) + $ROW_OVERHEAD"
    const val RAW_BYTES_SQL = "$DISPLAY_BYTES_SQL + length(CAST(protocol AS BLOB))"

    /** Full mutation paths still materialize originals, unlike the lightweight action projection. */
    fun requireMutationFits(db: SQLiteDatabase, id: ConversationId) {
        check(db.inTransaction())
        val budget = HistoryMemoryBudget.current().mutationBytes
        db.rawQuery("SELECT $RAW_BYTES_SQL FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { cursor ->
            var remaining = budget
            while (cursor.moveToNext()) {
                remaining -= cursor.getLong(0)
                require(remaining >= 0) {
                    android.util.Log.w("DaiyuHistoryMutation",
                        "admission_rejected budget_bytes=$budget scanned_bytes=${budget - remaining}")
                    "当前可用内存不足以安全修改完整历史；原消息未变更"
                }
            }
        }
    }

    /** Keep a contiguous page while moving toward earlier messages, evicting from the newer end. */
    fun <T> prepend(older: List<T>, current: List<T>, cost: (T) -> Long): List<T> {
        var remaining = HistoryMemoryBudget.current().retainedWindowBytes - older.sumOf(cost)
        val kept = current.take((MAX_ROWS - older.size).coerceAtLeast(0)).takeWhile {
            remaining -= cost(it)
            remaining >= 0
        }
        return older + kept
    }

    /** Mirror prepend: admit the nearest new rows, trimming only the opposite end. */
    fun <T> append(current: List<T>, newer: List<T>, cost: (T) -> Long): List<T> =
        prepend(newer.asReversed(), current.asReversed(), cost).asReversed()

    private fun text(value: String?) = 48L + 2L * (value?.length ?: 0)
    private fun blocks(blocks: List<MessageBlock>): Long = blocks.sumOf { block ->
        96L + when (block) {
            is MessageBlock.Text -> text(block.itemId) + text(block.text)
            is MessageBlock.Tool -> text(block.invocation.id.value) + text(block.invocation.name) +
                text(block.invocation.arguments) + text(block.result)
            is MessageBlock.Image, is MessageBlock.Video -> 512L
        }
    }
    private fun reasoning(items: List<ReportedReasoning>) = items.sumOf { 64L + text(it.itemId) + text(it.text) }
    fun retained(message: Message): Long = ROW_OVERHEAD + blocks(message.blocks) + text(message.error) +
        message.protocolItems.sumOf(::text) + reasoning(message.reportedReasoning) + message.historySegments.sumOf {
            ROW_OVERHEAD + blocks(it.blocks) + it.protocolItems.sumOf(::text) + reasoning(it.reportedReasoning)
        }
    fun retained(row: MessageDisplayRow): Long = ROW_OVERHEAD + blocks(row.blocks) +
        (if (row.coordinateBlocks === row.blocks) 0L else blocks(row.coordinateBlocks)) + text(row.error) + row.segments.sumOf {
            ROW_OVERHEAD + blocks(it.blocks) + (if (it.coordinateBlocks === it.blocks) 0L else blocks(it.coordinateBlocks)) +
                reasoning(it.reportedReasoning)
        }
}
