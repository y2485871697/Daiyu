package app.daiyu.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ContextMessageColumns
import app.daiyu.android.context.ContextService
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationDatabase

/** Real SQLite on the isolated handset only. No application database is opened. */
internal fun verifyLargeSendRead(context: Context) {
    check(context.packageName == "app.daiyu.android.synthetic")
    val store = ConversationDatabase(context)
    val owner = ConversationId("read-test")
    val id = MessageId("m")
    val first = MessageBlock.Text("p", "界/😃\\\"\n".repeat(230_000))
    val tail = MessageBlock.Text("t", "end")
    val protocol = listOf("p".repeat(550_000), "tail")
    val row = Message(id, owner, RunId("r"), Message.ASSISTANT_ROLE, listOf(first, tail),
        RunStatus.INTERRUPTED, "error-界", protocol, listOf(
            MessageHistorySegment(id, Message.ASSISTANT_ROLE, listOf(first), protocol.take(1),
                reportedReasoning = listOf(ReportedReasoning("reason", "思考"))),
            MessageHistorySegment(id, Message.ASSISTANT_ROLE, listOf(tail), protocol.takeLast(1))), createdAt = 42L)
    val legacy = Message(MessageId("u"), owner, RunId("r"), Message.USER_ROLE, listOf(first), RunStatus.COMPLETED)
    SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,conversation_id TEXT," +
            "run_id TEXT,role TEXT,blocks TEXT,status TEXT,error TEXT,protocol TEXT,history_segments TEXT,created_at INTEGER)")
        db.beginTransaction()
        try {
            val rows = listOf(legacy, row)
            rows.forEach { db.insertOrThrow("messages", null, ContextService.messageValues(it)) }
            val scratch = ContextMessageColumns.Proof()
            fun match(candidate: Message = row, strict: Boolean = true) =
                store.matchesStoredHistory(db, owner, listOf(legacy, candidate), strict)
            for (strict in listOf(true, false)) {
                check(rows.all { store.provenSendRow(db, owner, it, strict, scratch) })
                check(match(strict = strict))
                check(!match(row.copy(error = null), strict))
                check(!match(row.copy(error = "error-海"), strict))
                check(!match(row.copy(protocolItems = listOf(protocol.first(), "sail")), strict))
                check(!match(row.copy(blocks = listOf(first, tail.copy(text = "and"))), strict))
                check(!match(row.copy(historySegments = row.historySegments.reversed()), strict))
            }
            check(!store.matchesStoredHistory(db, owner, listOf(legacy), true))
            check(!store.matchesStoredHistory(db, owner, rows.reversed(), true))
            db.execSQL("UPDATE messages SET blocks=blocks||'  ',protocol=' '||protocol,history_segments=history_segments||' ' WHERE id='m'")
            check(!store.provenSendRow(db, owner, row, true, scratch))
            check(match() && match(strict = false))
            db.execSQL("CREATE TRIGGER mutate AFTER INSERT ON messages BEGIN UPDATE messages SET " +
                "history_segments=replace(history_segments,'tail','sail') WHERE id='m'; END")
            val next = legacy.copy(id = MessageId("next"), blocks = listOf(tail))
            db.insertOrThrow("messages", null, ContextService.messageValues(next))
            check(!store.matchesStoredHistory(db, owner, rows + next, false))
        } finally { db.endTransaction() }
        check(db.compileStatement("SELECT count(*) FROM messages").use { it.simpleQueryForLong() } == 0L)
    }
    android.util.Log.i("DaiyuHistoryCheck", "send_read=ok multi=ok alternate=ok trigger=ok rollback=ok")
}
