package app.daiyu.android.model

import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Controller-local load, not a global queue. This is *before* admission to the runner.
 * Cursor/retry sessions must retain the exact sink return boundary and all capabilities.
 * A published event still has its own synchronous checkpoint and SQL proof. */
internal class ParallelStreamInput {
    private val requests = AtomicInteger()

    fun wrap(port: ModelPort, visible: () -> Boolean): ModelPort = object : ModelPort by port {
        private fun input(source: ModelSession): ModelSession {
            if (source is ResumableModelSession || source is RequestRebindingModelSession) return source
            return object : ModelSession by source {
                // Never wait for the delivery monitor in cancel(): a sink can be inside
                // runner/owner locks. The existing delivery gate drains in-flight events.
                @Volatile private var cancelled = false
                override fun cancel() {
                    cancelled = true
                    source.cancel()
                }
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    val batch = AdjacentStreamInput(sink, requests::get, visible, cancelled = { cancelled })
                    requests.incrementAndGet()
                    try {
                        try { source.next(outputs, batch::accept) }
                        catch (transport: Exception) {
                            // A transport failure must not erase the last partial answer, or
                            // mask a failed commit. A rejected write is never attempted twice.
                            try { batch.finish() } catch (write: Throwable) {
                                if (write !== transport) write.addSuppressed(transport)
                                throw write
                            }
                            throw transport
                        }
                        batch.finish()
                    } finally {
                        requests.decrementAndGet()
                        batch.close()
                    }
                }
            }
        }
        override fun open(history: List<Message>) = input(port.open(history))
        override fun open(history: List<Message>, tools: Set<ReadOnlyTool>) = input(port.open(history, tools))
        override fun open(history: List<Message>, definitions: List<ToolDefinition>) = input(port.open(history, definitions))
        override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan) =
            input(port.open(history, definitions, images))
    }
}

/** One bounded, not-yet-delivered adjacent run. No item, phase, final, cumulative
 * replacement, tool, usage, or request boundary can be crossed. The source thread
 * normally drains it. A stalled source must not indefinitely hide its last bytes. */
internal class AdjacentStreamInput(
    private val sink: (ModelEvent) -> Unit,
    private val requests: () -> Int,
    private val visible: () -> Boolean,
    private val cancelled: () -> Boolean = { false },
    private val counters: CheckpointPressure? = RuntimeDiagnostics.checkpointPressure,
    private val now: () -> Long = System::nanoTime,
    private val schedule: (Long, Runnable) -> Runnable = { delay, action ->
        val future = scheduler.schedule(action, delay, TimeUnit.MILLISECONDS)
        Runnable { future.cancel(false) }
    },
) {
    private var closed = false
    private var failure: Throwable? = null
    private var item: String? = null
    private var reason = false
    private var since = 0L
    private var epoch = 0L
    private var alarm: Runnable? = null
    private var pending: StringBuilder? = null
    private var trace: CheckpointPressure.EventClock? = null

    @Synchronized fun accept(event: ModelEvent) {
        if (closed) return
        failure?.let { throw it }
        if (cancelled()) { close(); return }
        val id: String
        val text: String
        val thought = event is ModelEvent.ReasoningDelta
        when {
            event is ModelEvent.TextDelta -> { id = event.itemId; text = event.text }
            event is ModelEvent.ReasoningDelta && !event.cumulative -> { id = event.itemId; text = event.text }
            else -> { flush(); item = null; emit(event, null); return }
        }
        counters?.streamPieces?.incrementAndGet()
        counters?.streamUnits?.addAndGet(text.length.toLong())
        // A background sink is the transport's backpressure. Returning early on
        // every lane lets in-flight replies grow together, displacing the bounded
        // SQL witnesses. Keep only the visible lane eligible for batching. Reset
        // the key on departure, so the first visible piece is synchronous too.
        if (requests() < 3 || !visible()) {
            flush()
            item = null
            counters?.streamDirect?.incrementAndGet()
            emit(event, text.length)
            return
        }
        if (id != item || reason != thought || text.isEmpty() || text.length >= LIMIT) {
            flush()
            item = id; reason = thought
            emit(event, text.length)
            return
        }
        if ((pending?.length ?: 0) > LIMIT - text.length) flush()
        val ms = 144L
        val builder = pending ?: StringBuilder().also {
            since = now()
            val ticket = ++epoch
            // Give a continuous stream first chance to flush on its own calling thread.
            trace = counters?.replayEvent?.get()
            alarm = schedule(ms + 80L, Runnable { idle(ticket) })
            pending = it
        }
        builder.append(text)
        if (builder.length >= LIMIT || now() - since >= ms * 1_000_000L) flush()
    }

    private fun emit(event: ModelEvent, units: Int?) {
        if (cancelled()) return
        try { sink(event) } catch (error: Throwable) { failure = error; throw error }
        if (units != null) {
            counters?.replayEvent?.get()?.delivered?.invoke()
            counters?.streamEmits?.incrementAndGet()
            counters?.streamEmitUnits?.addAndGet(units.toLong())
        }
    }
    private fun flush() {
        val text = pending?.toString() ?: return
        discard()
        val id = checkNotNull(item)
        emit(if (reason) ModelEvent.ReasoningDelta(id, text) else ModelEvent.TextDelta(id, text), text.length)
    }
    private fun discard() {
        ++epoch
        pending = null
        trace = null
        alarm?.run(); alarm = null
    }
    @Synchronized private fun idle(ticket: Long) {
        if (closed || ticket != epoch || failure != null) return
        if (cancelled()) { close(); return }
        counters?.streamIdle?.incrementAndGet()
        val replay = counters?.replayEvent
        val clock = trace
        if (clock != null) replay?.set(clock)
        try { flush() } catch (error: Throwable) {
            // Scheduled tasks cannot report failures to next() by throwing on their own thread.
            failure = error
        } finally { if (clock != null) replay?.remove() }
    }
    @Synchronized fun finish() {
        if (closed) return
        failure?.let { throw it }
        closed = true
        if (cancelled()) discard() else flush()
    }
    @Synchronized fun close() { closed = true; discard() }

    companion object {
        private const val LIMIT = 2048
        private val scheduler by lazy {
            ScheduledThreadPoolExecutor(2) { task -> Thread(task, "stream-idle").apply { isDaemon = true } }.apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(15, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }
    }
}
