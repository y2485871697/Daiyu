package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.lang.ref.WeakReference
import org.json.JSONObject

internal typealias JsonSink = (ByteArray, Int, Int) -> Unit

/** Transaction-local UTF-8 producer. Stream the prior comparison, not a SQL
 * concatenation tree: the latter holds bound blobs AND native intermediates. */
internal class LargeSqlJson(val size: Int, private val padding: Int,
    private val restore: (() -> Message?)? = null, private val emit: (JsonSink) -> Unit) {
    init { require(size in 1..RunCheckpointCodec.MAX_BYTES && padding in 0 until size) }

    // Only a candidate for the separate, fresh three-column SQL comparison.
    fun rowHint(): Message? = heapSite(HeapSite.WORK_REBUILD_ROW, size, 5) { restore?.invoke() }

    internal fun chunks(slab: ByteArray, consume: (Int, Int) -> Unit) {
        // One chunk choice for the whole comparison, even if pressure changes.
        require(slab.size in 1..SLAB)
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
                val n = minOf(start + count - pos, slab.size - used)
                bytes.copyInto(slab, used, pos, pos + n)
                pos += n
                used += n
                if (used == slab.size) flush()
            }
        }
        check(offset + used == size - padding)
        while (offset + used < size) {
            val end = minOf(slab.size, size - offset)
            slab.fill(32, used, end)
            used = end
            if (used == slab.size) flush()
        }
        if (used != 0) flush()
        check(offset == size)
    }

    // A single, already retired checkpoint binding. Each SQL parameter owns
    // its bound copy before the next column overwrites the same range.
    internal fun writeInto(released: ByteArray) {
        require(size <= released.size)
        var at = 0
        emit { bytes, start, count ->
            check(count in 0..(size - padding - at))
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            bytes.copyInto(released, at, start, start + count)
            at += count
        }
        check(at == size - padding)
        released.fill(32, at, size)
    }

    private class Different : RuntimeException()

    // Always open a new statement. No digest, prefix, previous UPDATE or in-memory
    // layout is a receipt, including when a trigger only modifies the last space.
    @android.annotation.TargetApi(35)
    fun matches(db: SQLiteDatabase, id: String, slab: ByteArray): Boolean {
        check(db.inTransaction())
        val actual = ByteArray(slab.size)
        return try {
            db.createRawStatement("SELECT CAST(payload AS BLOB) FROM runtime_checkpoints WHERE message_id=?").use { query ->
                query.bindText(1, id)
                if (!query.step() || query.getColumnLength(0) != size) return@use false
                chunks(slab) { offset, count ->
                    check(query.readColumnBlob(0, actual, 0, count, offset) == count)
                    if (!java.util.Arrays.equals(slab, 0, count, actual, 0, count)) throw Different()
                }
                true
            }
        } catch (_: Different) { false }
        finally { actual.fill(0); slab.fill(0) }
    }

    companion object {
        const val SLAB = 64 * 1024

        @android.annotation.TargetApi(35)
        fun updateColumns(db: SQLiteDatabase, m: Message, columns: List<Pair<String, LargeSqlJson>>, released: ByteArray) {
            check(db.inTransaction() && m.status == RunStatus.RUNNING && m.error == null && columns.isNotEmpty())
            check(released.size > ChatCacheBudget.CHECKPOINT_BYTES)
            val sets = columns.joinToString("") { (name, value) ->
                require(name == "blocks" || name == "protocol" || name == "history_segments")
                require(value.size <= released.size)
                ",$name=CAST(? AS TEXT)"
            }
            val sql = "UPDATE messages SET status=?,error=?$sets " +
                "WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' AND status='RUNNING'"
            try {
                db.createRawStatement(sql).use { stmt ->
                    stmt.bindText(1, m.status.name)
                    stmt.bindNull(2)
                    var next = 3
                    for ((name, value) in columns) {
                        heapSite(HeapSite.RANGE_COLUMN, value.size, SQLiteText.diagnosticField("messages", name)) {
                            value.writeInto(released)
                            stmt.bindBlob(next++, released, 0, value.size)
                        }
                    }
                    stmt.bindText(next++, m.id.value)
                    stmt.bindText(next++, m.conversationId.value)
                    stmt.bindText(next, m.runId.value)
                    check(!stmt.step() && db.lastChangedRowCount.toLong() == 1L) { "运行消息已结束，拒绝迟到检查点" }
                }
            } finally { released.fill(0) }
        }
    }
}

