package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.ConversationId

/** A transactional change witness for each row, including direct SQL writers. */
internal class ChatRowRevision {
    data class Entry(val revision: Long, val message: Message, val wireBytes: Long)
    private var owner: ConversationId? = null
    private var entries = emptyMap<String, Entry>()
    @Synchronized fun snapshot(id: ConversationId): Map<String, Entry> = if (owner == id) entries else emptyMap()
    @Synchronized fun put(id: ConversationId, rows: Map<String, Entry>) {
        owner = id
        var remaining = HistoryMemoryBudget.current().retainedRowBytes
        entries = rows.entries.asSequence().take(ChatHistoryPayload.MAX_ROWS)
            .filter {
                // One large, uncacheable receipt must not exhaust the budget for the
                // rest of this page. This never changes page admission or wire costs.
                val charge = ChatHistoryPayload.retained(it.value.message)
                if (charge > remaining) false else { remaining -= charge; true }
            }
            .associate { it.key to it.value }
    }
    @Synchronized fun clear() { owner = null; entries = emptyMap() }

    companion object {
        fun install(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS chat_row_revision(message_id TEXT PRIMARY KEY,revision INTEGER NOT NULL)")
            for (change in listOf("INSERT", "UPDATE", "DELETE")) {
                val remove = if (change == "INSERT") "" else "DELETE FROM chat_row_revision WHERE message_id=OLD.id;"
                val add = if (change == "DELETE") "" else "INSERT OR REPLACE INTO chat_row_revision SELECT NEW.id,revision FROM retained_display_revision WHERE id=1;"
                // Increment here independently of trigger ordering; versions cannot be reused on delete/reinsert.
                db.execSQL("CREATE TRIGGER IF NOT EXISTS chat_row_$change AFTER $change ON messages BEGIN UPDATE retained_display_revision SET revision=revision+1 WHERE id=1; $remove $add END")
            }
        }
    }
}
