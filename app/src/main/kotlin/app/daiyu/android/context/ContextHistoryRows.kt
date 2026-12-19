package app.daiyu.android.context

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.estimateTokens
import app.daiyu.android.storage.ChatHistoryPayload
import app.daiyu.android.storage.SendHistoryBudget
import app.daiyu.android.storage.HistoryStringReader
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.ScreenHistoryReceiptReuse

/** Synchronous, transaction-local decoder shared by full reads and compression proofs.
 * Only the ordered SQL keys and bounded decode scratch survive the current row. */
internal class ContextHistoryRows(
    private val db: SQLiteDatabase,
    private val owner: ConversationId,
    private val signal: CancellationSignal? = null,
    private val evidence: HistoryReceiptEvidence? = null,
    private val send: app.daiyu.android.diagnostics.CheckpointPressure.SendWindow? = null,
    private val sendBudget: SendHistoryBudget? = null,
) {
    init {
        if (sendBudget != null) {
            check(db.inTransaction() && evidence == null)
            sendBudget.checkSpace()
        }
    }
    private data class Key(val id: MessageId, val run: RunId, val role: String, val status: RunStatus, val time: Long?, val bytes: Long)
    private val sizeColumn = if (sendBudget == null) "0" else ChatHistoryPayload.RAW_BYTES_SQL
    private val keys: List<Key> = db.rawQuery("SELECT id,run_id,role,status,created_at,$sizeColumn FROM messages WHERE conversation_id=? ORDER BY seq",
        arrayOf(owner.value), signal).use { c ->
        buildList { while (c.moveToNext()) {
            signal?.throwIfCanceled()
            sendBudget?.checkSpace()
            add(Key(MessageId(c.getString(0)), RunId(c.getString(1)), c.getString(2), RunStatus.valueOf(c.getString(3)),
                if (c.isNull(4)) null else c.getLong(4), c.getLong(5)))
        } }
    }
    private val scratch = HistoryStringReader.Scratch(sendBudget = sendBudget)
    private val proof = ContextMessageColumns.Proof()

    private fun read(key: Key, adjacent: List<MessageHistorySegment> = emptyList(),
        receipt: ScreenHistoryReceiptReuse = ScreenHistoryReceiptReuse(maxEntries = 1)): Message {
        signal?.throwIfCanceled()
        sendBudget?.before(key.bytes)
        send?.sample()
        val id = key.id.value
        val proposed = if (key.role == Message.ASSISTANT_ROLE && adjacent.size == 1)
            ContextMessageColumns(db, id, signal, adjacent, proof).adjacentHistory(receipt) else null
        val segments = proposed ?: requireNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", id,
            cancellationSignal = signal) { MessageHistoryCodec.read(it, receipt, scratch) })
        send?.sample()
        sendBudget?.checkSpace()
        val columns = ContextMessageColumns(db, id, signal, segments, proof)
        val protocol = columns.protocol()
        send?.sample()
        sendBudget?.checkSpace()
        val message = Message(key.id, owner, key.run, key.role, columns.blocks(), key.status,
            SQLiteText.read(db, "messages", "error", "id", id, cancellationSignal = signal),
            protocol, segments, createdAt = key.time)
        signal?.throwIfCanceled()
        MessageHistoryCodec.validate(message, receipt)
        send?.rows?.incrementAndGet()
        send?.sample()
        return message
    }

    fun all(frozen: List<Message>? = null, edit: app.daiyu.android.storage.EditHistoryBudget? = null): List<Message> {
        check(sendBudget == null || (edit == null && frozen == null))
        check(edit == null || (frozen == null && evidence == null && db.inTransaction()))
        app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.HISTORY)
        var adjacent = emptyList<MessageHistorySegment>()
        // The writer publishes a new spelling at every commit. Check the hot
        // tail against this snapshot immediately after reading the keys, not
        // after traversing all older receipts. A miss still decodes in order.
        fun proven(key: Key) = evidence?.reuse(owner, key.id, key.run, key.role, key.status, key.time)
        val tail = if (frozen == null && evidence != null) keys.lastOrNull()?.takeIf {
            it.role == Message.ASSISTANT_ROLE && it.status == RunStatus.RUNNING
        } else null
        val verifiedTail = tail?.let { proven(it) }
        return keys.mapIndexed { index, key ->
            signal?.throwIfCanceled()
            edit?.before(key.id)
            val hit = when {
                frozen != null -> null
                key === tail -> verifiedTail
                else -> proven(key)
            }
            hit?.let {
                adjacent = emptyList()
                return@mapIndexed it
            }
            val receipt = ScreenHistoryReceiptReuse(maxEntries = 1)
            val decoded = read(key, adjacent, receipt)
            // A manual compression already owns an immutable snapshot. Never trust its id or
            // digest alone: share only after decoding and comparing every field, timestamps too.
            val message = frozen?.getOrNull(index)?.takeIf { it == decoded } ?: decoded
            scratch.previous(message)
            adjacent = message.historySegments
            // Retain the ordinary representation for adjacency and for caller-owned frozen rows.
            if (frozen == null) {
                if (sendBudget != null) sendBudget.retain(message)
                else if (edit != null) edit.retain(message)
                else {
                    val compact = SharedReceiptProtocol.compact(message)
                    evidence?.retain(compact, receipt) ?: compact
                }
            } else message
        }.also { signal?.throwIfCanceled(); MessageHistory.validate(it); signal?.throwIfCanceled() }
            .also { rows -> if (rows.isNotEmpty()) app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.HISTORY, rows, rows.size.toLong()) }
    }

    /** No blocks, protocol payloads, reasoning or error strings in this index. */
    internal data class Position(val source: Int, val ordinal: Int, val id: MessageId, val runId: RunId,
        val role: String, val createdAt: Long?, val tokens: Long, val blocksCut: Boolean)

    fun positions(measure: Boolean): List<Position> {
        check(db.inTransaction())
        val byId = keys.associateBy { it.id }
        check(byId.size == keys.size)
        val claimed = hashSetOf<Pair<RunId, MessageId>>()
        val result = ArrayList<Position>(keys.size)
        keys.forEachIndexed { source, key ->
            val row = read(key)
            // The SQL primary key guarantees one physical owner. Cross-row invariants
            // are the unique (run, supplement) claims and exact standalone matches.
            // Validate actual bytes/fields before discarding either side, in either order.
            for (segment in row.historySegments) if (segment.role == Message.USER_ROLE) {
                require(claimed.add(row.runId to segment.messageId)) { "补充消息被多个历史片段引用" }
                val standalone = byId[segment.messageId]?.takeIf { it.run == row.runId } ?: continue
                MessageHistory.validate(listOf(row, read(standalone)))
            }
            MessageHistory.expand(listOf(row)).forEachIndexed { ordinal, message ->
                val time = message.createdAt ?: byId[message.id]?.takeIf { it.run == row.runId }?.time
                result.add(Position(source, ordinal, message.id, message.runId, message.role, time,
                    if (measure) estimateTokens(listOf(message)) else 0L, TokenTailCompression.blocksCut(message)))
            }
        }
        // A standalone can precede its owner. Suppress it only after seeing all claims.
        return if (claimed.isEmpty()) result else result.filterNot {
            keys[it.source].role == Message.USER_ROLE && (it.runId to it.id) in claimed
        }
    }

    /** Consumed inside the same transaction. Even a cut within an owner must preserve
     * segment order, independent supplement time, and original (not model-projected) data. */
    fun messages(positions: List<Position>, start: Int, end: Int): Sequence<Message> = sequence {
        var cursor = start
        while (cursor < end) {
            check(db.inTransaction())
            val source = positions[cursor].source
            val logical = MessageHistory.expand(listOf(read(keys[source])))
            while (cursor < end && positions[cursor].source == source) {
                val position = positions[cursor++]
                val message = logical[position.ordinal]
                check(message.id == position.id && message.runId == position.runId && message.role == position.role)
                yield(if (message.createdAt == position.createdAt) message else message.copy(createdAt = position.createdAt))
            }
        }
    }
}
