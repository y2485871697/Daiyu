package app.daiyu.android

import android.app.Instrumentation
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import app.daiyu.android.diagnostics.FrameUiRange
import app.daiyu.android.diagnostics.NavigationFrameBand
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Test-APK-only raw collection; callback labels are hints, not presentation boundaries. */
internal class SyntheticFrameCollector(instrumentation: Instrumentation, private val window: Window, collectGpu: Boolean = false) : AutoCloseable {
    private val instrumentation = instrumentation
    private val metrics = linkedMapOf(
        "unknown_delay_ns" to FrameMetrics.UNKNOWN_DELAY_DURATION,
        "input_handling_ns" to FrameMetrics.INPUT_HANDLING_DURATION,
        "animation_ns" to FrameMetrics.ANIMATION_DURATION,
        "layout_measure_ns" to FrameMetrics.LAYOUT_MEASURE_DURATION,
        "draw_ns" to FrameMetrics.DRAW_DURATION,
        "sync_ns" to FrameMetrics.SYNC_DURATION,
        "command_issue_ns" to FrameMetrics.COMMAND_ISSUE_DURATION,
        "swap_buffers_ns" to FrameMetrics.SWAP_BUFFERS_DURATION,
        "total_duration_ns" to FrameMetrics.TOTAL_DURATION,
        "first_draw_frame_flag" to FrameMetrics.FIRST_DRAW_FRAME,
        "intended_vsync_timestamp_ns" to FrameMetrics.INTENDED_VSYNC_TIMESTAMP,
        "vsync_timestamp_ns" to FrameMetrics.VSYNC_TIMESTAMP)
    private data class Frame(val callbackNs: Long, val label: String, val dropped: Int, val values: LongArray)
    private val ids = metrics.values.toIntArray()
    private val thread = HandlerThread("synthetic-frame-metrics").apply { start() }
    private val lock = Any()
    // 120 Hz × 1100 seconds exceeds the original 50k limit. Keep fixed pages instead
    // of growing/copying a flat vector while the FrameMetrics callback holds the lock.
    private class ActivityFrames(private val ids: IntArray, private val collectGpu: Boolean) {
        private class Page(width: Int) {
            val data = LongArray(512 * width)
            val labels = arrayOfNulls<String>(512)
        }
        private val width = ids.size + if (collectGpu) 3 else 2
        private val pages = ArrayList<Page>()
        var size = 0
            private set
        fun append(frame: FrameMetrics, callbackNs: Long, label: String, dropped: Int) {
            val slot = size % 512
            if (slot == 0) pages.add(Page(width))
            val page = pages.last()
            val start = slot * width
            page.labels[slot] = label
            page.data[start] = callbackNs
            page.data[start + 1] = dropped.toLong()
            for (i in ids.indices) page.data[start + 2 + i] = frame.getMetric(ids[i])
            if (collectGpu) page.data[start + 2 + ids.size] = if (android.os.Build.VERSION.SDK_INT >= 31)
                frame.getMetric(FrameMetrics.GPU_DURATION) else -1L
            size++
        }
        fun gpu(index: Int) = if (collectGpu) value(index, ids.size) else -1L
        private fun value(index: Int, metric: Int) = pages[index / 512].data[index % 512 * width + 2 + metric]
        fun countBetween(metric: Int, start: Long, end: Long): Int {
            var n = 0
            for (i in 0 until size) if (value(i, metric) in start until end) n++
            return n
        }
        // Only after drain. Keep one primitive duration per sample in this interval;
        // materialize just the worst frame so its component costs stay paired.
        fun chatWindow(vsync: Int, total: Int, start: Long, end: Long, budget: Long,
            delays: PrivateFrameSites.Delays?, log: (String) -> Unit): Frame? {
            val delay = ids.indexOf(FrameMetrics.UNKNOWN_DELAY_DURATION)
            val draw = ids.indexOf(FrameMetrics.DRAW_DURATION)
            val samples = LongArray(countBetween(vsync, start, end))
            var used = 0
            var worst = -1
            var longest = -1L
            var over = 0
            var slow = 0
            var streak = 0
            var longestStreak = 0
            for (i in 0 until size) {
                if (value(i, vsync) !in start until end) continue
                val duration = value(i, total)
                delays?.add(value(i, vsync), duration, value(i, delay), value(i, draw))
                if (duration < 0L) { streak = 0; continue }
                samples[used++] = duration
                if (duration > budget) over++
                if (duration > 32_000_000L) {
                    slow++
                    streak++
                    longestStreak = maxOf(longestStreak, streak)
                } else streak = 0
                if (duration > longest) { longest = duration; worst = i }
            }
            log("chat_frames=$used chat_invalid=${samples.size - used} chat_over=$over chat_slow=$slow")
            if (worst < 0) return null
            log("chat_slow_streak=$longestStreak")
            java.util.Arrays.sort(samples, 0, used)
            log("chat_pninetyfive_us=${samples[(95 * used + 99) / 100 - 1] / 1000L} " +
                "chat_pninetynine_us=${samples[(99 * used + 99) / 100 - 1] / 1000L} chat_max_us=${longest / 1000L}")
            return this[worst]
        }
        fun slice(metric: Int, start: Long, end: Long): List<Frame> = buildList {
            for (i in 0 until this@ActivityFrames.size) if (value(i, metric) in start until end) add(this@ActivityFrames[i])
        }
        // After drain only. Inspect two primitive columns; never materialize the whole
        // recording just to recover long frames that straddle the action boundary.
        fun navigation(vsync: Int, total: Int, down: Long, from: Long, end: Long,
            drag: MutableList<Frame>, action: MutableList<Frame>) {
            for (i in 0 until size) {
                when (NavigationFrameBand.of(value(i, vsync), value(i, total), down, from, end)) {
                    NavigationFrameBand.DRAG -> drag.add(this[i])
                    NavigationFrameBand.ACTION -> action.add(this[i])
                    NavigationFrameBand.OUTSIDE -> Unit
                }
            }
        }
        // Called after drain. Read the same primitive columns in metric_names order;
        // do not allocate a Frame, a metric array, boxed lists or JSON trees per row.
        fun writeRows(output: BufferedWriter) {
            val row = StringBuilder(512)
            var buffer = CharArray(512)
            var previousLabel: String? = null
            var quotedLabel = ""
            for (index in 0 until size) {
                val page = pages[index / 512]
                val slot = index % 512
                val start = slot * width
                val label = checkNotNull(page.labels[slot])
                if (label != previousLabel) {
                    quotedLabel = JSONObject.quote(label)
                    previousLabel = label
                }
                row.setLength(0)
                row.append("""{"type":"frame","index":""").append(index)
                    .append(""","callback_ns":""").append(page.data[start])
                    .append(""","scenario_hint":""").append(quotedLabel)
                    .append(""","framework_drop_count":""").append(page.data[start + 1])
                    .append(""","metrics":[""")
                for (i in ids.indices) {
                    if (i != 0) row.append(',')
                    row.append(page.data[start + 2 + i])
                }
                row.append("]}")
                if (row.length > buffer.size) buffer = CharArray(row.length)
                row.toCharArray(buffer, 0, 0, row.length)
                output.write(buffer, 0, row.length)
                output.newLine()
            }
        }
        fun slowest(vsync: Int, total: Int, inBand: (Long, Long) -> Boolean): Int {
            var largest = 32_000_000L
            var result = -1
            for (i in 0 until size) {
                val duration = value(i, total)
                if (duration > largest && inBand(value(i, vsync), duration)) {
                    largest = duration
                    result = i
                }
            }
            return result
        }

