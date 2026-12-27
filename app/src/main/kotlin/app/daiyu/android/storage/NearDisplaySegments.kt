package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray

/** Worker-local transfer for ONE near batch. No reference from any published index,
 * display receipt or gallery. The consumer must first verify the physical revision
 * inside its own transaction, even for an identical message id. */
internal class NearDisplaySegments(traceFirst: Boolean = false) {
    // No row identity or content leaves the worker.
    enum class Boundary { EMPTY, AMBIGUOUS, ALIGNED }
    var boundary: Boundary? = null
    private class Entry(val revision: Long, val segments: JSONArray, val slice: HistoryDisplaySlice.Hit? = null)
    private val pending = HashMap<String, Entry>()
    // Replay-only. Split SQL copying from decoding without exposing a row identifier.
    val timing = if (traceFirst || onPhase != null) IndexReadStats(timing = true) else null
    private var owner: SQLiteDatabase? = null
    var useSlices = false
    var sliceHits = 0
        private set

    fun slice(db: SQLiteDatabase, id: String, revision: Long): Long? {
        if (!useSlices || revision <= 0 || pending.size >= 4 || db === replaySeparateDb ||
            (owner != null && owner !== db)) return null
        val hit = HistoryDisplaySlice.read(db, id) ?: return null
        owner = db
        pending[id] = Entry(revision, hit.tree, hit)
        sliceHits++
        return hit.bytes
    }

    // Only try very small display trees in protocol-heavy rows. Gson may have one
    // buffer of lookahead per skip, so cap both skips and charged input. On overflow
    // fall back to the original metadata-only scanner (never truncate a body).
    // A policy limit, not an unreadable SQL column. Only this exact signal
    // allows a second decoder on the already pinned row / original first chunk.
    internal class BudgetExceeded : RuntimeException()
    internal var metadataFallbacks = 0
        private set
    class Budget(source: java.io.Reader) : java.io.FilterReader(source) {
        private var left = 8192
        private var skips = 0
        private var skipping = false
        override fun read(buffer: CharArray, off: Int, len: Int): Int {
            val n = super.read(buffer, off, len)
            if (!skipping && n > 0) { left -= n; if (left < 0) throw BudgetExceeded() }
            return n
        }
        fun protocol(skip: () -> Unit) {
            if (++skips > 8) throw BudgetExceeded()
            skipping = true
            try { skip() } finally { skipping = false }
        }
    }

    fun scan(db: SQLiteDatabase, id: String, revision: Long, bytes: Long): List<String>? {
        if (revision <= 0 || bytes < SQLiteText.CHUNK_BYTES || pending.size >= 4 ||
            (owner != null && owner !== db) || db === replaySeparateDb) return null
        var scanningIds = false
        return try {
            var candidate: JSONArray? = null
            val ids = SQLiteText.readSegments(db, id, bytes, timing, displayProjection = true,
                onBudget = { source ->
                    scanningIds = true
                    metadataFallbacks++
                    ChatHistoryIndex.scanIds(source, id)
                }) {
                val source = Budget(it)
                val tree = MessageDisplayStore.stripProtocols(source, source)
                val names = List(tree.length()) { i -> tree.getJSONObject(i).get("message_id") as String }
                candidate = tree
                names
            } ?: return null
            // Publish only a complete display tree, after successful strict EOF.
            candidate?.let { tree ->
                owner = db
                pending[id] = Entry(revision, tree)
            }
            ids
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
        catch (_: Exception) {
            // A failed strict ID pass has the same result as readSegments on corrupt data.
            // Only a projection-only failure still needs the independent metadata reader.
            if (scanningIds) emptyList() else null
        }
    }

    // The transaction below may only group rows whose nontrivial segment
    // projections already reached strict EOF. Never batch an overflow scan.
    fun readyForGroup(db: SQLiteDatabase, row: ChatHistoryIndex.Row): Boolean =
        owner === db && row.revision > 0 && (row.segmentBytes in 0L..2L || pending[row.id]?.revision == row.revision)

    fun restoreSlice(db: SQLiteDatabase, row: ChatHistoryIndex.Row) {
        check(db.inTransaction())
        if (row.id in pending) return
        val bytes = slice(db, row.id, row.revision) ?: return
        if (bytes != row.segmentBytes) {
            pending.remove(row.id)
            sliceHits--
            return
        }
        onPhase?.invoke("restored_slice", bytes, 0L)
    }

    fun verifiedSlice(db: SQLiteDatabase, row: ChatHistoryIndex.Row): HistoryDisplaySlice.Hit? {
        check(db.inTransaction())
        if (db !== owner) return null
        return pending[row.id]?.takeIf { it.revision == row.revision }?.slice
    }

    fun take(db: SQLiteDatabase, row: ChatHistoryIndex.Row): JSONArray? {
        check(db.inTransaction())
        if (db !== owner) return null
        val item = pending.remove(row.id) ?: return null
        if (item.revision != row.revision) return null
        return item.segments
    }

    companion object {
        @Volatile var replaySeparateDb: SQLiteDatabase? = null
        @Volatile var onPhase: ((String, Long, Long) -> Unit)? = null
        @Volatile var onReuse: (() -> Unit)? = null
    }
}
