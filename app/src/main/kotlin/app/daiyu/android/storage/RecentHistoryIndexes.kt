package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId

/** Two small metadata snapshots for pane round trips, never a prepared archive,
 * payload, display receipt, activity or strong reference to an open connection.
 * These are only candidates: every physical row is rechecked in the new snapshot. */
internal class RecentHistoryIndexes {
    private val saved = LinkedHashMap<ConversationId, ChatHistoryIndex>()
    private var generation = 0L

    @Synchronized fun clear() { generation++; saved.clear() }

    // A near read can be superseded after SQL commits but before the complete
    // archive reaches Main. Retain only the expensive *identities* in the same
    // two bounded slots. These sparse candidates are never a display window or a
    // prefix: readSnapshot must walk all physical rows and resolve owners again.
    fun near(db: SQLiteDatabase, id: ConversationId, before: Long, limit: Int, transfer: NearDisplaySegments? = null): ChatHistoryIndex? {
        val epoch: Long
        val prior = synchronized(this) {
            epoch = generation
            saved[id]?.takeIf { it.belongsTo(db) }
        }
        val page = ChatHistoryIndex.readNear(db, id, before, limit, prior, transfer) ?: return null
        if (!page.belongsTo(db) || HistoryReadStop.cancelled() || page.rows.size > 512) return page
        val changed = page.rows.filter { row ->
            row.revision > 0 && row.segmentBytes >= SQLiteText.CHUNK_BYTES && row.segments.isNotEmpty() &&
                (prior == null || prior.rows.getOrNull(prior.rows.binarySearchBy(row.seq) { it.seq }) !== row)
        }
        if (changed.isEmpty()) return page
        val rows = ArrayList<ChatHistoryIndex.Row>()
        var i = 0
        for (row in prior?.rows.orEmpty()) {
            while (i < changed.size && changed[i].seq < row.seq) rows.add(changed[i++])
            if (i < changed.size && changed[i].seq == row.seq) rows.add(changed[i++]) else rows.add(row)
        }
        while (i < changed.size) rows.add(changed[i++])
        val hints = ChatHistoryIndex(id, rows, java.lang.ref.WeakReference(db))
        if (fits(hints)) synchronized(this) {
            // A concurrent full refresh, a trim or a close wins over this hint.
            if (epoch == generation && saved[id] === prior && !HistoryReadStop.cancelled()) save(id, hints)
        }
        return page
    }

    private fun save(id: ConversationId, index: ChatHistoryIndex) {
        saved.remove(id)
        if (saved.size == 2) saved.remove(saved.keys.first())
        saved[id] = index
    }

    fun read(db: SQLiteDatabase, id: ConversationId, previous: ChatHistoryIndex?, stats: IndexReadStats?): ChatHistoryIndex {
        if (db.inTransaction()) return ChatHistoryIndex.read(db, id, null, stats)
        val epoch: Long
        val cached = synchronized(this) {
            epoch = generation
            saved[id]?.takeIf { it.belongsTo(db) }
        }
        // An explicit (possibly short) suffix used to hide *all* other known
        // identities. Prefer it, but consult the second source on a miss.
        val prior = previous?.takeIf { it.conversation == id && it.belongsTo(db) }
        val next = ChatHistoryIndex.read(db, id, prior, stats, cached)
        val small = fits(next)
        synchronized(this) {
            if (generation == epoch && !HistoryReadStop.cancelled()) {
                if (small) save(id, next) else saved.remove(id)
            }
        }
        return next
    }

    private fun fits(index: ChatHistoryIndex): Boolean {
        if (index.rows.size !in 1..512) return false
        var budget = 256L * 1024 - 512 - 2L * index.conversation.value.length
        for (row in index.rows) {
            budget -= 448L + 2L * (row.id.length.toLong() + row.role.length + row.run.length + row.key.length)
            if (budget < 0 || row.segments.size > 512) return false
            for (segment in row.segments) {
                budget -= 80L + 2L * segment.length
                if (budget < 0) return false
            }
        }
        return true
    }
}
