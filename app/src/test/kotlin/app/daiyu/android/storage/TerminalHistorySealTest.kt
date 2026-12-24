package app.daiyu.android.storage

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TerminalHistorySealTest {
    private val id = ConversationId("seal")
    private fun question(conversation: ConversationId, key: String, text: String) = Message(
        MessageId(key), conversation, RunId("run-$key"), Message.USER_ROLE,
        listOf(MessageBlock.Text("block-$key", text)), RunStatus.COMPLETED, createdAt = 42L)
    private fun checkpoint(user: Message, rows: List<Message>, text: String, logical: Boolean = false): RunCheckpoint {
        val body = listOf(MessageBlock.Text("body", text))
        val answer = MessageId("answer")
        val reply = user.copy(id = answer, role = Message.ASSISTANT_ROLE, status = RunStatus.RUNNING,
            blocks = body, historySegments = listOf(MessageHistorySegment(answer, Message.ASSISTANT_ROLE, body, createdAt = 42L)))
        return RunCheckpoint(reply, rows + user, ExecutionPhase.BOUNDARY, owner = "seal-owner", revision = 1L, logicalTail = logical)
    }
    private fun stopped(running: RunCheckpoint) = running.copy(message = running.message.copy(status = RunStatus.STOPPED),
        revision = running.revision + 1L, phase = ExecutionPhase.TERMINAL)

    @Test fun sealedHistoryAndIndependentHotPoolsRecoverWithoutALink() {
        val first = "[]\\\"🙂\n汉".repeat(18000)
        val second = "xy/".repeat(33000)
        val hot = "本轮".repeat(36000)
        for (logical in listOf(false, true)) {
            val running = checkpoint(question(id, "u", "question"), listOf(first, second, first, second).mapIndexed { n, text ->
                question(id, "old-$n", text)
            }, hot, logical)
            val writer = CheckpointJsonWriter()
            val link = checkNotNull(RunCheckpointCodec.initialLinked(running, writer, 1..RunCheckpointCodec.MAX_BYTES) { "test-key" })
            val done = stopped(running)
            fun seal() = checkNotNull(RunCheckpointCodec.terminalSeal(done, checkNotNull(link.seal), link.data.size,
                writer, ScreenHistoryReceiptReuse()))
            val plan = seal()
            val result = plan.payload.finish(RuntimeCheckpointReuse(), null)
            val digest = plan.fill(link.data.inputStream(), result)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(link.data), digest)
            assertTrue(result.size < link.data.size)
            assertEquals(3, JSONObject(result.decodeToString()).getJSONArray("strings").length())
            assertEquals(done, RunCheckpointCodec.decode(result.decodeToString()))
            assertTrue(runCatching { plan.payload.finish(RuntimeCheckpointReuse(), null) }.isFailure)
            for (bad in listOf(link.data.copyOf(link.data.size - 1), link.data + byteArrayOf(32))) {
                val incomplete = seal()
                assertTrue(runCatching { incomplete.fill(bad.inputStream(), ByteArray(incomplete.payload.size)) }.isFailure)
            }
        }
    }

    @Test fun rejectsMutableLeavesForeignOwnersAndAmbiguousPools() {
        val text = "x".repeat(300000)
        val leaves = mutableListOf<MessageBlock>(MessageBlock.Text("before", text))
        val row = question(id, "old", "value").copy(blocks = leaves)
        val run = checkpoint(question(id, "u", "ask"), listOf(row), "short")
        val done = stopped(run)
        val writer = CheckpointJsonWriter()
        val frame = checkNotNull(RunningHistoryFrame.prepare(run, "process", null, writer)).frame
        fun candidate(target: RunCheckpoint, process: String = "process") =
            frame.terminal(target, process, writer, ScreenHistoryReceiptReuse())
        assertNotNull(candidate(done))
        assertNull(candidate(done, "other"))
        assertNull(candidate(done.copy(owner = "other")))
        assertNull(candidate(done.copy(logicalTail = true)))
        assertNull(candidate(done.copy(revision = 1)))
        assertNull(candidate(done.copy(history = done.history.reversed())))
        val overlap = stopped(checkpoint(run.history.last(), listOf(row), text))
        assertNull(candidate(overlap))
        leaves[0] = MessageBlock.Text("before", "y".repeat(text.length))
        assertNull(candidate(done))
    }

    @Test fun terminalUpdateRetiresOnlyItsOwnFrameAndRollsBackWithMessage() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        val database = ConversationDatabase(context)
        val runtime = SQLiteRuntimeStore.acquire(database)
        try {
            runtime.recoverPending()
            val db = database.writableDatabase
            val text = "档案/🙂".repeat(95000)
            val runs = List(3) { n ->
                val conversation = database.create("default").id
                val user = question(conversation, "u-$n", "ask")
                val value = checkpoint(user, List(2) { question(conversation,"old-$n-$it", text) }, "reply $n", n == 1)
                val key = MessageId("r-$n")
                val hot = value.message.copy(id = key, historySegments = value.message.historySegments.map { it.copy(messageId = key) })
                database.send(user, hot.copy(blocks = emptyList(), historySegments = emptyList()))
                value.copy(message = hot, owner = "owner-$n").also { runtime.commitCheckpoint(it) }
            }
            fun frames() = db.compileStatement("SELECT count(*) FROM runtime_history_frames").use { it.simpleQueryForLong() }
            assertEquals(3L, frames())
            db.execSQL("CREATE TRIGGER reject_reply BEFORE UPDATE ON messages WHEN NEW.id='r-0' AND NEW.status='STOPPED' BEGIN SELECT RAISE(ABORT,'reject_reply'); END")
            try { assertTrue(runCatching { runtime.commitCheckpoint(stopped(runs.first())) }.isFailure) }
            finally { db.execSQL("DROP TRIGGER reject_reply") }
            assertEquals(3L, frames())
            assertEquals(runs.first(), SQLiteRuntimeStore.readCheckpointSnapshot(db, "r-0"))
            for (run in runs.drop(1)) {
                val terminal = stopped(run)
                runtime.commitCheckpoint(terminal)
                val key = terminal.message.id.value
                assertEquals(terminal, SQLiteRuntimeStore.readCheckpointSnapshot(db, key))
                val payload = checkNotNull(SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", key))
                assertEquals(terminal, RunCheckpointCodec.decode(payload))
                assertEquals(terminal.message, database.messages(terminal.message.conversationId).last().second)
            }
            assertEquals(1L, frames())
        } finally {
            runtime.close(); database.close(); context.deleteDatabase("conversations.db")
        }
    }
}
