package app.daiyu.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.test.InstrumentationTestCase
import android.view.WindowManager.LayoutParams
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.CheckpointPressure.SendWindow
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work
import java.util.concurrent.atomic.AtomicLongArray
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.*
import app.daiyu.android.domain.tools.DispatchOutcome
import app.daiyu.android.domain.tools.ToolDispatchResult
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Local, finite model tape. Real owner, runner, tool ledger, controller and database.
 * Nothing from an invocation goes to the platform. Keep each result below the long
 * string pool cutoff, rather than building one multi-megabyte visible paragraph. */
internal class WideReply(widthKiB: Int, receipts: Int) {
    private val calls = List(receipts) { n -> ToolInvocation(ToolCallId("wf-0-0-$n"), "terminal_exec",
        """{"environment":"linux","command":"printf 'offline-$n'"}""") }
    private val results = calls.mapIndexed { n, call ->
        val data = "record-$n-0123456789abcdef".let { it.repeat(1 + widthKiB * 1024 / it.length).take(widthKiB * 1024) }
        val receipt = JSONObject().put("stdout", data).put("ok", true).put("state", "exited")
            .put("environment", "linux").put("execution", "executed").put("exit_code", 0).toString()
        ToolOutput(call.id, receipt)
    }
    private val protocol = calls.map { JSONObject().put("type", "function_call").put("call_id", it.id.value)
        .put("name", it.name).put("arguments", it.arguments).toString() } + results.map {
        JSONObject().put("type", "function_call_output").put("call_id", it.callId.value).put("output", it.output).toString()
    }
    private val body = "\n\n**离线对照**\n\n|键|值|\n|---|---|\n|序号|42|\n|记录|abc🔎|\n\n```kt\nval n = 42\n```\n"
    private val requests = ArrayBlockingQueue<CountDownLatch>(1)
    val ready = CountDownLatch(1)
    @Volatile var worker: Thread? = null
    private var first = true
    private var ticks = 0

    fun execute(batch: List<ToolInvocation>, cancelled: () -> Boolean): List<ToolDispatchResult> {
        check(batch == calls && !cancelled())
        return results.map { ToolDispatchResult(it.callId, DispatchOutcome.Confirmed(it.output, false)) }
    }
    fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, cancelled: CountDownLatch) {
        worker = Thread.currentThread()
        if (first) {
            first = false
            check(outputs.isEmpty())
            for (call in calls) {
                if (cancelled.count == 0L) return
                sink(ModelEvent.ToolReady(call))
            }
            return
        }
        check(outputs == results)
        sink(ModelEvent.ProtocolOutput(protocol))
        ready.countDown()
        while (cancelled.count != 0L) {
            val signal = requests.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (signal.count == 0L) return
            repeat(8) {
                if (cancelled.await(50, TimeUnit.MILLISECONDS)) return
                sink(ModelEvent.TextDelta("wide-body", body))
                ticks++
            }
            signal.countDown()
        }
    }
    fun advance() {
        val signal = CountDownLatch(1)
        check(requests.offer(signal) && signal.await(45, TimeUnit.SECONDS))
    }
    fun verify(row: Message) {
        check(ticks == 32 && row.protocolItems == protocol)
        check(row.blocks.filterIsInstance<MessageBlock.Tool>().map { it.result } == results.map { it.output })
        check(row.blocks.filterIsInstance<MessageBlock.Text>().single().text == body.repeat(ticks))
        check(requests.offer(CountDownLatch(0)))
    }
}

private fun wideLog(row: String) { android.util.Log.i("DyWide", row) }