        // Only selected navigation or popup intervals need materialized samples.
        operator fun get(index: Int): Frame {
            val page = pages[index / 512]
            val start = index % 512 * width
            return Frame(page.data[start], checkNotNull(page.labels[index % 512]), page.data[start + 1].toInt(),
                page.data.copyOfRange(start + 2, start + width))
        }
    }
    // One writer (the metrics looper); serialize only after join. Retain the first
    // 16 loss notifications and at most four preceding callbacks for each. A notice
    // belongs to the receiving callback, not to a known missing VSYNC or UI phase.
    private class DropTrace {
        private val recent = Array(5) { LongArray(5) { -1L } }
        private val windows = Array(16) { Array(recent.size) { LongArray(5) } }
        private var next = 0
        private var calls = 0L
        private var notices = 0L

        fun record(entered: Long, acquired: Long, finished: Long, dropped: Int, beforeLock: Long) {
            val row = recent[next]
            row[0] = calls++
            row[1] = entered
            row[2] = acquired - beforeLock
            row[3] = finished - acquired
            row[4] = dropped.toLong()
            next = (next + 1) % recent.size
            if (dropped <= 0) return
            val notice = notices++
            if (notice >= windows.size) return
            val window = windows[notice.toInt()]
            for (i in window.indices) recent[(next + i) % recent.size].copyInto(window[i])
        }

