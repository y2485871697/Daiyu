package app.daiyu.android.storage

import android.content.ContentValues
import android.database.CursorWrapper
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ContextService
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], manifest = Config.NONE)
class SQLiteRuntimeSnapshotTest {
    private val call = ToolInvocation(ToolCallId("screen-call"), "screen", "{\"operation\":\"observe\"}")
    private fun checkpoint(revision: Long, text: String = "reply-$revision"): RunCheckpoint {
        val tool = MessageBlock.Tool(call, "native receipt")
        val message = Message(MessageId("assistant"), ConversationId("conversation"), RunId("run"),
            Message.ASSISTANT_ROLE, listOf(tool, MessageBlock.Text("reply", text)), RunStatus.RUNNING)
        return RunCheckpoint(message, emptyList(), ExecutionPhase.STREAMING,
            tools = listOf(ToolRecord(call, ToolDisposition.SUCCEEDED, tool.result)), owner = "owner", revision = revision)
    }
    @Test fun rotatingProofsSurviveOneScanButExpireAndCannotCrossOwners() {
        val n = 512 * 1024
        val base = checkpoint(1)
        val cache = RuntimeCheckpointReuse(5 * n)
        val rows = List(8) { i -> base.copy(message = base.message.copy(id = MessageId("slot-$i"))) }
        var hits = 0
        repeat(8) { round ->
            for (row in rows) {
                val id = row.message.id.value
                if (round > 0) {
                    val stamp = RuntimeCheckpointStamp.of(row.copy(revision = round.toLong()), "process")
                    val prior = cache.expectedPayload(id)
                    if (prior.isNotEmpty()) {
                        assertEquals(round, prior[0].toInt())
                        assertNotNull(cache.preservation(stamp, true))
                        assertNull(cache.preservation(stamp.copy(owner = "different"), true))
                        assertNull(cache.preservation(stamp, false))
                        hits++
                    }
                }
                val buffer = cache.takeRetired(n) ?: ByteArray(n)
                assertTrue(rows.none { cache.expectedPayload(it.message.id.value) === buffer })
                buffer[0] = (round + 1).toByte()
                cache.committed(row.copy(revision = round + 1L), "process", buffer)
                assertTrue(rows.count { cache.expectedPayload(it.message.id.value).isNotEmpty() } <= 4)
            }
        }
        assertTrue(hits >= 14)
        repeat(20) { i ->
            val other = base.copy(message = base.message.copy(id = MessageId("other-$i")))
            cache.committed(other, "process", cache.takeRetired(n) ?: ByteArray(n))
        }
        assertTrue(rows.all { cache.expectedPayload(it.message.id.value).isEmpty() })
        cache.clear()
        assertNull(cache.takeRetired(n))
        // A change of active set fits in one pass. Reversed scheduling must retain all four.
        repeat(6) { round ->
            var healthy = 0
            for (row in if (round % 2 == 0) rows else rows.asReversed()) {
                if (cache.expectedPayload(row.message.id.value).isNotEmpty()) healthy++
                cache.committed(row.copy(revision = round + 1L), "process", cache.takeRetired(n) ?: ByteArray(n))
            }
            assertEquals(if (round == 0) 0 else 4, healthy)
        }
    }

