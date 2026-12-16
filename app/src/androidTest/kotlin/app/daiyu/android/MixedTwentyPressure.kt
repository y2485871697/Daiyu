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
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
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
    private fun sample() {
        val bytes = reading() ?: return
        peak.accumulateAndGet(bytes) { a, b -> maxOf(a,b) }
        accepted.incrementAndGet()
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
        val isolated = object : ContextWrapper(base) {
            override fun getDatabasePath(name: String): File = base.getDatabasePath("mixed20-$name")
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

    private fun runPressure(database: ConversationDatabase) {
        val db = database.writableDatabase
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
            val blocks = listOf(MessageBlock.Text("body", "$i:$prefix" + tail))
            val history = MessageHistorySegment(reply.id,"assistant",blocks,createdAt=reply.createdAt)
            return RunCheckpoint(reply.copy(blocks=blocks,historySegments=listOf(history)),listOf(q),
                ExecutionPhase.BOUNDARY,owner="mixed-$i",revision=revision.toLong())
        }
        val intervals = LongArray(7)
        val retained = arrayOfNulls<List<Message>>(20)
        val pool = Executors.newFixedThreadPool(40)
        val sampler = Executors.newSingleThreadScheduledExecutor()
        val previous = RuntimeDiagnostics.enabled
        val times = LongArray(5120)
        val readTimes = LongArray(720)
        val active = AtomicInteger()
        val streams = Array(20) { StringBuilder() }
        SQLiteRuntimeStore.acquire(database).use { store ->
            store.recoverPending()
            inputs.forEach { (q,a) -> database.send(q,a) }
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.enabled = true
            val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
            val startGc = gc()
            val startBlocking = blocking()
            val initialDraws = draws.get()
            val start = System.nanoTime()
            val phases = ArrayList<LongArray>()
            fun window(w: Int) {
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
                        val begin = System.nanoTime()
                        val concurrent = active.get() > 0
                        store.commitCheckpoint(cp)
                        times[w*20+i] = (System.nanoTime()-begin)/1000L
                        if (concurrent) overlap.incrementAndGet()
                        writes.incrementAndGet()
                    } }
                    tasks.forEach { it.get(240,TimeUnit.SECONDS) }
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
        SQLiteRuntimeStore.acquire(database).use { it.recoverPending() }
        inputs.indices.forEach { i ->
            val expected = value(i,256).message
            val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db,expected.id.value)).message
            check(saved.status==RunStatus.INTERRUPTED && saved.blocks==expected.blocks && saved.historySegments==expected.historySegments)
            check(database.messages(expected.conversationId).last().second==saved)
        }
        emit(4,20,used(),accepted.get(),invalid.get(),*intervals)
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private fun activityUpdate(text: String) { check(main.post { progress.value = text }) }
}
