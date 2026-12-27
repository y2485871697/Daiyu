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
    private const val HEAD = "length(CAST(blocks AS BLOB)) + "
    private const val TAIL = " + coalesce(length(CAST(error AS BLOB)),0) + $ROW_OVERHEAD"
    const val DISPLAY_BYTES_SQL = HEAD + "length(CAST(history_segments AS BLOB))" + TAIL
    // Only display-window admission. A CAST forces SQLite to read the entire
    // value before counting bytes, even for neighbours we will never decode.
    // Keep raw mutation costs, the NULL error rule and the old-device path intact.
    fun displayBytesSql(db: SQLiteDatabase) = if (SQLiteText.supportsOctets(db))
        "octet_length(blocks) + octet_length(history_segments) + coalesce(octet_length(error),0) + $ROW_OVERHEAD"
        else DISPLAY_BYTES_SQL
    const val RAW_BYTES_SQL = "$DISPLAY_BYTES_SQL + length(CAST(protocol AS BLOB))"

    // Only for sizing an uncached chat window. Unlike the display projection, the
    // window also reads protocol. Never apply this to mutation or send budgets.
    fun windowBytesSql(db: SQLiteDatabase) = if (SQLiteText.supportsOctets(db))
        "${displayBytesSql(db)} + octet_length(protocol)" else RAW_BYTES_SQL

    /** Nearest first, in either direction. An indivisible assistant row may carry
     * its blocks twice plus a much larger stream of protocol items. Never let it
     * strand the index behind a trailing supplement. No extra budget for ordinary
     * pages, arbitrary protocols, or a second run; charge the real wire size. */
    fun <T> page(db: SQLiteDatabase, nearest: List<T>, id: (T) -> String, size: (T) -> Long): List<T> {
        val budget = HistoryMemoryBudget.current()
        val ordinary = budget.pageBytes
        var used = 0L
        for ((index, row) in nearest.withIndex()) {
            val bytes = size(row)
            if (used + bytes <= ordinary) { used += bytes; continue }
            val normal = nearest.take(index)
            val siblingLimit = 256L * 1024
            val ceiling = budget.segmentedWindowBytes
            if (bytes <= ordinary || used > siblingLimit || used + bytes > ceiling) return normal
            // The exceptional row must use the existing chunked history decoder.
            // Its non-streamed columns must still fit the ordinary page by themselves.
            val run = db.rawQuery("SELECT run_id,${SQLiteText.historyLengthSql(db)} FROM messages " +
                "WHERE id=? AND role=?", arrayOf(id(row), Message.ASSISTANT_ROLE)).use { c ->
                if (!c.moveToFirst()) return normal
                val history = c.getLong(1)
                if (history !in SQLiteText.CHUNK_BYTES.toLong()..budget.streamedHistoryBytes ||
                    bytes - history > ordinary) return normal
                c.getString(0)
            }
            // Only tiny same-run user rows can accompany it. Never cross a gap,
            // reorder a supplement or pull a different run into this window.
            db.compileStatement("SELECT count(*) FROM messages WHERE id=? AND role=? AND run_id=?").use { user ->
                user.bindString(2, Message.USER_ROLE)
                user.bindString(3, run)
                fun sibling(candidate: T): Boolean {
                    user.bindString(1, id(candidate))
                    return user.simpleQueryForLong() == 1L
                }
                if (!normal.all(::sibling)) return normal
                var end = index + 1
                while (end < nearest.size) {
                    val next = nearest[end]
                    used += size(next)
                    if (used > siblingLimit || used + bytes > ceiling || !sibling(next)) break
                    end++
                }
                return nearest.take(end)
            }
        }
        return nearest
    }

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
