package app.daiyu.android

import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.test.InstrumentationTestCase
import android.util.Base64
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.context.ContextService
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.CheckpointPressure.EventClock
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.context.HistoryReceiptEvidence
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.PackedSqlBytes
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.CommitMessageDecodeReuse
import app.daiyu.android.storage.StoredMessageColumns
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.SQLiteRuntimeStore
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Opt-in only. Host receives counters, not a dump, model output or database. */
@Suppress("DEPRECATION")
class MixedTwentyPressure : InstrumentationTestCase() {
    private val heap = Runtime.getRuntime()
    private val peak = AtomicLong()
    private val draws = AtomicInteger()
    private val writes = AtomicInteger()
    private val reads = AtomicInteger()
    private val deltas = AtomicInteger()
    private val overlap = AtomicInteger()
    private val progress = mutableStateOf("ready")
    private val cap = heap.maxMemory()
    private val invalid = AtomicLong()
    private val accepted = AtomicLong()
    // ART can change the footprint between the two Runtime calls. Do not turn a
    // cross-GC pair into a peak or clip it to the limit. Account for rejected reads.
    private fun reading(): Long? {
        val before = heap.totalMemory()
        val free = heap.freeMemory()
        val after = heap.totalMemory()
        if (before != after || free !in 0 until before || before - free > cap) {
            invalid.incrementAndGet()
            return null
        }
        return before - free
    }
    private fun used(): Long {
        repeat(64) { reading()?.let { return it } }
        error("unstable footprint")
    }
    // Same sampler and same score. Only the sampler writes these rows; consume
    // after termination. Counts near a sample describe overlap, not attribution.
    private val startup = Array(16) { LongArray(9) }
    private val historyWindows = Array(16) { LongArray(9) }
    private val slabWindows = Array(16) { LongArray(9) }
    private val currentWave = AtomicInteger(-1)
    private val built = AtomicInteger()
    private val active = AtomicInteger()
    private fun sample() {
        val wave = currentWave.get()
        val bytes = reading() ?: return
        peak.accumulateAndGet(bytes) { a, b -> maxOf(a,b) }
        accepted.incrementAndGet()
        if (wave in startup.indices) {
            val ready = built.get()
            val done = writes.get()
            val reading = active.get()
            if (currentWave.get() != wave) return
            val row = startup[wave]
            row[1]++
            if (bytes > row[2]) {
                row[2] = bytes
                row[3] = ready.toLong()
                row[4] = done.toLong()
                row[5] = reading.toLong()
            }
        }
    }
    private fun emit(vararg counters: Long) {
        instrumentation.sendStatus(2, Bundle().apply { putString("mixed20", counters.joinToString(",")) })
    }
    private fun gc() = checkNotNull(Debug.getRuntimeStat("art.gc.gc-count")).toLong()
    private fun blocking() = checkNotNull(Debug.getRuntimeStat("art.gc.blocking-gc-count")).toLong()

