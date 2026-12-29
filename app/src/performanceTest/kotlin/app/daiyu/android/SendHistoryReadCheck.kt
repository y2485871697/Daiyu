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


/** On pre-35 SQLite, compare all three fields afresh at each boundary. No app DB. */
internal fun verifyMappedRunningRow(context: Context) {
    check(context.packageName == "app.daiyu.android.synthetic")
    val store = ConversationDatabase(context)
    val owner = ConversationId("wide-local")
    val id = MessageId("active")
    val text = "界".repeat(1_050_000) + "\u0000\"</🙂"
    val parts = List(3) { MessageBlock.Text("b$it", "$it:$text") }
    val protocol = listOf("{\"name\":\"alpha\"}")
    val start = Message(id, owner, RunId("r"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING, createdAt = 42L)
    val row = start.copy(blocks = parts.take(1), protocolItems = protocol, historySegments = listOf(
        MessageHistorySegment(id, start.role, parts, protocol, createdAt = start.createdAt)))
    val writer = app.daiyu.android.storage.CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
    fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
    SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,conversation_id TEXT," +
            "run_id TEXT,role TEXT,blocks TEXT,status TEXT,error TEXT,protocol TEXT,history_segments TEXT,created_at INTEGER)")
        db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY)")
        db.execSQL("INSERT INTO conversations VALUES(?)", arrayOf(owner.value))
        db.insertOrThrow("messages", null, ContextService.messageValues(start))
        var cold = 0L
        var mapped = 0L
        db.beginTransaction()
        try {
            app.daiyu.android.storage.CommitMessageDecodeReuse().use { reuse ->
                store.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true, beforeCheckpoint = start)
                check(reuse.oversizedProofs == 1)
                val begin = allocated()
                check(store.runtimeMessage(db, row, reuse) == row)
                cold = allocated() - begin
                val next = allocated()
                val fresh = store.runtimeMessage(db, row, reuse, row, writer)
                mapped = allocated() - next
                check(fresh == row && fresh !== row && fresh.historySegments !== row.historySegments)
                check(reuse.oversizedProofs == 2 && reuse.retainedEntries == 0)
                store.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true, beforeCheckpoint = fresh)
                check(reuse.oversizedProofs == 4)
                // Same-length protocol replacement must not be accepted as a match.
                db.execSQL("UPDATE messages SET protocol=replace(protocol,'alpha','omega')")
                val actual = store.runtimeMessage(db, row, reuse, row, writer)
                check(actual.protocolItems == listOf(protocol.single().replace("alpha", "omega")))
                check(reuse.oversizedProofs == 4)
                db.execSQL("UPDATE messages SET protocol=replace(protocol,'omega','alpha')")
                db.execSQL("CREATE TRIGGER damage AFTER UPDATE OF blocks ON messages BEGIN UPDATE messages SET " +
                    "history_segments=CAST(substr(CAST(history_segments AS BLOB),1,length(CAST(history_segments AS BLOB))-1) AS TEXT)||'!' " +
                    "WHERE id=NEW.id; END")
                val changed = row.copy(blocks = row.blocks + MessageBlock.Text("tail", "more"))
                val error = runCatching {
                    store.writeRuntimeMessage(db, changed, reuse, writer, allowUnchanged = true, beforeCheckpoint = fresh)
                }.exceptionOrNull()
                check(error is Exception && reuse.oversizedProofs == 5)
                check(db.compileStatement("SELECT count(*) FROM messages WHERE substr(history_segments,-1)='!'").use {
                    it.simpleQueryForLong() } == 1L)
            }
        } finally { db.endTransaction(); writer.clear() }
        check(store.storedMessage(db, owner, id.value) == start)
        android.util.Log.i("DaiyuHistoryCheck", "mapped_row=1 cold_alloc=$cold mapped_alloc=$mapped " +
            "fresh=1 protocol=1 bad_tail=1 rollback=1")
    }
}
