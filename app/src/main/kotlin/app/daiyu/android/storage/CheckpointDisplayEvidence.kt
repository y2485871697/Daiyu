package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.question.QuestionCheckpointEvidence
import app.daiyu.android.ui.RetainedToolOutcomes
import java.security.MessageDigest

/** Presentation-only evidence derived from an entire validated checkpoint. Never used to recover a run. */
internal object CheckpointDisplayEvidence {
    private const val HEADER = "checkpoint_display_header"
    private const val TOOLS = "checkpoint_display_tools"
    data class Evidence(val outcomes: Map<RetainedToolOutcomes.Result, ToolDisposition>, val question: QuestionCheckpointEvidence?)

    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $HEADER(message_id TEXT PRIMARY KEY REFERENCES runtime_checkpoints(message_id) ON DELETE CASCADE,conversation_id TEXT NOT NULL,run_id TEXT NOT NULL,owner TEXT NOT NULL,revision INTEGER NOT NULL,recovery_owner TEXT)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TOOLS(message_id TEXT NOT NULL REFERENCES $HEADER(message_id) ON DELETE CASCADE,position INTEGER NOT NULL,call_id TEXT NOT NULL,name TEXT NOT NULL,arguments_hash TEXT NOT NULL,result_hash TEXT,disposition TEXT,PRIMARY KEY(message_id,position,call_id))")
        for (change in listOf("UPDATE", "DELETE")) {
            db.execSQL("CREATE TRIGGER IF NOT EXISTS checkpoint_display_$change BEFORE $change ON runtime_checkpoints BEGIN DELETE FROM $HEADER WHERE message_id=OLD.message_id; END")
        }
    }

    // Hash UTF-16 code units, including unpaired surrogates, without copying large strings.
    // One lazy instance per read/write, never shared across calls or threads.
    internal class EvidenceHasher {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val buffer = ByteArray(8192)

        fun hash(text: String): String {
            digest.reset()
            var offset = 0
            while (offset < text.length) {
                val count = minOf(buffer.size / 2, text.length - offset)
                repeat(count) { i ->
                    val c = text[offset + i].code
                    buffer[i * 2] = (c ushr 8).toByte(); buffer[i * 2 + 1] = c.toByte()
                }
                digest.update(buffer, 0, count * 2); offset += count
            }
            val bytes = digest.digest()
            val hex = "0123456789abcdef"
            return buildString(bytes.size * 2) {
                for (byte in bytes) {
                    val value = byte.toInt() and 255
                    append(hex[value ushr 4]); append(hex[value and 15])
                }
            }
        }
    }

    fun write(db: SQLiteDatabase, checkpoint: RunCheckpoint, recoveryOwner: String?) {
        check(db.inTransaction())
        val m = checkpoint.message
        val id = m.id.value
        db.delete(HEADER, "message_id=?", arrayOf(id))
        check(db.insertOrThrow(HEADER, null, ContentValues().apply {
            put("message_id", id); put("conversation_id", m.conversationId.value); put("run_id", m.runId.value)
            put("owner", checkpoint.owner); put("revision", checkpoint.revision); put("recovery_owner", recoveryOwner)
        }) != -1L)
        val hasher by lazy(LazyThreadSafetyMode.NONE) { EvidenceHasher() }
        fun insert(position: Int, invocation: ToolInvocation, result: String?, disposition: ToolDisposition?) {
            check(db.insertOrThrow(TOOLS, null, ContentValues().apply {
                put("message_id", id); put("position", position); put("call_id", invocation.id.value); put("name", invocation.name)
                put("arguments_hash", hasher.hash(invocation.arguments)); put("result_hash", result?.let { hasher.hash(it) }); put("disposition", disposition?.name)
            }) != -1L)
        }
        RetainedToolOutcomes.outcomes(m, checkpoint.tools).forEach { (key, disposition) ->
            insert(key.position, key.invocation, key.text, disposition)
        }
        checkpoint.tools.filter { it.invocation.name == app.daiyu.android.domain.question.ASK_USER_TOOL_NAME }
            .forEach { insert(-1, it.invocation, null, null) }
    }

    class LegacyBudget(var remaining: Long = HistoryMemoryBudget.current().legacyCheckpointBytes)

    fun read(db: SQLiteDatabase, source: RetainedToolOutcomes.Source, budget: LegacyBudget): Evidence? {
        // Lazy backfill of legacy rows; all metadata and payload reads share one transaction.
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        db.beginTransactionNonExclusive()
        try {
            val args = arrayOf(source.message, source.conversation, source.run)
            fun header() = db.rawQuery("SELECT h.owner,h.recovery_owner FROM $HEADER h JOIN runtime_checkpoints r ON r.message_id=h.message_id AND r.revision=h.revision AND r.owner=h.owner AND r.conversation_id=h.conversation_id AND r.run_id=h.run_id WHERE h.message_id=? AND h.conversation_id=? AND h.run_id=?", args).use {
                if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
            }
            var owner = header()
            if (owner == null) {
                val bytes = db.rawQuery("SELECT length(CAST(payload AS BLOB))+coalesce((SELECT length(hf.payload) FROM runtime_history_frames hf WHERE hf.message_id=runtime_checkpoints.message_id),0) FROM runtime_checkpoints WHERE message_id=? AND conversation_id=? AND run_id=?", args).use {
                    if (it.moveToFirst()) it.getLong(0) else return null
                }
                if (bytes !in 1..budget.remaining) return null
                budget.remaining -= bytes
                val (snapshot, recoveryOwner) = SQLiteRuntimeStore.readQuestionCheckpoint(db, source.message) ?: return null
                if (snapshot.message.id.value != source.message || snapshot.message.runId.value != source.run ||
                    snapshot.message.conversationId.value != source.conversation) return null
                write(db, snapshot, recoveryOwner)
                owner = header() ?: return null
            }
            val hasher by lazy(LazyThreadSafetyMode.NONE) { EvidenceHasher() }
            val matches = mutableMapOf<RetainedToolOutcomes.Result, ToolDisposition>()
            val calls = mutableListOf<ToolInvocation>()
            val questions = source.tools.filter { it.invocation.name == app.daiyu.android.domain.question.ASK_USER_TOOL_NAME }
                .groupBy { it.invocation.id.value }
            db.rawQuery("SELECT position,call_id,name,arguments_hash,result_hash,disposition FROM $TOOLS WHERE message_id=? ORDER BY position", arrayOf(source.message)).use { c ->
                while (c.moveToNext()) {
                    val position = c.getInt(0)
                    fun matchesCall(call: ToolInvocation) = call.id.value == c.getString(1) && call.name == c.getString(2) && hasher.hash(call.arguments) == c.getString(3)
                    if (position == -1) {
                        questions[c.getString(1)].orEmpty().forEach { if (matchesCall(it.invocation)) calls.add(it.invocation) }
                    } else {
                        val block = source.tools.getOrNull(position) ?: continue
                        if (matchesCall(block.invocation) && block.result?.let { hasher.hash(it) } == c.getString(4)) {
                            matches[RetainedToolOutcomes.Result(block.invocation, block.result, position)] = ToolDisposition.valueOf(c.getString(5))
                        }
                    }
                }
            }
            val question = if (calls.isEmpty()) null else QuestionCheckpointEvidence.from(MessageId(source.message), ConversationId(source.conversation), RunId(source.run), owner.first, owner.second, calls)
            db.setTransactionSuccessful()
            return Evidence(matches, question)
        } finally { db.endTransaction() }
    }
}