// A wall-clock sample is not a CPU counter. Only source locations, never arguments,
// stack text, private identifiers or exception messages. Optional, off for scoring.
private class WideSamples(private val tape: WideReply) : AutoCloseable {
    @Volatile var phase = 0
    @Volatile private var running = true
    private val counts = HashMap<String, Int>()
    // Only this diagnostic run: match UI samples with the worst frame, rather
    // than attributing any background work seen in the step to that frame.
    private val uiSamples = ArrayList<Pair<Long, String>>()
    fun worst(step: Int, span: LongRange) {
        val selected = synchronized(uiSamples) { uiSamples.filter { it.first in span } }
        wideLog("worst=$step ui_samples=${selected.size}")
        // Samples 13, 15 and 17 are the worst frames inside steps 3, 5 and 7.
        selected.groupingBy { it.second }.eachCount().forEach { (key, count) ->
            wideLog("sample=${step + 10} $key count=$count")
        }
    }
    private fun sample(thread: Thread, slot: Int) {
        val at = phase
        val timestamp = System.nanoTime()
        val stack = thread.stackTrace
        val frame = stack.firstOrNull { it.className.startsWith("app.daiyu.android.") &&
            it.fileName?.endsWith(".kt") == true && it.fileName != "WideReplyPressureTest.kt" }
        if (slot == 2 && frame == null) return
        val top = stack.firstOrNull()?.className.orEmpty()
        val group = when {
            top == "android.os.MessageQueue" -> 1
            top.startsWith("android.database.") -> 2
            top.startsWith("androidx.compose.") -> 3
            top.startsWith("android.text.") -> 4
            top.startsWith("java.util.concurrent.") || top.contains("Unsafe") -> 5
            else -> 0
        }
        val source = frame?.fileName?.substringBefore('.')?.takeIf { it.length <= 64 && it.all(Char::isLetterOrDigit) } ?: "Other"
        val key = "sample=$at worker=$slot top=$group site=$source line=${frame?.lineNumber ?: 0}"
        if (slot == 0 && (at == 3 || at == 5 || at == 7)) synchronized(uiSamples) {
            if (uiSamples.size < 2048) uiSamples.add(timestamp to key.substringAfter(' '))
        }
        if (counts.size < 4096 || key in counts) counts[key] = (counts[key] ?: 0) + 1
    }
    private val thread = Thread({
        val ui = Looper.getMainLooper().thread
        val candidates = arrayOfNulls<Thread>(160)
        var sequence = 0
        while (running) {
            sample(ui, 0)
            val runner = tape.worker
            runner?.let { sample(it, 1) }
            // The writer is not bound until the first model call. The send
            // preparation and concurrent readers are NOT that thread.
            if (sequence++ % 3 == 0) {
                val n = Thread.enumerate(candidates)
                for (i in 0 until n) {
                    val t = candidates[i] ?: continue
                    candidates[i] = null
                    if (t !== ui && t !== runner && t !== Thread.currentThread() && t.state == Thread.State.RUNNABLE) sample(t, 2)
                }
            }
            Thread.sleep(32)
        }
    }, "wide-source-sample").apply { start() }
    override fun close() {
        running = false
        thread.join()
        counts.entries.groupBy { it.key.substringBefore(" top=") }.values.forEach { bucket ->
            bucket.sortedByDescending { it.value }.take(12).forEach { wideLog("${it.key} count=${it.value}") }
        }
    }
}

// Source run only. Aggregate completed spans, including nested work. They are
// not disjoint wall time or CPU time and cannot be summed as either.
private class WideWork : VisitProbe {
    private val calls = AtomicLongArray(Work.entries.size)
    private val nanos = AtomicLongArray(Work.entries.size)
    private val mainNanos = AtomicLongArray(Work.entries.size)
    override fun <T> during(kind: Work, block: () -> T): T {
        val begin = System.nanoTime()
        return try { block() } finally {
            val elapsed = System.nanoTime() - begin
            nanos.addAndGet(kind.ordinal, elapsed)
            if (Looper.myLooper() === Looper.getMainLooper()) mainNanos.addAndGet(kind.ordinal, elapsed)
            calls.incrementAndGet(kind.ordinal)
        }
    }
    override fun prepared(kind: VisitProbe.Kind, value: Any, count: Long) = Unit
    override fun field(category: Int, length: Long) = Unit
    fun report(step: Int) {
        for (kind in Work.entries) {
            val n = calls.getAndSet(kind.ordinal, 0)
            val us = nanos.getAndSet(kind.ordinal, 0) / 1000
            val mainUs = mainNanos.getAndSet(kind.ordinal, 0) / 1000
            if (n != 0L || us != 0L) wideLog("work=$step kind=${kind.ordinal} n=$n us=$us main_us=$mainUs")
        }
    }
}

