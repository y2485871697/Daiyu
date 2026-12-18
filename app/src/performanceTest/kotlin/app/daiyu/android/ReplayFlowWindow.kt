package app.daiyu.android

import app.daiyu.android.diagnostics.ChatGeometryTrace
import org.json.JSONArray
import org.json.JSONObject

/** Source counters are independent samples, not an atomic snapshot or a paint receipt.
 * All IDs are local; only numeric counters, synthetic phase names and times leave the process. */
internal object ReplayFlowWindow {
    fun capture(into: JSONArray, point: String, sessions: List<ControlledPerformanceModel.Session>) {
        val start = System.nanoTime()
        val lanes = JSONArray()
        sessions.forEachIndexed { lane, session ->
            val stream = session.stream ?: return@forEachIndexed
            val clock = stream.checkpointClock.snapshot()
            lanes.put(JSONArray().put(lane).put(stream.phase).put(session.emitted.get()).put(stream.bodyTicks)
                .put(stream.thinking.get()).put(stream.terminalReady.get()).put(stream.dispatched.get())
                .put(stream.produced.get()).put(stream.completed.get()).put(stream.sinkNs())
                .put(clock[0]).put(clock[1]).put(clock[2]).put(session.drained.count == 0L))
        }
        into.put(JSONObject().put("point", point).put("from_ns", start).put("to_ns", System.nanoTime()).put("lanes", lanes))
    }

    // One pass through the existing clipped draw callback. A visible text container
    // can advance its reveal frontier while the newest glyph is outside the clip.
    // Do not turn this diagnostic into a visibility assertion or a workflow credit.
    class Fling(private val lane: Int, private val session: ControlledPerformanceModel.Session,
        private val row: String?, private val focus: () -> Boolean) {
        private val stream = checkNotNull(session.stream)
        private val pass = stream.completed.get()
        private val body = session.emitted.get()
        private val thought = stream.thinking.get()
        private val clock = stream.checkpointClock.snapshot()
        private val sink = stream.sinkNs()
        private val lost = ChatGeometryTrace.droppedRows()
        private val maxSeen = IntArray(8)
        private val draws = IntArray(2)
        private val advances = IntArray(2)
        private val first = LongArray(2)
        private val last = LongArray(2)
        private var closed = false
        private val low = maxOf(0, pass - 1)
        private val keys = Array(8) { i ->
            val round = low + i / 2
            if (i % 2 == 0) "wf-thought-$lane-$round" else row?.let { "body:${it.length}:$it:body-$round" }
        }
        @Synchronized fun paint(id: Long, part: Int, chars: Int) {
            if (closed || chars <= 0 || (part != 0 && part != 4) || !focus()) return
            val kind = if (part == 0) 0 else 1
            for (i in kind until keys.size step 2) {
                val key = keys[i] ?: continue
                if (ChatGeometryTrace.replayOwnerId(key) != id) continue
                draws[kind]++
                if (chars > maxSeen[i]) {
                    if (maxSeen[i] > 0) {
                        val now = System.nanoTime()
                        if (first[kind] == 0L) first[kind] = now
                        last[kind] = now
                        advances[kind]++
                    }
                    maxSeen[i] = chars
                }
                return
            }
        }
        @Synchronized fun finish(): JSONObject {
            closed = true
            val end = stream.checkpointClock.snapshot()
            return JSONObject().put("lane", lane).put("row_bound", row != null)
                .put("body", session.emitted.get() - body).put("thought", stream.thinking.get() - thought)
                .put("rounds", stream.completed.get() - pass).put("sink_ns", stream.sinkNs() - sink)
                .put("cp_wait_ns", end[0] - clock[0]).put("cp_held_ns", end[1] - clock[1]).put("calls", end[2] - clock[2])
                .put("trace_drops", ChatGeometryTrace.droppedRows() - lost)
                .put("clipped_draws", JSONArray(draws.toList())).put("frontier_advances", JSONArray(advances.toList()))
                .put("first_advance_ns", JSONArray(first.toList())).put("last_advance_ns", JSONArray(last.toList()))
        }
    }
}
