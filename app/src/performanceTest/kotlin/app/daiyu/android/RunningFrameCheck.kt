package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.RunningHistoryFrame
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.SQLiteRuntimeStore

/** Android JSON, CursorWindow, triggers and the actual cold reader, before timing. */
internal object RunningFrameCheck {
    private fun verifyMixedProofs(input: RunCheckpoint) {
        val pool = app.daiyu.android.storage.RuntimeCheckpointReuse().apply { enablePacking() }
        val rows = List(20) { i -> input.copy(message = input.message.copy(id = MessageId("proof-$i")),
            history = emptyList(), owner = "writer-$i") }
        val proofs = List(20) { i -> ByteArray(if (i == 5) 310 * 1024 else 1024 + i) { i.toByte() } }
        rows.forEachIndexed { i, cp -> pool.committed(cp, "p", proofs[i], linked = i != 5) }
        rows.forEachIndexed { i, cp ->
            val stamp = app.daiyu.android.storage.RuntimeCheckpointStamp.of(cp, "p")
            check(pool.expectedPayload(stamp.message) === proofs[i])
            check(pool.preservation(stamp, true) != null && pool.preservation(stamp, false) == null)
            check(pool.preservation(stamp.copy(owner = "other"), true) == null)
            check(pool.preservation(stamp.copy(revision = 2L), true) == null)
        }
        val tight = app.daiyu.android.storage.RuntimeCheckpointReuse(3072).apply { enablePacking() }
        rows.forEachIndexed { i, cp -> tight.committed(cp, "p", ByteArray(1024), linked = i != 1) }
        check(rows.count { tight.expectedPayload(it.message.id.value).isNotEmpty() } == 3)
        check(tight.expectedPayload(rows[1].message.id.value).isEmpty())
        tight.clear(); pool.clear()
    }

    private fun verifyFrozenPrefix(cp: RunCheckpoint, writer: CheckpointJsonWriter) {
        val original = cp.history.single()
        val text = (original.blocks.single() as MessageBlock.Text).text
        val source = mutableListOf<MessageBlock>(MessageBlock.Text("item", text))
        val segment = MessageHistorySegment(original.id, original.role, source)
        val mutable = mutableListOf(original.copy(blocks = source, historySegments = listOf(segment)))
        val frozen = app.daiyu.android.context.freezeContextMessages(java.util.Collections.unmodifiableList(mutable))
        mutable.clear()
        source.clear()
        check(frozen.single().blocks == original.blocks && frozen.single().historySegments.single().blocks == original.blocks)
        check(physicalVideoHistoryCopy(frozen) === frozen)
        val packed = app.daiyu.android.storage.RetainedHistory().add(frozen.single())
        check(packed == frozen.single() && packed.blocks is app.daiyu.android.storage.ColdHistoryList<*>)
        val mixed = mutableListOf("tail")
        val history = listOf(packed.copy(protocolItems = mixed))
        val input = cp.copy(history = history)
        val first = checkNotNull(RunningHistoryFrame.prepare(input, "p", null, writer))
        val next = input.copy(revision = 2L)
        check(first.frame.matches(next, "p"))
        check(RunningHistoryFrame.prepare(next, "p", first.frame, writer)?.frame === first.frame)
        mixed[0] = "changed"
        check(!first.frame.matches(next, "p"))
        check(!first.frame.matches(next.copy(history = listOf(packed)), "p"))

        // Escaped payloads straddle the reader's 8192-char slab. A late mismatch
        // must keep the matched prefix, not silently reuse the old token.
        val escaped = "x".repeat(8190) + "\n\"\\/\t".repeat(16000)
        val scratch = app.daiyu.android.storage.HistoryStringReader.Scratch(hint = escaped,
            sendBudget = app.daiyu.android.storage.SendHistoryBudget({ false }))
        fun roundTrip(value: String): String {
            val encoded = app.daiyu.android.storage.MessageHistoryCodec.encode(listOf(
                segment.copy(blocks = listOf(MessageBlock.Text("item", value)))))
            val decoded = app.daiyu.android.storage.MessageHistoryCodec.read(encoded.toString().reader(), null, scratch)
            return (decoded.single().blocks.single() as MessageBlock.Text).text
        }
        check(roundTrip(escaped) === escaped)
        for (value in listOf(escaped.dropLast(1) + "\n", escaped + "!", escaped.dropLast(1))) {
            check(roundTrip(value) == value)
        }
    }