/** This separate, explicitly selected test cannot issue a sweep pass. */
@Suppress("DEPRECATION")
class WideReplyPressureTest : InstrumentationTestCase() {
    private fun <T> main(block: () -> T) = syntheticMain(instrumentation, block)
    private fun until(ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        while (!ready()) { check(System.nanoTime() < end); Thread.sleep(25) }
    }
    fun testFixedHistoryTape() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" && instrumentation.context.packageName == "${target.packageName}.test")
        check(Build.VERSION.SDK_INT >= 29 && target.applicationInfo.isProfileableByShell)
        check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("privateChatLocalOnly") == "true" && args.getString("privateHandsetStage") == null &&
            args.getString("privateSweep") == null && args.getString("dbArchiveLoad") == null)
        val width = checkNotNull(args.getString("wideKiB")).toInt()
        check(width in setOf(1, 50, 62))
        // Keep all historical controls unchanged. Increase the number, not the
        // width, of distinct receipts so the same storage dictionary applies.
        val receipts = (args.getString("wideReceipts") ?: "48").toInt()
        check(receipts == 48 || receipts == 114 && width == 62)
        val sample = (args.getString("wideSources") ?: "false").toBooleanStrict()
        val input = PrivateChatReplay(checkNotNull(args.getString("privateChatDigest")))
        val app = target.applicationContext as ChatApplication
        val original = main { app.controller }
        val saved = RuntimeDiagnostics.enabled
        val model = ControlledPerformanceModel(true, true)
        var fixture: PerformanceFixture? = null
        var host: MainActivity? = null
        try {
            until { main { original.ready } }
            val f = PerformanceFixture(target, UUID.randomUUID().toString(), diagnosticsEnabled = true,
                controlledModel = model, privateHistory = input).also { fixture = it }
            val ctl = f.controller
            until { main { ctl.ready } }
            check(main { ctl.problem == null })
            val visitor = ChatOnboarding(f.context.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false)); visitor.guideShown()
            check(f.context.getSharedPreferences("release-reminders", 0).edit().putBoolean("auto_check_releases", false).commit())
            val chats = input.owners(f.database)
            main { app.controller = ctl }
            val a = (instrumentation.startActivitySync(Intent(target, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity).also { host = it }
            main { a.window.addFlags(LayoutParams.FLAG_KEEP_SCREEN_ON or LayoutParams.FLAG_SECURE) }
            until { main { !a.isFinishing && a.window.decorView.isAttachedToWindow && a.hasWindowFocus() } }
            wideLog("width=$width receipts=$receipts sources=${if (sample) 1 else 0} cap=${Runtime.getRuntime().maxMemory()}")
            SyntheticFrameCollector(instrumentation, a.window).use { frames ->
                ComplexMotionReplay(a, instrumentation, frames, true).use { motion ->
                    val tape = WideReply(width, receipts)
                    val sources = if (sample) WideSamples(tape) else null
                    try { exercise(f, model, tape, chats, motion, frames, sources, width, receipts) }
                    finally { sources?.close() }
                }
            }
        } catch (e: Exception) {
            var reason: Throwable? = e
            repeat(5) {
                val why = reason ?: return@repeat
                val at = why.stackTrace.firstOrNull { it.fileName == "WideReplyPressureTest.kt" }
                wideLog("failure=${why.javaClass.simpleName} line=${at?.lineNumber ?: 0}")
                reason = why.cause
            }
            throw IllegalStateException("fixed_history_tape_failed")
        } finally {
            try { fixture?.stopController() } finally {
                model.close()
                host?.let { a -> main { a.finish() }; until { main { a.isDestroyed } } }
                main { app.controller = original }
                try { fixture?.close() } finally { RuntimeDiagnostics.enabled = saved }
            }
        }
    }

    private fun exercise(f: PerformanceFixture, model: ControlledPerformanceModel, tape: WideReply,
        chats: List<Conversation>, motion: ComplexMotionReplay, frames: SyntheticFrameCollector,
        sources: WideSamples?, width: Int, receipts: Int) {
        val chat = chats.first()
        val background = chats.last()
        val ctl = f.controller
        val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
        val timer = checkNotNull(ScrollTextTiming.replay)
        val live = SendHistoryPressure.HeapInterval(trackCollections = true)
        val probe = if (sources == null) null else WideWork()
        val spans = mutableListOf<Pair<Long, Long>>()
        val evidence = JSONObject()
        fun stat(key: String) = checkNotNull(Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        fun snapshot() = longArrayOf(stat("bytes-allocated"), stat("bytes-freed"), stat("gc-count"),
            stat("blocking-gc-count"), pressure.freshPayloadBytes.get(), pressure.reusedPayloadBytes.get(),
            pressure.freshColumnBytes.get(), pressure.reusedColumnBytes.get())
        fun step(id: Int, block: () -> Unit) {
            sources?.phase = id
            wideLog("begin=$id")
            val before = snapshot()
            val times = pressure.timingSnapshot()
            val writes = pressure.writeIntervals()
            val texts = timer.completedWork()
            val t = System.nanoTime()
            live.beginVisit()
            try { block() } finally {
                val end = System.nanoTime()
                spans.add(t to end)
                val heap = live.endVisit(id, 0)
                val after = snapshot()
                val done = pressure.timingSnapshot()
                val written = pressure.writeIntervals()
                probe?.report(id)
                wideLog("links=$id writes=${pressure.linkedWrites.get()} cold=${pressure.linkedCold.get()} read_bytes=${pressure.frameReadBytes.get()}")
                val rendered = timer.completedWork()
                wideLog("step=$id elapsed_us=${(end - t) / 1000} peak=${heap.getLong("max_bytes")} low=${heap.getLong("min_bytes")} gc_low=${heap.optLong("gc_low_bytes", -1)}")
                fun delta(a: LongArray, b: LongArray, keys: List<String>) = keys.mapIndexed { k, key -> "$key=${b[k] - a[k]}" }.joinToString(" ")
                wideLog("step=$id " + delta(before, after, listOf("allocated", "freed", "gc", "blocking", "new_payload", "reused_payload", "new_column", "reused_column")))
                wideLog("step=$id " + delta(times, done, listOf("wait_us", "held_us", "encode_us", "before_us", "prior_us", "row_us", "write_us", "finish_us", "publish_us")))
                wideLog("step=$id " + delta(writes, written, listOf("payload_us", "second_us", "columns_us", "update_us", "verify_us")))
                wideLog("step=$id " + ScrollTextTiming.Part.entries.joinToString(" ") { part ->
                    val i = part.ordinal * 2
                    val key = part.name.lowercase(java.util.Locale.ROOT)
                    "${key}_n=${rendered[i] - texts[i]} ${key}_us=${(rendered[i + 1] - texts[i + 1]) / 1000}"
                })
            }
        }
        fun state(id: Int): Long {
            val db = f.database.readableDatabase
            return db.rawQuery("SELECT c.revision,length(CAST(c.payload AS BLOB)),length(CAST(m.blocks AS BLOB))," +
                "length(CAST(m.history_segments AS BLOB)) FROM runtime_checkpoints c JOIN messages m ON m.id=c.message_id " +
                "WHERE c.conversation_id=? AND c.phase!='TERMINAL'", arrayOf(chat.id.value)).use {
                check(it.moveToFirst() && it.count == 1)
                wideLog("state=$id rev=${it.getLong(0)} payload=${it.getLong(1)} blocks=${it.getLong(2)} history=${it.getLong(3)}")
                // Require the actual persisted BLOB, not estimated source sizes.
                if (receipts == 114) check(it.getLong(1) >= 13L * 1024 * 1024 + 768L * 1024)
                it.getLong(0)
            }
        }
        fun select(c: Conversation, round: Int) {
            if (!main { motion.resendFocused(c) }) motion.switchPane(c, round, false)
            until { main { motion.resendFocused(c) } }
            Thread.sleep(350)
        }
        live.start()
        try {
            check(pressure.visitProbe == null && pressure.sendWindow == null)
            pressure.visitProbe = probe
            step(0) { select(background, 0) }
            val admission = if (sources == null) null else SendWindow()
            pressure.sendWindow = admission
            step(1) {
                val prompt = "固定输出对照"
                f.database.draft(chat.id, prompt)
                val session = model.enqueue()
                checkNotNull(session.stream).wide = tape
                val ticket = ChatController.TextSendTicket()
                val done = CountDownLatch(1)
                var accepted = false
                main { check(ctl.sendText(chat, 1L, 1, prompt, ticket) {
                    ctl.acknowledgeTextSend(ticket)
                    accepted = it is ChatController.TextSendResult.Accepted
                    done.countDown()
                }) }
                check(done.await(45, TimeUnit.SECONDS) && accepted && session.entered.await(45, TimeUnit.SECONDS))
                check(tape.ready.await(90, TimeUnit.SECONDS))
            }
            pressure.sendWindow = null
            if (admission != null) for (phase in SendWindow.Step.entries) {
                wideLog("admit=${phase.ordinal} entered_us=${admission.enteredUs(phase)} paged=${admission.pagedUnits(phase)} " +
                    "compared=${admission.comparedUnits(phase)} restored=${admission.restoredUnits(phase)} rebuilt=${admission.rebuiltUnits(phase)}")
            }
            var rev = state(1)
            // B-A-A-B: identical synchronous events, mount and drag in their own idle windows.
            fun update(index: Int, shown: Boolean) {
                check(main { motion.resendFocused(if (shown) chat else background) })
                step(index) { tape.advance(); Thread.sleep(300) }
                val after = state(index)
                check(after > rev)
                rev = after
            }
            update(2, false)
            step(3) { select(chat, 1) }
            check(state(3) == rev)
            update(4, true)
            val moves = motion.editMoves()
            step(5) { motion.editDrag(false); Thread.sleep(450); motion.editDrag(true); Thread.sleep(450) }
            wideLog("moves=${motion.editMoves() - moves}")
            check(state(5) == rev)
            update(6, true)
            step(7) { select(background, 2) }
            check(state(7) == rev)
            update(8, false)
            val owner = checkNotNull(ctl.activeFor(chat.id))
            step(9) {
                tape.verify(owner)
                until { ctl.activeFor(chat.id) == null }
                check(f.database.readableDatabase.compileStatement("SELECT count(*) FROM messages WHERE id=? AND status='COMPLETED'").use {
                    it.bindString(1, owner.id.value); it.simpleQueryForLong() == 1L
                })
            }
        } finally {
            pressure.visitProbe = null
            pressure.sendWindow = null
            live.end(evidence, "wide")
            val stats = JSONObject().also { pressure.appendTo(it) }
            wideLog("whole=${evidence.getLong("wide_peak")} admissions=${stats.getLong("cp_admitted_total")} mismatch=${stats.getLong("cp_mismatch_total")}")
        }
        frames.close()
        spans.forEachIndexed { id, span ->
            val n = frames.framesBetween(span.first, span.second)
            wideLog("frame_step=$id frames=$n")
            if (n > 0) frames.editStats(span.first, span.second) { wideLog("frame_step=$id $it") }
            if (id == 3 || id == 5 || id == 7) {
                check(n > 0)
                val worst = frames.wideFrame(span.first, span.second) { wideLog("worst=$id $it") }
                sources?.worst(id, worst)
            }
        }
        wideLog("tape_complete=1 ticks=32 width=$width receipts=$receipts")
        check(evidence.getLong("wide_peak") in 1L..350L * 1024 * 1024)
    }
}