/** A bounded recipe for the exact prior spelling. No JSONObject, message, working
 * buffer or strong reference to a large leaf can escape into this receipt. */
internal class LargeCheckpointRecipe private constructor(
    private val size: Int, private val padding: Int, private val literals: ByteArray,
    private val offsets: IntArray, private val ordinals: IntArray, private val leaves: Array<WeakReference<String>>,
) {
    val charge get() = 256 + literals.size + COST * offsets.size
    fun resolve(): LargeSqlJson? {
        val pinned = ArrayList<String>(leaves.size)
        for (leaf in leaves) pinned.add(leaf.get() ?: return null)
        return LargeSqlJson(size, padding, restore = { restoreRow(pinned) }) { sink ->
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

    // GC may have cleared the old Message while its immutable leaves are
    // still live in the next revision. Restore only from this matched recipe,
    // never from the next tail. Count real empty strings (including names)
    // and diverted ones together: no sentinel or user string can select a leaf.
    private fun restoreRow(pinned: List<String>): Message? {
        if (literals.size > 256 * 1024) return null // bound transient parser work as well as retention
        var ordinal = 0
        var next = 0
        val parsed = JsonReader(literals.inputStream().reader(Charsets.UTF_8)).use { reader ->
            reader.strictness = Strictness.STRICT
            val value = readJsonValue(reader, 0, Int.MAX_VALUE, restore = { text ->
                if (text.isNotEmpty()) text else {
                    val position = ordinal++
                    if (next < ordinals.size && ordinals[next] == position) pinned[next++] else text
                }
            }, preserveInt = true)
            check(reader.peek() == JsonToken.END_DOCUMENT && next == pinned.size)
            value as JSONObject
        }
        val root = CheckpointStringPool.unpack(parsed, RunCheckpointCodec.MAX_BYTES)
        return ArchiveCodec.decodeCheckpointArray(root.getJSONArray("message")).single()
    }

    private class TooWide : RuntimeException()
    companion object {
        private const val LIMIT = 2 * 1024 * 1024
        private const val COST = 112
        const val LEAF = 4096
        fun capture(root: JSONObject, size: Int, padding: Int, memory: DmrCheckpoint? = null): LargeCheckpointRecipe? {
            if ((memory?.pressure() ?: 0) > 0) return null
            // Count only literals and diverted leaf positions. Neither pass copies
            // the large leaves. Avoid a doubling stream plus its toByteArray copy.
            val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
            var count = 0
            var bytes = 0
            try {
                writer.emitLarge(root, divert = { text ->
                    if (text.isNotEmpty()) {
                        if (++count > 4096 || bytes > LIMIT - 256 - COST * count) throw TooWide()
                    }
                }) { _, _, length ->
                    if (length > LIMIT - 256 - COST * count - bytes) throw TooWide()
                    bytes += length
                }
            } catch (_: TooWide) { return null }
            if (memory?.speculate(256L + bytes + COST * count) == false) return null
            val literals = ByteArray(bytes)
            val positions = IntArray(count)
            val ordinals = IntArray(count)
            val strings = arrayOfNulls<WeakReference<String>>(count)
            var offset = 0
            var ordinal = 0
            var next = 0
            writer.emitLarge(root, divert = { text ->
                if (text.isNotEmpty()) {
                    positions[next] = offset
                    ordinals[next] = ordinal
                    strings[next++] = WeakReference(text)
                }
                ordinal++
            }) { data, start, length ->
                data.copyInto(literals, offset, start, start + length)
                offset += length
            }
            check(offset == bytes && next == count)
            return LargeCheckpointRecipe(size, padding, literals, positions, ordinals, strings.requireNoNulls())
        }
    }
}

/** Delay the single direct output until after prior SQL proof / cold decode.
 * Drop the producer at first use. Neither it nor the binding enters the cache. */
internal class LargeCheckpoint(val size: Int, val receipt: LargeCheckpointRecipe?, encode: () -> ByteArray) {
    private var pending: (() -> ByteArray)? = encode
    fun finish(): ByteArray {
        val producer = checkNotNull(pending)
        pending = null
        return producer().also { check(it.size == size) }
    }
}
