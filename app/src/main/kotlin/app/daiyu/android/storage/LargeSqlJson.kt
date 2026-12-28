package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteRawStatement
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.RunCheckpoint
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import org.json.JSONObject

internal typealias JsonSink = (ByteArray, Int, Int) -> Unit

/** Transaction-local UTF-8 producer. Bind one slab at a time, never an intermediate
 * row. A balanced concatenation bounds copy depth to six at the 64 MiB limit.
 * SQLite joins raw bytes (even split UTF-8) before the final TEXT conversion. */
internal class LargeSqlJson(val size: Int, private val padding: Int, private val emit: (JsonSink) -> Unit) {
    init { require(size in 1..RunCheckpointCodec.MAX_BYTES && padding in 0 until size) }
    private val parts = (size + SLAB - 1) / SLAB
    fun expression(): String {
        fun join(n: Int): String = if (n == 1) "?" else "(${join(n / 2)}||${join(n - n / 2)})"
        return "CAST(${join(parts)} AS TEXT)"
    }

    internal fun chunks(slab: ByteArray, consume: (Int, Int) -> Unit) {
        require(slab.size == SLAB)
        var offset = 0
        var used = 0
        fun flush() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            consume(offset, used)
            offset += used
            used = 0
        }
        emit { bytes, start, count ->
            check(count in 0..(size - padding - offset - used))
            var pos = start
            while (pos < start + count) {
                val n = minOf(start + count - pos, SLAB - used)
                bytes.copyInto(slab, used, pos, pos + n)
                pos += n
                used += n
                if (used == SLAB) flush()
            }
        }
        check(offset + used == size - padding)
        while (offset + used < size) {
            val end = minOf(SLAB, size - offset)
            slab.fill(32, used, end)
            used = end
            if (used == SLAB) flush()
        }
        if (used != 0) flush()
        check(offset == size)
    }

    @android.annotation.TargetApi(35)
    fun bind(statement: SQLiteRawStatement, index: Int, slab: ByteArray): Int {
        var next = index
        chunks(slab) { _, count -> statement.bindBlob(next++, slab, 0, count) }
        check(next == index + parts)
        return next
    }

    private class Different : RuntimeException()

    // Always open a new statement. No digest, prefix, previous UPDATE or in-memory
    // layout is a receipt, including when a trigger only modifies the last space.
    @android.annotation.TargetApi(35)
    fun matches(db: SQLiteDatabase, id: String, slab: ByteArray): Boolean {
        check(db.inTransaction())
        val actual = ByteArray(64 * 1024)
        return try {
            db.createRawStatement("SELECT CAST(payload AS BLOB) FROM runtime_checkpoints WHERE message_id=?").use { query ->
                query.bindText(1, id)
                if (!query.step() || query.getColumnLength(0) != size) return@use false
                chunks(slab) { offset, count ->
                    var at = 0
                    while (at < count) {
                        val n = minOf(actual.size, count - at)
                        check(query.readColumnBlob(0, actual, 0, n, offset + at) == n)
                        if (!java.util.Arrays.equals(slab, at, at + n, actual, 0, n)) throw Different()
                        at += n
                    }
                }
                true
            }
        } catch (_: Different) { false }
        finally { actual.fill(0); slab.fill(0) }
    }

    companion object {
        const val SLAB = 1024 * 1024

        @android.annotation.TargetApi(35)
        fun updateColumns(db: SQLiteDatabase, m: Message, columns: List<Pair<String, LargeSqlJson>>, slab: ByteArray) {
            check(db.inTransaction() && m.status == RunStatus.RUNNING && m.error == null && columns.isNotEmpty())
            val sets = columns.joinToString("") { (name, value) ->
                require(name == "blocks" || name == "protocol" || name == "history_segments")
                ",$name=${value.expression()}"
            }
            val sql = "UPDATE messages SET status=?,error=?$sets " +
                "WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' AND status='RUNNING'"
            try {
                db.createRawStatement(sql).use { stmt ->
                    stmt.bindText(1, m.status.name)
                    stmt.bindNull(2)
                    var next = 3
                    for ((_, value) in columns) next = value.bind(stmt, next, slab)
                    stmt.bindText(next++, m.id.value)
                    stmt.bindText(next++, m.conversationId.value)
                    stmt.bindText(next, m.runId.value)
                    check(!stmt.step() && db.lastChangedRowCount.toLong() == 1L) { "运行消息已结束，拒绝迟到检查点" }
                }
            } finally { slab.fill(0) }
        }
    }
}

