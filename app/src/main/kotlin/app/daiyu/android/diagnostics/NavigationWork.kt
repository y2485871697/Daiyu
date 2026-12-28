package app.daiyu.android.diagnostics

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReferenceArray
import org.json.JSONArray
import org.json.JSONObject

/** One main-window producer, read asynchronously by its frame worker. Not a composition
 * tracer: record only explicit spans, including fast controls. No UI objects in the ring. */
internal class NavigationWork(private val epoch: () -> Long?, private val clock: () -> Long = System::nanoTime) {
    enum class Stage(val detail: Boolean = false) { RELEASE, ROUTE, TRANSITION, ROOT, BIND, ACTIONS, LIST, TARGET, MEASURE, RECORD,
        REPLY(true), RECEIPTS(true), SECTION(true), WORKFLOW(true), SETTINGS_ROWS(true),
        FORGET_AFTER(true), FORGET_BEFORE(true), APPLIED(true), SURFACE(true),
        RETAINED_MEASURE(true), INDEXED_ROW(true), INDEXED_TURNS(true),
        PROVIDER_DIRECTORY(true), PROVIDER_PROJECTION(true), PROVIDER_HERO(true), PROVIDER_SEARCH(true),
        PROVIDER_FILTER(true), PROVIDER_ROW(true), PROVIDER_MEASURE(true), INDEXED_DISPATCH(true) }
    private class Span(val id: Long, val epoch: Long, val stage: Stage, val from: Long, val end: Long, val flags: Int)
    private val main = Ring()
    private val details = Ring()
    // Only arm fine-grained work during the switch. Never let a long list evict the route marker.
    private var detailEpoch: Long? = null
    private var routeStart = 0L

    inner class Ticket(val capture: Long, private val stage: Stage, private val start: Long) {
        fun finish(flags: Int = 0) {
            val end = clock()
            if (end < start || capture != epoch()) return
            val ring = if (stage.detail) details else main
            ring.add(capture, stage, start, end, flags)
        }
    }
    fun begin(stage: Stage): Ticket? {
        if (stage.detail) {
            val capture = detailEpoch ?: return null
            val now = clock()
            if (now - routeStart !in 0L..<160_000_000L || capture != epoch()) {
                detailEpoch = null
                return null
            }
            return Ticket(capture, stage, now)
        }
        val capture = epoch() ?: return null
        val now = clock()
        if (stage == Stage.ROUTE) {
            routeStart = now
            detailEpoch = capture
        }
        return Ticket(capture, stage, now)
    }

    // Per mounted list, never snapshot state. A collected previous object cannot be
    // the current input. Never walk, hash, serialize or retain a reply or a callback.
    class Inputs {
        private var previousEpoch: Long? = null
        private var turns: WeakReference<Any>? = null
        private var actions: WeakReference<Any>? = null
        private var extras: WeakReference<Any>? = null
        private var stable: WeakReference<Any>? = null
        fun stableChange(bindings: Any): Int {
            if (stable?.get() === bindings) return 0
            val flag = if (stable == null) 0 else 32
            stable = WeakReference(bindings)
            return flag
        }
        fun changes(capture: Long, rows: Any, bindings: Any, content: Any): Int {
            val first = previousEpoch != capture
            if (first) stable = null
            previousEpoch = capture
            var flags = if (first) 2 else 0
            if (turns?.get() !== rows) { turns = WeakReference(rows); if (!first) flags = flags or 4 }
            if (actions?.get() !== bindings) { actions = WeakReference(bindings); if (!first) flags = flags or 8 }
            if (extras?.get() !== content) { extras = WeakReference(content); if (!first) flags = flags or 16 }
            return flags
        }
    }

    // Keep the handoff even when its intended vsync belongs to the outgoing route.
    // Report missing history explicitly; do not charge these spans to individual frames.
    fun append(row: JSONObject, capture: Long, base: Long, until: Long) {
        main.append(row, capture, base, until, "navigation_work", 48)
        details.append(row, capture, base, until, "navigation_detail", 96)
    }

    private class Ring {
        private val recent = AtomicReferenceArray<Span>(256)
        @Volatile private var written = 0L
        fun add(capture: Long, stage: Stage, start: Long, end: Long, flags: Int) {
            val id = written + 1
            recent.set((id % recent.length()).toInt(), Span(id, capture, stage, start, end, flags))
            written = id
        }

        fun append(row: JSONObject, capture: Long, base: Long, until: Long, field: String, limit: Int) {
            val bound = written
            val first = maxOf(1L, bound - recent.length() + 1)
            val picked = ArrayList<Span>(limit)
            var incomplete = false
            for (id in first..bound) {
                val span = recent.get((id % recent.length()).toInt())
                if (span == null || span.id != id) { incomplete = true; continue }
                if (span.epoch != capture) continue
                if (id == first && first > 1 && span.end >= base - 120_000_000L) incomplete = true
                if (span.end < base - 120_000_000L || span.from >= until) continue
                if (picked.size == limit) { incomplete = true; break }
                picked.add(span)
            }
            val spans = JSONArray()
            picked.sortedBy { it.from }.forEach {
                spans.put(JSONArray().put(it.id).put(it.stage.name).put(it.from - base).put(it.end - it.from).put(it.flags))
            }
            row.put(field, spans).put("${field}_truncated", incomplete)
        }
    }
}