    fun verify() {
        val db = SQLiteDatabase.create(null)
        try {
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY,conversation_id TEXT,run_id TEXT,owner TEXT,revision INTEGER,phase TEXT,process_owner TEXT,payload TEXT)")
            RunningHistoryFrame.install(db)
            val writer = CheckpointJsonWriter(retainUtf8Fragments = false)
            val id = ConversationId("frame-test")
            val owner = Message(MessageId("m"), id, RunId("r"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
            val blocks = mutableListOf<MessageBlock>(MessageBlock.Text("item", "界xyz\n\"🌊".repeat(115000)))
            val old = owner.copy(id = MessageId("past"), runId = RunId("past"), status = RunStatus.COMPLETED, blocks = blocks)
            val cp = RunCheckpoint(owner, listOf(old), ExecutionPhase.STREAMING, owner = "writer", revision = 1L)
            verifyMixedProofs(cp)
            verifyFrozenPrefix(cp, writer)
            for (logical in listOf(false, true)) {
                val input = if (logical) cp.copy(logicalTail = true, history = listOf(old, old)) else cp
                val write = checkNotNull(RunningHistoryFrame.prepare(input, "p", null, writer))
                val next = input.copy(revision = 2L)
                check(write.frame.matches(next, "p") && !write.frame.matches(next, "other"))
                check(!write.frame.matches(next.copy(owner = "other"), "p"))
                check(runCatching { RunCheckpointCodec.decode(write.hot.decodeToString()) }.isFailure)
                db.beginTransaction()
                try {
                    db.execSQL("INSERT INTO runtime_checkpoints VALUES('m','frame-test','r','writer',1,'STREAMING','p',CAST(? AS TEXT))", arrayOf(write.hot))
                    write.verify(db)
                    val snapshot = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, "m"))
                    check(snapshot == input)
                    check(snapshot.history.all { it.blocks is app.daiyu.android.storage.ColdHistoryList<*> })
                    val decoded = RunningHistoryFrame.read(db, "m", write.frame.key, logical, write.frame.size)
                    check(decoded.canonicalBytes == write.frame.size && decoded.rows == input.history)
                    val second = checkNotNull(RunningHistoryFrame.prepare(next, "p", write.frame, writer))
                    db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT),revision=2", arrayOf(second.hot))
                    second.verify(db)
                    check(SQLiteRuntimeStore.readCheckpointSnapshot(db, "m") == next)
                    val saved = blocks[0]
                    blocks[0] = MessageBlock.Text("item", "changed")
                    check(!write.frame.matches(next, "p"))
                    blocks[0] = saved
                    check(runCatching { db.execSQL("UPDATE runtime_history_frames SET payload=x'00'") }.isFailure)
                    check(runCatching { db.execSQL("DELETE FROM runtime_history_frames") }.isFailure)
                    check(runCatching { RunningHistoryFrame.read(db, "m", write.frame.key, logical, 32) }.isFailure)
                    check(runCatching { RunningHistoryFrame.read(db, "m", write.frame.key, !logical, Int.MAX_VALUE) }.isFailure)
                    // Only this disposable in-memory DB drops its guard. The outer
                    // rollback must restore the trigger before the next case.
                    db.execSQL("DROP TRIGGER rhf_update")
                    val data = db.rawQuery("SELECT substr(payload,1,32) FROM runtime_history_frames", null).use {
                        check(it.moveToFirst()); it.getBlob(0)
                    }
                    check(data[0] == '['.code.toByte())
                    db.execSQL("UPDATE runtime_history_frames SET payload=CAST(payload || x'20' AS BLOB)")
                    check(runCatching { SQLiteRuntimeStore.readCheckpointSnapshot(db, "m") }.exceptionOrNull()
                        ?.message == "runtime_history_frame_invalid")
                    db.execSQL("UPDATE runtime_history_frames SET payload=CAST(payload || x'5b5d' AS BLOB)")
                    check(runCatching { SQLiteRuntimeStore.readCheckpointSnapshot(db, "m") }.isFailure)
                    db.execSQL("UPDATE runtime_history_frames SET payload=CAST(x'ff' || substr(payload,2) AS BLOB)")
                    check(runCatching { SQLiteRuntimeStore.readCheckpointSnapshot(db, "m") }.isFailure)
                    db.execSQL("UPDATE runtime_checkpoints SET phase='TERMINAL'")
                    check(db.compileStatement("SELECT count(*) FROM runtime_history_frames").use { it.simpleQueryForLong() } == 0L)
                } finally { db.endTransaction() } // intentional rollback
                check(db.compileStatement("SELECT count(*) FROM runtime_checkpoints").use { it.simpleQueryForLong() } == 0L)
            }
        } finally { db.close() }
    }
}
