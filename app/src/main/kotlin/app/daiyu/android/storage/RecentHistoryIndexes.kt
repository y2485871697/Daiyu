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

    fun near(db: SQLiteDatabase, id: ConversationId, before: Long, limit: Int, transfer: NearDisplaySegments? = null): ChatHistoryIndex? {
        val prior = synchronized(this) { saved[id] }
        return ChatHistoryIndex.readNear(db, id, before, limit, prior, transfer)
    }

    fun read(db: SQLiteDatabase, id: ConversationId, previous: ChatHistoryIndex?, stats: IndexReadStats?): ChatHistoryIndex {
        if (db.inTransaction()) return ChatHistoryIndex.read(db, id, null, stats)
        val epoch: Long
        // A progressive preview may cover only a few rows before the reading edge.
        // Keep the last full index available for rows missing or stale in that preview.
        val recent = synchronized(this) {
            epoch = generation
            saved[id]
        }
        // Never hold the cache lock while waiting for SQLite or walking strings.
        val next = ChatHistoryIndex.read(db, id, previous, stats, recent)
        val small = fits(next)
        synchronized(this) {
            if (generation == epoch && !Thread.currentThread().isInterrupted) {
                saved.remove(id)
                if (small) {
                    if (saved.size == 2) saved.remove(saved.keys.first())
                    saved[id] = next
                }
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
