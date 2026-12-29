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
            // Force the independent multi-segment column readers with padding. The
            // escaped body, final protocol token and segment must all be identical.
            val input = app.daiyu.android.storage.HistoryStringReader.Scratch(
                sendBudget = app.daiyu.android.storage.SendHistoryBudget({ false }))
            val columns = ContextMessageColumns(db, id.value, null, row.historySegments, scratch,
                sendStrings = input)
            check(columns.protocol() == protocol && columns.blocks() == row.blocks)
            try {
                db.execSQL("UPDATE messages SET protocol=protocol||'[]' WHERE id='m'")
                val accepted = try { match() } catch (_: java.io.IOException) { false }
                    catch (_: IllegalArgumentException) { false }
                check(!accepted)
            } finally {
                db.execSQL("UPDATE messages SET protocol=substr(protocol,1,length(protocol)-2) WHERE id='m'")
            }
            check(match())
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

/** Exercise the real UPDATE, both post-write BLOB proofs and fresh cold reads. */
internal fun verifyHistoryOnlyRotation(context: Context) {
    check(context.packageName == "app.daiyu.android.synthetic")
    val store = ConversationDatabase(context)
    val owner = ConversationId("history-rotation")
    val user = Message(MessageId("q"), owner, RunId("r"), Message.USER_ROLE,
        listOf(MessageBlock.Text("q", "question")), RunStatus.COMPLETED, createdAt = 12L)
    val first = user.copy(id = MessageId("answer"), role = Message.ASSISTANT_ROLE,
        blocks = emptyList(), status = RunStatus.RUNNING, createdAt = 13L)
    fun reply(n: Int, suffix: String = "Aa"): Message {
        val parts = listOf(MessageBlock.Text("body", "x".repeat(160000) + "中🙂" + suffix))
        return first.copy(blocks = parts, historySegments = listOf(MessageHistorySegment(first.id, first.role,
            parts, createdAt = first.createdAt, reportedReasoning = listOf(ReportedReasoning("r", "line-$n")))))
    }
    val counters = app.daiyu.android.diagnostics.CheckpointPressure()
    val writer = app.daiyu.android.storage.CheckpointJsonWriter(
        checkpointBuffers = app.daiyu.android.storage.RuntimeCheckpointReuse { counters })
    SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,conversation_id TEXT," +
            "run_id TEXT,role TEXT,blocks TEXT,status TEXT,error TEXT,protocol TEXT,history_segments TEXT,created_at INTEGER)")
        db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY)")
        db.execSQL("INSERT INTO conversations VALUES(?)", arrayOf(owner.value))
        listOf(user, first).forEach { db.insertOrThrow("messages", null, ContextService.messageValues(it)) }
        app.daiyu.android.storage.CommitMessageDecodeReuse().use { cache ->
            cache.enablePacking(rotatingRows = true)
            fun write(value: Message, commit: Boolean = true) {
                db.beginTransaction()
                try {
                    store.writeRuntimeMessage(db, value, cache, writer, allowUnchanged = true)
                    check(store.storedMessage(db, owner, first.id.value) == value)
                    if (commit) db.setTransactionSuccessful()
                } finally { db.endTransaction(); writer.releaseColumns() }
                if (commit) cache.committed(first.id.value)
            }
            write(reply(0))
            val fresh = counters.freshColumnBytes.get()
            check(fresh >= 320000L)
            for (i in 1..4) write(reply(i))
            check(counters.freshColumnBytes.get() == fresh && counters.reusedColumnBytes.get() >= 640000L)
            write(reply(5), commit = false)
            db.beginTransaction()
            try {
                check(store.runtimeMessage(db, first, cache) == reply(4))
                check(store.storedMessage(db, owner, first.id.value) == reply(4))
            } finally { db.endTransaction() }
            write(reply(6, "BB"))
            db.execSQL("CREATE TRIGGER alter_body AFTER UPDATE OF history_segments ON messages BEGIN " +
                "UPDATE messages SET blocks='not-json' WHERE id='answer'; END")
            db.beginTransaction()
            try {
                val failed = runCatching {
                    store.writeRuntimeMessage(db, reply(7, "BB"), cache, writer, allowUnchanged = true)
                }.exceptionOrNull()
                check(failed is Exception)
                check(db.compileStatement("SELECT count(*) FROM messages WHERE blocks='not-json'").use { it.simpleQueryForLong() } == 1L)
            } finally { db.endTransaction(); writer.releaseColumns() }
            db.execSQL("DROP TRIGGER alter_body")
            check(store.storedMessage(db, owner, first.id.value) == reply(6, "BB"))
            write(reply(8, "BB"))
        }
    }
    android.util.Log.i("DaiyuHistoryCheck", "history_only=4 reused=1 trigger=1 rollback=1")
}
