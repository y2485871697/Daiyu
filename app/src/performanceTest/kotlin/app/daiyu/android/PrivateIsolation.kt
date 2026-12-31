package app.daiyu.android

import android.app.Instrumentation
import android.os.Debug
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// Each condition gets a fresh disposable database from the same device-local
// bundle. No lane or body carry-over. The argument chooses no file or owner.
internal enum class IsolationLoad(val argument: String, val live: Int) {
    HISTORY("history_v1", 0), LITERAL("literal_v1", 0), SETTLED("settled_v1", 0),
    ONE("one_v1", 1), TWENTY("twenty_v1", 20);

    fun opening(): IsolationOpening? {
        if (this == HISTORY) return null
        val rich = RichReplayData.stream(0).joinToString("").repeat(3)
        // Literal control: same text units and line breaks, inert punctuation.
        // Not pixel-equivalent; report actual travel and completed layouts too.
        val body = if (this != LITERAL) rich else buildString(rich.length) {
            for (ch in rich) append(if (ch in "|#*>`-") (ch.code + 0xfee0).toChar() else ch)
        }
        check(body.length == rich.length && body.length in 1..65536)
        return IsolationOpening(body, live == 0)
    }
}

internal class IsolationOpening(val text: String, val finish: Boolean) {
    val delivered = CountDownLatch(1)
}

