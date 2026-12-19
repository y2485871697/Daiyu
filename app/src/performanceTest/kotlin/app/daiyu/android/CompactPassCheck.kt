package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.storage.CommitMessageDecodeReuse
import app.daiyu.android.storage.CheckpointJsonWriter
import org.json.JSONArray
import app.daiyu.android.storage.RuntimeRowRead
import app.daiyu.android.storage.RuntimeRowRead.Point

/** Isolated SQLite and source-coordinate checks. Never operate on the private fixture. */
internal object CompactPassCheck {
    fun verify() {
        for (input in listOf("", "\r", "\n\n", "中\r\n🌊\r\n", "x\r😃\n\r中", "\uD800\r\uDC00", "A\rB\nC\r\nD🌊".repeat(200))) {
            val trace = MarkdownSourceTrace(input)
            val lines = trace.lines()
            val joined = trace.join(lines)
            check(joined == input.replace("\r\n", "\n").replace('\r', '\n'))
            var raw = 0
            for (i in joined.indices) {
                if (input[raw] == '\r' && input.getOrNull(raw + 1) == '\n') raw++
                val end = if (input[raw].isHighSurrogate() && input.getOrNull(raw + 1)?.isLowSurrogate() == true) raw + 1 else raw
                check(trace.at(joined, i) == end)
                raw++
            }
            check(raw == input.length && trace.at(joined, joined.length) == raw)
            check(lines.all { line -> trace.positions(trace.slice(line, 0)).contentEquals(trace.positions(line)) })
        }
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,conversation_id TEXT,run_id TEXT,role TEXT," +
                "status TEXT,created_at INTEGER,blocks TEXT,error TEXT,protocol TEXT,history_segments TEXT)")
            db.beginTransaction()
            try {
                CommitMessageDecodeReuse().use { cache ->
                    cache.enablePacking(rotatingRows = true)
                    val body = "[{\"type\":\"text\",\"item\":\"t\",\"text\":\"中🌊\"}]"
                    for (n in 0 until 20) {
                        val id = "r$n"
                        val time = if (n % 2 == 0) null else 7L
                        db.execSQL("INSERT INTO messages VALUES(?,?,?,'assistant','RUNNING',?,?,NULL,'[]','[]')",
                            arrayOf<Any?>(id, "c$n", id, time, body))
                        val row = checkNotNull(RuntimeRowRead.read(db, id, "c$n", Point.BEFORE))
                        val m = Message(MessageId(id), ConversationId("c$n"), RunId(id), Message.ASSISTANT_ROLE,
                            listOf(MessageBlock.Text("t", "中🌊")), RunStatus.RUNNING, createdAt = time)
                        cache.read(row, { m }, {})
                        val u = row.copy(messageId = "u$n", role = Message.USER_ROLE, status = RunStatus.COMPLETED.name)
                        cache.read(u, { m.copy(id = MessageId("u$n"), role = Message.USER_ROLE, status = RunStatus.COMPLETED) }, {})
                    }
                    check(cache.retainedEntries == 40 && cache.retainedCharacters <= 20L * 1024 * 1024)
                    val writer = CheckpointJsonWriter()
                    val sample = checkNotNull(cache.compactPrior(db, "c1", "r1", Point.BEFORE))
                    val blockBytes = body.toByteArray()
                    fun proof(changed: ByteArray?, source: String = body, hist: String = "[]") =
                        cache.compactWritten(db, sample, changed, hist.toByteArray(), RuntimeRowRead.Written(writer).apply {
                            if (changed != null) this.body = JSONArray(source)
                            history = JSONArray()
                        }) { JSONArray(source) }
                    val bound = checkNotNull(proof(blockBytes))
                    check(bound.compactBody === blockBytes)
                    cache.read(bound, { sample }, {})
                    check(proof(null)?.compactBody === blockBytes)
                    check(proof(blockBytes, "[]") == null && proof(blockBytes, hist = "[ ]") == null)
                    db.execSQL("CREATE TRIGGER swap_body AFTER UPDATE OF history_segments ON messages " +
                        "WHEN NEW.id='r1' BEGIN UPDATE messages SET blocks=CAST(x'F09F' AS TEXT) WHERE id='r1'; END")
                    db.execSQL("UPDATE messages SET history_segments='[]' WHERE id='r1'")
                    check(proof(null) == null && proof(blockBytes) == null)
                    db.execSQL("DROP TRIGGER swap_body")
                    db.execSQL("UPDATE messages SET blocks=? WHERE id='r1'", arrayOf<Any>(body))
                    check(proof(null) != null)
                    for (n in 0 until 20) {
                        val id = "r$n"
                        check(cache.compactPrior(db, "c$n", id, Point.BEFORE)?.id?.value == id)
                        check(cache.compactPrior(db, "c$n", id, Point.AFTER_CHECKPOINT)?.id?.value == id)
                        check(cache.compactPrior(db, "c$n", id, Point.AFTER_MESSAGE) == null)
                        check(cache.compactPrior(db, "other", id, Point.BEFORE) == null)
                    }
                    // Repeat with mixed and paired byte keys before the trigger checks.
                    for (n in 0 until 20) {
                        val id = "r$n"
                        val row = checkNotNull(RuntimeRowRead.read(db, id, "c$n", Point.BEFORE))
                        val prior = checkNotNull(cache.compactPrior(db, "c$n", id, Point.BEFORE))
                        val key = row.copy(
                            blocks = if (n % 3 != 2) "" else row.blocks,
                            compactBody = if (n % 3 != 2) row.blocks.toByteArray() else null,
                            history = if (n % 3 != 1) "" else row.history,
                            compactHistory = if (n % 3 != 1) row.history.toByteArray() else null)
                        cache.read(key, { prior }, {})
                    }
                    check(cache.retainedEntries == 40)
                    for (n in 0 until 20) {
                        check(cache.compactPrior(db, "c$n", "r$n", Point.AFTER_CHECKPOINT)?.id?.value == "r$n")
                    }
                    // Over 128 KiB as UTF-8, still a compact row. Prove the full
                    // value including the last byte, then invalidate just that byte.
                    val wide = "中".repeat(48 * 1024)
                    val wideBody = body.replace("中🌊", wide)
                    db.execSQL("UPDATE messages SET blocks=? WHERE id='r19'", arrayOf<Any>(wideBody))
                    val actual = checkNotNull(RuntimeRowRead.read(db, "r19", "c19", Point.BEFORE))
                    val bytes = actual.blocks.toByteArray()
                    check(bytes.size > 128 * 1024 && actual.blocks == wideBody)
                    cache.read(actual.copy(blocks = "", compactBody = bytes), {
                        Message(MessageId("r19"), ConversationId("c19"), RunId("r19"), Message.ASSISTANT_ROLE,
                            listOf(MessageBlock.Text("t", wide)), RunStatus.RUNNING, createdAt = actual.createdAt)
                    }, {})
                    check(cache.compactPrior(db, "c19", "r19", Point.BEFORE)?.blocks == listOf(MessageBlock.Text("t", wide)))
                    db.execSQL("UPDATE messages SET blocks=? WHERE id='r19'", arrayOf<Any>(wideBody.dropLast(1) + " "))
                    check(cache.compactPrior(db, "c19", "r19", Point.AFTER_CHECKPOINT) == null)
                    db.execSQL("CREATE TABLE events(n INTEGER)")
                    db.execSQL("CREATE TRIGGER changed AFTER INSERT ON events BEGIN UPDATE messages SET " +
                        "history_segments='[ ]' WHERE id='r0'; END")
                    db.execSQL("INSERT INTO events VALUES(1)")
                    check(cache.compactPrior(db, "c0", "r0", Point.AFTER_CHECKPOINT) == null)
                    listOf("error=''", "status='STOPPED'", "role='user'", "created_at=33", "blocks='[]'",
                        "protocol='[ ]'", "run_id='changed'", "blocks=CAST(x'F09F' AS TEXT)").forEachIndexed { i, change ->
                        val n = i + 1
                        db.execSQL("UPDATE messages SET $change WHERE id='r$n'")
                        check(cache.compactPrior(db, "c$n", "r$n", Point.AFTER_CHECKPOINT) == null)
                    }
                    cache.clear()
                    check(cache.retainedEntries == 0 && cache.retainedCharacters == 0L)
                }
            } finally { db.endTransaction() }
        }
    }
}
