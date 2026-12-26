package app.daiyu.android

import android.util.Log
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.ui.screens.chat.conversation.ToolActivityUi
import org.json.JSONObject

/** Five-lane synthetic diagnostics only. Fixed slots; no cursor, text, owner keys or paint credit. */
internal class WorkflowHandoffTiming(private val lane: Int, private val first: Int, private val startNs: Long) {
    private enum class Phase {
        SOURCE, SOURCE_ACTIVE, SOURCE_GROWTH, SOURCE_LAST_GROWTH, SOURCE_ENDED,
        SECTION_BLOCKED, SECTION_OPEN, SURFACE, SURFACE_RUNNING, SURFACE_EXPANDED,
        SURFACE_LIVE_DETAIL, SURFACE_GROWTH, INK, INK_GROWTH, STEP_PREPARING, STEP_RUNNING, STEP_RESULT
    }
    private class Round {
        val times = LongArray(Phase.entries.size)
        var source = 0
        var runningSurface = 0
        var ink = 0
        var inkFirst = 0
        var prior: Long? = null
        fun stamp(phase: Phase, ms: Long) {
            if (times[phase.ordinal] == 0L || phase == Phase.SOURCE_LAST_GROWTH) times[phase.ordinal] = ms
        }
    }
    private class Body {
        var pendingMs = 0L
        var sealedMs = 0L
        var exactMs = 0L
        var visibleMs = 0L
        var settledMs = 0L
        // Raw UTF-16 counts and mapped display counts are different coordinates.
        // A mapped character is never evidence that a glyph was drawn.
        var firstPending = 0
        var interludeSource = 0
        var restoredDisplay = 0
        var pendingPeak = 0
        var answerChars = 0
        fun report() = JSONObject(mapOf("pending_ms" to pendingMs, "sealed_ms" to sealedMs,
            "exact_ms" to exactMs, "visible_ms" to visibleMs, "settled_ms" to settledMs,
            "first_pending_chars" to firstPending, "interlude_source_chars" to interludeSource,
            "restored_display_chars" to restoredDisplay,
            "pending_peak_chars" to pendingPeak, "answer_chars" to answerChars))
    }
    private val rounds = Array(6) { Round() }
    private val sourceSlots = rounds.indices.associateBy { "wf-thought-$lane-${first + it}" }
    private val thoughtIds = sourceSlots.entries.associate { (key, slot) -> ChatGeometryTrace.replayOwnerId(key) to slot }
    private val bodies = HashMap<Long, Body>()
    private fun elapsedMs() = 1L + (System.nanoTime() - startNs) / 1_000_000L
    private fun thought(id: Long) = thoughtIds[id]?.let { rounds[it] }

    fun body(key: Long, pendingChars: Int, answerChars: Int, complete: Boolean,
        exact: Boolean, visible: Boolean, settled: Boolean, receivedChars: Int, restoredChars: Int) {
        if (pendingChars == 0 && answerChars == 0) return
        if (key !in bodies && bodies.size >= 32) return
        val body = bodies.getOrPut(key) { Body() }
        val ms = elapsedMs()
        if (pendingChars > 0 && body.pendingMs == 0L) {
            body.pendingMs = ms
            body.firstPending = pendingChars
        }
        body.interludeSource = maxOf(body.interludeSource, receivedChars)
        body.restoredDisplay = maxOf(body.restoredDisplay, restoredChars)
        if (complete && answerChars > 0) {
            if (body.sealedMs == 0L) body.sealedMs = ms
            if (exact && body.exactMs == 0L) body.exactMs = ms
            if (visible && body.visibleMs == 0L) body.visibleMs = ms
            if (settled && body.settledMs == 0L) body.settledMs = ms
        }
        body.pendingPeak = maxOf(body.pendingPeak, pendingChars)
        body.answerChars = maxOf(body.answerChars, answerChars)
    }

    fun source(key: String, chars: Int, active: Boolean) {
        val row = rounds[sourceSlots[key] ?: return]
        val ms = elapsedMs()
        row.stamp(Phase.SOURCE, ms)
        row.stamp(if (active) Phase.SOURCE_ACTIVE else Phase.SOURCE_ENDED, ms)
        if (row.source > 0 && chars > row.source) {
            row.stamp(Phase.SOURCE_GROWTH, ms)
            row.stamp(Phase.SOURCE_LAST_GROWTH, ms)
        }
        row.source = chars
    }

    fun gate(id: Long, admitted: Boolean, prior: Long?) {
        val row = thought(id) ?: return
        row.stamp(if (admitted) Phase.SECTION_OPEN else Phase.SECTION_BLOCKED, elapsedMs())
        if (row.prior == null) row.prior = prior
    }

    fun surface(id: Long, chars: Int, active: Boolean, running: Boolean, expanded: Boolean, detailsVisible: Boolean) {
        val row = thought(id) ?: return
        val ms = elapsedMs()
        row.stamp(Phase.SURFACE, ms)
        if (running) row.stamp(Phase.SURFACE_RUNNING, ms)
        if (expanded && detailsVisible) row.stamp(Phase.SURFACE_EXPANDED, ms)
        if (running && expanded && detailsVisible) {
            if (active) row.stamp(Phase.SURFACE_LIVE_DETAIL, ms)
            if (row.runningSurface > 0 && chars > row.runningSurface) row.stamp(Phase.SURFACE_GROWTH, ms)
            row.runningSurface = chars
        }
    }

    fun ink(id: Long, chars: Int) {
        val row = thought(id) ?: return
        val ms = elapsedMs()
        row.stamp(Phase.INK, ms)
        if (row.inkFirst == 0) row.inkFirst = chars
        if (row.ink > 0 && chars > row.ink) row.stamp(Phase.INK_GROWTH, ms)
        row.ink = maxOf(row.ink, chars)
    }

    fun step(round: Int, activity: Int) {
        val row = rounds.getOrNull(round - first) ?: return
        val phase = when (activity) {
            ToolActivityUi.PREPARING.ordinal -> Phase.STEP_PREPARING
            ToolActivityUi.RUNNING.ordinal -> Phase.STEP_RUNNING
            ToolActivityUi.SUCCESS.ordinal, ToolActivityUi.FAILED.ordinal -> Phase.STEP_RESULT
            else -> return
        }
        row.stamp(phase, elapsedMs())
    }

    fun report(visit: Int) {
        rounds.forEachIndexed { slot, row ->
            if (row.times.all { it == 0L }) return@forEachIndexed
            val phases = Phase.entries.associate { it.name to row.times[it.ordinal] }
            val prior = row.prior?.let(bodies::get)?.report()
            Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_handoff_timing", "lane" to lane,
                "visit" to visit, "round" to first + slot, "phase_ms" to JSONObject(phases),
                "prior_body" to (prior ?: JSONObject.NULL), "first_ink_chars" to row.inkFirst,
                "max_ink_chars" to row.ink)).toString())
        }
    }
}
