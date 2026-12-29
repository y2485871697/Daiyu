package app.daiyu.android

import android.os.Looper
import app.daiyu.android.diagnostics.FrameUiRange
import app.daiyu.android.diagnostics.FrameWorkSpans
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Explicit generated fixture only. Nothing from this buffer enters private/acceptance logs. */
internal class GeneratedMotionWork : ScrollTextTiming.FrameWorkTap, NavigationFrameWork.Capture {
    private val uiThread = Looper.getMainLooper().thread
    private val parts = ScrollTextTiming.Part.entries
    private val paths = ScrollTextTiming.MeasurePath.entries
    private val changes = ScrollTextTiming.InputChange.entries
    private val rows = ScrollTextTiming.RowKind.entries
    private val drawOffset = parts.size + paths.size * changes.size * rows.size
    private val navigationOffset = drawOffset + ScrollDrawTiming.Kind.entries.size
    // Additive kinds; the v2 [starts, inclusive_ns] and gap contract is unchanged.
    private val labels = buildList {
        parts.forEach { add(it.name.lowercase(Locale.ROOT)) }
        for (path in paths) for (change in changes) for (row in rows) {
            add("measure_${path.label}_${change.label}_${row.label}")
        }
        ScrollDrawTiming.Kind.entries.forEach { add("draw_${it.name.lowercase(Locale.ROOT)}") }
        NavigationFrameWork.Phase.entries.forEach { add(it.label) }
    }
    private val history = FrameWorkSpans(labels.size, gapCapacity = 16)
    private val started = System.nanoTime()
    private var finished = -1L

    override fun text(part: ScrollTextTiming.Part, start: Long, end: Long, path: ScrollTextTiming.MeasurePath?,
        change: ScrollTextTiming.InputChange?, row: ScrollTextTiming.RowKind) {
        if (Thread.currentThread() !== uiThread) return
        val kind = if (part == ScrollTextTiming.Part.MEASURE && path != null && change != null)
            parts.size + (path.ordinal * changes.size + change.ordinal) * rows.size + row.ordinal else part.ordinal
        history.add(kind, start, end)
    }

    override fun draw(kind: ScrollDrawTiming.Kind, start: Long, end: Long) {
        if (Thread.currentThread() === uiThread) history.add(drawOffset + kind.ordinal, start, end)
    }

    override fun record(phase: NavigationFrameWork.Phase, start: Long, end: Long) {
        if (Thread.currentThread() === uiThread) history.add(navigationOffset + phase.ordinal, start, end)
    }

    fun pauseWorkflow() { check(Thread.currentThread() === uiThread); history.pause(System.nanoTime()) }
    fun resumeWorkflow() { check(Thread.currentThread() === uiThread); history.resume(System.nanoTime()) }
    fun finish() { check(Thread.currentThread() === uiThread); finished = System.nanoTime() }

    fun header(): JSONObject = JSONObject().put("schema", "daiyu.synthetic.motion_work.v2")
        .put("span_count", history.count).put("omitted_spans", history.skipped)
        .put("diagnostic_buffer_bytes", history.bufferBytes).put("heap_acceptance", false)
        .put("workflow_capture_gaps_ns", JSONArray().apply {
            val gaps = history.captureGaps()
            for (i in gaps.indices step 2) put(JSONArray().put(gaps[i]).put(gaps[i + 1]))
        }).put("pairs", JSONArray(listOf("starts_in_slice", "inclusive_overlap_ns")))

    fun append(output: JSONObject, range: FrameUiRange?) {
        if (range == null) { output.put("work_status", "ui_bounds_unavailable"); return }
        if (range.intended < started || range.drawEnd > finished) {
            output.put("work_status", "outside_capture"); return
        }
        output.put("estimated_input_ns", range.input).put("estimated_draw_end_ns", range.drawEnd)
        fun slice(from: Long, until: Long): JSONObject? = history.sample(from, until)?.let { sums ->
            JSONObject().apply {
                labels.forEachIndexed { i, label ->
                    val starts = sums[2 * i]
                    val ns = sums[2 * i + 1]
                    if (starts != 0L || ns != 0L) put(label, JSONArray().put(starts).put(ns))
                }
            }
        }
        val before = slice(range.intended, range.input)
        val ui = slice(range.input, range.drawEnd)
        output.put("work_status", when {
            history.intersectsGap(range.intended, range.drawEnd) -> "workflow_gap"
            before == null || ui == null -> "trace_truncated"
            else -> "captured"
        })
        output.put("before_ui_overlap", before ?: JSONObject.NULL).put("in_ui_overlap", ui ?: JSONObject.NULL)
    }
}
