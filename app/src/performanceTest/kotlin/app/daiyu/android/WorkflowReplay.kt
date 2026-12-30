package app.daiyu.android

import android.graphics.Bitmap
import android.util.Base64
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.ToolOutput
import app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.DispatchOutcome
import app.daiyu.android.domain.tools.ToolDispatchResult
import app.daiyu.android.ui.screens.chat.conversation.ToolCardPresentations
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only the fixture supplies these receipts. There is no fallback or external execution. */
internal object WorkflowReplay {
    // Count only completed text/reasoning deliveries, never their content.
    @Volatile var navigationDelta: ((Int) -> Unit)? = null
    private class Example(val name: String, val arguments: String, val receipt: String, val error: Boolean = false)
    private fun chart(): String {
        // Additional lossless chart; the six high-entropy 600x560 receipts per lane are unchanged.
        val pixels = IntArray(600 * 560) { i ->
            val x = i % 600
            val y = i / 600
            if (x % 30 < 23 && y > 510 - (x / 30 * 137 % 420) && y < 520) 0xff246aa0.toInt() else 0xffedf3fa.toInt()
        }
        val png = Bitmap.createBitmap(pixels, 600, 560, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try { check(png.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { png.recycle() }
        return JSONObject().put("observation_id", "offline-chart").put("width", 600).put("height", 560)
            .put("mime_type", "image/png").put("data_base64", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)).toString()
    }
    private val examples by lazy { listOf(
        Example("browser_read", """{"action":"get_readable"}""", """{"ok":true,"title":"离线对照页","text":"采样 20 组，正在核对各组时间。"}"""),
        Example("read_text_file", """{"uri":"content://synthetic/report.txt"}""", """{"ok":true,"text":"时间,数量\n12:00,20\n12:05,20","has_more":false}"""),
        Example("terminal_exec", """{"environment":"linux","command":"printf 'sample'"}""", """{"ok":true,"stdout":"sample","environment":"linux","synthetic":true,"backend":"linux:debian","uid":1000,"guest_uid":1000,"host_root":false,"state":"exited","execution":"executed","exit_code":0,"offset":0,"next_offset":6,"total_bytes":6,"has_more":false,"output_complete":true}"""),
        Example("screen", """{"operation":"screenshot"}""", chart()),
        Example("read_text_file", """{"uri":"content://synthetic/missing.txt"}""", """{"ok":false,"error":"offline_file_missing"}""", true)
    ) }
    private val heavy by lazy { examples.toMutableList().apply {
        this[2] = Example("terminal_exec", ExpandedWorkflowData.arguments, ExpandedWorkflowData.receipt)
    } }
    private fun rows(expanded: Boolean) = if (expanded) heavy else examples
    private fun batch(lane: Int, round: Int, expanded: Boolean) = rows(expanded).mapIndexed { index, item ->
        ToolInvocation(ToolCallId("wf-$lane-$round-$index"), item.name, item.arguments)
    }
    // Check the actual presentation adapter, not the requested environment. A missing
    // receipt target makes a completed terminal row ineligible for the workflow.
    fun verifyFixture(expanded: Boolean = false) {
        val item = rows(expanded).single { it.name == "terminal_exec" }
        val view = ToolCardPresentations.presentForChat(item.name, item.arguments, item.receipt)
        check(view.category == "terminal" && !view.targetLabel.isNullOrBlank()) { "workflow_terminal_target_missing" }
    }
    fun executor(catalog: ReceiptBatchToolExecutor, expanded: Boolean, streamFor: (Int) -> Stream) = object : ReceiptBatchToolExecutor {
        private lateinit var owner: RunExecutionOwner
        override fun bindOwner(owner: RunExecutionOwner) {
            catalog.bindOwner(owner)
            this.owner = owner
        }
        override fun execute(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): List<ToolDispatchResult> {
            check(owner.owns(message))
            val ids = invocations.first().id.value.split('-')
            val stream = streamFor(ids[1].toInt())
            stream.wide?.let { return it.execute(invocations, cancelled) }
            check(invocations == batch(ids[1].toInt(), ids[2].toInt(), expanded))
            stream.phase = "dispatch"
            stream.dispatched.incrementAndGet()
            repeat(32) {
                if (cancelled()) throw InterruptedException()
                Thread.sleep(ControlledPerformanceModel.INTERVAL_MS)
            }
            return invocations.mapIndexed { index, call ->
                val row = rows(expanded)[index]
                ToolDispatchResult(call.id, DispatchOutcome.Confirmed(row.receipt, row.error))
            }.also { stream.produced.incrementAndGet(); stream.phase = "produced" }
        }
    }

    class Stream(private val lane: Int, private val parts: List<String>, private val expanded: Boolean) {
        // Count overlap with each visit, including a phase still running at the end.
        // await_dispatch includes both the gate and the real durable transitions.
        private val durations = LongArray(4)
        private var phaseAt = System.nanoTime()
        private fun phaseSlot(value: String) = when (value) {
            "reason" -> 0
            "ready" -> 1
            "await_dispatch" -> 2
            "dispatch" -> 3
            else -> -1
        }
        @Synchronized fun phaseTimes(): LongArray = durations.copyOf().also {
            val index = phaseSlot(phase)
            if (index >= 0) it[index] += System.nanoTime() - phaseAt
        }
        @Volatile var wide: WideReply? = null
        private var round = 0
        private var start = 0L
        // Independent evidence, not a substitute for a visible step or glyph.
        val terminalReady = AtomicInteger()
        val dispatched = AtomicInteger()
        val produced = AtomicInteger()
        val completed = AtomicInteger()
        val thinking = AtomicInteger()
        @Volatile var phase = "initial"
            set(value) {
                synchronized(this) {
                    val now = System.nanoTime()
                    val index = phaseSlot(field)
                    if (index >= 0) durations[index] += now - phaseAt
                    phaseAt = now
                    field = value
                }
            }
        @Volatile var bodyTicks = 0
        val checkpointClock = app.daiyu.android.diagnostics.CheckpointPressure.EventClock().also {
            it.delivered = { navigationDelta?.invoke(lane) }
        }
        private var spent = 0L
        private var enteredAt = 0L
        // A window can cut through a blocked synchronous sink. Include only its overlap,
        // not its full duration in whichever visit happens to see the return.
        @Synchronized fun sinkNs(): Long = spent + if (enteredAt == 0L) 0L else System.nanoTime() - enteredAt
        private fun deliver(event: ModelEvent, sink: (ModelEvent) -> Unit) {
            synchronized(this) { enteredAt = System.nanoTime() }
            val trace = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.replayEvent
            trace?.set(checkpointClock)
            try { sink(event) } finally {
                trace?.remove()
                synchronized(this) { spent += System.nanoTime() - enteredAt; enteredAt = 0L }
            }
        }
        fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, cancelled: CountDownLatch, emitted: AtomicInteger) {
            wide?.let { return it.next(outputs, sink, cancelled) }
            val tick = ControlledPerformanceModel.INTERVAL_MS
            fun waitTick() = cancelled.await(tick, TimeUnit.MILLISECONDS)
            if (round == 0) {
                check(outputs.isEmpty())
                start = System.nanoTime()
            } else {
                phase = "verify"
                val expected = batch(lane, round - 1, expanded)
                check(outputs.size == expected.size && outputs.indices.all {
                    outputs[it].callId == expected[it].id && outputs[it].output == rows(expanded)[it].receipt
                }) { "workflow_receipt_mismatch" }
                completed.incrementAndGet()
                // Keep the original body cursor and its wall-clock budget through the tool round.
                // No markdown chunk is dropped or replaced by a thought or receipt.
                phase = "body"
                repeat(96) {
                    val due = 1 + (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) / tick).toInt()
                    val count = (due - emitted.get()).coerceIn(1, 5)
                    repeat(count) {
                        if (cancelled.count == 0L) return
                        val index = emitted.get()
                        deliver(ModelEvent.TextDelta("body-$round", parts[index % parts.size]), sink)
                        emitted.incrementAndGet()
                    }
                    bodyTicks++
                    if (waitTick()) return
                }
            }
            phase = "reason"
            val reason = if (expanded) ExpandedWorkflowData.reasoning(lane, round) else "第 $lane 路第 $round 轮。先检查浏览器离线样例和文件行数，再对照终端回执与图片，单独记录文件缺失的情况。"
            val id = "wf-thought-$lane-$round"
            for (chunk in reason.chunked(if (expanded) 1 else 2)) {
                deliver(ModelEvent.ReasoningDelta(id, chunk), sink); thinking.incrementAndGet()
                if (cancelled.await(if (expanded) 14L else tick, TimeUnit.MILLISECONDS)) return
            }
            deliver(ModelEvent.ReasoningFinal(id, reason), sink)
            phase = "ready"
            for (call in batch(lane, round, expanded)) {
                deliver(ModelEvent.ToolReady(call), sink)
                if (call.name == "terminal_exec") terminalReady.incrementAndGet()
                if (waitTick()) return
            }
            // READY is not a dispatch. Don't force an undispatched step into the UI.
            repeat(8) { if (waitTick()) return }
            phase = "await_dispatch"
            round++
        }
    }
}
