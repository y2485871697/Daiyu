package app.daiyu.android

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.SummaryReference
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** A previously summarized prefix, in addition to (not instead of) the entire rich tail.
 * Produce one turn at a time. No padding, forced collection or heap-limit changes. */
internal object SendHistoryPressure {
    const val PREFIX = 48
    private const val WIDTH = 24 * 1024
    private fun originals(c: Conversation): Sequence<Message> = sequence {
        repeat(PREFIX / 2) { turn ->
            val key = "send-pressure-$turn"
            val user = Message(MessageId("q-$key"), c.id, RunId(key), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "离线校验第 $turn 组原文")), RunStatus.COMPLETED)
            yield(user)
            // Many mid-sized independent fields take the streaming owner path, not the
            // single large receipt fast path. Keep Unicode and JSON escapes across buffers.
            val blocks = List(12) { i ->
                val line = "$turn/$i \"离线记录\" \\ 0123456789abcdefghijklmnopqrstuvwxyz 😃\n"
                MessageBlock.Text("t-$turn-$i", line.repeat(WIDTH / line.length))
            }
            val id = MessageId("a-$key")
            yield(user.copy(id = id, role = Message.ASSISTANT_ROLE, blocks = blocks,
                historySegments = listOf(MessageHistorySegment(id, Message.ASSISTANT_ROLE, blocks, emptyList()))))
        }
    }
    fun seed(db: SQLiteDatabase, c: Conversation) {
        check(BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && db.inTransaction())
        originals(c).forEach { db.insertOrThrow("messages", null, ContextService.messageValues(it)) }
        repeat(4) { i ->
            val count = (i + 1) * (PREFIX / 4)
            db.insertOrThrow("context_archives", null, ContentValues().apply {
                put("id", "send-archive-$i"); put("conversation_id", c.id.value); put("prefix_count", count)
                put("revision", ContextRevision.digest(originals(c).take(count)))
                put("blob_hash", SummaryReference.PHYSICAL.locator); put("created", System.currentTimeMillis() + i)
                put("active", if (i == 3) 1 else 0); put("summary", ExpandedBoundaries.summary(i))
            })
        }
    }
    // Check persisted spelling, not just a count, a revision string or a successful send.
    fun verifyPrefix(db: SQLiteDatabase, c: Conversation) {
        db.beginTransaction()
        try {
            db.compileStatement("SELECT count(*) FROM messages WHERE conversation_id=? AND id=? AND run_id=? " +
                "AND role=? AND status=? AND error IS NULL AND created_at IS NULL AND " +
                "CAST(blocks AS BLOB)=CAST(? AS BLOB) AND CAST(protocol AS BLOB)=CAST(? AS BLOB) " +
                "AND CAST(history_segments AS BLOB)=CAST(? AS BLOB)").use { stmt ->
                originals(c).forEach { m ->
                    val fields = ContextService.messageValues(m)
                    listOf("conversation_id", "id", "run_id", "role", "status", "blocks", "protocol", "history_segments")
                        .forEachIndexed { i, name -> stmt.bindString(i + 1, fields.getAsString(name)) }
                    check(stmt.simpleQueryForLong() == 1L) { "resend_original_changed" }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    // A fresh isolated read after the run, never a mutation of persisted history.
    fun verifySendProof(database: app.daiyu.android.storage.ConversationDatabase, c: Conversation) {
        val row = originals(c).first { it.role == Message.ASSISTANT_ROLE }
        val blocks = row.blocks.toMutableList()
        val tail = blocks.last() as MessageBlock.Text
        blocks[blocks.lastIndex] = tail.copy(text = tail.text.dropLast(1) + "!")
        val changed = row.copy(blocks = blocks, historySegments = listOf(row.historySegments.single().copy(blocks = blocks)))
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val proof = app.daiyu.android.context.ContextMessageColumns.Proof()
            fun test(value: Message, strict: Boolean) = database.provenSendRow(db, c.id, value, strict, proof)
            for (strict in listOf(true, false)) {
                check(test(row, strict))
                check(!test(changed, strict))
                check(!test(row.copy(createdAt = 1L), strict))
                check(!test(row.copy(runId = RunId("other-run")), strict))
                val segment = row.historySegments.single()
                check(!test(row.copy(historySegments = listOf(segment.copy(createdAt = 1L))), strict))
                check(test(row, strict))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "send_proof_verified").put("count", 12).toString())
    }

    // Independent reference on the handset, outside all measured windows. Fields
    // include UTF-8 width boundaries and malformed input on both sides of a cut.
    fun verifyRevision(c: Conversation) {
        val samples = listOf("", "a".repeat(1023), "b".repeat(1024), "界".repeat(8192),
            "a".repeat(8191) + "😃" + "Z".repeat(8192), "\u0000\u007f\u0080\u07ff\u0800😃".repeat(4096),
            "a".repeat(8191) + "\ud800" + "z", "b".repeat(8192) + "\udc00", "q".repeat(131073))
        val rows = samples.mapIndexed { index, value ->
            Message(MessageId("revision-$index"), c.id, RunId("revision-$index"), Message.USER_ROLE,
                listOf(MessageBlock.Text("item", value)), RunStatus.COMPLETED)
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val length = java.nio.ByteBuffer.allocate(4)
        var tokens = 0L
        fun field(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(length.putInt(0, bytes.size).array())
            digest.update(bytes)
        }
        rows.forEachIndexed { index, row ->
            listOf(row.id.value, row.conversationId.value, row.runId.value, row.role, row.status.name,
                "null", "", "1", "text", "item", samples[index], "0").forEach(::field)
            tokens += 16L + samples[index].toByteArray(Charsets.UTF_8).size
        }
        val expected = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(ContextRevision.digest(rows) == expected && ContextRevision.digest(rows.asSequence()) == expected)
        check(app.daiyu.android.domain.context.estimateTokens(rows) == tokens)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "revision_bytes_verified")
            .put("count", rows.size).toString())
    }

    fun verifySizing() {
        val writer = app.daiyu.android.storage.CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val rows = org.json.JSONArray().put(JSONObject.NULL).put(false).put(true).put(-7).put(0.125)
            .put(org.json.JSONArray()).put(JSONObject()).put("😃界".repeat(8193))
        val root = JSONObject().put("history", rows).put("escaped\"\n", "a\\b\nc")
            .put("text", JSONObject().put("type", "text").put("item", "段落"))
        val raw = root.toString().toByteArray(Charsets.UTF_8)
        check(writer.measureUtf8(root, raw.size) == raw.size)
        check(writer.writeJsonUtf8(root, raw.size).contentEquals(raw))
        try {
            writer.measureUtf8(root, raw.size - 1)
            error("checkpoint_size_limit_missed")
        } catch (_: app.daiyu.android.storage.CheckpointJsonWriter.ByteLimitExceeded) { }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "checkpoint_size_verified").put("count", 3).toString())
    }

    /** Independent of the send window. Sample the entire existing foreground dwell. */
    class HeapInterval(private val trackCollections: Boolean = false,
        private val drainWork: ReplayDrainWork? = null) {
        private val active = AtomicBoolean(true)
        private val window = CheckpointPressure.SendWindow()
        // Same sampler, no new thread, no resetting the all-run peak at visit boundaries.
        @Volatile private var visiting = false
        private var samples = 0
        private var high = 0L
        private var low = Long.MAX_VALUE
        private var highAt = 0L
        private var firstOverAt = 0L
        // Diagnostic only: the first sample after an observed ART counter
        // increase still includes intervening allocations. Not a live-set size.
        private var gcCount: Long? = null
        private var gcWindows = 0
        private var gcLow = Long.MAX_VALUE
        private var gcLast = 0L
        private var gcLastCommitted = 0L
        @Volatile var privateProfile: PrivateVisitStats? = null
        @Volatile var ledger: PrivateFrameLedger? = null
        @Synchronized private fun recordVisit() {
            if (!visiting) return
            val rt = Runtime.getRuntime()
            val gc = if (trackCollections && samples % 5 == 0)
                android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() else null
            val committed = rt.totalMemory()
            val used = committed - rt.freeMemory()
            if (gc != null) {
                val previous = gcCount
                if (previous != null && gc > previous) {
                    ledger?.collectionObserved()
                    gcWindows++
                    gcLow = minOf(gcLow, used)
                    gcLast = used
                    gcLastCommitted = committed
                }
                gcCount = gc
            }
            // Same monotonic clock as ComplexMotionReplay. Only the sampler's
            // observation is timestamped, not a cause or an allocation owner.
            if (used > high) {
                high = used
                highAt = System.nanoTime()
                if (firstOverAt == 0L && used > 350L * 1024 * 1024) firstOverAt = highAt
            }
            privateProfile?.sample(used)
            drainWork?.sample(used)
            low = minOf(low, used)
            samples++
        }
        @Synchronized fun sampleBoundary() {
            if (!visiting) return
            window.sample()
            recordVisit()
        }
        @Synchronized fun beginVisit() {
            check(!visiting)
            samples = 0; high = 0; low = Long.MAX_VALUE
            highAt = 0L; firstOverAt = 0L
            gcCount = null; gcWindows = 0; gcLow = Long.MAX_VALUE; gcLast = 0L; gcLastCommitted = 0L
            visiting = true
            recordVisit()
        }
        @Synchronized fun endVisit(index: Int, lane: Int): JSONObject {
            check(visiting)
            recordVisit()
            visiting = false
            return JSONObject().put("stage", "visit_heap").put("visit", index).put("lane", lane)
                .put("samples", samples).put("min_bytes", low).put("max_bytes", high)
                .put("max_ns", highAt).put("first_over_ns", firstOverAt)
                .also { row ->
                    if (trackCollections) row.put("gc_windows", gcWindows)
                    if (gcWindows > 0) row.put("gc_low_bytes", gcLow).put("gc_last_bytes", gcLast)
                        .put("gc_last_committed", gcLastCommitted)
                }
        }
        private val thread = Thread({
            while (active.get()) {
                window.sample()
                app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.observe()
                if (visiting) recordVisit()
                Thread.sleep(20)
            }
        }, "offline-live-heap")
        fun peakSoFar() = window.peak.get()
        fun start() { window.sample(); thread.start() }
        fun end(evidence: JSONObject, label: String) {
            window.sample()
            active.set(false)
            thread.join()
            evidence.put(label + "_peak", window.peak.get()).put(label + "_samples", window.samples.get())
        }
    }

    /** Keep the precise row samples separate from the whole send interval. */
    fun <T> measure(pressure: CheckpointPressure, evidence: JSONObject, work: () -> T): T {
        check(pressure.sendWindow == null)
        val reads = CheckpointPressure.SendWindow()
        val timer = CheckpointPressure.SendWindow()
        val active = AtomicBoolean(true)
        val worker = Thread({
            while (active.get()) { timer.sample(); reads.observe(); Thread.sleep(20) }
        }, "offline-send-heap")
        timer.sample()
        evidence.put("stage", "resend_begin").put("used", timer.peak.get()).put("ns", System.nanoTime())
        android.util.Log.i("DaiyuDbReplay", evidence.toString())
        worker.start()
        pressure.sendWindow = reads
        try { return work() } finally {
            pressure.sendWindow = null
            active.set(false); worker.join(); timer.sample()
            val phases = reads.phasePeaks()
            val high = CheckpointPressure.SendWindow.Step.entries.maxOf { phases.getLong(it.name) }
            evidence.put("phases", phases).put("verified_rows", reads.verifiedRows.get())
                .put("startup_detail", reads.startupReport())
            evidence.put("stage", "resend_measure").put("before", evidence.getLong("used"))
                .put("used", maxOf(high, reads.peak.get(), timer.peak.get())).put("row_peak", reads.peak.get())
                .put("reads", reads.reads.get()).put("rows", reads.rows.get()).put("samples", timer.samples.get())
                .put("end_ns", System.nanoTime())
            android.util.Log.i("DaiyuDbReplay", evidence.toString())
        }
    }
}