    private fun write(db: SQLiteDatabase, checkpoint: RunCheckpoint) {
        db.insertWithOnConflict("runtime_checkpoints", null, ContentValues().apply {
            put("message_id", checkpoint.message.id.value); put("conversation_id", checkpoint.message.conversationId.value)
            put("run_id", checkpoint.message.runId.value); put("owner", checkpoint.owner)
            put("revision", checkpoint.revision); put("phase", checkpoint.phase.name); put("process_owner", "process")
            put("payload", RunCheckpointCodec.encode(checkpoint))
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }
    private fun database(afterQuery: ((String) -> Unit)? = null, work: (SQLiteDatabase) -> Unit) {
        val file = File.createTempFile("runtime-snapshot-", ".db")
        val factory = SQLiteDatabase.CursorFactory { _, driver, table, query ->
            object : CursorWrapper(SQLiteCursor(driver, table, query)) {
                override fun close() { super.close(); afterQuery?.invoke(query.toString()) }
            }
        }
        try {
            SQLiteDatabase.openOrCreateDatabase(file, factory).use { db ->
                db.enableWriteAheadLogging()
                db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, conversation_id TEXT, run_id TEXT, owner TEXT, revision INTEGER, phase TEXT, process_owner TEXT, payload TEXT)")
                work(db)
            }
        } finally { SQLiteDatabase.deleteDatabase(file) }
    }
    // API 35 raw statements never create a SQLiteCursor. Commit a real competing
    // write AFTER the first successful slab and BEFORE reading the rest of that row.
    private fun <T> duringSlab(db: SQLiteDatabase, expectedField: Int, interrupt: () -> Unit, read: () -> T): T {
        if (android.os.Build.VERSION.SDK_INT < 35) return read()
        val wasEnabled = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.enabled = true
        val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
        val prior = pressure.visitProbe
        val reader = Thread.currentThread()
        var triggered = false
        pressure.visitProbe = object : CheckpointPressure.VisitProbe {
            override fun prepared(kind: CheckpointPressure.VisitProbe.Kind, value: Any, count: Long) {}
            override fun field(category: Int, length: Long) {}
            override fun firstSlab(category: Int, count: Int, total: Int) {
                if (Thread.currentThread() !== reader || category != expectedField || triggered) return
                assertTrue(db.inTransaction())
                assertTrue(count > 0 && count < total)
                triggered = true
                interrupt()
            }
        }
        try { return read().also { assertTrue("partial raw read must be observed", triggered) } }
        finally { pressure.visitProbe = prior; RuntimeDiagnostics.enabled = wasEnabled }
    }

    @Test fun historyReaderKeepsOneSnapshotAndDoesNotClaimTheWalWriterOn35() {
        var hook: (() -> Unit)? = null
        database(afterQuery = { sql ->
            if (android.os.Build.VERSION.SDK_INT < 35 && sql.contains("SELECT length(CAST(history_segments AS BLOB))")) hook?.invoke()
        }) { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY, id TEXT UNIQUE, conversation_id TEXT, " +
                "run_id TEXT, role TEXT, status TEXT, created_at INTEGER, blocks TEXT, error TEXT, protocol TEXT, history_segments TEXT)")
            fun row(text: String): Message {
                val message = checkpoint(1).message.copy(blocks=listOf(MessageBlock.Text("body",text)),status=RunStatus.COMPLETED)
                return message.copy(historySegments=listOf(MessageHistorySegment(message.id,message.role,message.blocks)))
            }
            val before = row("a".repeat(1_120_000) + "旧🙂")
            val after = row("b".repeat(1_120_000) + "新🙂")
            val values = ContextService.messageValues(after)
            db.insertOrThrow("messages",null,ContextService.messageValues(before))
            val done = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            var thread: Thread? = null
            hook = {
                hook = null
                check(db.inTransaction())
                thread = Thread {
                    try { check(db.update("messages",values,"id=?",arrayOf("assistant")) == 1) }
                    catch (failure: Throwable) { error.set(failure) }
                    finally { done.countDown() }
                }.apply { start() }
                if (android.os.Build.VERSION.SDK_INT >= 35) check(done.await(15,TimeUnit.SECONDS))
            }
            fun read() = ContextService.read(db,before.conversationId).single()
            try { assertEquals(before, duringSlab(db, 3, { hook?.invoke() }) { read() }) }
            finally { hook = null; thread?.join(15_000) }
            assertNotNull(thread); assertEquals(0L,done.count); error.get()?.let { throw AssertionError(it) }
            assertFalse(db.inTransaction()); assertEquals(after,read())
            db.beginTransactionNonExclusive()
            try {
                check(db.update("messages",ContextService.messageValues(before),"id=?",arrayOf("assistant")) == 1)
                assertEquals(before,read()); assertTrue(db.inTransaction())
            } finally { db.endTransaction() }
            assertEquals(after,read())
            db.execSQL("UPDATE messages SET history_segments=CAST(x'ff' AS TEXT)")
            assertTrue(runCatching { read() }.isFailure); assertFalse(db.inTransaction())
        }
    }