/** A bounded recipe for the exact prior spelling. No JSONObject, message, working
 * buffer or strong reference to a large leaf can escape into this receipt. */
internal class LargeCheckpointRecipe private constructor(
    private val size: Int, private val padding: Int, private val literals: ByteArray,
    private val offsets: IntArray, private val leaves: Array<WeakReference<String>>,
) {
    val charge get() = 256 + literals.size + 96 * offsets.size
    fun resolve(): LargeSqlJson? {
        val pinned = ArrayList<String>(leaves.size)
        for (leaf in leaves) pinned.add(leaf.get() ?: return null)
        return LargeSqlJson(size, padding) { sink ->
            val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
            var from = 0
            for (i in offsets.indices) {
                sink(literals, from, offsets[i] - from)
                writer.emitStringBody(pinned[i], sink)
                from = offsets[i]
            }
            sink(literals, from, literals.size - from)
        }
    }

    private class TooWide : RuntimeException()
    companion object {
        private const val LIMIT = 2 * 1024 * 1024
        const val LEAF = 4096
        fun capture(root: JSONObject, size: Int, padding: Int): LargeCheckpointRecipe? {
            val literal = ByteArrayOutputStream(8192)
            val positions = ArrayList<Int>()
            val strings = ArrayList<WeakReference<String>>()
            val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
            return try {
                writer.emitLarge(root, divert = { text ->
                    if (strings.size == 4096 || literal.size() > LIMIT - 256 - 96 * (strings.size + 1)) throw TooWide()
                    positions.add(literal.size())
                    strings.add(WeakReference(text))
                }) { bytes, start, length ->
                    if (length > LIMIT - 256 - 96 * strings.size - literal.size()) throw TooWide()
                    literal.write(bytes, start, length)
                }
                LargeCheckpointRecipe(size, padding, literal.toByteArray(), positions.toIntArray(), strings.toTypedArray())
            } catch (_: TooWide) { null } // still stream the full tree; no cache admission
        }
    }
}

/** One noninitial RUNNING UPDATE only. The original, fully measured normalized
 * tree remains private to this operation and supplies the independent readback. */
internal class LargeCheckpoint(root: JSONObject, val size: Int, padding: Int) {
    val slab = ByteArray(LargeSqlJson.SLAB)
    private val full = LargeSqlJson(size, padding) { sink ->
        CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false).emitLarge(root, sink = sink)
    }
    private val recipe = LargeCheckpointRecipe.capture(root, size, padding)
    private val spelling = recipe?.resolve()
    val receipt get() = recipe?.takeIf { spelling != null }

    @android.annotation.TargetApi(35)
    fun update(db: SQLiteDatabase, checkpoint: RunCheckpoint, process: String, prior: RuntimeCheckpointStamp) {
        val m = checkpoint.message
        check(db.inTransaction() && m.status == RunStatus.RUNNING && prior.belongsTo(m, checkpoint.owner, process) &&
            prior.revision == checkpoint.revision - 1)
        val value = spelling ?: full
        val sql = "UPDATE runtime_checkpoints SET message_id=?,conversation_id=?,run_id=?,owner=?,revision=?,phase=?," +
            "process_owner=?,payload=${value.expression()} WHERE message_id=? AND owner=? AND revision=? " +
            "AND phase!='TERMINAL' AND process_owner=?"
        try {
            db.createRawStatement(sql).use { stmt ->
                stmt.bindText(1, m.id.value)
                stmt.bindText(2, m.conversationId.value)
                stmt.bindText(3, m.runId.value)
                stmt.bindText(4, checkpoint.owner)
                stmt.bindLong(5, checkpoint.revision)
                stmt.bindText(6, checkpoint.phase.name)
                stmt.bindText(7, process)
                var i = value.bind(stmt, 8, slab)
                stmt.bindText(i++, prior.message)
                stmt.bindText(i++, prior.owner)
                stmt.bindLong(i++, prior.revision)
                stmt.bindText(i, prior.process)
                check(!stmt.step() && db.lastChangedRowCount.toLong() == 1L)
            }
            check(full.matches(db, m.id.value, slab)) { "检查点写入回执不一致" }
        } finally { slab.fill(0) }
    }
}
