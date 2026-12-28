package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.question.QuestionCheckpointEvidence
import app.daiyu.android.ui.RetainedToolOutcomes
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReferenceArray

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

    internal class Entry(val position: Int, val id: String, val name: String, val arguments: String,
        val result: String?, val disposition: ToolDisposition?)

    // Streaming revisions repeatedly publish the same immutable receipt strings.
    // This lease-local memo has no SQL, message, invocation or disposition and
    // cannot supply any of them. Slot collisions and collected inputs are misses.
    // A single atomic read observes the source and its digest as one record.
    internal class DisplayHashes(slots: Int = 256) {
        private class Saved(text: String, val digest: String) : WeakReference<String>(text)
        private val table = AtomicReferenceArray<Saved?>(slots)
        init { require(slots in 1..256) }

        fun hash(text: String, hasher: Lazy<EvidenceHasher>): String {
            val slot = (System.identityHashCode(text) and Int.MAX_VALUE) % table.length()
            val prior = table.get(slot)
            if (prior != null && prior.get() === text) return prior.digest
            val digest = hasher.value.hash(text)
            table.set(slot, Saved(text, digest))
            return digest
        }
        fun clear() { for (i in 0 until table.length()) table.set(i, null) }
    }

    // Always derive positions, unique IDs and current outcomes from this frozen
    // revision. Read-side matches below still recompute both hashes independently.
    fun prepare(checkpoint: RunCheckpoint, hashes: DisplayHashes? = null): List<Entry> {
        if (checkpoint.tools.isEmpty()) return emptyList()
        val hasher = lazy(LazyThreadSafetyMode.NONE) { EvidenceHasher() }
        fun hash(text: String) = hashes?.hash(text, hasher) ?: hasher.value.hash(text)
        fun entry(position: Int, call: ToolInvocation, result: String?, disposition: ToolDisposition?) =
            Entry(position, call.id.value, call.name, hash(call.arguments), result?.let(::hash), disposition)
        val occurrences = checkpoint.tools.groupingBy { it.invocation.id }.eachCount()
        return buildList {
            RetainedToolOutcomes.outcomes(checkpoint.message, checkpoint.tools).forEach { (key, disposition) ->
                if (occurrences[key.invocation.id] == 1) add(entry(key.position, key.invocation, key.text, disposition))
            }
            for (tool in checkpoint.tools) if (tool.invocation.name == app.daiyu.android.domain.question.ASK_USER_TOOL_NAME)
                add(entry(-1, tool.invocation, null, null))
        }
    }

    fun write(db: SQLiteDatabase, checkpoint: RunCheckpoint, recoveryOwner: String?, entries: List<Entry> = prepare(checkpoint)) {
        check(db.inTransaction())
        val m = checkpoint.message
        val id = m.id.value
        db.delete(HEADER, "message_id=?", arrayOf(id))
        check(db.insertOrThrow(HEADER, null, ContentValues().apply {
            put("message_id", id); put("conversation_id", m.conversationId.value); put("run_id", m.runId.value)
            put("owner", checkpoint.owner); put("revision", checkpoint.revision); put("recovery_owner", recoveryOwner)
        }) != -1L)
        if (entries.isEmpty()) return
        // Keep the header and all rows in the caller's transaction. Do not keep a
        // statement or any of its bindings across revisions, triggers or failures.
        db.compileStatement("INSERT INTO $TOOLS(message_id,position,call_id,name,arguments_hash,result_hash,disposition) " +
            "VALUES(?,?,?,?,?,?,?)").use { row ->
            row.bindString(1, id)
            for (entry in entries) {
                row.bindLong(2, entry.position.toLong())
                row.bindString(3, entry.id)
                row.bindString(4, entry.name)
                row.bindString(5, entry.arguments)
                if (entry.result == null) row.bindNull(6) else row.bindString(6, entry.result)
                if (entry.disposition == null) row.bindNull(7) else row.bindString(7, entry.disposition.name)
                check(row.executeInsert() != -1L)
            }
        }
    }

    // A header is retired by any parent UPDATE/DELETE. Resolve just this call against
    // the exact committed owner and position, never a cache or a similarly named call.
    fun screenshot(db: SQLiteDatabase, message: Message, callId: String): ToolRecord? {
        check(db.inTransaction() && message.role == Message.ASSISTANT_ROLE)
        val args = arrayOf(callId, message.id.value, message.conversationId.value, message.runId.value)
        val proof = db.rawQuery("""SELECT t.position,t.name,t.arguments_hash,t.result_hash,t.disposition
            FROM $HEADER h JOIN runtime_checkpoints r ON r.message_id=h.message_id
                AND r.revision=h.revision AND r.owner=h.owner AND r.conversation_id=h.conversation_id AND r.run_id=h.run_id
            LEFT JOIN $TOOLS t ON t.message_id=h.message_id AND t.position>=0 AND t.call_id=?
            WHERE h.message_id=? AND h.conversation_id=? AND h.run_id=? LIMIT 2""", args).use { c ->
            if (!c.moveToFirst()) null else {
                if (c.isNull(0) || c.isNull(3) || c.count != 1) return null
                Entry(c.getInt(0), callId, c.getString(1), c.getString(2), c.getString(3), ToolDisposition.valueOf(c.getString(4)))
            }
        }
        val names = setOf("screen", "browser_read", "browser_write")
        val blocks = if (message.historySegments.isEmpty()) message.blocks.asSequence() else
            message.historySegments.asSequence().filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.blocks.asSequence() }
        val match = blocks.filterIsInstance<MessageBlock.Tool>().withIndex().singleOrNull {
            it.value.invocation.id.value == callId
        } ?: return null
        val tool = match.value
        if (proof == null) {
            // Pre-projection databases: never infer success from an owner block alone.
            val prior = SQLiteRuntimeStore.readCheckpointSnapshot(db, message.id.value) ?: return null
            check(prior.message.id == message.id && prior.message.role == message.role &&
                prior.message.conversationId == message.conversationId && prior.message.runId == message.runId)
            val record = prior.tools.singleOrNull { it.invocation.id.value == callId } ?: return null
            return record.takeIf { it.disposition == ToolDisposition.SUCCEEDED && it.invocation.name in names &&
                it.invocation == tool.invocation && it.result != null && it.result == tool.result }
        }
        if (proof.position != match.index || proof.name !in names || proof.disposition != ToolDisposition.SUCCEEDED) return null
        val result = tool.result ?: return null
        val hash = EvidenceHasher()
        if (tool.invocation.id.value != callId || tool.invocation.name != proof.name ||
            hash.hash(tool.invocation.arguments) != proof.arguments || hash.hash(result) != proof.result) return null
        return ToolRecord(tool.invocation, ToolDisposition.SUCCEEDED, result)
    }

    class LegacyBudget(var remaining: Long = HistoryMemoryBudget.current().legacyCheckpointBytes)

    fun read(db: SQLiteDatabase, source: RetainedToolOutcomes.Source, budget: LegacyBudget): Evidence? {
        // Header hits and tools with no checkpoint need no writer. If backfill really
        // is needed, drop the read snapshot and start over, including owner, header,
        // budget and revision checks. Never promote a stale read or charge twice.
        if (android.os.Build.VERSION.SDK_INT >= 35 && !db.inTransaction() && db.isWriteAheadLoggingEnabled) {
            var legacy = false
            val evidence = readSnapshot(db, source, budget) { legacy = true }
            if (!legacy) return evidence
        }
        return readSnapshot(db, source, budget, null)
    }

    private fun readSnapshot(db: SQLiteDatabase, source: RetainedToolOutcomes.Source, budget: LegacyBudget,
        needsBackfill: (() -> Unit)?): Evidence? {
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        if (needsBackfill != null && android.os.Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly()
        else db.beginTransactionNonExclusive()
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
                if (needsBackfill != null) {
                    needsBackfill()
                    return null
                }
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