        fun appendTo(meta: JSONObject, retained: Int) {
            if (notices == 0L) return
            val samples = JSONArray()
            for (i in 0 until minOf(notices, windows.size.toLong()).toInt()) {
                val callbacks = JSONArray()
                for (row in windows[i]) {
                    if (row[0] < 0L) continue
                    callbacks.put(JSONObject().put("callback_index", row[0])
                        .put("frame_index", if (row[0] < retained) row[0] else -1L)
                        .put("callback_ns", row[1]).put("lock_wait_ns", row[2])
                        .put("record_ns", row[3]).put("framework_drop_count", row[4]))
                }
                samples.put(callbacks)
            }
            meta.put("framework_drop_notices", notices).put("framework_drop_windows", samples)
        }
    }
    private val frames = ActivityFrames(ids, collectGpu)
    private val dropTrace = DropTrace()
    private val label = AtomicReference("setup")
    private var closed = false
    private var listenerDetached = false
    private val startedNs = System.nanoTime()
    private var endedNs = 0L
    var overflow = 0L; private set
    var droppedReports = 0L; private set
    val frameCount get() = synchronized(lock) { frames.size }
    private val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
        // Android reuses frame: copy every metric before returning from this callback.
        val callbackNs = System.nanoTime()
        val hint = label.get()
        val beforeLock = System.nanoTime()
        val acquired: Long
        synchronized(lock) {
            acquired = System.nanoTime()
            droppedReports += dropped
            if (frames.size < 160_000) frames.append(frame, callbackNs, hint, dropped) else overflow++
        }
        dropTrace.record(callbackNs, acquired, System.nanoTime(), dropped, beforeLock)
    }
    init {
        try { syntheticMain(instrumentation) { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) } }
        catch (failure: Throwable) { thread.quitSafely(); thread.join(5_000); throw failure }
    }
    // Never mix two windows in the activity stream or score one window's vsync twice.
    // Keep the per-dialog lists alive (not their Windows) until the metrics looper is drained.
    private val popupFinalizers = mutableListOf<() -> Unit>()
    inner class PopupFrames {
        private val samples = ArrayList<Frame>()
        private var overflowCount = 0L
        private var droppedCount = 0L
        private val callback = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            val sample = Frame(System.nanoTime(), "popup", dropped, LongArray(ids.size) { frame.getMetric(ids[it]) })
            synchronized(lock) {
                droppedCount += dropped
                if (samples.size < 50_000) samples.add(sample) else overflowCount++
            }
        }
        fun attach(dialog: Window) {
            check(!closed && dialog !== window)
            dialog.addOnFrameMetricsAvailableListener(callback, Handler(thread.looper))
        }
        fun detach(dialog: Window) {
            try { dialog.removeOnFrameMetricsAvailableListener(callback) }
            catch (e: RuntimeException) { if (dialog.decorView.isAttachedToWindow) throw e }
        }
        fun hasPaintFrame(drawNs: Long): Boolean {
            val intended = metrics.keys.indexOf("intended_vsync_timestamp_ns")
            val total = metrics.keys.indexOf("total_duration_ns")
            return synchronized(lock) {
                samples.any { it.values[intended] > 0 && it.values[total] > 0 &&
                    it.values[intended] + it.values[total] >= drawNs }
            }
        }
        fun report(row: JSONObject) {
            val start = row.getLong("start_ns")
            val close = row.getLong("close_ns")
            val end = row.getLong("end_ns")
            val budget = (1e9 / row.getDouble("hz")).roundToLong()
            val intended = metrics.keys.indexOf("intended_vsync_timestamp_ns")
            val total = metrics.keys.indexOf("total_duration_ns")
            fun summary(source: List<Frame>, from: Long, until: Long): JSONObject {
                val slice = source.filter { it.values[intended] >= from && it.values[intended] < until }
                val durations = slice.map { it.values[total] }.filter { it > 0 }.sorted()
                val jank = durations.count { it > budget }
                // Duration-based lost refresh periods, not SurfaceFlinger presentation drops.
                val lost = durations.sumOf { (it - 1L) / budget }
                val result = JSONObject().put("frames", slice.size).put("invalid", slice.size - durations.size)
                    .put("framework_dropped_reports", slice.sumOf { it.dropped.toLong() })
                    .put("lost", lost).put("jank", jank).put("over_50_ms", durations.count { it > 50_000_000L })
                if (durations.isNotEmpty()) result.put("p95_ms", durations[ceil(durations.size * .95).toInt() - 1] / 1e6)
                    .put("max_ms", durations.last() / 1e6).put("jank_ratio", jank.toDouble() / durations.size)
                return result
            }
            fun phase(source: List<Frame>, from: Long, until: Long) = summary(source, from, until)
                .put("start_ns", from).put("end_ns", until)
            fun windowStats(source: List<Frame>) = summary(source, start, end)
                .put("open", phase(source, start, close)).put("close", phase(source, close, end))
            fun update() {
                val dialog = synchronized(lock) {
                    row.put("framework_dropped_reports", droppedCount).put("collector_overflow_count", overflowCount)
                    samples.toList()
                }
                val activity = synchronized(lock) { frames.slice(intended, start, end) }
                row.put("budget_ns", budget).put("lost_kind", "sum_ceil_total_over_budget_minus_one")
                    .put("dialog", windowStats(dialog)).put("activity", windowStats(activity))
                    .put("metric_names", JSONArray(metrics.keys.toList()))
                val raw = JSONArray()
                for (sample in dialog) {
                    val values = JSONArray()
                    for (metric in sample.values) values.put(metric)
                    raw.put(JSONObject().put("callback_ns", sample.callbackNs)
                        .put("framework_drop_count", sample.dropped).put("metrics", values))
                }
                row.put("dialog_frames", raw)
            }
            update()
            // Late reports are attributed by intended vsync, even if delivered in another visit.
            popupFinalizers.add(::update)
        }
    }
    // Private fixture only. Compute after listener drain, including the frame straddling UP.
    // Report whole-window costs, not attribution to any particular composable.
    fun reportNavigation(intervals: org.json.JSONArray, emit: (String) -> Unit, sites: PrivateFrameSites? = null) {
        var reported = 0
        check(closed && !thread.isAlive)
        val vsync = ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            val line = StringBuilder()
            fun log(field: String) { if (line.isNotEmpty()) line.append(' '); line.append(field) }
            val phase = when (row.getString("kind")) {
                "settings_enter", "child_enter" -> 1
                "release", "child_swipe" -> if (row.getBoolean("commit")) 3 else 2
                else -> continue
            }
            val from = row.getLong(if (phase == 1) "start_ns" else "release_ns")
            val end = row.getLong("end_ns")
            val period = (1e9 / row.getDouble("hz")).toLong().coerceAtLeast(1L)
            val down = if (phase == 1) from else row.getLong("drag_ns")
            val drag = ArrayList<Frame>()
            val window = ArrayList<Frame>()
            frames.navigation(vsync, total, down, from, end, drag, window)
            // Sample the true release bands, not fixed spring-duration guesses.
            fun delaySummary(group: Int, samples: List<Frame>) {
                if (sites == null) return
                val delays = sites.Delays(group, i)
                val delay = ids.indexOf(FrameMetrics.UNKNOWN_DELAY_DURATION)
                val draw = ids.indexOf(FrameMetrics.DRAW_DURATION)
                for (frame in samples) delays.add(frame.values[vsync], frame.values[total],
                    frame.values[delay], frame.values[draw])
                delays.report(emit)
            }
            delaySummary(10 + phase, window)
            val costs = window.map { it.values[total] }.sorted()
            val early = window.filter { it.values[vsync] < from + 100_000_000L }
            val moving = window.filter { it.values[vsync] < from + 400_000_000L }
            // A gap needs two actual samples. Leave it absent for a sparse window.
            val gap = moving.zipWithNext { a, b -> b.values[vsync] - a.values[vsync] }.maxOrNull()
            log("nav_phase=$phase nav_index=$i nav_seq=${reported++} nav_missing=${if (costs.isEmpty()) 1 else 0}")
            if (row.has("source")) {
                for (key in listOf("source", "destination", "visit", "early_deltas", "tail_deltas", "lanes", "selected_deltas")) {
                    log("nav_${key}=${row.getInt(key)}")
                }
            }
            if (phase != 1) {
                log("nav_drag_frames=${drag.size}")
                log("nav_drag_slow=${drag.count { it.values[total] > 32_000_000L }}")
                drag.maxOfOrNull { it.values[total] }?.let { log("nav_drag_peak_us=${it / 1000}") }
            }
            if (phase == 3) {
                val finished = row.optLong("motion_end_ns", 0L)
                // Samples that span the completion callback have a separate bin.
                // No synthetic cutoff for cancelled or unobserved motion.
                if (finished <= from || finished > end) log("nav_finish_missing=1") else {
                    log("nav_finish_missing=0 nav_finish_us=${(finished - from) / 1000L}")
                    val bands = window.groupBy {
                        val start = it.values[vsync]
                        when {
                            start >= finished -> "after"
                            it.values[total] > finished - start -> "straddle"
                            else -> "motion"
                        }
                    }
                    for (name in listOf("motion", "straddle", "after")) {
                        val frames = bands[name].orEmpty()
                        delaySummary(when (name) { "motion" -> 21; "straddle" -> 22; else -> 23 }, frames)
                        log("nav_${name}_frames=${frames.size} nav_${name}_slow=${frames.count { it.values[total] > 32_000_000L }}")
                        frames.maxOfOrNull { it.values[total] }?.let { log("nav_${name}_peak_us=${it / 1000L}") }
                    }
                }
            }
            val crossing = window.filter { it.values[vsync] < from }
            log("nav_cross_frames=${crossing.size}")
            log("nav_cross_slow=${crossing.count { it.values[total] > 32_000_000L }}")
            crossing.maxOfOrNull { it.values[total] }?.let { log("nav_cross_peak_us=${it / 1000}") }
            log("nav_travel=${(row.optDouble("travel", 0.0) * 100 + .5).toInt()}")
            log("nav_period_us=${period / 1000}")
            log("nav_frames=${costs.size}")
            log("nav_early=${early.size}")
            log("nav_moving=${moving.size}")
            log("nav_over=${costs.count { it > period }}")
            log("nav_slow=${costs.count { it > 32_000_000L }}")
            if (gap != null) log("nav_gap_us=${gap / 1000}")
            early.maxOfOrNull { it.values[total] }?.let { log("nav_early_us=${it / 1000}") }
            costs.lastOrNull()?.let { log("nav_peak_us=${it / 1000}") }
            costs.getOrNull((costs.size * 95 + 99) / 100 - 1)?.let { log("nav_pninetyfive_us=${it / 1000}") }
            // Report loss at the callback that carries the counter. This cannot
            // establish which specific missing frames belonged to an interval.
            log("nav_drop_notices=${window.sumOf { it.dropped.toLong() }}")
            // Keep the components paired with one actual slow frame, not the
            // independent maxima of unrelated frames. Missing metrics are not zero.
            fun peak(prefix: String, samples: List<Frame>) {
                log("nav_${prefix}_frames=${samples.size}")
                val frame = samples.maxByOrNull { it.values[total] } ?: return
                log("nav_${prefix}_start_us=${(frame.values[vsync] - from).coerceAtLeast(0L) / 1000}")
                log("nav_${prefix}_cross=${if (frame.values[vsync] < from) 1 else 0}")
                for ((field, id) in metrics) {
                    if (id == FrameMetrics.FIRST_DRAW_FRAME || id == FrameMetrics.INTENDED_VSYNC_TIMESTAMP ||
                        id == FrameMetrics.VSYNC_TIMESTAMP) continue
                    val ns = frame.values[ids.indexOf(id)]
                    if (ns >= 0) log("nav_${prefix}_${field.removeSuffix("_ns")}_us=${ns / 1000}")
                }
                log("nav_${prefix}_slow=${samples.count { it.values[total] > 32_000_000L }}")
            }
            peak("onset", early)
            if (row.has("control_lanes")) {
                for (key in listOf("control_lanes", "control_early", "control_tail")) {
                    log("nav_${key}=${row.getInt(key)}")
                }
                // The slowest return can start outside the first 100 ms.
                if (costs.lastOrNull()?.let { it > 100_000_000L } == true) peak("worst", window)
            }
            // Relative-to-action bands, not a claim that the spring finished at 700 ms.
            peak("tail", window.filter { it.values[vsync] - from in 400_000_000L until 700_000_000L })
            peak("post", window.filter { it.values[vsync] - from >= 700_000_000L })
            log("nav_mid_slow=${moving.count { it.values[vsync] >= from + 100_000_000L && it.values[total] > 32_000_000L }}")
            if (phase == 1) log("nav_dispatch_us=${(row.getLong("returned_ns") - from) / 1000}")
            // Do not fragment one interval over dozens of independently droppable records.
            check(line.length <= 3600)
            emit(line.append(" nav_end=").append(i).toString())
            if (sites != null) window.maxByOrNull { it.values[total] }?.let { peak ->
                sites.report(10 + phase, i, peak.values[vsync], peak.values[total], emit)
            }
        }
        emit("reported_nav_windows=$reported")
    }

    // This is an anonymous cost ledger, never an export of the private raw frame buffer.
    // Keep the existing gesture boundaries (including a delayed frame crossing UP).
    fun reportLedger(intervals: JSONArray, ledger: PrivateFrameLedger, sites: PrivateFrameSites, emit: (String) -> Unit) {
        check(closed && !thread.isAlive)
        ledger.prepare(emit)
        for (index in 0 until frames.size) {
            val frame = frames[index]
            fun metric(id: Int) = frame.values[ids.indexOf(id)]
            val t = metric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val cost = metric(FrameMetrics.TOTAL_DURATION)
            var window = -1
            var band = 0
            var offset = 0L
            for (i in 0 until intervals.length()) {
                val row = intervals.getJSONObject(i)
                val start = row.getLong("start_ns")
                val end = row.getLong("end_ns")
                val kind = row.getString("kind")
                if (kind == "release" || kind == "settings_enter") {
                    val up = if (kind == "release") row.getLong("release_ns") else start
                    val down = if (kind == "release") row.getLong("drag_ns") else start
                    val finish = row.optLong("motion_end_ns", 0L)
                    val part = NavigationFrameBand.of(t, cost, down, up, end)
                    if (part == NavigationFrameBand.OUTSIDE) continue
                    offset = t - up
                    band = when {
                        part == NavigationFrameBand.DRAG -> 1
                        t < up -> 2
                        finish > up && t >= finish -> 6
                        finish > up && cost > finish - t -> 5
                        offset < 100_000_000L -> 3
                        else -> 4
                    }
                } else {
                    if (t !in start until end) continue
                    offset = t - start
                }
                window = i
                break
            }
            ledger.frame(index, window, band, offset, cost, t, metric(FrameMetrics.UNKNOWN_DELAY_DURATION),
                metric(FrameMetrics.INPUT_HANDLING_DURATION), metric(FrameMetrics.ANIMATION_DURATION),
                metric(FrameMetrics.LAYOUT_MEASURE_DURATION), metric(FrameMetrics.DRAW_DURATION),
                metric(FrameMetrics.SYNC_DURATION), metric(FrameMetrics.COMMAND_ISSUE_DURATION),
                metric(FrameMetrics.SWAP_BUFFERS_DURATION), frames.gpu(index), frame.dropped, sites, emit)
        }
        ledger.summary(emit)
    }

    // Never export private frame pages, labels, owners or absolute times. These are
    // interval observations (including settling), not touch-to-display latency.
    fun reportChatWindows(intervals: org.json.JSONArray, emit: (String) -> Unit, sites: PrivateFrameSites? = null) {
        var reported = 0
        check(closed && !thread.isAlive)
        val vsync = ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            val line = StringBuilder()
            fun log(field: String) { if (line.isNotEmpty()) line.append(' '); line.append(field) }
            val phase = when (row.getString("kind")) {
                "drawer_enter" -> 1
                "switch_draw" -> 2
                "workflow_live" -> 3
                "long_older" -> 4
                "long_newer" -> 5
                "drawer_exit" -> 6
                else -> continue
            }
            val start = row.getLong("start_ns")
            val end = row.getLong("end_ns")
            val budget = (1e9 / row.getDouble("hz")).toLong().coerceAtLeast(1L)
            log("chat_phase=$phase chat_index=$i chat_seq=${reported++} chat_period_us=${budget / 1000L} chat_window_us=${(end - start) / 1000L}")
            if (phase == 2) {
                val drawn = row.getLong("draw_ns")
                if (drawn in start until end) log("chat_switch_draw_us=${(drawn - start) / 1000L}")
                else log("chat_switch_missing=1")
            }
            if (phase == 4 || phase == 5) {
                val travel = (kotlin.math.abs(row.getDouble("screens")) * 1000.0).toLong()
                log("chat_travel=$travel chat_flicks=${row.getInt("fast_count")} chat_dispatched=${row.getInt("fast_dispatch_count")}")
            }
            if (row.optBoolean("work_owned")) row.optJSONArray("warm_row_work")?.let { warm ->
                log("chat_kept=${warm.getLong(0)} chat_keep_us=${warm.getLong(1) / 1000L} " +
                    "chat_warm_return=${warm.getLong(2)} chat_gap_one=${warm.getLong(3)}")
            }
            if (row.optBoolean("work_owned")) row.optJSONArray("below_row_work")?.let { below ->
                log("chat_continued_below=${below.getLong(0)} chat_detached_cuts=${below.getLong(1)} chat_detached_rows=${below.getLong(2)}")
            }
            if (row.optBoolean("work_owned")) row.optJSONArray("initial_row_bands")?.let { bands ->
                for (area in app.daiyu.android.diagnostics.ScrollTextTiming.RowBand.entries) {
                    val prefix = "chat_band_${area.name.lowercase(java.util.Locale.ROOT)}"
                    val at = area.ordinal * 2
                    log("${prefix}_n=${bands.getLong(at)} ${prefix}_us=${bands.getLong(at + 1) / 1000L}")
                }
            }
            if (row.optBoolean("work_owned")) row.optJSONArray("native_row_work")?.let { costs ->
                for (kind in app.daiyu.android.diagnostics.ScrollTextTiming.Admission.entries) {
                    val prefix = "chat_row_${kind.name.lowercase(java.util.Locale.ROOT)}"
                    val at = kind.ordinal * 4
                    log("${prefix}_n=${costs.getLong(at)} ${prefix}_us=${costs.getLong(at + 1) / 1000L}")
                    log("${prefix}_first_n=${costs.getLong(at + 2)} ${prefix}_first_us=${costs.getLong(at + 3) / 1000L}")
                }
            }
            val delays = if (sites != null && phase in 4..5) sites.Delays(phase, i) else null
            val peak = frames.chatWindow(vsync, total, start, end, budget, delays, ::log)
            delays?.report(emit)
            log("chat_missing=${if (peak == null) 1 else 0}")
            // Inclusive completed work (not mutually exclusive CPU or frame times).
            // Only fixed instrumentation counters; never export the replay row itself.
            if (row.optBoolean("work_owned")) for (group in listOf("completed_text", "completed_draw")) {
                val work = row.getJSONObject(group)
                for (key in work.keys()) {
                    val pair = work.getJSONArray(key)
                    val label = key.lowercase()
                    log("chat_${label}_calls=${pair.getLong(0)} chat_${label}_us=${pair.getLong(1) / 1000L}")
                }
            }
            if (peak == null) {
                emit(line.append(" chat_end=").append(i).toString()); continue
            }
            for ((field, id) in metrics) {
                if (id == FrameMetrics.FIRST_DRAW_FRAME || id == FrameMetrics.INTENDED_VSYNC_TIMESTAMP ||
                    id == FrameMetrics.VSYNC_TIMESTAMP || id == FrameMetrics.TOTAL_DURATION) continue
                val ns = peak.values[ids.indexOf(id)]
                if (ns >= 0) log("chat_peak_${field.removeSuffix("_ns")}_us=${ns / 1000L}")
            }
            check(line.length <= 3600)
            emit(line.append(" chat_end=").append(i).toString())
            sites?.report(phase, i, peak.values[vsync], peak.values[total], emit)
        }
        emit("reported_chat_windows=$reported")
    }

    // Diagnostic only, after the listener drains. Keep all metrics paired with the
    // same worst VSYNC. A component's maximum on another frame is not evidence.
    fun wideFrame(from: Long, until: Long, log: (String) -> Unit): LongRange {
        check(closed && !thread.isAlive)
        val vsync = ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        val rows = frames.slice(vsync, from, until)
        val worst = rows.maxBy { it.values[total] }.values
        val sorted = rows.map { it.values[total] }.sorted()
        val start = worst[vsync]
        log("at_us=${(start - from) / 1000} p95_us=${sorted[(sorted.size * 95 - 1) / 100] / 1000} " +
            metrics.keys.take(total + 1).mapIndexed { i, key -> "${key.removeSuffix("_ns")}_us=${worst[i] / 1000}" }.joinToString(" "))
        return start until (start + worst[total])
    }

    fun editStats(from: Long, until: Long, log: (String) -> Unit) {
        check(closed && !thread.isAlive)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        val durations = frames.slice(ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), from, until)
            .map { it.values[total] }.sorted()
        check(durations.isNotEmpty() && durations.first() >= 0L)
        log("edit_frames=${durations.size}")
        log("edit_lost=$droppedReports")
        log("edit_slow=${durations.count { it > 32_000_000L }}")
        log("edit_max_us=${durations.last() / 1000L}")
    }

    // One short, private diagnostic lap only. Match the regular navigation band
    // (including frames crossing release), never callback labels or return time.
    fun isolationWindows(intervals: JSONArray, emit: (String) -> Unit) {
        check(closed && !thread.isAlive)
        val vsync = ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            val kind = row.getString("kind")
            val start = row.getLong("start_ns")
            val end = row.getLong("end_ns")
            val action = if (kind == "release") row.getLong("release_ns") else start
            val drag = ArrayList<Frame>()
            val sample = if (kind == "release" || kind == "settings_enter") ArrayList<Frame>().also {
                frames.navigation(vsync, total, row.optLong("drag_ns", start), action, end, drag, it)
            } else frames.slice(vsync, start, end)
            val valid = sample.count { it.values[total] >= 0L }
            val stalls = sample.count { it.values[total] >= 1_000_000_000L }
            val dragStalls = drag.count { it.values[total] >= 1_000_000_000L }
            emit("iso_index=$i iso_valid=$valid iso_invalid=${sample.size - valid} iso_stalls=$stalls iso_drag_stalls=$dragStalls " +
                "iso_moves=${row.getLong("moving_draws")} iso_shift=${row.optInt("shifted_downs")} " +
                "iso_outputs=${row.optInt("control_lanes", -1)} iso_early=${row.optInt("control_early", -1)}")
            // Whole gesture + settling work, not attributed exclusively to the
            // release band. Keep navigation counters comparable to chat work.
            check(row.getBoolean("work_owned"))
            val text = row.getJSONObject("completed_text")
            val draw = row.getJSONObject("completed_draw")
            val queue = row.optJSONArray("max_queue_ms")
            val grid = row.getJSONArray("table_rows")
            emit(buildString {
                append("iso_work=$i iso_placements=${grid.getLong(0)} iso_candidates=${grid.getLong(1)} iso_mounted=${grid.getLong(2)}")
                if (queue != null && queue.length() > 0) append(" iso_queue_ms=${(0 until queue.length()).maxOf { queue.getLong(it) }}")
                for (group in listOf(text, draw)) for (key in group.keys()) {
                    val pair = group.getJSONArray(key)
                    val label = key.lowercase(java.util.Locale.ROOT)
                    append(" iso_${label}_n=${pair.getLong(0)} iso_${label}_us=${pair.getLong(1) / 1000L}")
                }
            })
            check(valid > 0 && valid == sample.size)
        }
    }

    fun framesBetween(startNs: Long, endNs: Long): Int {
        check(closed)
        val index = metrics.keys.indexOf("intended_vsync_timestamp_ns")
        return synchronized(lock) { frames.countBetween(index, startNs, endNs) }
    }
    // Read only after drain. Preserve the raw row index, and keep phase overlap
    // separate from the UI portion of the same frame. Callback labels do not bind it.
    fun generatedMotionWork(intervals: JSONArray, work: GeneratedMotionWork): JSONObject {
        check(closed && !thread.isAlive)
        val vsync = ids.indexOf(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = ids.indexOf(FrameMetrics.TOTAL_DURATION)
        fun metric(frame: Frame, id: Int) = frame.values[ids.indexOf(id)]
        val rows = JSONArray()
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            val kind = row.getString("kind")
            val start = row.getLong("start_ns")
            val end = row.getLong("end_ns")
            fun record(band: String, boundary: Long, inBand: (Long, Long) -> Boolean) {
                val index = frames.slowest(vsync, total, inBand)
                if (index < 0) return
                val frame = frames[index]
                val t = frame.values[vsync]
                val range = FrameUiRange.fromMetrics(t, frame.values[total],
                    metric(frame, FrameMetrics.UNKNOWN_DELAY_DURATION), metric(frame, FrameMetrics.INPUT_HANDLING_DURATION),
                    metric(frame, FrameMetrics.ANIMATION_DURATION), metric(frame, FrameMetrics.LAYOUT_MEASURE_DURATION),
                    metric(frame, FrameMetrics.DRAW_DURATION))
                rows.put(JSONObject().put("frame_index", index).put("motion_index", i)
                    .put("band", band).put("starts_before_boundary", t < boundary)
                    .apply { work.append(this, range) })
            }
            when (kind) {
                "release", "child_swipe" -> {
                    if (row.optBoolean("release_evidence_missing")) continue
                    val down = row.getLong("drag_ns")
                    val release = row.getLong("release_ns")
                    record("drag", release) { t, d ->
                        NavigationFrameBand.of(t, d, down, release, end) == NavigationFrameBand.DRAG
                    }
                    record("crosses_release", release) { t, d ->
                        t < release && NavigationFrameBand.of(t, d, down, release, end) == NavigationFrameBand.ACTION
                    }
                    record("after_release", release) { t, _ -> t in release until end }
                }
                "settings_enter", "child_enter" -> record("entry", start) { t, d ->
                    NavigationFrameBand.of(t, d, start, start, end) == NavigationFrameBand.ACTION
                }
                "drawer_enter", "drawer_exit", "switch_draw", "long_older", "long_newer" ->
                    record("window", start) { t, _ -> t in start until end }
            }
        }
        return work.header().put("peaks", rows)
    }

    fun scenario(value: String) { check(!closed); label.set(value) }
    override fun close() {
        if (closed) return
        try {
            if (!listenerDetached) {
                syntheticMain(instrumentation) { window.removeOnFrameMetricsAvailableListener(listener) }
                listenerDetached = true
            }
        } finally {
            thread.quitSafely()
            thread.join(5_000)
        }
        check(!thread.isAlive) { "frame_callback_drain_unconfirmed" }
        endedNs = System.nanoTime()
        closed = true
        popupFinalizers.forEach { it() }
        popupFinalizers.clear()
    }
    fun write(file: File, environment: JSONObject, inputs: List<JSONObject>) {
        check(closed && !thread.isAlive)
        val count = synchronized(lock) { frames.size }
        check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        file.bufferedWriter(Charsets.UTF_8).use { output ->
            fun line(value: JSONObject) { output.write(value.toString()); output.newLine() }
            val meta = JSONObject().put("type", "metadata").put("schema", "daiyu.synthetic.performance.raw.v1")
                .put("synthetic_data", true).put("production_delivery", false).put("business_acceptance", false)
                .put("collection_authenticated", false).put("measurement_kind", "release_instrumented_synthetic")
                .put("clock", "System.nanoTime").put("started_ns", startedNs).put("ended_ns", endedNs)
                .put("frame_count", count).put("framework_dropped_reports", droppedReports)
                .put("collector_overflow_count", overflow).put("metric_unavailable_value", -1)
                .put("scenario_label_kind", "hint_at_callback_delivery").put("environment", environment)
                .put("metric_names", JSONArray(metrics.keys.toList()))
                .put("measurement_scope", "raw_frames_and_instrumented_synthetic_workloads")
                .put("not_measured_by_this_report", JSONArray(listOf("cold_start", "migration_ui_progress", "backend_migration", "stop_first_visible_feedback", "real_provider_streaming", "system_ime_round_trip", "anr_count", "memory_growth")))
            dropTrace.appendTo(meta, count)
            line(meta)
            frames.writeRows(output)
            inputs.forEach(::line)
        }
    }
}

internal fun <T> syntheticMain(instrumentation: Instrumentation, action: () -> T): T {
    val result = AtomicReference<T>()
    val failure = AtomicReference<Throwable?>()
    instrumentation.runOnMainSync { try { result.set(action()) } catch (caught: Throwable) { failure.set(caught) } }
    failure.get()?.let { throw it }
    return result.get()
}
