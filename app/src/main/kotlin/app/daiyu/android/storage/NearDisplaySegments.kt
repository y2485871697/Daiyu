package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray

/** Worker-local transfer for ONE near batch. No reference from any published index,
 * display receipt or gallery. The consumer must first verify the physical revision
 * inside its own transaction, even for an identical message id. */
internal class NearDisplaySegments {
    // No row identity or content leaves the worker.
    enum class Boundary { EMPTY, AMBIGUOUS, ALIGNED }
    var boundary: Boundary? = null
    private class Entry(val revision: Long, val segments: JSONArray)
    private val pending = HashMap<String, Entry>()
    // Replay-only. Split SQL copying from decoding without exposing a row identifier.
    val timing = onPhase?.let { IndexReadStats(timing = true) }
    private var owner: SQLiteDatabase? = null

    // Only try very small display trees in protocol-heavy rows. Gson may have one
    // buffer of lookahead per skip, so cap both skips and charged input. On overflow
    // fall back to the original metadata-only scanner (never truncate a body).
    class Budget(source: java.io.Reader) : java.io.FilterReader(source) {
        private var left = 8192
        private var skips = 0
        private var skipping = false
        override fun read(buffer: CharArray, off: Int, len: Int): Int {
            val n = super.read(buffer, off, len)
            if (!skipping && n > 0) { left -= n; require(left >= 0) }
            return n
        }
        fun protocol(skip: () -> Unit) {
            require(++skips <= 8)
            skipping = true
            try { skip() } finally { skipping = false }
        }
    }

    fun scan(db: SQLiteDatabase, id: String, revision: Long, bytes: Long): List<String>? {
        if (revision <= 0 || bytes < SQLiteText.CHUNK_BYTES || pending.size >= 4 ||
            (owner != null && owner !== db) || db === replaySeparateDb) return null
        return try {
            val tree = SQLiteText.readSegments(db, id, bytes, timing, displayProjection = true) {
                val source = Budget(it)
                MessageDisplayStore.stripProtocols(source, source)
            } ?: return null
            val ids = List(tree.length()) { tree.getJSONObject(it).get("message_id") as String }
            owner = db
            pending[id] = Entry(revision, tree)
            ids
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
        catch (_: Exception) { null }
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
