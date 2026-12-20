package app.daiyu.android.storage

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CheckpointAppendSQLiteTest {
    @Test fun priorProofIsRetiredOnlyOnExactMatchAndRollbackKeepsDurableVersion() {
        verifyStorage(linked = true)
        verifyStorage(linked = false)
    }

    private fun verifyStorage(linked: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        val database = ConversationDatabase(context)
        var runtime = SQLiteRuntimeStore.acquire(database)
        try {
            runtime.recoverPending()
            val db = database.writableDatabase
            val id = database.create("default").id
            val user = Message(MessageId("user"), id, RunId("run"), "user",
                listOf(MessageBlock.Text("question", "question")), RunStatus.COMPLETED, createdAt = 12L)
            val reply = user.copy(id = MessageId("answer"), role = "assistant", blocks = emptyList(), status = RunStatus.RUNNING)
            database.send(user, reply)
            // Original fixture qualifies for a separate immutable history. Exercise the
            // full-payload fallback too, just beyond the 512-row witness ceiling.
            val large = List(3) { i -> user.copy(id = MessageId("history-$i"),
                runId = RunId("history-run-$i"), blocks = listOf(MessageBlock.Text("text-$i", "$i:" + "x".repeat(2_900_000)))) } + user
            val history = if (linked) large else List(509) { i ->
                user.copy(id = MessageId("older-$i"), runId = RunId("older-run-$i"))
            } + large
            fun next(n: Int): RunCheckpoint {
                val blocks = listOf(MessageBlock.Text("body", "正文🙂".repeat(n)))
                val part = MessageHistorySegment(reply.id, "assistant", blocks, createdAt = reply.createdAt)
                return RunCheckpoint(reply.copy(blocks = blocks, historySegments = listOf(part)), history,
                    ExecutionPhase.BOUNDARY, owner = "test-owner", revision = n.toLong())
            }
            val field = SQLiteRuntimeStore::class.java.getDeclaredField("checkpointReuse").apply { isAccessible = true }
            val cache = field.get(runtime) as RuntimeCheckpointReuse
            runtime.commitCheckpoint(next(1))
            val old = cache.expectedPayload("answer")
            fun frameBytes() = db.compileStatement(
                "SELECT coalesce(sum(length(payload)),0) FROM runtime_history_frames WHERE message_id='answer'"
            ).use { it.simpleQueryForLong() }
            if (linked) {
                val size = frameBytes()
                assertTrue(size > 8 * 1024 * 1024)
                assertTrue(old.size in 1 until 256 * 1024)
                assertEquals(next(1), SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer"))
                runtime.commitCheckpoint(next(2))
                assertEquals(size, frameBytes())
                assertTrue(cache.expectedPayload("answer").size in 1 until 256 * 1024)
                assertEquals(next(2), SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer"))
                return
            }
            assertEquals(0L, frameBytes())
            check(old.size > 8 * 1024 * 1024)
            runtime.commitCheckpoint(next(2))
            assertSame(old, cache.expectedPayload("answer"))
            assertArrayEquals(RunCheckpointCodec.encodeUtf8(next(2), CheckpointJsonWriter()), old)
            assertEquals(next(2), SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer"))
            // Same identity and length, but a byte of JSON padding differs in SQLite.
            val changed = old.copyOf()
            check(changed.last() == 32.toByte())
            changed[changed.lastIndex] = 9
            db.compileStatement("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT) WHERE message_id='answer'").use {
                it.bindBlob(1, changed)
                check(it.executeUpdateDelete() == 1)
            }
            runtime.commitCheckpoint(next(3))
            assertNotSame(old, cache.expectedPayload("answer"))
            assertArrayEquals(RunCheckpointCodec.encodeUtf8(next(2), CheckpointJsonWriter()), old)
            assertEquals(next(3), SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer"))
            val beforeAbort = cache.expectedPayload("answer")
            db.execSQL("CREATE TRIGGER abort_append AFTER UPDATE ON runtime_checkpoints BEGIN SELECT RAISE(ABORT,'rollback'); END")
            try { assertTrue(runCatching { runtime.commitCheckpoint(next(4)) }.isFailure) }
            finally { db.execSQL("DROP TRIGGER abort_append") }
            assertArrayEquals(RunCheckpointCodec.encodeUtf8(next(4), CheckpointJsonWriter()), beforeAbort)
            assertEquals(0, cache.expectedPayload("answer").size)
            assertEquals(next(3), SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer"))
            assertEquals(next(3).message, database.messages(id).last().second)
            runtime.close()
            runtime = SQLiteRuntimeStore.acquire(database)
            runtime.recoverPending()
            val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, "answer")).message
            assertEquals(RunStatus.INTERRUPTED, saved.status)
            assertEquals(next(3).message.blocks, saved.blocks)
            assertEquals(saved, database.messages(id).last().second)
        } finally {
            runtime.close()
            database.close()
            context.deleteDatabase("conversations.db")
        }
    }
}
