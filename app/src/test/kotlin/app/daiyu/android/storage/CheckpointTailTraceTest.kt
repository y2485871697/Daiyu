package app.daiyu.android.storage

import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Independent, opt-in synthetic timing diagnostic. Not the paired workload:
 * retain its original source, fingerprint and assertions. No payloads or IDs in logs. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CheckpointTailTraceTest {
    private class Sample(val start: Long, val end: Long, val marks: LongArray,
        ticket: CheckpointPressure.EventClock.TicketTimes, val cpu: Long) {
        val total = end - start
        // Outside includes preparation admission and bookkeeping, not just queue time.
        val parts = longArrayOf(marks[0] - start, marks[1] - marks[0], marks[2] - marks[1],
            marks[3] - marks[2], end - marks[3])
        // Nested in parts[0]: entry, enqueued through grant, then wakeup + setup.
        val gate = longArrayOf(marks[4] - start, marks[5] - marks[4], marks[0] - marks[5])
        // Nested in parts[3]: before tail, usage/context, transaction return,
        // publication + cleanup. Return includes wrapper work; not a disk timer.
        val hold = longArrayOf(marks[6] - marks[2], marks[7] - marks[6], marks[8] - marks[7], marks[3] - marks[8])
        // Partition hold[0] in order: setup+encode, transaction entry, previous
        // checkpoint, message before, payload, message after, columns, UPDATE,
        // run verification + bookkeeping until tail. Includes scheduling gaps.
        private val cuts = longArrayOf(marks[2], ticket.enterSql, ticket.prior, ticket.row, ticket.payload,
            ticket.second, ticket.columns, ticket.update, ticket.verify, marks[6])
        val rowWork = LongArray(cuts.lastIndex) { cuts[it + 1] - cuts[it] }
        // Wall time around SQLiteDatabase.endTransaction, NOT fsync time.
        val close = longArrayOf(ticket.endBegin - marks[7], ticket.endDone - ticket.endBegin, marks[8] - ticket.endDone)
        val pairs = ticket.pairs
        val checkpointPrefix = ticket.checkpointPrefixBytes
        val measures = ticket.columnMeasures
        val columns = ticket.columnScans
        val checks = ticket.checkScans
        val copied = ticket.columnPrefixBytes
        val proof = longArrayOf(ticket.sqlEnd - ticket.pairStart, ticket.bodyEnd - ticket.sqlEnd,
            ticket.historyEnd - ticket.bodyEnd)
        init {
            check(checkpointPrefix >= 0 && measures >= 0 && columns >= 0 && checks >= 0 && copied >= 0)
            check(total > 0L && parts.all { it >= 0L } && parts.sum() == total)
            check(gate.all { it >= 0L } && gate.sum() == parts[0])
            check(hold.all { it >= 0L } && hold.sum() == parts[3])
            check(close.all { it >= 0L } && close.sum() == hold[2] && cpu >= 0)
            check(rowWork.all { it >= 0L } && rowWork.sum() == hold[0])
            check(pairs in 0L..1L && proof.all { it >= 0L } && proof.sum() <= rowWork.last())
            if (pairs == 0L) check(proof.sum() == 0L)
            else check(ticket.verify <= ticket.pairStart && ticket.historyEnd <= marks[6])
        }
    }

    // Outside the twenty-writer measurement. Same uncached writer, same raw
    // column; alternate original emission and exact range comparison. A
    // microdiagnostic only: neither a SQLite proof nor a performance gate.
    private fun compareColdProofs() {
        val writer = CheckpointJsonWriter(maxEntries = 0)
        val cases = listOf("plain" to ("12:" + "x".repeat(1_120_000) + "</增🙂"),
            "mixed" to "标题：中英 text </换行\n🙂".repeat(32_000))
        for ((name, text) in cases) {
            val array = JSONArray().put(JSONObject().put("text", text))
            val raw = writer.writeRunningColumnUtf8(array, 4 * 1024 * 1024)
            val spelling = JSONObject.quote(text).toByteArray().size - 2
            fun elapsed(direct: Boolean): Long {
                val start = System.nanoTime()
                if (direct) {
                    var span: CheckpointJsonWriter.Spelling? = null
                    check(writer.matchesColumn(array, raw, text) { span = it })
                    check(checkNotNull(span).bytes == spelling)
                } else check(writer.matchesColumn(array, raw))
                return System.nanoTime() - start
            }
            repeat(48) { i ->
                val first = elapsed(i % 2 == 0)
                val second = elapsed(i % 2 != 0)
                if (i >= 16) println("PROOF kind=$name index=$i direct_first=${i % 2 == 0} ns=$first,$second")
            }
        }
    }

    @Test fun separateAdmissionFromMonitorAndCommit() {
        val long = System.getProperty("daiyu.tail.twenty") == "true"
        if (long) check(Runtime.getRuntime().maxMemory() == 512L * 1024 * 1024)
        val width = if (long) 20 else 4
        val steps = if (long) 256 else 3
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        val db = ConversationDatabase(context)
        var store = SQLiteRuntimeStore.acquire(db)
        val enabled = RuntimeDiagnostics.enabled
        val pool = Executors.newFixedThreadPool(width)
        try {
            store.recoverPending()
            val inputs = List(width) { i ->
                val id = db.create("default").id
                val user = Message(MessageId("q-$i"), id, RunId("r-$i"), "user",
                    listOf(MessageBlock.Text("question", "question")), RunStatus.COMPLETED, createdAt = 12L)
                val reply = user.copy(id = MessageId("a-$i"), role = "assistant", blocks = emptyList(), status = RunStatus.RUNNING)
                db.send(user, reply)
                user to reply
            }
            val prefix = "x".repeat(1_120_000)
            fun value(i: Int, step: Int): RunCheckpoint {
                val (question, reply) = inputs[i]
                val blocks = listOf(MessageBlock.Text("body", "$i:$prefix" + "增🙂".repeat(step)))
                val history = MessageHistorySegment(reply.id, "assistant", blocks, createdAt = reply.createdAt)
                return RunCheckpoint(reply.copy(blocks = blocks, historySegments = listOf(history)), listOf(question),
                    ExecutionPhase.BOUNDARY, owner = "load-owner-$i", revision = step.toLong())
            }
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.enabled = true
            val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
            val samples = List(width) { ArrayList<Sample>(steps) }
            val stages = ArrayList<LongArray>(steps + 1)
            // One read outside the timed workload, not a checkpoint or a change
            // to connection policy. The native runner can differ from a phone.
            val sql = db.writableDatabase
            fun pragma(key: String) = sql.rawQuery("PRAGMA $key", null).use {
                check(it.moveToFirst()); it.getString(0)
            }
            println("STORE journal=${pragma("journal_mode")} sync=${pragma("synchronous")} " +
                "page=${pragma("page_size")} auto=${pragma("wal_autocheckpoint")}")
            // CPU for the caller's WHOLE save, not just SQLite; sampled outside
            // both the monitor and the wall interval. Never log thread identities.
            val bean = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getThreadMXBean").invoke(null)
            val threadCpu = Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime")
            fun cpuNow() = (threadCpu.invoke(bean) as Long).also { check(it >= 0L) }
            val gc = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getGarbageCollectorMXBeans").invoke(null) as List<*>
            val cycles = Class.forName("java.lang.management.GarbageCollectorMXBean").getMethod("getCollectionCount")
            check(gc.isNotEmpty())
            fun cut() {
                // Quiescent boundaries only. Process GC can include the next input preparation.
                val collections = gc.sumOf { (cycles.invoke(it) as Long).also { n -> check(n >= 0L) } }
                stages.add(pressure.timingSnapshot() + pressure.writeIntervals() + collections)
            }
            val gate = CyclicBarrier(width) { cut() }
            val tasks = inputs.indices.map { i -> pool.submit {
                repeat(steps) { wave ->
                    val cp = value(i, wave + 1)
                    val clock = CheckpointPressure.EventClock()
                    val ticket = CheckpointPressure.EventClock.TicketTimes()
                    clock.ticket = ticket
                    pressure.replayEvent.set(clock)
                    try {
                        gate.await(60L, SECONDS)
                        val cpuStart = cpuNow()
                        val start = System.nanoTime()
                        store.commitCheckpoint(cp)
                        val end = System.nanoTime()
                        val cpu = cpuNow() - cpuStart
                        samples[i].add(Sample(start, end, clock.completedCall(), ticket, cpu))
                    } finally { pressure.replayEvent.remove() }
                }
            } }
            tasks.forEach { it.get(720L, SECONDS) }
            cut()
            val totals = JSONObject().also { pressure.appendTo(it) }
            check(stages.size == steps + 1 && samples.all { it.size == steps })
            check(totals.getInt("cp_admitted_total") == width * steps && totals.getInt("cp_pending") == 0)
            check(totals.getInt("cp_mismatch_total") == 0)
            check(pressure.comparisonSnapshot()[0] == samples.sumOf { list -> list.sumOf { it.pairs } })
            for (i in inputs.indices) {
                val expected = value(i, steps)
                check(SQLiteRuntimeStore.readCheckpointSnapshot(sql, expected.message.id.value) == expected)
                check(db.messages(expected.message.conversationId).last().second == expected.message)
            }
            sql.execSQL("CREATE TRIGGER abort_tail AFTER UPDATE ON runtime_checkpoints BEGIN SELECT RAISE(ABORT,'rollback'); END")
            try { check(runCatching { store.commitCheckpoint(value(0, steps + 1)) }.isFailure) }
            finally { sql.execSQL("DROP TRIGGER abort_tail") }
            store.close()
            store = SQLiteRuntimeStore.acquire(db)
            store.recoverPending()
            for (i in inputs.indices) {
                val expected = value(i, steps).message
                val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(sql, expected.id.value)).message
                check(saved.status == RunStatus.INTERRUPTED && saved.blocks == expected.blocks && saved.historySegments == expected.historySegments)
                check(db.messages(expected.conversationId).last().second == saved)
            }
            // Single critical call per wave plus all holders in that wave. Neither
            // these disjoint per-call parts nor global sub-timers should be added to parents.
            repeat(steps) { wave ->
                val row = samples.map { it[wave] }
                val last = row.maxBy { it.total }
                val increments = stages[wave].mapIndexed { j, n -> stages[wave + 1][j] - n }
                check(increments.size == 15 && increments.all { it >= 0L })
                val holds = row.sortedBy { it.marks[2] }
                check(holds.zipWithNext().all { (a, b) -> a.marks[3] <= b.marks[2] })
                // Wall time of other holders overlapping this particular call,
                // not an assertion about the state of the caller or its scheduler.
                val overlap = holds.filter { it !== last }.sumOf {
                    (minOf(last.end, it.marks[3]) - maxOf(last.start, it.marks[2])).coerceAtLeast(0L)
                }
                check(overlap + last.parts[3] <= last.total)
                // Preserve all 20 samples in acquisition order: wave maxima
                // cannot answer per-call percentiles or locate a blocking peer.
                val calls = holds.joinToString(";") { s ->
                    longArrayOf(s.total, s.gate[1], s.parts[2], s.parts[3], s.hold[2],
                        s.close[0], s.close[1], s.close[2], s.cpu).joinToString(",")
                }
                println("ENDS wave=${wave+1} calls=$calls")
                val slow = holds.maxBy { it.parts[3] }
                val all = LongArray(4) { k -> holds.sumOf { it.hold[k] } }
                check(all.sum() == holds.sumOf { it.parts[3] })
                val rows = LongArray(9) { k -> holds.sumOf { it.rowWork[k] } }
                val proofs = LongArray(3) { k -> holds.sumOf { it.proof[k] } }
                check(rows.sum() == all[0] && proofs.sum() <= rows.last())
                // Split within the same wave. A large string scan can also be a
                // suffix-only scan: report actual copied prefix bytes separately.
                val withScan = holds.filter { it.columns != 0L }
                println("SCAN wave=${wave+1} emitted=${holds.count { it.checkpointPrefix > 0 }} " +
                    "calls=${withScan.size} covered=${withScan.count { it.checkpointPrefix > 0 }} " +
                    "counts=${holds.sumOf { it.measures }},${holds.sumOf { it.columns }},${holds.sumOf { it.checks }} " +
                    "bytes=${holds.sumOf { it.copied }} work_ns=${withScan.sumOf { it.rowWork[6] }},${withScan.sumOf { it.rowWork[8] }}")
                println("ROWS wave=${wave+1} own_ns=${last.rowWork.joinToString(",")} " +
                    "slow_ns=${slow.rowWork.joinToString(",")} all_ns=${rows.joinToString(",")} " +
                    "proofs=${holds.sumOf { it.pairs }} proof_ns=${proofs.joinToString(",")}")
                println("NEST wave=${wave+1} gate_ns=${last.gate.joinToString(",")} " +
                    "own_ns=${last.hold.joinToString(",")} slow_ns=${slow.hold.joinToString(",")} " +
                    "all_ns=${all.joinToString(",")}")
                println("TAIL wave=${wave+1} total_ns=${last.total} parts_ns=${last.parts.joinToString(",")} " +
                    "overlap_ns=$overlap max_hold_ns=${holds.maxOf { it.parts[3] }} " +
                    "wave_us=${increments.dropLast(1).joinToString(",")} collections=${increments.last()}")
            }
            if (long) compareColdProofs()
            println("TAIL_DONE writers=$width steps=$steps saved=${width * steps} restored=$width")
        } finally {
            pool.shutdownNow()
            try { check(pool.awaitTermination(60, SECONDS)) } finally {
                RuntimeDiagnostics.enabled = enabled
                store.close()
                db.close()
                context.deleteDatabase("conversations.db")
            }
        }
    }
}
