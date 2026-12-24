package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageHistory
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.security.DigestInputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

/** One durable history per running message. Never a shared history cache. A writer
 * can reference it only while its exact row/segment/leaf witnesses still match.
 * Cold readers resolve and verify the whole array in the parent transaction. */
internal class RunningHistoryFrame private constructor(
    private val first: RuntimeCheckpointStamp, private val logical: Boolean,
    private val proof: ProjectedHistoryPrefix, val key: String, val size: Int,
    private val sealIndex: TerminalHistorySeal.Index?,
) {
    fun stillCovers(history: List<Message>) = proof.matchesEntire(history)

    fun belongsTo(message: Message, owner: String?, process: String) = first.belongsTo(message, owner, process)

    fun matches(next: RunCheckpoint, process: String): Boolean {
        val m = next.message
        return next.context == null && next.logicalTail == logical && m.status == RunStatus.RUNNING &&
            next.phase != ExecutionPhase.TERMINAL && belongsTo(m, next.owner, process) &&
            next.revision > 1 && proof.matchesEntire(next.history)
    }

    fun terminal(next: RunCheckpoint, process: String, writer: CheckpointJsonWriter,
        receipts: ScreenHistoryReceiptReuse): TerminalHistorySeal? {
        val index = sealIndex ?: return null
        if (next.phase != ExecutionPhase.TERMINAL || next.message.status == RunStatus.RUNNING ||
            next.context != null || next.logicalTail != logical || next.revision <= 1 ||
            !belongsTo(next.message, next.owner, process) || !proof.matchesEntire(next.history)) return null
        return RunCheckpointCodec.terminalSeal(next, index, size, writer, receipts)
    }

    fun fillTerminal(db: SQLiteDatabase, next: RunCheckpoint, process: String,
        seal: TerminalHistorySeal, target: ByteArray) {
        check(db.inTransaction() && seal.belongsTo(sealIndex, size))
        check(next.phase == ExecutionPhase.TERMINAL && next.message.status != RunStatus.RUNNING &&
            next.revision > 1 && next.context == null && next.logicalTail == logical &&
            belongsTo(next.message, next.owner, process) && proof.matchesEntire(next.history))
        requireStored(db)
        val digest = checkNotNull(SQLiteText.withUtf8Bytes(db, "runtime_history_frames", "payload", "message_id",
            first.message, {}) { seal.fill(it, target) })
        check(key == (if (logical) "logical:" else "physical:") + hexDigest(digest)) { "runtime_history_frame_invalid" }
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.let {
            it.frameReads.incrementAndGet(); it.frameReadBytes.addAndGet(size.toLong())
        }
    }

    fun requireStored(db: SQLiteDatabase) {
        check(db.rawQuery("SELECT 1 FROM runtime_history_frames WHERE message_id=? AND frame_key=? AND length(payload)=CAST(? AS INTEGER)",
            arrayOf(first.message, key, size.toString())).use { it.moveToFirst() }) { "runtime_history_frame_missing" }
    }

    class Write(val frame: RunningHistoryFrame, val hot: ByteArray, private val initial: ByteArray? = null) {
        fun verify(db: SQLiteDatabase) {
            if (initial != null) {
                db.execSQL("INSERT INTO runtime_history_frames(message_id,frame_key,payload) VALUES(?,?,?)",
                    arrayOf(frame.first.message, frame.key, initial))
                check(db.compileStatement("SELECT payload=? FROM runtime_history_frames WHERE message_id=?").use {
                    it.bindBlob(1, initial); it.bindString(2, frame.first.message); it.simpleQueryForLong() == 1L
                })
            }
            frame.requireStored(db)
        }
    }

    internal class Decoded(val rows: List<Message>, val canonicalBytes: Int)

    // A cursor owns at most one JSON row. Neither the reader nor its parse tree
    // escapes; identity and supplement checks still span the complete snapshot.
    private class FrameRows(private val logical: Boolean) {
        private val measure = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        private val retained = RetainedHistory()
        private val rows = ArrayList<Message>()
        private val identities = HashSet<Triple<String, String, String>>()
        private var canonical = 2 // []

        fun append(reader: JsonReader) {
            require(rows.size < ArchiveCodec.MAX_MESSAGES)
            val item = app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE) as JSONObject
            val comma = if (rows.isEmpty()) 0 else 1
            val cost = measure.measureUtf8(item, RunCheckpointCodec.MAX_BYTES - canonical - comma)
            canonical += comma + cost
            val row = if (logical) RunCheckpointCodec.projectedRow(item, measure) else {
                val decoded = ArchiveCodec.decodeCheckpointArray(JSONArray().put(item), measure).single()
                require(identities.add(Triple(decoded.conversationId.value, decoded.runId.value, decoded.id.value)))
                decoded
            }
            rows.add(retained.add(row))
        }

        fun finish(): Decoded {
            // Logical rows are validated together by RunCheckpointCodec.validate;
            // repeated flattened assistant occurrences are legal only there.
            if (!logical) MessageHistory.validate(rows)
            return Decoded(rows, canonical)
        }
    }

    companion object {
        private const val MIN = 256 * 1024
        private const val MAX = 32 * 1024 * 1024
        private fun digest(bytes: ByteArray) = hexDigest(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hexDigest(raw: ByteArray): String {
            val hex = "0123456789abcdef"
            return buildString(64) { for (byte in raw) { append(hex[(byte.toInt() ushr 4) and 15]); append(hex[byte.toInt() and 15]) } }
        }
        fun install(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS runtime_history_frames(message_id TEXT NOT NULL PRIMARY KEY REFERENCES runtime_checkpoints(message_id) ON DELETE CASCADE, frame_key TEXT NOT NULL, payload BLOB NOT NULL CHECK(typeof(payload)='blob'))")
            // REPLACE must not bypass the UPDATE guard. Terminal publication and
            // cascading parent deletion are the only legal retirement points.
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rhf_update BEFORE UPDATE ON runtime_history_frames BEGIN SELECT RAISE(ABORT,'immutable history'); END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rhf_insert BEFORE INSERT ON runtime_history_frames WHEN EXISTS(SELECT 1 FROM runtime_history_frames WHERE message_id=NEW.message_id) BEGIN SELECT RAISE(ABORT,'duplicate history'); END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rhf_delete BEFORE DELETE ON runtime_history_frames WHEN EXISTS(SELECT 1 FROM runtime_checkpoints WHERE message_id=OLD.message_id AND phase!='TERMINAL') BEGIN SELECT RAISE(ABORT,'live history'); END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rhf_close AFTER UPDATE OF phase ON runtime_checkpoints WHEN NEW.phase='TERMINAL' BEGIN DELETE FROM runtime_history_frames WHERE message_id=NEW.message_id; END")
        }

        fun prepare(next: RunCheckpoint, process: String, previous: RunningHistoryFrame?, writer: CheckpointJsonWriter): Write? {
            if (next.context != null || next.message.status != RunStatus.RUNNING || next.phase == ExecutionPhase.TERMINAL) return null
            if (previous != null) {
                if (!previous.matches(next, process)) return null
                return RunCheckpointCodec.linked(next, writer, previous)?.let { Write(previous, it) }
            }
            if (next.revision != 1L || next.history.isEmpty()) return null
            val (stable, proof) = ProjectedHistoryPrefix.freezeEntire(next.history) ?: return null
            val link = RunCheckpointCodec.initialLinked(next.copy(history = stable), writer, MIN..MAX) { data ->
                (if (next.logicalTail) "logical:" else "physical:") + digest(data)
            } ?: return null
            val frame = RunningHistoryFrame(RuntimeCheckpointStamp.of(next, process), next.logicalTail, proof,
                link.key, link.data.size, link.seal)
            return Write(frame, link.hot, link.data)
        }

        fun read(db: SQLiteDatabase, id: String, key: String, logical: Boolean, limit: Int): Decoded {
            check(db.inTransaction())
            val size = db.rawQuery("SELECT length(payload) FROM runtime_history_frames WHERE message_id=? AND frame_key=?",
                arrayOf(id, key)).use { check(it.moveToFirst()); it.getLong(0) }
            check(size in MIN.toLong()..minOf(limit, MAX).toLong())
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.let {
                it.frameReads.incrementAndGet(); it.frameReadBytes.addAndGet(size)
            }
            // The same snapshot supplies the size, bytes and digest. Do not retain a
            // contiguous frame or its decoded JSON string alongside the object graph.
            val hash = MessageDigest.getInstance("SHA-256")
            val rows = checkNotNull(SQLiteText.withUtf8Bytes(db, "runtime_history_frames", "payload", "message_id", id, {}) { input ->
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val stream = DigestInputStream(input, hash)
                JsonReader(InputStreamReader(stream, decoder)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    val result = FrameRows(logical)
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
                        result.append(reader)
                    }
                    reader.endArray()
                    require(reader.peek() == JsonToken.END_DOCUMENT)
                    result.finish()
                }
            })
            check(key == (if (logical) "logical:" else "physical:") + hexDigest(hash.digest())) { "runtime_history_frame_invalid" }
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.FRAME, rows.rows, size)
            return rows
        }
    }
}