    @Test fun longRunningRoundCountersPersistAndReadWithoutFormerRoundCap() {
        database { db ->
            for (round in listOf(101, 130, 10_001, Int.MAX_VALUE)) {
                val value = checkpoint(1).copy(round = round)
                write(db, value)
                assertEquals(value, SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant"))
            }
        }
    }
    private fun concurrentRead(duringPayload: Boolean) {
        val raw = duringPayload && android.os.Build.VERSION.SDK_INT >= 35
        val interruptAt = if (duringPayload) "SELECT substr(CAST(payload AS BLOB)" else "SELECT conversation_id,run_id"
        var hook: (() -> Unit)? = null
        database(afterQuery = { sql -> if (!raw && sql.contains(interruptAt)) hook?.invoke() }) { db ->
            val before = checkpoint(1, "数🙂".repeat(400000))
            val after = checkpoint(2, "新🙂".repeat(450000))
            assertTrue(RunCheckpointCodec.encode(before).toByteArray(Charsets.UTF_8).size > SQLiteText.CHUNK_BYTES * 2)
            assertTrue(RunCheckpointCodec.encode(after).toByteArray(Charsets.UTF_8).size > SQLiteText.CHUNK_BYTES * 2)
            write(db, before)
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            var writer: Thread? = null
            hook = {
                hook = null
                writer = Thread {
                    try { write(db, after) } catch (caught: Throwable) { failure.set(caught) }
                    finally { done.countDown() }
                }.apply { start() }
                // The old reader lets this commit between queries. A snapshot holds it until extraction ends.
                if (!db.inTransaction() || android.os.Build.VERSION.SDK_INT >= 35) {
                    assertTrue("concurrent writer did not commit", done.await(10, TimeUnit.SECONDS))
                }
            }
            fun read() = SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant")
            try {
                val actual = if (raw) duringSlab(db, 5, { hook?.invoke() }) { read() } else read()
                assertEquals(before, actual)
            } finally {
                hook = null
                writer?.join(10_000)
                assertNotNull("concurrent writer hook must be reached", writer)
                assertEquals(0L, done.count)
                failure.get()?.let { throw AssertionError(it) }
            }
            assertEquals(after, SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant"))
        }
    }
    @Test fun metadataAndPayloadCannotComeFromDifferentRevisions() = concurrentRead(duringPayload = false)
    @Test fun payloadChunksCannotMixConcurrentStreamingRevisions() = concurrentRead(duringPayload = true)

    @Test fun aLargeUtf8CheckpointRemainsCompleteAcrossCursorWindows() = database { db ->
        val saved = checkpoint(1, "a".repeat(65535) + "数🙂".repeat(400000))
        write(db, saved)
        assertEquals(saved, SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant"))
        assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, "missing"))
        assertFalse(db.inTransaction())
    }
    @Test fun theCallerStillOwnsItsTransactionAndRollback() = database { db ->
        val saved = checkpoint(1); write(db, saved)
        db.beginTransactionNonExclusive()
        try {
            assertEquals(saved, SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant"))
            assertTrue(db.inTransaction())
            write(db, checkpoint(2))
        } finally { db.endTransaction() }
        assertEquals(saved, SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant"))
    }
    @Test fun genuinelyCorruptMetadataIsStillRejectedAndReleasesTheRead() = database { db ->
        write(db, checkpoint(1))
        db.execSQL("UPDATE runtime_checkpoints SET revision=2 WHERE message_id='assistant'")
        assertTrue(runCatching { SQLiteRuntimeStore.readCheckpointSnapshot(db, "assistant") }.exceptionOrNull() is IllegalStateException)
        assertFalse(db.inTransaction())
    }
}
