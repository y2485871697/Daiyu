package app.daiyu.android.diagnostics

import android.os.Debug
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLongArray

// Anchor offsets are local to Material's drawer. Never persist the offsets or item identities.
internal fun drawerMotionPhase(open: Boolean, animating: Boolean, targetOpen: Boolean,
    offset: Float, width: Int): String = when {
    animating -> if (targetOpen) "opening" else "closing"
    offset.isFinite() && offset < -0.5f && offset > -width + 0.5f ->
        if (open) "drag-from-open" else "drag-from-closed"
    open -> "open"
    else -> "closed"
}

internal fun isSidebarMotion(kind: String, phase: String): Boolean = when (kind) {
    "drawer" -> phase == "drag-from-open" || phase == "drag-from-closed" || phase == "opening" || phase == "closing"
    "sidebar-list" -> phase == "drag" || phase == "scroll"
    else -> false
}

/** Count successful, already traced spans only. Fixed counters, no additional per-operation rows. */
internal object SidebarWorkCounters {
    private val names = arrayOf("large_reads", "large_read_bytes", "decodes", "checkpoint_encodes",
        "message_writes", "sql_proofs", "ui_publishes")
    private val counts = AtomicLongArray(names.size)
    fun completed(stage: RuntimeDiagnostics.Stage, size: Long) {
        val slot = when (stage) {
            RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ -> { counts.addAndGet(1, size.coerceAtLeast(0)); 0 }
            RuntimeDiagnostics.Stage.MESSAGE_DECODE -> 2
            RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE -> 3
            RuntimeDiagnostics.Stage.MESSAGE_WRITE -> 4
            RuntimeDiagnostics.Stage.SQL_TEXT_PROOF -> 5
            RuntimeDiagnostics.Stage.UI_PUBLISH -> 6
            else -> return
        }
        counts.incrementAndGet(slot)
    }
    fun sample(): Map<String, Long> = buildMap {
        names.forEachIndexed { i, name -> put(name, counts.get(i)) }
        fun stat(key: String, field: String) {
            try { Debug.getRuntimeStat(key)?.toLongOrNull()?.takeIf { it >= 0 }?.let { put(field, it) } }
            catch (_: RuntimeException) { /* Optional on OEM runtimes. Missing is not zero. */ }
        }
        stat("art.gc.bytes-allocated", "allocated_bytes")
        stat("art.gc.gc-count", "gc_count")
        stat("art.gc.gc-time", "gc_ms")
        stat("art.gc.blocking-gc-count", "blocking_gc_count")
        stat("art.gc.blocking-gc-time", "blocking_gc_ms")
    }
}

/** Confined to the metrics handler; one baseline per observer. These are process-wide deltas,
 * not main-thread wait times or allocation ownership. Include worker lag for alignment. */
internal class SidebarMotionTrace(private val kind: String,
    private val sample: () -> Map<String, Long> = SidebarWorkCounters::sample) {
    private data class Start(val epoch: Long, val phase: String, val mark: Long, val sampled: Long,
        val counters: Map<String, Long>)
    private var start: Start? = null

    fun boundary(epoch: Long, phase: String, mark: Long): JSONObject? {
        val previous = start?.takeIf { it.epoch == epoch }
        start = null
        val moving = isSidebarMotion(kind, phase)
        if (previous == null && !moving) return null
        val now = sample()
        val sampled = System.nanoTime()
        if (moving) start = Start(epoch, phase, mark, sampled, now)
        if (previous == null || mark < previous.mark) return null
        val delta = JSONObject()
        now.forEach { (name, value) ->
            val before = previous.counters[name]
            if (before != null && value >= before) delta.put(name, value - before)
        }
        return JSONObject().put("kind", "chat_geometry").put("event", SIDEBAR_INPUT_EVENT)
            .put("surface", kind).put("phase", previous.phase).put("time_ms", System.currentTimeMillis())
            .put("start_ns", previous.mark).put("at_ns", mark).put("clock", "monotonic")
            .put("sample_start_ns", previous.sampled).put("sample_end_ns", sampled)
            .put("process_delta", delta)
    }
}
