package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ConversationId

/** A transactional change witness for each row, including direct SQL writers. */
internal class ChatRowRevision {
    data class Entry(val revision: Long, val message: Message, val wireBytes: Long)
    private var owner: ConversationId? = null
    private var entries = emptyMap<String, Entry>()
    @Synchronized fun snapshot(id: ConversationId): Map<String, Entry> = if (owner == id) entries else emptyMap()
    // A validated text-only row can be too expensive to retain, but decoding
    // its full provider history again cannot add any attachment. Retain only
    // its bounded identity and positive physical revision, never a row or file.
    private var withoutMedia = emptyMap<String, Long>()
    @Synchronized fun emptyMediaRevision(id: ConversationId, key: String): Long? =
        if (owner == id) withoutMedia[key] else null

    private fun noMedia(message: Message): Boolean {
        fun absent(blocks: List<MessageBlock>) = blocks !is ColdHistoryList<*> && blocks.all {
            when (it) {
                is MessageBlock.Image, is MessageBlock.Video -> false
                is MessageBlock.Text, is MessageBlock.Tool -> true
            }
        }
        return absent(message.blocks) && message.historySegments.all { absent(it.blocks) }
    }

    @Synchronized fun put(id: ConversationId, rows: Map<String, Entry>) {
        withoutMedia = buildMap {
            for ((key, entry) in rows.entries.asSequence().take(ChatHistoryPayload.MAX_ROWS)) {
                if (entry.revision > 0L && key.length <= 200 && entry.message.conversationId == id &&
                    entry.message.id.value == key && noMedia(entry.message)) put(key, entry.revision)
            }
        }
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
    @Synchronized fun clear() { owner = null; entries = emptyMap(); withoutMedia = emptyMap() }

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
