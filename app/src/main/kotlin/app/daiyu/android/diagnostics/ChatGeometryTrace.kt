package app.daiyu.android.diagnostics

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Main-thread, bounded geometry metadata. Rows never contain conversation or tool data. */
internal object ChatGeometryTrace {
    @Volatile var sink: ((JSONObject) -> Unit)? = null
    // Numeric test taps only. No additional production log rows or gesture decisions.
    @Volatile internal var replayScroll: ((Float, Boolean) -> Unit)? = null
    @Volatile internal var replayNavReady: ((Int) -> Unit)? = null
    @Volatile internal var replayIconEntry: (((() -> Unit)?) -> Unit)? = null
    @Volatile internal var replaySettingsReady: ((Boolean) -> Unit)? = null
    @Volatile internal var replayRelease: ((Float, Float, Boolean) -> Unit)? = null
    // Captured by the specific release motion on creation. Normal completion only;
    // this is neither the destination's ready time nor a presentation fence.
    @Volatile internal var replayMotionEnd: (() -> Unit)? = null
    // Synthetic observation only. None of these stages is a successful draw.
    internal enum class PaintStage {
        ATTACH, DETACH, PLACED, UNLOCATED, EMPTY, CLIPPED, NO_INK,
        PARENT_CONNECTING, PARENT_ZERO_ALPHA, PARENT_POSITIVE_ALPHA
    }
    // Existing body frame, not a draw or workflow admission receipt.
    internal enum class BodyPace {
        PAUSED, NO_CUTOFF, TAIL, CLEARANCE_HELD, PUBLICATION_PENDING,
        PARTIAL_ADMISSION, FIRST_GLYPH, AWAIT_DRAW, CATCH_UP
    }
    // One opaque identity per binding. Never retain the input key or use the scoring owner cache.
    internal interface PaintBinding
    internal interface WorkflowPaint {
        val expandCards: Boolean get() = false
        val sampleHandoffTiming: Boolean get() = false
        fun bodyHandoffTiming(key: Long, pendingChars: Int, answerChars: Int, complete: Boolean,
            exact: Boolean, visible: Boolean, settled: Boolean, receivedChars: Int, restoredChars: Int) {}
        fun thoughtSurfaceTiming(id: Long, chars: Int, active: Boolean, running: Boolean,
            expanded: Boolean, detailsVisible: Boolean) {}
        fun bindPaint(key: String, thought: Boolean): PaintBinding? = null
        fun paintStage(binding: PaintBinding, stage: PaintStage) {}
        fun content(id: Long, part: Int, chars: Int) {}
        fun clippedContent(id: Long, part: Int) {}
        fun sectionGate(thought: Long, admitted: Boolean, waitingBody: Boolean, priorMask: Int, priorKey: Long?) {}
        fun sectionFrontier(key: Long, mask: Int) {}
        fun bodyOwner(key: Long, owner: Long) {}
        fun bodyTick(owner: Long, elapsedNs: Long, advanced: Double, pace: BodyPace,
            needsDraw: Boolean, remaining: Int, leafStops: Int, endedLeaf: Boolean) {}
        fun closeStage(id: Long, finishing: Boolean, reasoningReady: Boolean, textReady: Boolean,
            expanded: Boolean, closing: Boolean) {}
        fun surface(id: Long, running: Boolean, expanded: Boolean, closed: Boolean, header: Int,
            painted: Int, visible: Int, thoughtChars: Int, thoughtId: Long?)
        // Eligibility is not paint. Only the existing step callback carries a draw receipt.
        fun preparing(id: Long, visible: Boolean, terminal: Boolean, missingTarget: Boolean,
            awaitingDispatch: Boolean, raw: Boolean, atCard: Boolean) {}
        // Eligibility, composition and background cursor reuse never earn paint.
        fun preparingHeader(id: Long, clipped: Boolean) {}
        fun backgroundResume(skipped: Int, bodies: Int, firstInput: Boolean, viewport: Boolean) {}
        fun interlude(restored: Int, projected: Int, detached: Boolean) {}
        fun backgroundBody(retainedChars: Int, restoredChars: Int) {}
        fun step(id: Long, activity: Int, screenshot: Boolean)
    }
    @Volatile internal var replayWorkflow: WorkflowPaint? = null
    private const val MAX_ROWS_PER_SECOND = 240
    private const val MAX_DETAIL_ROWS_PER_SECOND = 1500
    private var windowStartNs = 0L
    private var rows = 0
    private var detailRows = 0
    private val sequence = AtomicLong()
    private val droppedTotal = AtomicLong()
    private val idSource = AtomicLong()
    private val last = HashMap<String, Any>()
    private val lastProductionDraw = object : LinkedHashMap<Any, Array<out Pair<String, Any?>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Array<out Pair<String, Any?>>>?) = size > 128
    }

    // Compare the same ordered field sequence without allocating two filtered lists per draw.
    private fun sameDraw(before: Array<out Pair<String, Any?>>?, after: Array<out Pair<String, Any?>>): Boolean {
        if (before == null) return false
        fun ignored(key: String) = key == "traversal" || key == "gesture"
        var i = 0
        for (field in after) {
            if (ignored(field.first)) continue
            while (i < before.size && ignored(before[i].first)) i++
            if (i == before.size || before[i++] != field) return false
        }
        while (i < before.size && ignored(before[i].first)) i++
        return i == before.size
    }
    // Stable only within this process and bounded; the underlying keys never leave this map.
    private val replayOwners = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 256
    }
    private val observers = CopyOnWriteArrayList<(JSONObject) -> Unit>()

    val active: Boolean get() = sink != null || observers.isNotEmpty()

    fun newId(): Long = idSource.incrementAndGet()
    fun replayOwnerId(key: String?): Long? = key?.let { replayOwners.getOrPut(it, ::newId) }
    fun droppedRows(): Long = droppedTotal.get()

    /** Test-only observer; removing its lease leaves the production sink untouched. */
    fun observe(observer: (JSONObject) -> Unit): AutoCloseable {
        observers += observer
        return AutoCloseable { observers -= observer }
    }

    fun record(event: String, vararg values: Pair<String, Any?>) =
        ScrollDrawTiming.timed(ScrollDrawTiming.Kind.GEOMETRY) { publish(event, true, values) }
    fun sample(event: String, vararg values: Pair<String, Any?>) =
        ScrollDrawTiming.timed(ScrollDrawTiming.Kind.GEOMETRY) { publish(event, false, values) }

    // Explicit fallback for the retained reply lane only. Ordinary geometry stays window-bound.
    fun replyHandoff(fallback: ((JSONObject) -> Unit)?, vararg values: Pair<String, Any?>) =
        publish("background_reply_handoff", true, values, fallback)

    private fun publish(event: String, deduplicate: Boolean, values: Array<out Pair<String, Any?>>,
        fallback: ((JSONObject) -> Unit)? = null) {
        var target = fallback ?: sink
        val listeners = observers.iterator()
        if (target != null && (event == "disclosure_draw" || event == "tail_clip_draw" ||
                event == "reply_text_draw" || event == "reply_reveal_source" || event == "reply_body_state" ||
                event == "reasoning_disclosure_state" || event == "workflow_disclosure_state" ||
                event == "timeline_notice_draw" || event == "reconnect_parts_draw")) {
            // Stationary owners must not evict the gesture that reproduced a jump.
            val owner = values.firstOrNull { it.first == "owner" }?.second
            if (owner != null) {
                val key = Triple(event, owner, values.firstOrNull { it.first == "part" }?.second)
                if (sameDraw(lastProductionDraw[key], values)) target = null
                else lastProductionDraw[key] = values
            }
        }
        if (target == null && !listeners.hasNext()) return
        // A completed press is an event, not geometry state. Two selection containers can
        // report identical fields (including pointer uptime after a test clock restart).
        // Keep the usual row limit, but never merge distinct gestures or stringify their leaves.
        if (deduplicate && event != "chat_text_selection_press") {
            // Hot list events have fixed, immutable scalar fields. Compare the actual pairs
            // without formatting every float, flag and offset on every UI frame.
            val signature: Any = when (event) {
                "chat_list_draw", "chat_tail_follow_draw", "tail", "reply_detached_state",
                "card", "reply_action_state", "reply_presentation", "reply_reveal_source",
                "reply_text_draw", "tail_clip_draw", "chat_header_draw", "drawer_ime_draw",
                "drawer_ime_geometry", "reply_body_state", "chat_tail_scroll_transfer" -> values.asList()
                else -> values.joinToString(",") { "${it.first}=${it.second}" }
            }
            if (last[event] == signature) return
            last[event] = signature
        }
        val now = System.nanoTime()
        if (now - windowStartNs >= 1_000_000_000L || now < windowStartNs) {
            windowStartNs = now
            rows = 0
            detailRows = 0
        }
        val seq = sequence.incrementAndGet()
        if (if (deduplicate) ++rows > MAX_ROWS_PER_SECOND else ++detailRows > MAX_DETAIL_ROWS_PER_SECOND) {
            droppedTotal.incrementAndGet()
            return
        }
        try {
            val row = JSONObject().put("kind", "chat_geometry").put("event", event)
                .put("seq", seq).put("at_ns", now).put("time_ms", System.currentTimeMillis())
                .put("clock", "monotonic").put("rate_dropped_total", droppedTotal.get())
            values.forEach { (name, value) ->
                row.put(name, when {
                    value == null -> JSONObject.NULL
                    value is Float && !value.isFinite() -> value.toString()
                    else -> value
                })
            }
            target?.invoke(row)
            listeners.forEach { observer ->
                try { observer(row) } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
    }
}
