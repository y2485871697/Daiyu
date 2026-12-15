package app.daiyu.android.diagnostics

import org.json.JSONArray
import org.json.JSONObject

/** Index existing metrics only. Main publishes immutable intervals, the metrics worker
 * can receive a frame batch after a refresh or close. Correlation is not attribution. */
internal class HtmlOpenEvidence {
    private data class Visit(val epoch: Long, val id: Long, val start: Long, val end: Long)
    @Volatile private var visits = emptyList<Visit>()

    fun mark(epoch: Long, row: JSONObject) {
        val phase = row.optString("phase")
        if (phase != "route_applied" && phase != "composition_entered" && phase != "released") return
        val id = row.optLong("attempt", -1L)
        val at = row.optLong("at_ns", -1L)
        if (at <= 0 || id <= 0) return
        val recent = visits.filter { it.epoch == epoch }
        if (phase == "released") {
            visits = recent.map { if (it.id == id) it.copy(end = minOf(it.end, at)) else it }
            return
        }
        // Chat emits route_applied; workspace and refresh can start at composition instead.
        if (recent.any { it.id == id }) return
        val prior = recent.takeLast(3).map { it.copy(end = minOf(it.end, at)) }
        // Include the first web frames now that the sheet enters before page creation.
        visits = prior + Visit(epoch, id, at, at + 1_000_000_000L)
    }

    fun append(log: FramePerformanceLog, epoch: Long, row: JSONObject) {
        val snapshot = visits
        val last = snapshot.lastOrNull()
        if (last == null || last.epoch != epoch ||
            row.optLong("start_ns", row.optLong("start_vsync_ns", -1L)) >= last.end) {
            log.append(epoch, row)
            return
        }
        var batch: MutableList<JSONObject>? = null
        try {
            for (visit in snapshot) {
                if (visit.epoch != epoch) continue
                val copy = if (row.has("frames")) frames(visit, row) else slow(visit, row)
                if (copy != null) {
                    if (batch == null) batch = mutableListOf(row)
                    batch.add(copy.put("kind", "html_open_work").put("attempt", visit.id)
                        .put("open_ns", visit.start))
                }
            }
        } catch (_: RuntimeException) { log.reportCaptureFailure() }
        if (batch == null) log.append(epoch, row) else log.appendRows(epoch, batch)
    }

    private fun frames(visit: Visit, row: JSONObject): JSONObject? {
        val window = row.optString("window")
        if (window != "main" && window != "html-sheet") return null
        val base = row.optLong("start_vsync_ns", -1L)
        if (base <= 0 || base >= visit.end) return null
        val source = row.optJSONArray("frames") ?: return null
        val kept = JSONArray()
        for (i in 0 until source.length()) {
            val frame = source.optJSONArray(i) ?: continue
            val start = base + frame.getLong(0) * 1_000L
            val duration = frame.getLong(1) * 1_000L
            // Keep the leading frame even if its intended vsync preceded the route mark.
            if (start < visit.end && start + duration > visit.start) kept.put(frame)
        }
        if (kept.length() == 0) return null
        return JSONObject().put("window", window).put("start_vsync_ns", base).put("frames", kept)
    }

    private fun slow(visit: Visit, row: JSONObject): JSONObject? {
        val stack = row.optString("kind") == "main_slow_stack"
        if (!stack && row.optString("kind") != "main_slow_message") return null
        val start = row.optLong("start_ns", -1L)
        val key = if (stack) "at_ns" else "end_ns"
        val at = row.optLong(key, -1L)
        if (start <= 0 || at < start || at < visit.start || start >= visit.end || (stack && at >= visit.end)) return null
        val out = JSONObject().put("seq", row.optLong("seq")).put("start_ns", start).put(key, at)
        if (!stack) return out
        // Retain only a fixed vocabulary, in leaf-to-caller order. Never copy dispatch labels or symbols.
        val symbols = row.optJSONArray("symbols") ?: return null
        val areas = linkedSetOf<String>()
        for (i in 0 until symbols.length()) {
            val s = symbols.optString(i)
            areas += when {
                ".BinderProxy#" in s -> "binder"
                "Accessibility" in s -> "accessibility"
                ".WebView" in s || "chromium." in s -> "webview"
                ".AndroidView" in s -> "android_view"
                ".WindowManager" in s || ".ViewRootImpl#" in s -> "window"
                ".Dialog#" in s || ".ModalBottomSheet" in s -> "modal"
                ".StandardChatSheet" in s || ".DeliveryHtmlBrowser" in s -> "html_sheet"
                ".ChatMessageList" in s || ".ChatScreen" in s -> "chat"
                ".DeliveryCard" in s -> "delivery_card"
                ".PageRetainedContent" in s || ".PageBackGestures" in s -> "navigation"
                ".LazyList" in s || ".LazyLayout" in s -> "lazy_list"
                ".AndroidParagraph" in s || ".MultiParagraph" in s -> "text"
                ".MeasurePassDelegate" in s || ".LayoutNode" in s -> "layout"
                ".RenderNode" in s || ".HardwareRenderer" in s -> "renderer"
                ".SnapshotStateObserver" in s -> "snapshot"
                ".Recomposer" in s || "Composer#" in s -> "compose"
                ".Choreographer#" in s -> "frame"
                else -> continue
            }
        }
        return out.put("areas", JSONArray(areas.toList()))
    }
}