    fun testTwentyMixed() {
        if (InstrumentationRegistry.getArguments().getString("mixed20") != "cloud-only") return
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.contains("x86_64"))
        // The API 35 image may actually expose 576 MiB despite the AVD setting.
        // Use only the excess as a test-only resident payload. Report both values;
        // this is not a different runtime limit and does not simulate ART policy.
        val excess = (cap - 512L * 1024 * 1024).coerceAtLeast(0L)
        check(excess <= 256L * 1024 * 1024)
        emit(1, 35, cap, excess)
        val reserve = ByteArray(excess.toInt())
        for (page in reserve.indices step 4096) reserve[page] = 1
        val base = instrumentation.targetContext
        val run = InstrumentationRegistry.getArguments().getString("dbround") ?: "1"
        check(run == "1" || run == "2" || run == "3")
        val isolated = object : ContextWrapper(base) {
            override fun getDatabasePath(name: String): File = base.getDatabasePath("mixed20-$run-$name")
        }
        check(!isolated.getDatabasePath("conversations.db").exists())
        val activity = instrumentation.startActivitySync(Intent(base, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    BasicText(progress.value, Modifier.drawWithContent { drawContent(); draws.incrementAndGet() })
                }
            }
            ConversationDatabase(isolated).use { database -> runPressure(database) }
        } finally {
            java.lang.ref.Reference.reachabilityFence(reserve)
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    // Distinct PNG ancillary chunks and CRCs: no warm identical-row shortcut across all six receipts.
    private fun receipt(id: ConversationId, n: Int): Message {
        val png = Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aE6sAAAAASUVORK5CYII=", Base64.DEFAULT)
        val padding = ByteArray(1_000_000).apply { this[0] = n.toByte() }
        val type = "raNd".toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply { update(type); update(padding) }.value.toInt()
        val bytes = java.nio.ByteBuffer.allocate(png.size + padding.size + 12).put(png,0,png.size-12)
            .putInt(padding.size).put(type).put(padding).putInt(crc).put(png,png.size-12,12).array()
        val args = "{\"operation\":\"screenshot\"}"
        val result = JSONObject().put("observation_id", "synthetic").put("width",1).put("height",1)
            .put("mime_type","image/png").put("data_base64",Base64.encodeToString(bytes, Base64.NO_WRAP)).toString()
        val call = "screen-$n"
        val block = MessageBlock.Tool(ToolInvocation(ToolCallId(call),"screen",args),result)
        val protocol = listOf(JSONObject().put("type","function_call").put("call_id",call).put("name","screen")
            .put("arguments",args).toString(), JSONObject().put("type","function_call_output").put("call_id",call)
            .put("output",result).toString())
        val mid = MessageId("history-$n")
        return Message(mid,id,RunId("old-$n"),"assistant",listOf(block),RunStatus.COMPLETED,
            protocolItems = protocol, historySegments = listOf(MessageHistorySegment(mid,"assistant",listOf(block),protocol)))
    }

    // Process-wide ART deltas, not per-thread attribution or UI pauses. During mixed
    // pressure measure only four disjoint intervals. Replay after the last scored
    // counter, with no competing lanes, using the same DB and a blank control.
    private class AllocationProbe {
        private val names = arrayOf("art.gc.bytes-allocated", "art.gc.bytes-freed", "art.gc.gc-count",
            "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")
        // attempts, rejected, elapsed us, then the six ART counters above
        val totals = Array(14) { LongArray(9) }
        private fun snapshot(): LongArray = LongArray(names.size) {
            Debug.getRuntimeStat(names[it])?.toLongOrNull() ?: -1L
        }
        private fun add(index: Int, start: Long, before: LongArray) {
            val micros = (System.nanoTime() - start) / 1000L
            val after = snapshot()
            val row = totals[index]
            row[0]++
            if (before.indices.any { before[it] < 0 || after[it] < before[it] }) {
                row[1]++
                return
            }
            row[2] += micros
            for (i in before.indices) row[i+3] += after[i] - before[i]
        }
        private var last = LongArray(0)
        private var since = 0L
        fun boundary(wave: Int) {
            val slot = when (wave) { 0 -> -1; 1 -> 0; 16 -> 1; 240 -> 2; 256 -> 3; else -> return }
            if (slot >= 0) add(slot, since, last)
            if (wave != 256) {
                last = snapshot()
                since = System.nanoTime()
            }
        }
        fun <T> measure(index: Int, work: () -> T): T {
            val before = snapshot()
            val start = System.nanoTime()
            val result = work()
            add(index, start, before)
            return result
        }
    }

    private fun replay(db: android.database.sqlite.SQLiteDatabase, probe: AllocationProbe,
        fixture: (Int) -> RunCheckpoint) {
        val encoder = PackedSqlBytes.Encoder()
        repeat(20) { i ->
            probe.measure(4) { Unit }
            val cp = probe.measure(5) { fixture(i) }
            val bytes = probe.measure(6) { RunCheckpointCodec.encodeUtf8(cp, CheckpointJsonWriter()) }
            val packed = probe.measure(7) { checkNotNull(encoder.pack(bytes, 512 * 1024)) }
            val out = ByteArray(bytes.size)
            packed.restore(out)
            check(out.contentEquals(bytes))
            val id = cp.message.id.value
            db.beginTransactionReadOnly()
            try {
                // Recovery changes the payload. Use its actual SQL spelling, including padding.
                val raw = checkNotNull(SQLiteText.withUtf8Bytes(db, "runtime_checkpoints", "payload",
                    "message_id", id, {}) { it.readBytes() })
                probe.measure(8) {
                    db.compileStatement("SELECT length(CAST(? AS BLOB))").use {
                        it.bindBlob(1, raw)
                        check(it.simpleQueryForLong() == raw.size.toLong())
                    }
                }
                probe.measure(9) {
                    db.compileStatement("SELECT CAST(payload AS BLOB)=CAST(? AS BLOB) " +
                        "FROM runtime_checkpoints WHERE message_id=?").use {
                        it.bindBlob(1, raw)
                        it.bindString(2, id)
                        check(it.simpleQueryForLong() == 1L)
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val owner = cp.message.conversationId
            HistoryReceiptEvidence.clear(db)
            val cold = probe.measure(10) { ContextService.read(db, owner) }
            val warm = probe.measure(11) { ContextService.read(db, owner) }
            check(cold.size == 8 && cold == warm && cold.last().id == cp.message.id)
            val result = checkNotNull((cold.first().blocks.single() as MessageBlock.Tool).result)
            val body = result.toByteArray(Charsets.UTF_8)
            val proof = checkNotNull(encoder.pack(body, 128 * 1024))
            val restored = probe.measure(12) { HistoryReceiptEvidence.restoreBody(proof, body.size == result.length) }
            check(restored == result)
            val saved = probe.measure(13) { SQLiteRuntimeStore.readCheckpointSnapshot(db, id) }
            check(checkNotNull(saved).message.blocks == cp.message.blocks)
        }
        for ((index, row) in probe.totals.withIndex()) instrumentation.sendStatus(2, Bundle().apply {
            putString("dballoc", "$index," + row.joinToString(","))
        })
    }

    // After all scored windows, compare three independent full-column proofs
    // on the same live rows in one snapshot. Rotate order per row/pass. Never
    // carry a match into a later read; also require rejection of changed tails.
    @android.annotation.TargetApi(35)
    private fun proofCosts(db: android.database.sqlite.SQLiteDatabase, ids: List<Message>) {
        val times = LongArray(3)
        val verifier = CommitMessageDecodeReuse()
        val scratch = ByteArray(65536)
        val expected = ByteArray(scratch.size)
        val where = " FROM messages WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' "
        val after = " AND status='RUNNING' AND error IS NULL AND CAST(protocol AS BLOB)=x'5b5d' " +
            "AND created_at IS ?4 AND typeof(created_at) IN ('integer','null')"
        val bound = "SELECT EXISTS(SELECT 1" + where + "AND CAST(blocks AS BLOB)=?5" + after +
            " AND CAST(history_segments AS BLOB)=?6)"
        val pull = "SELECT CAST(blocks AS BLOB), CAST(history_segments AS BLOB)" + where + after
        fun same(stmt: android.database.sqlite.SQLiteRawStatement, col: Int, bytes: ByteArray): Boolean {
            if (stmt.getColumnLength(col) != bytes.size) return false
            var start = 0
            while (start < bytes.size) {
                val n = minOf(bytes.size-start, scratch.size)
                check(stmt.readColumnBlob(col, scratch, 0, n, start) == n)
                if (n == scratch.size) {
                    bytes.copyInto(expected, 0, start, start+n)
                    if (!expected.contentEquals(scratch)) return false
                } else for (j in 0 until n) if (bytes[start+j] != scratch[j]) return false
                start += n
            }
            return true
        }
        db.beginTransactionReadOnly()
        try {
            ids.forEachIndexed { index, m ->
                val id = m.id.value
                val owner = m.conversationId.value
                val run = m.runId.value
                val time = m.createdAt
                fun blob(key: String) = checkNotNull(SQLiteText.withUtf8Bytes(db, "messages", key, "id", id, {}) { it.readBytes() })
                val b = blob("blocks")
                val h = blob("history_segments")
                check(b.size >= SQLiteText.CHUNK_BYTES && h.size >= SQLiteText.CHUNK_BYTES)
                val fields = StoredMessageColumns(id, owner, run, m.role, m.status.name, time, "", null, "[]", "")
                fun checkPair(which: Int): Boolean {
                    if (which == 0) return db.compileStatement(bound).use { q ->
                        q.bindString(1, id); q.bindString(2, owner); q.bindString(3, run)
                        if (time == null) q.bindNull(4) else q.bindLong(4, time)
                        q.bindBlob(5, b); q.bindBlob(6, h)
                        q.simpleQueryForLong() == 1L
                    }
                    if (which == 1) return verifier.sameRunning(db, fields, b, h)
                    return db.createRawStatement(pull).use { q ->
                        q.bindText(1, id); q.bindText(2, owner); q.bindText(3, run)
                        if (time == null) q.bindNull(4) else q.bindLong(4, time)
                        q.step() && same(q, 0, b) && same(q, 1, h)
                    }
                }
                check(!verifier.sameRunning(db, fields.copy(runId = run + "-other"), b, h))
                check(!verifier.sameRunning(db, fields.copy(createdAt = if (time == null) 0L else null), b, h))
                check(!verifier.sameRunning(db, fields.copy(conversationId = owner + "-other"), b, h))
                repeat(3) { check(checkPair(it)) }
                repeat(6) { pass ->
                    repeat(3) { offset ->
                        val which = (index + pass + offset) % 3
                        val start = System.nanoTime()
                        check(checkPair(which))
                        times[which] += System.nanoTime() - start
                    }
                }
                for (value in listOf(b, h)) {
                    val at = if (index % 2 == 0) value.lastIndex else value.size / 2
                    val original = value[at]
                    value[at] = (original.toInt() xor 1).toByte()
                    repeat(3) { check(!checkPair(it)) }
                    value[at] = original
                }
            }
            db.setTransactionSuccessful()
        } finally { verifier.close(); db.endTransaction() }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("dbproof", "${ids.size * 6}," + times.joinToString(","))
        })
    }

    // Only the synthetic fixture, after scoring. Rotate the order of cache budgets
    // and alternate messages. Time a read/prove/re-read cycle under the primary
    // transaction; never change row contents, durable settings or production limits.
    private fun pageCosts(db: android.database.sqlite.SQLiteDatabase, ids: List<Message>) {
        fun scalar(sql: String) = db.compileStatement(sql).use { it.simpleQueryForLong() }
        val sizes = intArrayOf(2000, 4096, 6144)
        val times = LongArray(6)
        val verifier = CommitMessageDecodeReuse()
        db.beginTransaction()
        try {
            val original = scalar("PRAGMA main.cache_size")
            val page = scalar("PRAGMA main.page_size")
            try {
                for ((group, batch) in ids.chunked(4).withIndex()) {
                    val proofs = batch.map { m ->
                        val id = m.id.value
                        val fields = StoredMessageColumns(id, m.conversationId.value, m.runId.value,
                            m.role, m.status.name, m.createdAt, "", null, "[]", "")
                        fun blob(table: String, name: String, key: String) = checkNotNull(
                            SQLiteText.withUtf8Bytes(db, table, name, key, id, {}) { it.readBytes() })
                        val b = blob("messages", "blocks", "id")
                        val h = blob("messages", "history_segments", "id")
                        val p = blob("runtime_checkpoints", "payload", "message_id")
                        val proof: () -> Unit = {
                            db.compileStatement("SELECT CAST(payload AS BLOB)=? FROM runtime_checkpoints WHERE message_id=?").use {
                                it.bindBlob(1, p); it.bindString(2, id)
                                check(it.simpleQueryForLong() == 1L)
                            }
                            check(verifier.sameRunning(db, fields, b, h))
                        }
                        proof
                    }
                    repeat(3) { pass ->
                        repeat(3) { pos ->
                            val i = (group + pass + pos) % sizes.size
                            db.execSQL("PRAGMA main.cache_size=-${sizes[i]}")
                            check(scalar("PRAGMA main.cache_size") == -sizes[i].toLong())
                            for (proof in proofs) {
                                val first = System.nanoTime()
                                proof()
                                val again = System.nanoTime()
                                proof()
                                times[i * 2 + 1] += System.nanoTime() - again
                                times[i * 2] += again - first
                            }
                        }
                    }
                }
            } finally {
                db.execSQL("PRAGMA main.cache_size=$original")
                check(scalar("PRAGMA main.cache_size") == original)
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("dbpages", "$original,$page,${ids.size * 3}," + times.joinToString(","))
            })
        } finally { verifier.close(); db.endTransaction() }
    }

    // Independent of the scored run and its recovery. Same writer, payload and
    // 20-way wave on every pass. Each cache budget occupies every order position.
    private fun pageWrites(database: ConversationDatabase) {
        val db = database.writableDatabase
        fun budget(kib: Long? = null) = run {
            db.beginTransaction()
            try {
                if (kib != null) db.execSQL("PRAGMA main.cache_size=$kib")
                val actual = db.compileStatement("PRAGMA main.cache_size").use { it.simpleQueryForLong() }
                if (kib != null) check(kib == actual)
                db.setTransactionSuccessful()
                actual
            } finally { db.endTransaction() }
        }
        val old = budget()
        val qas = List(20) { n ->
            val owner = database.create("default").id
            val q = Message(MessageId("pw-q-$n"), owner, RunId("pw-r-$n"), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "question")), RunStatus.COMPLETED, createdAt = 12L)
            q to q.copy(id = MessageId("pw-a-$n"), role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING)
        }
        val prefix = "x".repeat(1_120_000)
        fun next(n: Int, revision: Int): RunCheckpoint {
            val (q, a) = qas[n]
            val text = listOf(MessageBlock.Text("body", "$n:$prefix" + "增🙂".repeat(revision * 4)))
            val part = MessageHistorySegment(a.id, a.role, text, createdAt = a.createdAt)
            return RunCheckpoint(a.copy(blocks = text, historySegments = listOf(part)), listOf(q),
                ExecutionPhase.BOUNDARY, owner = "pw-$n", revision = revision.toLong())
        }
        val sizes = longArrayOf(-2000, -4096, -6144)
        val times = LongArray(18)
        val paired = LongArray(36)
        val pool = Executors.newFixedThreadPool(20)
        try {
            SQLiteRuntimeStore.acquire(database).use { store ->
                store.recoverPending()
                qas.forEach { (q, a) -> database.send(q, a) }
                var rev = 0
                fun wave(overlap: Boolean = true): Long {
                    val current = ++rev
                    val gate = CyclicBarrier(21)
                    val workers = qas.indices.map { n -> pool.submit {
                        val cp = next(n, current)
                        gate.await(120, TimeUnit.SECONDS)
                        store.commitCheckpoint(cp, overlapPrefix = overlap)
                    } }
                    val begin = System.nanoTime()
                    gate.await(120, TimeUnit.SECONDS)
                    workers.forEach { it.get(180, TimeUnit.SECONDS) }
                    return System.nanoTime() - begin
                }
                repeat(3) { wave() }
                repeat(6) { pass ->
                    repeat(3) { pos ->
                        val i = (pass + if (pass < 3) pos else 2 - pos) % 3
                        budget(sizes[i])
                        times[pass * 3 + i] = wave()
                        check(budget() == sizes[i])
                    }
                }
                // Unscored, on the very same lease. Cross all six orderings
                // with alternating within-pair order. Never select a production
                // cache policy or feed these timings into the scored windows.
                val smaller = longArrayOf(-512, -1024, -2000)
                repeat(6) { pass ->
                    repeat(3) { pos ->
                        val i = (pass + if (pass < 3) pos else 2 - pos) % 3
                        budget(smaller[i])
                        repeat(2) { turn ->
                            val mode = (pass + turn) % 2
                            paired[pass * 6 + i * 2 + mode] = wave(mode == 1)
                            check(budget() == smaller[i])
                        }
                    }
                }
                check(rev == 57)
                for (n in qas.indices) {
                    val cp = next(n, rev)
                    check(SQLiteRuntimeStore.readCheckpointSnapshot(db, cp.message.id.value) == cp)
                    check(database.messages(cp.message.conversationId).last().second == cp.message)
                }
            }
        } finally {
            try {
                pool.shutdownNow()
                check(pool.awaitTermination(60, TimeUnit.SECONDS))
            } finally { budget(old) }
        }
        SQLiteRuntimeStore.acquire(database).use { it.recoverPending() }
        for (n in qas.indices) {
            val cp = next(n, 57)
            val result = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, cp.message.id.value)).message
            check(result.status == RunStatus.INTERRUPTED && result.blocks == cp.message.blocks &&
                result.historySegments == cp.message.historySegments)
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("dbwrites", times.joinToString(","))
        })
        instrumentation.sendStatus(2, Bundle().apply {
            putString("dbpaired", paired.joinToString(","))
        })
    }

    // Only after recovery. Compare complete 4 KiB slabs with non-aligned
    // starts. These costs are NOT subtracted from any stage or scored result.
    @android.annotation.TargetApi(35)
    private fun comparisonProbe(totals: LongArray) {
        val slab = CheckpointJsonWriter.UTF8_CHUNK_CHARS
        val raw = ByteArray(273 * slab + 23) { (it * 17 + (it ushr 8)).toByte() }
        val chunks = List(273) { raw.copyOfRange(19 + it * slab, 19 + (it + 1) * slab) }
        val buffer = ByteArray(slab)
        val lhs = LongArray(slab / 8)
        val rhs = LongArray(slab / 8)
        val order = java.nio.ByteOrder.nativeOrder()
        val input = java.nio.ByteBuffer.wrap(raw).order(order)
        val part = java.nio.ByteBuffer.wrap(buffer).order(order).asLongBuffer()
        fun equal(mode: Int): Boolean {
            var pos = 19
            for (bytes in chunks) {
                when (mode) {
                    0 -> {
                        raw.copyInto(buffer, 0, pos, pos + slab)
                        if (!buffer.contentEquals(bytes)) return false
                    }
                    1 -> if (!java.util.Arrays.equals(raw, pos, pos + slab, bytes, 0, slab)) return false
                    2 -> {
                        input.position(pos)
                        input.asLongBuffer().get(lhs)
                        bytes.copyInto(buffer)
                        part.position(0)
                        part.get(rhs)
                        if (!lhs.contentEquals(rhs)) return false
                    }
                    3 -> {
                        val src = java.nio.ByteBuffer.wrap(bytes).order(order)
                        var i = 0
                        while (i < slab) {
                            if (src.getLong(i) != input.getLong(pos + i)) return false
                            i += 8
                        }
                    }
                }
                pos += slab
            }
            return true
        }
        for (at in intArrayOf(19, 19 + slab - 1, 19 + slab, raw.size / 2, raw.size - 5)) {
            val v = raw[at]
            raw[at] = (v.toInt() xor 128).toByte()
            repeat(4) { check(!equal(it)) }
            raw[at] = v
        }
        val ns = LongArray(4)
        repeat(128) { pass ->
            repeat(4) { index ->
                val mode = (pass + index) % 4
                val started = System.nanoTime()
                check(equal(mode))
                if (pass >= 8) ns[mode] += System.nanoTime() - started
            }
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("dbcompare", (totals + ns).joinToString(","))
        })
    }

    // One writer publishes to one slot. Read only after joining ALL the futures.
    // Never forward a timestamp, lane, message, database key or runner output.
    private class Save(val begin: Long, val end: Long, val readers: Int, clock: EventClock) {
        val duration = end - begin
        val marks = clock.completedCall()
        val ticket = checkNotNull(clock.ticket)
        val acquired = marks[2]
        val released = marks[3]
        init {
            check(begin <= marks[4] && released <= end && duration > 0L)
            check(acquired <= ticket.enterSql && ticket.enterSql <= ticket.prior && ticket.prior <= ticket.payload &&
                ticket.payload <= ticket.verify && ticket.verify <= marks[6] && marks[7] <= ticket.endBegin &&
                ticket.endBegin <= ticket.endDone && ticket.endDone <= marks[8])
        }

        // Five disjoint subsets of a hold inside the slow call: transaction
        // entry, old checkpoint + old row, through UPDATE, verification, and
        // endTransaction (wall time, not fsync). Never add them to the hold.
        fun include(slow: Save, row: LongArray, start: Int, detail: LongArray) {
            fun overlap(a: Long, b: Long) = (minOf(slow.end, b) - maxOf(slow.begin, a)).coerceAtLeast(0L)
            row[start] += overlap(ticket.enterSql, ticket.prior)
            row[start + 1] += overlap(ticket.prior, ticket.payload)
            row[start + 2] += overlap(ticket.payload, ticket.verify)
            row[start + 3] += overlap(ticket.verify, marks[6])
            row[start + 4] += overlap(ticket.endBegin, ticket.endDone)
            // Clip every subset independently, not by prorating a wave total.
            val peer = this !== slow
            val from = if (peer) 15 else 6
            if (peer) {
                val span = overlap(acquired, released)
                row[13] += span
                if (span > 0L) detail[2]++
                detail[3] = maxOf(detail[3], span)
                fun during(a: Long, b: Long) = (minOf(b, released) - maxOf(a, acquired)).coerceAtLeast(0L)
                detail[4] += during(slow.marks[4], slow.marks[5])
                detail[5] += during(slow.marks[1], slow.acquired)
            }
            check(ticket.payload <= ticket.second && ticket.second <= ticket.columns &&
                ticket.columns <= ticket.update && ticket.update <= ticket.verify)
            detail[from] += overlap(acquired, ticket.enterSql)
            detail[from + 1] += overlap(ticket.payload, ticket.second)
            detail[from + 2] += overlap(ticket.second, ticket.columns)
            detail[from + 3] += overlap(ticket.columns, ticket.update)
            detail[from + 4] += overlap(ticket.update, ticket.verify)
            if (ticket.pairs != 0L) {
                check(ticket.pairs == 1L && ticket.verify <= ticket.pairStart && ticket.pairStart <= ticket.sqlEnd &&
                    ticket.sqlEnd <= ticket.bodyEnd && ticket.bodyEnd <= ticket.historyEnd && ticket.historyEnd <= marks[6])
                detail[from + 5] += overlap(ticket.pairStart, ticket.sqlEnd)
                detail[from + 6] += overlap(ticket.sqlEnd, ticket.bodyEnd)
                detail[from + 7] += overlap(ticket.bodyEnd, ticket.historyEnd)
            }
            detail[from + 8] += overlap(marks[8], released)
        }
    }

    private class MixedTail {
        val wave = arrayOfNulls<Save>(20)
        val windows = Array(4) { LongArray(20) }
        val details = Array(4) { LongArray(24) }
        fun joined(number: Int) {
            val slot = when (number) { 1 -> 0; in 2..16 -> 1; in 17..240 -> 2; else -> 3 }
            val row = windows[slot]
            val calls = wave.requireNoNulls().sortedBy { it.acquired }
            wave.fill(null)
            for (i in 1 until calls.size) check(calls[i-1].released <= calls[i].acquired)
            row[1] += calls.count { it.duration >= 1_000_000_000L }.toLong()
            val slow = calls.maxBy { it.duration }
            if (row[2] >= slow.duration) return
            row.fill(0L, 2)
            row[0] = number.toLong()
            row[2] = slow.duration
            row[3] = slow.marks[5] - slow.marks[4] // queued until grant
            row[4] = slow.marks[1] - slow.marks[0] // prepare
            row[5] = slow.acquired - slow.marks[1] // monitor
            row[6] = slow.released - slow.acquired
            row[7] = row[2] - row[3] - row[4] - row[5] - row[6] // entry, wakeup, return
            val detail = details[slot]
            detail.fill(0L)
            detail[0] = row[0]; detail[1] = row[2]
            for (call in calls) call.include(slow, row, if (call === slow) 8 else 14, detail)
            check(detail[4] <= row[3] && detail[5] <= row[5] && detail[4] + detail[5] <= row[13])
            row[19] = slow.readers.toLong()
            check(row[7] >= 0 && row[6] + row[13] <= row[2])
        }
    }

    private fun runPressure(database: ConversationDatabase) {
        val db = database.writableDatabase
        fun primaryCache(): Long {
            db.beginTransaction()
            try {
                return db.compileStatement("PRAGMA main.cache_size").use { it.simpleQueryForLong() }
            } finally { db.endTransaction() }
        }
        val cacheAtOpen = primaryCache()
        val inputs = List(20) { i ->
            val id = database.create("default").id
            repeat(6) { db.insertOrThrow("messages",null,ContextService.messageValues(receipt(id,i*6+it))) }
            val q = Message(MessageId("q-$i"),id,RunId("r-$i"),"user",listOf(MessageBlock.Text("q","question")),
                RunStatus.COMPLETED,createdAt=12L)
            val reply = q.copy(id=MessageId("a-$i"), role="assistant", blocks=emptyList(), status=RunStatus.RUNNING)
            q to reply
        }
        check(inputs.map { it.first.conversationId }.toSet().size == 20)
        val prefix = "x".repeat(1_120_000)
        fun value(i: Int, revision: Int, tail: String = "增🙂".repeat(revision * 4)): RunCheckpoint {
            val (q,reply) = inputs[i]
            // One independent full string per lane and revision. Do not build a
            // second megabyte-sized string as an intermediate input to the writer.
            val number = i.toString()
            val body = buildString(number.length + 1 + prefix.length + tail.length) {
                append(number); append(':'); append(prefix); append(tail)
            }
            val blocks = listOf(MessageBlock.Text("body", body))
            val history = MessageHistorySegment(reply.id,"assistant",blocks,createdAt=reply.createdAt)
            return RunCheckpoint(reply.copy(blocks=blocks,historySegments=listOf(history)),listOf(q),
                ExecutionPhase.BOUNDARY,owner="mixed-$i",revision=revision.toLong())
        }
        val probe = AllocationProbe()
        val intervals = LongArray(7)
        val comparisons = LongArray(5)
        val retained = arrayOfNulls<List<Message>>(20)
        val pool = Executors.newFixedThreadPool(40)
        val sampler = Executors.newSingleThreadScheduledExecutor()
        val previous = RuntimeDiagnostics.enabled
        val tail = MixedTail()
        val times = LongArray(5120)
        val readTimes = LongArray(720)
        val streams = Array(20) { StringBuilder() }
        SQLiteRuntimeStore.acquire(database).use { store ->
            store.recoverPending()
            inputs.forEach { (q,a) -> database.send(q,a) }
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.enabled = true
            val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
            val history = app.daiyu.android.diagnostics.CheckpointPressure.HistoryWindow()
            pressure.historyWindow = history
            fun art(name: String) = checkNotNull(Debug.getRuntimeStat(name)?.toLongOrNull())
            val initialAlloc = art("art.gc.bytes-allocated")
            val initialFreed = art("art.gc.bytes-freed")
            val startGc = gc()
            val startBlocking = blocking()
            val initialDraws = draws.get()
            val start = System.nanoTime()
            val phases = ArrayList<LongArray>()
            fun window(w: Int) {
                probe.boundary(w)
                if (w == 1 || w == 16 || w == 240 || w == 256) phases.add(longArrayOf(w.toLong()) + pressure.timingSnapshot())
                val current = used()
                peak.accumulateAndGet(current) { a,b -> maxOf(a,b) }
                emit(2,w.toLong(),writes.get().toLong(),reads.get().toLong(),deltas.get().toLong(),
                    (draws.get()-initialDraws).toLong(),overlap.get().toLong(),current,peak.get(),gc()-startGc,
                    blocking()-startBlocking,(System.nanoTime()-start)/1_000_000)
            }
            try {
                sampler.scheduleAtFixedRate({ sample() },0L,10L,TimeUnit.MILLISECONDS)
                window(0)
                repeat(256) { w ->
                    // First wave: 20 readers plus all 20 writers. Thereafter rotate 20 reloads per
                    // seven waves, keeping other conversations resident during each replacement.
                    val lanes = (0..19).filter { w == 0 || (w in 1..245 && (w-1)%7 == it%7) }
                    val gate = CyclicBarrier(20+lanes.size)
                    if (w in startup.indices) currentWave.set(w)
                    val tasks = lanes.map { i -> pool.submit {
                        gate.await(120,TimeUnit.SECONDS)
                        retained[i] = null
                        val begin = System.nanoTime()
                        active.incrementAndGet()
                        val rows = try { ContextService.read(db,inputs[i].first.conversationId) }
                            finally { active.decrementAndGet() }
                        check(rows.size == 8 && rows.all { it.conversationId == inputs[i].first.conversationId })
                        repeat(6) { j ->
                            check(rows[j].id == MessageId("history-${i*6+j}"))
                            check((rows[j].blocks.single() as MessageBlock.Tool).result!!.length > 1_000_000)
                        }
                        check(rows.last().id == inputs[i].second.id)
                        retained[i] = rows
                        readTimes[reads.getAndIncrement()] = (System.nanoTime()-begin)/1000L
                    } } + inputs.indices.map { i -> pool.submit {
                        gate.await(120,TimeUnit.SECONDS)
                        repeat(4) {
                            streams[i].append("增🙂")
                            deltas.incrementAndGet()
                            if (i == w%20) {
                                val view = MarkdownText.render("**$i · $w**\n" + streams[i].toString()).toString()
                                activityUpdate(view)
                            }
                        }
                        val cp = value(i,w+1,streams[i].toString())
                        if (w in startup.indices) built.incrementAndGet()
                        val clock = EventClock().apply { ticket = EventClock.TicketTimes() }
                        pressure.replayEvent.set(clock)
                        try {
                            val begin = System.nanoTime()
                            val concurrent = active.get()
                            store.commitCheckpoint(cp)
                            val end = System.nanoTime()
                            times[w*20+i] = (end-begin)/1000L
                            if (concurrent > 0) overlap.incrementAndGet()
                            writes.incrementAndGet()
                            tail.wave[i] = Save(begin, end, concurrent, clock)
                        } finally { pressure.replayEvent.remove() }
                    } }
                    tasks.forEach { it.get(240,TimeUnit.SECONDS) }
                    tail.joined(w + 1)
                    if (w in startup.indices) {
                        currentWave.set(-1)
                        val row = startup[w]
                        row[0] = (w + 1).toLong()
                        row[6] = used()
                        row[7] = gc() - startGc
                        row[8] = blocking() - startBlocking
                        // Workers are joined. These cumulative process-wide deltas
                        // are not attributed to a caller, nor subtracted from scores.
                        val detail = historyWindows[w]
                        detail[0] = row[0]
                        detail[1] = art("art.gc.bytes-allocated") - initialAlloc
                        detail[2] = art("art.gc.bytes-freed") - initialFreed
                        history.snapshot().copyInto(detail, 3)
                        // Cumulative byte traffic, not live heap. single counts fallback
                        // column proofs. These nested counters are never added to scores.
                        slabWindows[w] = longArrayOf(row[0], history.streamed.get(), history.captured.get(),
                            history.evicted.get(), history.larger.get(), history.single.get(),
                            pressure.freshPayloadBytes.get(), pressure.freshColumnBytes.get(), pressure.freshScratchBytes.get())
                        if (w == historyWindows.lastIndex) pressure.historyWindow = null
                    }
                    if (w < 3 || (w+1)%16 == 0) window(w+1)
                }
                check(retained.all { it?.size == 8 } && reads.get()==720 && writes.get()==5120 && overlap.get()>0)
                check(draws.get()>initialDraws && deltas.get()==20480)
                val stats = JSONObject().also { pressure.appendTo(it) }
                check(stats.getLong("cp_admitted_total")==5120L && stats.getLong("cp_pending")==0L &&
                    stats.getLong("cp_mismatch_total")==0L)
                intervals[0] = pressure.transferredBytes()
                intervals[1] = stats.getLong("cp_encode_us_total")
                pressure.writeIntervals().copyInto(intervals, 2)
                pressure.comparisonSnapshot().copyInto(comparisons)
                for (phase in phases) instrumentation.sendStatus(2, Bundle().apply {
                    putString("dbphases", phase.joinToString(","))
                })
                times.sort(); readTimes.sort()
                emit(3,times[4863],times[5068],times.last(),readTimes[683],stats.getLong("cp_wait_us_total"),
                    stats.getLong("cp_held_us_total"),stats.getLong("cp_proven_total"),pressure.coldPairCount(),
                    stats.getLong("cp_prior_us_total"),stats.getLong("cp_row_us_total"),stats.getLong("cp_write_us_total"))
                retained.fill(null)
                inputs.indices.forEach { i ->
                    val cp = value(i,256)
                    check(SQLiteRuntimeStore.readCheckpointSnapshot(db,cp.message.id.value)==cp)
                    check(database.messages(cp.message.conversationId).last().second==cp.message)
                }
                db.execSQL("CREATE TRIGGER abort_mixed AFTER UPDATE ON runtime_checkpoints BEGIN SELECT RAISE(ABORT,'rollback'); END")
                try { store.commitCheckpoint(value(0,257)); error("expected rollback") }
                catch (_: android.database.sqlite.SQLiteConstraintException) { }
                finally { db.execSQL("DROP TRIGGER abort_mixed") }
                check(SQLiteRuntimeStore.readCheckpointSnapshot(db,"a-0")==value(0,256))
            } finally {
                pool.shutdownNow(); sampler.shutdownNow()
                RuntimeDiagnostics.enabled = previous
                check(pool.awaitTermination(60,TimeUnit.SECONDS) && sampler.awaitTermination(60,TimeUnit.SECONDS))
            }
        }
        check(primaryCache() == cacheAtOpen)
        proofCosts(db, inputs.map { it.second })
        pageCosts(db, inputs.map { it.second })
        SQLiteRuntimeStore.acquire(database).use { it.recoverPending() }
        inputs.indices.forEach { i ->
            val expected = value(i,256).message
            val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db,expected.id.value)).message
            check(saved.status==RunStatus.INTERRUPTED && saved.blocks==expected.blocks && saved.historySegments==expected.historySegments)
            check(database.messages(expected.conversationId).last().second==saved)
        }
        emit(4,20,used(),accepted.get(),invalid.get(),*intervals)
        check(tail.windows.maxOf { it[2] } / 1000L == times.last())
        for (sample in tail.windows) instrumentation.sendStatus(2, Bundle().apply {
            putString("dbtail", sample.joinToString(","))
        })
        for (detail in tail.details) instrumentation.sendStatus(2, Bundle().apply {
            putString("dbhold", detail.joinToString(","))
        })
        for (early in startup) instrumentation.sendStatus(2, Bundle().apply {
            putString("dbstartup", early.joinToString(","))
        })
        for (detail in historyWindows) instrumentation.sendStatus(2, Bundle().apply {
            putString("dbhistory", detail.joinToString(","))
        })
        for (detail in slabWindows) instrumentation.sendStatus(2, Bundle().apply {
            putString("dbslabs", detail.joinToString(","))
        })
        replay(db, probe) { value(it, 256) }
        pageWrites(database)
        comparisonProbe(comparisons)
        check(primaryCache() == cacheAtOpen)
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private fun activityUpdate(text: String) { check(main.post { progress.value = text }) }
}
