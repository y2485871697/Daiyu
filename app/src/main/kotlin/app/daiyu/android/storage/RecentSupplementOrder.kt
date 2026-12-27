package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.references.MessageQuote

/** The physical page (including its first sequence number) must stay intact for
 * paging, actions and receipts. Only the chat projection defers mirror bubbles. */
internal class RecentSupplementOrder private constructor(
    private val source: List<Pair<Long, Message>>,
    val deferred: Set<String>,
) : AbstractList<Pair<Long, Message>>() {
    override val size get() = source.size
    override fun get(index: Int) = source[index]

    companion object {
        fun hydrated(db: SQLiteDatabase, conversation: ConversationId, rows: List<Pair<Long, Message>>): List<Pair<Long, Message>> {
            val deferred = keys(db, conversation, rows, { it.runId.value }, { it.role }, { it.id.value })
            return if (deferred.isEmpty()) rows else RecentSupplementOrder(rows, deferred)
        }

        fun display(db: SQLiteDatabase, conversation: ConversationId, rows: List<Pair<Long, MessageDisplayRow>>) =
            keys(db, conversation, rows, { it.runId.value }, { it.role }, { it.id.value })

        // A run normally has its reply in this page. Only unmatched user runs
        // need an older-owner lookup, on the same snapshot as the page read.
        private inline fun <T> keys(db: SQLiteDatabase, conversation: ConversationId, rows: List<Pair<Long, T>>,
            run: (T) -> String, role: (T) -> String, id: (T) -> String): Set<String> {
            val before = rows.firstOrNull()?.first ?: return emptySet()
            val local = hashSetOf<String>()
            for ((_, row) in rows) if (role(row) == Message.ASSISTANT_ROLE) local.add(run(row))
            var candidates: MutableMap<String, MutableSet<String>>? = null
            for ((_, row) in rows) if (role(row) == Message.USER_ROLE && run(row) !in local) {
                val users = candidates ?: mutableMapOf<String, MutableSet<String>>().also { candidates = it }
                users.getOrPut(run(row)) { hashSetOf() }.add(id(row))
            }
            return earlier(db, conversation, before, candidates ?: return emptySet())
        }

        private fun earlier(db: SQLiteDatabase, conversation: ConversationId, before: Long,
            candidates: Map<String, Set<String>>): Set<String> {
            check(db.inTransaction())
            val binds = candidates.keys.joinToString(",") { "?" }
            val args = (listOf(conversation.value, before.toString(), Message.ASSISTANT_ROLE) + candidates.keys).toTypedArray()
            val found = hashSetOf<String>()
            db.rawQuery("SELECT id,run_id,${SQLiteText.historyLengthSql(db)} FROM messages " +
                "WHERE conversation_id=? AND seq<? AND role=? AND run_id IN ($binds)", args).use { cursor ->
                while (cursor.moveToNext()) {
                    val bytes = cursor.getLong(2)
                    if (bytes <= 2L) continue
                    val run = cursor.getString(1)
                    val wanted = candidates.getValue(run)
                    // Same identity-only, streaming scan as the archive index. A
                    // shared run or a matching timestamp alone never hides a user.
                    for (user in ChatHistoryIndex.readSegments(db, cursor.getString(0), bytes, null)) {
                        if (user in wanted) found.add(MessageQuote.turnKey(conversation.value, run, user, 0))
                    }
                }
            }
            return found
        }
    }
}