/** Fixed-dose comparisons, never an alternative to the motion or paint gates. */
internal class PrivateIsolation(private val driver: Instrumentation, private val host: MainActivity,
    private val fixture: PerformanceFixture, private val log: (String) -> Unit) {
    private val ctl = fixture.controller
    private val sessions = ArrayList<ControlledPerformanceModel.Session>()
    private val owners = ArrayList<Message>()
    private val heap = SendHistoryPressure.HeapInterval(trackCollections = true)
    private val fields = listOf("bytes-allocated", "bytes-freed", "gc-count", "gc-time", "blocking-gc-count")
    private fun <T> main(block: () -> T) = syntheticMain(driver, block)
    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        while (!done()) { check(System.nanoTime() < deadline); Thread.sleep(25L) }
    }
    private fun counters() = LongArray(fields.size) { Debug.getRuntimeStat("art.gc.${fields[it]}")?.toLongOrNull() ?: -1L }
    private fun progress() = IntArray(sessions.size) { i ->
        val s = sessions[i]
        val w = checkNotNull(s.stream)
        s.emitted.get() + w.thinking.get() + w.produced.get()
    }
    // Own process only. PSS (KiB), malloc and managed heap (bytes) overlap:
    // never sum these observations or treat committed space as live objects.
    // Keep the slower PSS read outside the entire frame collector lifetime.
    private fun footprint(point: Int) {
        val rt = Runtime.getRuntime()
        val committed = rt.totalMemory()
        val used = committed - rt.freeMemory()
        val native = Debug.getNativeHeapAllocatedSize()
        val gc = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        log(buildString {
            append("iso_mem=$point iso_used=$used iso_committed=$committed iso_limit=${rt.maxMemory()} iso_native=$native")
            if (gc != null) append(" iso_collections=$gc")
            if (info.totalPss > 0) append(" iso_pss_kib=${info.totalPss}")
            info.getMemoryStat("summary.graphics")?.toLongOrNull()?.let { append(" iso_graphics_kib=$it") }
        })
    }
    // Live runner receipts and a separate post-drain log must agree exactly.
    // A missing action on either channel invalidates the visit; never backfill.
    private var actions: PrivateActionOutput? = null
    private var audit: ArrayList<String>? = null
    private fun live(line: String) {
        val sink = actions
        if (sink == null) log(line) else sink.row(line)
    }
    private fun measure(step: Int, action: () -> Unit) {
        val rt = Runtime.getRuntime()
        val stats = checkNotNull(heap.privateProfile)
        val counts = stats.openAction()
        heap.sampleBoundary()
        val initialUsed = rt.totalMemory() - rt.freeMemory()
        val before = counters()
        val initial = progress()
        val timing = checkNotNull(ScrollTextTiming.replay)
        val work = timing.motionSnapshot()
        val start = System.nanoTime()
        action()
        val elapsed = System.nanoTime() - start
        val observed = timing.motionSnapshot()
        val finalUsed = rt.totalMemory() - rt.freeMemory()
        val after = counters()
        heap.sampleBoundary()
        val cost = stats.closeAction(step, counts)
        val latest = progress()
        val advancing = initial.indices.count { latest[it] > initial[it] }
        val front = if (initial.isEmpty()) 0 else latest.last() - initial.last()
        val body = sessions.lastOrNull()?.emitted?.get() ?: 0
        live(cost)
        val summary = buildString {
            append("iso_step=$step iso_us=${elapsed / 1000} iso_advancing=$advancing iso_front=$front iso_body_total=$body")
            append(" iso_before=$initialUsed iso_after=$finalUsed")
            for (event in ScrollTextTiming.Motion.values()) {
                append(" iso_${event.field}=${observed[event.ordinal] - work[event.ordinal]}")
            }
            for (i in fields.indices) if (before[i] >= 0L && after[i] >= before[i]) {
                append(" iso_${fields[i].replace('-', '_')}=${after[i] - before[i]}")
            }
        }
        live(summary)
        audit?.let { it.add(cost); it.add(summary) }
    }
    private fun record(c: Conversation, ledger: PrivateFrameLedger?): () -> Unit {
        val collector = SyntheticFrameCollector(driver, host.window, collectGpu = ledger != null)
        val stats = PrivateVisitStats(heap::sampleBoundary)
        val sites = PrivateFrameSites(stats)
        val motion = ComplexMotionReplay(host, driver, collector, true)
        try {
            heap.privateProfile = stats
            motion.privateProfile = stats
            if (ledger != null) main { ledger.attach(host.window.decorView) }
            stats.begin()
            heap.beginVisit()
            try { motion.isolationCycle(c, ::measure) }
            finally {
                val sample = heap.endVisit(0, 0)
                log("iso_peak=${sample.getLong("max_bytes")} iso_samples=${sample.getInt("samples")}")
                // First observed samples after a counter increase, not an exact retained size.
                val observed = sample.getInt("gc_windows")
                log(buildString {
                    append("iso_min=${sample.getLong("min_bytes")} iso_gc_windows=$observed")
                    if (observed > 0) append(" iso_gc_low=${sample.getLong("gc_low_bytes")} iso_gc_last=${sample.getLong("gc_last_bytes")}")
                })
                stats.finish(log)
            }
        } finally {
            heap.privateProfile = null
            if (ledger != null) main { ledger.detach() }
            try { sites.close() } finally {
                try { stats.close() } finally { try { motion.close() } finally { collector.close() } }
            }
            log("collector_frames=${collector.frameCount} collector_drop=${collector.droppedReports} collector_overflow=${collector.overflow}")
            sites.summary(log)
            collector.reportChatWindows(motion.intervals, log, sites)
            collector.reportNavigation(motion.intervals, log, sites)
            collector.isolationWindows(motion.intervals, log)
            // Entire action windows, not only samples overlapping the worst
            // frame. A sample is not an exclusive attribution of CPU time.
            for (i in 0 until motion.intervals.length()) {
                val window = motion.intervals.getJSONObject(i)
                val begin = window.getLong("start_ns")
                sites.report(100, i, begin, window.getLong("end_ns") - begin, log)
                val geometry = window.getJSONObject("short_geometry")
                val edges = window.getJSONObject("table_clock").getJSONArray("SHORT_EDGES")
                log("iso_grid=$i iso_height_hits=${geometry.getLong("hit")} iso_height_misses=${geometry.getLong("miss")} " +
                    "iso_edges=${edges.getLong(0)} iso_edge_us=${edges.getLong(2) / 1000L} " +
                    "iso_size_mismatch=${window.getJSONArray("table_rows").getLong(3)}")
            }
        }
        check(collector.frameCount > 0 && collector.droppedReports == 0L && collector.overflow == 0L)
        // Reduction and log output must not compete with live work or pollute the heap visit.
        val recorded = motion.intervals
        return {
            if (ledger != null) {
                val output = PrivateFrameOutput(driver)
                collector.reportLedger(recorded, ledger, sites, output::row)
                output.finish()
            }
        }
    }
    fun run(load: IsolationLoad, chats: List<Conversation>,
        start: (Int, (ControlledPerformanceModel.Session) -> Unit) -> ControlledPerformanceModel.Session) {
        check(chats.size == 20 && ctl.activeRunOwners().isEmpty())
        check(main { android.animation.ValueAnimator.areAnimatorsEnabled() })
        val c = chats.first()
        val opening = load.opening()
        log("iso_mode=${load.ordinal} iso_live=${load.live} iso_units=${opening?.text?.length ?: 0}")
        // Park on the same non-participant for every condition. A visible
        // editor can adopt its in-flight text ticket on refresh; the replay's
        // own callback acknowledges that ticket outside the editor. Never
        // make the parking editor one of the 20 senders (even temporarily).
        val parking = fixture.database.conversations().first { row -> chats.none { it.id == row.id } }
        // pendingTextSend is a delegated property, not an ordinary field.
        // Ask the same predicate as the real composer, including media sends.
        val idle = MainActivity::class.java.getDeclaredMethod("composerInputIdle").apply { isAccessible = true }
        SyntheticFrameCollector(driver, host.window).use { setup ->
            ComplexMotionReplay(host, driver, setup, true).use { motion ->
                if (!main { motion.resendFocused(parking) }) motion.switchPane(parking, 0, false)
                check(main { motion.resendFocused(parking) })
            }
        }
        val evidence = JSONObject()
        footprint(0) // parked, before send preparation
        val ledger = if (load == IsolationLoad.ONE) PrivateFrameLedger() else null
        actions = if (ledger != null) PrivateActionOutput(driver) else null
        audit = if (ledger != null) ArrayList(22) else null
        heap.ledger = ledger
        val reportFrames: () -> Unit
        heap.start()
        try {
            // Admit the selected chat last so its body doesn't grow while other
            // histories are prepared. Background traffic is the unmodified replay.
            for (lane in 1 until load.live) {
                sessions.add(start(lane) {})
                owners.add(checkNotNull(ctl.activeFor(chats[lane].id)))
            }
            if (opening != null) {
                val selected = start(0) { it.isolationOpening = opening }
                check(opening.delivered.await(45, TimeUnit.SECONDS))
                if (opening.finish) {
                    until { ctl.activeRunOwners().isEmpty() }
                    val row = fixture.database.messages(c.id, limit = 1).single().second
                    check(row.status == RunStatus.COMPLETED && row.role == Message.ASSISTANT_ROLE)
                    check(row.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text } == opening.text)
                } else {
                    sessions.add(selected)
                    owners.add(checkNotNull(ctl.activeFor(c.id)))
                    until { checkNotNull(selected.stream).thinking.get() > 0 }
                }
            }
            val expected = owners.map { Triple(it.conversationId, it.id, it.runId) }.toSet()
            check(expected.size == load.live && ctl.activeRunOwners() == expected)
            footprint(1) // all requested owners prepared
            val editorIdle = main { idle.invoke(host) == true && ctl.textSendState() == null }
            log("iso_editor_idle=${if (editorIdle) 1 else 0}")
            check(editorIdle)
            val initial = progress()
            reportFrames = record(c, ledger)
            val latest = progress()
            footprint(2) // gestures complete, before stopping any owners
            check(ctl.activeRunOwners() == expected)
            log("iso_active=${expected.size} iso_progress=${initial.indices.count { latest[it] > initial[it] }}")
            if (load.live > 0) check(latest.last() > initial.last())
        } finally {
            try {
                for (owner in owners) main { check(ctl.stop(owner)) }
                until { ctl.activeRunOwners().isEmpty() && sessions.all { it.drained.count == 0L } }
                check(fixture.database.readableDatabase.compileStatement("SELECT count(*) FROM runtime_history_frames")
                    .use { it.simpleQueryForLong() } == 0L)
                log("runtime_history_frames=0")
                log("frames_drained=1")
            } finally {
                heap.ledger = null
                heap.end(evidence, "iso_all")
                log("iso_all_peak=${evidence.getLong("iso_all_peak")}")
            }
        }
        footprint(3) // drained; no forced collection or disposal of the visible chat
        Thread.sleep(5_000L)
        footprint(4)
        actions?.requireComplete()
        audit?.let { lines ->
            check(lines.size == 22)
            lines.forEach { line -> log(line.split(' ').joinToString(" ") { "echo_$it" }) }
        }
        reportFrames()
        log("isolation_recorded=1")
    }
}
