package app.daiyu.android

import app.daiyu.android.domain.Message
import app.daiyu.android.diagnostics.CheckpointPressure.SendWindow.Startup
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.ToolDefinition
import app.daiyu.android.domain.ReadOnlyTool
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ModelPort
import app.daiyu.android.domain.ModelSession
import app.daiyu.android.domain.ToolOutput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Test-only transport: no provider request or fallback is available. */
internal class ControlledPerformanceModel(val workflow: Boolean = false, val expanded: Boolean = false) : AutoCloseable {
    private val queued = java.util.ArrayDeque<Session>()
    private val sessions = ArrayList<Session>()
    // ChatRunner opens with the frozen catalog. The legacy single-method default
    // rejects nonempty definitions before the controlled session can emit anything.
    val port = object : ModelPort {
        override fun open(history: List<Message>): Session = synchronized(queued) {
            checkNotNull(queued.pollFirst()) { "synthetic_session_queue_empty" }.also { session ->
                RuntimeDiagnostics.checkpointPressure?.sendWindow?.start(Startup.MODEL)
                session.archiveSeen = history.any { it.id.value == "summary-send-archive-3" } &&
                    history.none { it.id.value.startsWith("a-send-pressure-") }
            }
        }
        override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession =
            open(history).also { it.definitions = definitions.size }
        // A real historical image takes the three-argument overload. Verify the
        // frozen plan against the exact offline provider, then consume one slot.
        override fun open(history: List<Message>, definitions: List<ToolDefinition>,
            images: app.daiyu.android.domain.ModelImagePlan): ModelSession {
            val plan = images as app.daiyu.android.model.images.FrozenMessageImagePlan
            val offline = app.daiyu.android.storage.ModelSettings("https://example.invalid", "performance", "synthetic-key", false)
            check(plan.hasImages)
            plan.validate(offline, offline.protocol, true, history)
            return open(history).also { it.definitions = definitions.size; it.imagePlanVerified = true }
        }
        override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession =
            open(history).also { it.definitions = tools.size }
    }
    fun workflowStream(lane: Int) = synchronized(queued) { checkNotNull(sessions[lane].stream) }
    fun enqueue(parts: List<String> = emptyList()): Session = synchronized(queued) {
        Session(parts, if (workflow) WorkflowReplay.Stream(sessions.size, parts, expanded) else null).also { sessions.add(it); queued.addLast(it) }
    }
    class Session(private val parts: List<String> = emptyList(), val stream: WorkflowReplay.Stream? = null) : ModelSession {
        @Volatile var archiveSeen = false
        var definitions = 0
        @Volatile var imagePlanVerified = false
        // Only the local isolation fixture can supply an offline opening event.
        // The normal workflow and its timer, including tools, remain unchanged.
        @Volatile var isolationOpening: IsolationOpening? = null
        val entered = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val emitted = AtomicInteger()
        private val cancelled = CountDownLatch(1)
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            RuntimeDiagnostics.checkpointPressure?.sendWindow?.start(Startup.NEXT)
            entered.countDown()
            if (stream != null) {
                synchronized(this) {
                    if (cancelled.count == 0L) return
                    inNext = true
                }
                try {
                    isolationOpening?.let { opening ->
                        check(outputs.isEmpty())
                        isolationOpening = null
                        sink(ModelEvent.TextDelta("isolation-opening", opening.text))
                        opening.delivered.countDown()
                        if (opening.finish) return
                    }
                    stream.next(outputs, sink, cancelled, emitted)
                }
                finally { synchronized(this) {
                    inNext = false
                    if (cancelled.count == 0L) drained.countDown()
                } }
                return
            }
            try {
                while (cancelled.count != 0L) {
                    val index = emitted.incrementAndGet()
                    sink(ModelEvent.TextDelta("body", if (parts.isEmpty()) "synthetic-$index " else parts[(index - 1) % parts.size]))
                    if (cancelled.await(INTERVAL_MS, TimeUnit.MILLISECONDS)) break
                }
            } finally { drained.countDown() }
        }
        private var inNext = false
        @Synchronized override fun cancel() {
            cancelled.countDown()
            if (stream != null && !inNext) drained.countDown()
        }
    }
    override fun close() {
        synchronized(queued) { sessions.toList().also { queued.clear() } }.forEach { it.cancel() }
    }
    companion object { const val INTERVAL_MS = 50L }
}
