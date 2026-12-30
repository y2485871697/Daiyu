package app.daiyu.android

import android.app.Instrumentation
import android.os.SystemClock
import android.view.MotionEvent
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.domain.Conversation
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Isolated performance APK only. Events stay inside this Activity; no system input injection.
 * Score by intended vsync within explicit intervals, never by callback labels. */
internal class ComplexMotionReplay(private val host: MainActivity, private val driver: Instrumentation,
    private val collector: SyntheticFrameCollector, private val rich: Boolean,
    private val workflow: WorkflowPaintProbe? = null,
    private val expanded: Boolean = false, private val collectFrameWork: Boolean = false) : AutoCloseable {
    private fun <T> main(block: () -> T) = syntheticMain(driver, block)
    private fun method(name: String, vararg types: Class<*>) = MainActivity::class.java
        .getDeclaredMethod(name, *types).apply { isAccessible = true }
    private val enter = method("setRetainedPage", String::class.java)
    private val page = method("getRetainedPage")
    private val open = method("openSidebar")
    private val dismiss = method("dismissSidebar")
    private val drawer = method("getSidebarVisible")
    private val choose = method("selectPaneConversation", String::class.java)
    private val selected = MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
    private val traceField = MainActivity::class.java.getDeclaredField("sidebarSwitchTrace").apply { isAccessible = true }
    private val drawn = AtomicLong()
    private val moves = AtomicLong()
    private var previous: Pair<Int, Int>? = null
    val intervals = JSONArray()
    internal var privateProfile: PrivateVisitStats? = null
        set(value) {
            field = value
            timing?.rowClock = if (value != null) ScrollTextTiming.RowClock() else null
        }
    val popupRows = JSONArray()
    // Main-thread, last drawn chat bounds. Never log touch coordinates or inspect text.
    private var historyTop = Float.NaN
    private var historyBottom = Float.NaN
    private var downZone = 0 // unknown, title, message lane, composer/below
    private var lastDirection = 0 // no vertical stroke, older, newer
    private val observer = ChatGeometryTrace.observe { row ->
        when (row.optString("event")) {
            "sidebar_switch_first_draw" -> drawn.compareAndSet(0L, row.getLong("at_ns"))
            "chat_list_draw" -> if (row.optBoolean("drawing") && !row.isNull("first_offset_px")) {
                if (row.optBoolean("page_active") && row.optBoolean("presentation_active")) {
                    val origin = row.optDouble("list_top_px").toFloat()
                    historyTop = origin + row.optDouble("header_inset_px").toFloat()
                    historyBottom = origin + row.optDouble("list_height_px").toFloat() - row.optDouble("editor_inset_px").toFloat()
                }
                val position = row.optInt("first_index") to row.getInt("first_offset_px")
                if (row.optBoolean("scroll_in_progress") && previous != null && position != previous) moves.incrementAndGet()
                previous = position
            }
        }
    }
    private val distance = AtomicLong()
    private val inertia = AtomicLong()
    private var target = 0f
    private var strokes = 0
    private var laneDowns = 0
    private var shiftedDowns = 0
    private var elapsed = 0L
    private val times = mutableListOf<Long>()
    private val mainQueue = android.os.Handler(android.os.Looper.getMainLooper())
    private val dispatchTimes = mutableListOf<Long>()
    private val queueDelays = mutableListOf<Long>()
    @Volatile private var settingsReady = false
    @Volatile private var settingsReadyNs = 0L
    @Volatile private var readyPage = 0
    @Volatile private var iconEntry: (() -> Unit)? = null
    private var childSource = 0
    private var childTarget = 0
    private var childVisit = 0
    private var childLane = 0
    private var gestureStart = 0L
    private class OutputWindow(val from: Long) {
        val lanes = java.util.concurrent.atomic.AtomicIntegerArray(20)
        val early = java.util.concurrent.atomic.AtomicInteger()
        val tail = java.util.concurrent.atomic.AtomicInteger()
        fun delta(lane: Int) {
            val elapsed = System.nanoTime() - from
            if (elapsed in 0L until 400_000_000L) {
                lanes.incrementAndGet(lane)
                if (elapsed < 100_000_000L) early.incrementAndGet()
            } else if (elapsed in 400_000_000L until 700_000_000L) tail.incrementAndGet()
        }
    }
    @Volatile private var outputWindow: OutputWindow? = null
    private val releases = listOf(.12f, .25f, .40f, .48f, .52f, .65f, .80f, .90f)
    @Volatile private var releaseNs = 0L
    @Volatile private var motionEndNs = 0L
    @Volatile private var released: Triple<Float, Float, Boolean>? = null
    // Keep the original frame stream and deadlines. Measure the same inclusive text,
    // draw and table slices in the default rich cloud run as in the expanded run.
    private val timing = if (rich) ScrollTextTiming() else null
    private val frameWork = if (collectFrameWork) GeneratedMotionWork() else null
    private val textNames = ScrollTextTiming.Part.entries.map { it.name } +
        ScrollTextTiming.MeasurePath.entries.map { it.label } + ScrollTextTiming.InputChange.entries.map { it.label }
    private val drawNames = ScrollDrawTiming.Kind.entries.map { it.name }
    private fun workDelta(names: List<String>, before: LongArray, after: LongArray): JSONObject {
        check(after.size == before.size && after.size == names.size * 2)
        return JSONObject().apply {
            names.forEachIndexed { i, name ->
                val count = after[2 * i] - before[2 * i]
                val ns = after[2 * i + 1] - before[2 * i + 1]
                check(count >= 0 && ns >= 0 && (count > 0 || ns == 0L))
                put(name, JSONArray().put(count).put(ns))
            }
        }
    }
    init {
        if (timing != null) ScrollTextTiming.beginReplay(timing)
        if (frameWork != null) {
            NavigationFrameWork.attach(frameWork)
            checkNotNull(timing).frameWorkTap = frameWork
            // The same native-row counters as the private replay. Generated
            // five-lane diagnostics never install a private profile.
            timing.rowClock = ScrollTextTiming.RowClock()
        }
        if (rich) {
            ChatGeometryTrace.replayNavReady = { readyPage = it }
            ChatGeometryTrace.replayIconEntry = { iconEntry = it }
            ChatGeometryTrace.replaySettingsReady = { ready ->
                if (collectFrameWork && ready && !settingsReady) settingsReadyNs = System.nanoTime()
                settingsReady = ready
            }
            ChatGeometryTrace.replayScroll = { y, fromFinger ->
                distance.addAndGet((y * 1000).toLong())
                if (!fromFinger) inertia.addAndGet((y * 1000).toLong())
            }
            ChatGeometryTrace.replayRelease = { ratio, speed, commit ->
                val token = System.nanoTime()
                releaseNs = token
                ChatGeometryTrace.replayMotionEnd = if (!commit) null else ({
                    if (releaseNs == token && motionEndNs == 0L) motionEndNs = System.nanoTime()
                })
                if (WorkflowReplay.navigationDelta != null) outputWindow = OutputWindow(releaseNs)
                released = Triple(ratio, speed, commit)
            }
        }
    }
    fun frameWorkEvidence(): JSONObject? = frameWork?.let { collector.generatedMotionWork(intervals, it) }

    override fun close() {
        if (frameWork != null) main {
            checkNotNull(timing).frameWorkTap = null
            timing.rowClock = null
            NavigationFrameWork.detach(frameWork)
            frameWork.finish()
        }
        if (timing != null) ScrollTextTiming.endReplay(timing)
        if (rich) {
            WorkflowReplay.navigationDelta = null
            ChatGeometryTrace.replayNavReady = null
            ChatGeometryTrace.replayIconEntry = null
            iconEntry = null
            ChatGeometryTrace.replaySettingsReady = null
            ChatGeometryTrace.replayScroll = null
            ChatGeometryTrace.replayRelease = null
            ChatGeometryTrace.replayMotionEnd = null
        }
        observer.close()
    }
    private fun await(label: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!ready()) {
            if (System.nanoTime() >= deadline) {
                if (label == "motion_focus_not_restored") main {
                    val roots = android.view.inspector.WindowInspector.getGlobalWindowViews()
                    // Failure-only diagnostics. No titles, text, other apps, or focus changes.
                    val other = roots.firstOrNull { it !== host.window.decorView && it.hasWindowFocus() }
                    val params = other?.layoutParams as? android.view.WindowManager.LayoutParams
                    val power = host.getSystemService(android.os.PowerManager::class.java)
                    android.util.Log.i("DaiyuMotion", JSONObject().put("kind", "focus_timeout")
                        .put("interactive", power?.isInteractive == true)
                        .put("resumed", host.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED)
                        .put("attached", host.window.decorView.isAttachedToWindow)
                        .put("focused", host.hasWindowFocus()).put("own_roots", roots.size)
                        .put("other_own_focus", other != null).put("other_type", params?.type ?: -1)
                        .put("workspace", host.replayWorkspacePresented()).put("picker", !host.replayPickersClosed())
                        .put("vertical", lastDirection).put("down_zone", downZone)
                        .put("other_width", other?.width ?: -1).put("other_height", other?.height ?: -1)
                        .put("other_dim", ((params?.flags ?: 0) and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0)
                        .put("other_decor", other != null && other.javaClass == host.window.decorView.javaClass)
                        .toString())
                }
                error(label)
            }
            Thread.sleep(16)
        }
    }
    private fun segment(kind: String, settle: Long, action: () -> Unit) {
        privateProfile?.stage = 11
        collector.scenario(kind)
        val hz = main { host.window.decorView.display.refreshRate }
        val height = main { host.window.decorView.height }.also { check(it > 0) }
        distance.set(0L); inertia.set(0L); released = null; strokes = 0; elapsed = 0L; times.clear(); dispatchTimes.clear(); queueDelays.clear()
        laneDowns = 0; shiftedDowns = 0
        val owned = timing != null && ScrollTextTiming.replay === timing
        val rowClock = timing?.rowClock
        val rowStart = rowClock?.snapshot()
        val bandStart = rowClock?.initialBands()
        val belowStart = rowClock?.belowWindow()
        val warmStart = rowClock?.warmWindow()
        val costStart = timing?.tableClockSnapshot()
        val tableStart = timing?.tableWorkSnapshot()
        val shortStart = timing?.shortGeometrySnapshot()
        val wrapStart = timing?.wrapSnapshot()
        val textStart = timing?.completedWork()
        val drawStart = timing?.draws?.completedWork()
        val motionProbe = if (kind == "long_older" || kind == "long_newer") workflow else null
        motionProbe?.beginFling()
        privateProfile?.stage = when (kind) {
            "drawer_enter", "drawer_exit" -> 2
            "switch_draw" -> 3
            "workflow_live" -> 4
            "long_older" -> 5
            "long_newer" -> 6
            "settings_enter", "child_enter" -> 7
            "release", "child_swipe" -> 8
            else -> 1
        }
        val child = kind == "child_enter" || kind == "child_swipe"
        val control = privateProfile != null && (kind == "settings_enter" || kind == "release")
        val release = kind == "release" || kind == "child_swipe"
        if (release) {
            gestureStart = 0L
            releaseNs = 0L
            motionEndNs = 0L
            ChatGeometryTrace.replayMotionEnd = null
        }
        if (child || control) {
            if (child) await("child_source_not_ready") { readyPage == childSource }
            outputWindow = null
            WorkflowReplay.navigationDelta = { lane -> outputWindow?.delta(lane) }
        }
        val start = System.nanoTime()
        if (kind == "child_enter" || control && kind == "settings_enter") outputWindow = OutputWindow(start)
        val before = moves.get()
        action()
        val returned = System.nanoTime()
        Thread.sleep(settle)
        if (rich && kind == "settings_enter") await("settings_not_ready") { settingsReady }
        if (kind == "release" && released?.third == false) await("cancel_not_settled") { settingsReady }
        if (child || control) {
            WorkflowReplay.navigationDelta = null
            if (child) await("child_destination_not_ready") { readyPage == childTarget }
        }
        val end = System.nanoTime()
        privateProfile?.stage = 12
        val textEnd = timing?.completedWork()
        val drawEnd = timing?.draws?.completedWork()
        val tableEnd = timing?.tableWorkSnapshot()
        val shortEnd = timing?.shortGeometrySnapshot()
        val wrapEnd = timing?.wrapSnapshot()
        val costEnd = timing?.tableClockSnapshot()
        val rowEnd = rowClock?.snapshot()
        val bandEnd = rowClock?.initialBands()
        val belowEnd = rowClock?.belowWindow()
        val warmEnd = rowClock?.warmWindow()
        val flow = motionProbe?.endFling()
        val row = JSONObject().put("kind", kind).put("start_ns", start).put("end_ns", end)
            .put("returned_ns", returned).put("hz", hz).put("moving_draws", moves.get() - before)
        if (kind == "switch_draw" || kind == "resend_draw" || kind == "archive_draw") row.put("draw_ns", drawn.get())
        if (rich && strokes > 0) row.put("dispatch_ms", JSONArray(dispatchTimes))
            .put("max_queue_ms", JSONArray(queueDelays)).put("producer_ms", JSONArray(times))
        if (kind.startsWith("long_")) row.put("screens", distance.get() / (1000.0 * height))
            .put("inertia_screens", inertia.get() / (1000.0 * height)).put("strokes", strokes).put("touch_ms", elapsed).put("stroke_ms", JSONArray(times))
            .put("lane_downs", laneDowns).put("shifted_downs", shiftedDowns)
            .put("fast_count", times.count { it <= 180L })
            .put("fast_dispatch_count", times.indices.count { times[it] <= 180L && dispatchTimes[it] <= 180L })
        if (kind == "release") {
            row.put("touch_ms", elapsed)
            val result = checkNotNull(released) { "back_not_claimed" }
            row.put("target", target).put("travel", result.first).put("speed", result.second)
                .put("commit", result.third).put("chat", main { page.invoke(host) == "chat" })
            check(kotlin.math.abs(result.first - target) < .005f) { "back_release_position_mismatch" }
            check(row.getBoolean("chat") == result.third) { "back_outcome_mismatch" }
        }
        // Keep the original interval/logcat schema and all acceptance data intact.
        // Additional counters live only in the isolated raw frame header. Snapshots
        // straddle the interval and count calls by completion, not clipped slices.
        android.util.Log.i("DaiyuMotion", row.toString())
        if (flow != null) row.put("fling_flow", flow)
        if (timing != null) {
            row.put("work_owned", owned && ScrollTextTiming.replay === timing)
            val wrapBefore = checkNotNull(wrapStart)
            val wrapAfter = checkNotNull(wrapEnd)
            row.put("wrap_detail", JSONArray(List(wrapBefore.size) { i -> wrapAfter[i] - wrapBefore[i] }))
            val costs = JSONObject()
            val from = checkNotNull(costStart)
            val until = checkNotNull(costEnd)
            check(from.size == 6 * ScrollTextTiming.TablePhase.entries.size && until.size == from.size)
            for (phase in ScrollTextTiming.TablePhase.entries) {
                val values = JSONArray()
                repeat(6) { offset ->
                    val index = phase.ordinal * 6 + offset
                    values.put((until[index] - from[index]).also { check(it >= 0L) })
                }
                check(values.getLong(4) <= values.getLong(3) && values.getLong(3) <= values.getLong(0))
                costs.put(phase.name, values)
            }
            row.put("table_clock", costs)
            if (warmStart != null && warmEnd != null) {
                row.put("warm_row_work", JSONArray(List(warmStart.size) { i -> warmEnd[i] - warmStart[i] }))
            }
            if (belowStart != null && belowEnd != null) {
                row.put("below_row_work", JSONArray(List(belowStart.size) { i -> belowEnd[i] - belowStart[i] }))
            }
            if (bandStart != null && bandEnd != null) {
                row.put("initial_row_bands", JSONArray(List(bandStart.size) { i -> bandEnd[i] - bandStart[i] }))
            }
            if (rowStart != null && rowEnd != null) {
                row.put("native_row_work", JSONArray(List(rowStart.size) { i -> rowEnd[i] - rowStart[i] }))
            }
            val tableDelta = JSONArray()
            val decisions = JSONArray()
            for (i in checkNotNull(tableStart).indices) {
                val value = checkNotNull(tableEnd)[i] - tableStart[i]
                check(value >= 0L)
                if (i < 5) tableDelta.put(value) else decisions.put(value)
            }
            // placements, candidate rows, mounted rows, size mismatches, guarded skips.
            row.put("table_rows", tableDelta).put("table_decisions", decisions)
            val shortBefore = checkNotNull(shortStart)
            val shortAfter = checkNotNull(shortEnd)
            row.put("short_geometry", JSONObject()
                .put("hit", (shortAfter[0] - shortBefore[0]).also { check(it >= 0L) })
                .put("miss", (shortAfter[1] - shortBefore[1]).also { check(it >= 0L) }))
            row.put("completed_text", workDelta(textNames, checkNotNull(textStart), checkNotNull(textEnd)))
            row.put("completed_draw", workDelta(drawNames, checkNotNull(drawStart), checkNotNull(drawEnd)))
        }
        if (collectFrameWork && kind == "settings_enter") {
            val ready = settingsReadyNs
            if (ready in start until end) row.put("settings_ready_ns", ready)
        }
        // The generated replay uses the very same gesture observer. Do not
        // substitute the driver's return (which includes queue drain) for release.
        if (release) {
            val observed = gestureStart in start until releaseNs && releaseNs <= returned
            if (control || child) check(observed)
            if (observed) row.put("drag_ns", gestureStart).put("release_ns", releaseNs)
            else row.put("release_evidence_missing", true)
            ChatGeometryTrace.replayMotionEnd = null
            val finished = motionEndNs
            if (observed && finished > releaseNs && finished <= end) row.put("motion_end_ns", finished)
        }
        if (control) {
            val window = checkNotNull(outputWindow)
            row.put("control_lanes", (0 until 20).count { window.lanes.get(it) > 0 })
                .put("control_early", window.early.get()).put("control_tail", window.tail.get())
            outputWindow = null
        }
        if (child) {
            check(main { page.invoke(host) } == when (childTarget) {
                1 -> "settings"; 2, 3 -> "appearance"; 4 -> "providers"; 5 -> "compression-settings"
                else -> error("invalid_destination")
            })
            if (kind == "child_swipe") {
                val result = checkNotNull(released) { "child_not_claimed" }
                check(kotlin.math.abs(result.first - target) < .005f && result.third == (childSource != childTarget))
                row.put("travel", result.first).put("commit", result.third)
            }
            val w = checkNotNull(outputWindow)
            row.put("source", childSource).put("destination", childTarget).put("visit", childVisit)
                .put("early_deltas", w.early.get()).put("tail_deltas", w.tail.get())
                .put("lanes", (0 until 20).count { w.lanes.get(it) > 0 })
                .put("selected_deltas", w.lanes.get(childLane))
            outputWindow = null
        }
        intervals.put(row)
        privateProfile?.stage = 1
    }
    fun editDrag(reverse: Boolean) = drag(false, reverse, 420L, hold = 120L)
    fun editMoves(): Long = moves.get()

    private fun drag(horizontal: Boolean, reverse: Boolean, duration: Long, travel: Float = .84f, hold: Long = 0L) {
        val view = main { host.window.decorView }
        if (rich) await("motion_focus_not_restored") { main {
            check(view.isAttachedToWindow && !host.isFinishing) { "motion_window_closed" }
            host.hasWindowFocus()
        } }
        if (rich && horizontal) await("release_before_settings_ready") {
            if (childSource != 0) readyPage == childSource else settingsReady
        }
        // The instrumentation thread samples input in real time even if the UI is blocked.
        // A single gesture is in flight; drain before the next. Never backdate a sample or
        // count its producer interval as the UI service time.
        val start = SystemClock.uptimeMillis()
        var downReceived = 0L
        var upReceived = 0L
        var delayMax = 0L
        var active = false
        // UI-thread only. Anchor once on DOWN: moving editor bounds must never change
        // the velocity or distance of an in-flight stroke. Leave horizontal input alone.
        var anchor = Float.NaN
        var failure: Throwable? = null
        fun send(action: Int, fraction: Float): Long {
            val whenMs = SystemClock.uptimeMillis()
            val task = Runnable {
                if (failure != null) return@Runnable
                try {
                    check(view.isAttachedToWindow && !host.isFinishing) { "motion_window_closed" }
                    check(host.hasWindowFocus()) { "motion_no_focus_$action" }
                    val received = SystemClock.uptimeMillis()
                    delayMax = maxOf(delayMax, received - whenMs)
                    if (action == MotionEvent.ACTION_DOWN) downReceived = received
                    if (action == MotionEvent.ACTION_UP) upReceived = received
                    val x = if (horizontal) .055f + travel * fraction else .47f
                    if (action == MotionEvent.ACTION_DOWN && rich && !horizontal) {
                        lastDirection = if (reverse) 2 else 1
                        val height = view.height.toFloat()
                        val margin = android.view.ViewConfiguration.get(view.context).scaledTouchSlop.coerceAtLeast(1)
                        val top = maxOf(0f, historyTop) + margin
                        val bottom = minOf(height, historyBottom) - margin
                        check(top.isFinite() && bottom.isFinite() && top < bottom) { "motion_history_bounds_missing" }
                        val requested = if (reverse) .775f else .205f
                        anchor = requested.coerceIn(top / height, bottom / height)
                        val end = anchor + if (reverse) -.57f else .57f
                        check(end >= 0f && end < 1f) { "motion_history_travel_outside_window" }
                        downZone = when {
                            height * anchor < historyTop -> 1
                            height * anchor < historyBottom -> 2
                            else -> 3
                        }
                        check(downZone == 2) { "motion_down_outside_history" }
                        laneDowns++
                        if (anchor != requested) shiftedDowns++
                    }
                    val y = when {
                        horizontal -> .57f
                        rich && reverse -> anchor - .57f * fraction
                        rich -> anchor + .57f * fraction
                        reverse -> .71f - .42f * fraction
                        else -> .29f + .42f * fraction
                    }
                    val e = MotionEvent.obtain(start, whenMs, action, view.width * x, view.height * y, 0)
                    e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    val consumed = try { host.dispatchTouchEvent(e) } finally { e.recycle() }
                    if (action == MotionEvent.ACTION_DOWN) {
                        check(consumed) { "motion_down_not_consumed" }
                        active = true
                    }
                    if (action == MotionEvent.ACTION_UP) active = false
                } catch (t: Throwable) { failure = t }
            }
            if (rich) check(mainQueue.post(task)) else main { task.run(); failure?.let { throw it } }
            return whenMs
        }
        try {
            if (horizontal) gestureStart = System.nanoTime()
            val down = send(MotionEvent.ACTION_DOWN, 0f)
            var steps = 0
            do {
                Thread.sleep(9)
                val f = ((SystemClock.uptimeMillis() - down).toFloat() / duration)
                    .coerceAtMost(if (rich) minOf(1f, ++steps / (if (horizontal) 4f else 3f)) else 1f)
                send(MotionEvent.ACTION_MOVE, f)
            } while (f < 1f)
            if (hold > 0L) { Thread.sleep(hold); send(MotionEvent.ACTION_MOVE, 1f) }
            val up = send(MotionEvent.ACTION_UP, 1f)
            main {
                failure?.let { throw it }
                check(upReceived >= downReceived && downReceived > 0L && !active) { "motion_not_drained" }
                dispatchTimes.add(upReceived - downReceived)
                queueDelays.add(delayMax)
            }
            strokes++
            times.add(up - down)
            elapsed += times.last()
        } finally {
            main {
                if (active && host.hasWindowFocus() && view.isAttachedToWindow && !host.isFinishing) {
                    val cancel = MotionEvent.obtain(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    try { host.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                }
            }
        }
    }
    fun resendFocused(c: Conversation) = host.hasWindowFocus() && host.window.decorView.isShown &&
        page.invoke(host) == "chat" && drawer.invoke(host) == false && (selected.get(host) as? Conversation)?.id == c.id

    fun switchPane(c: Conversation, round: Int, resend: Boolean, archive: Boolean = false) {
        check(main { page.invoke(host) == "chat" })
        segment("drawer_enter", 550) { main { open.invoke(host) } }
        check(main { drawer.invoke(host) == true }) { "drawer_not_open" }
        segment(if (resend) "resend_draw" else if (archive) "archive_draw" else "switch_draw", 360) {
            val requested = System.nanoTime()
            val raw = AtomicLong()
            val afterClose = java.util.concurrent.atomic.AtomicBoolean()
            val trace = main {
                drawn.set(0L)
                historyTop = Float.NaN; historyBottom = Float.NaN
                val previousTrace = traceField.get(host)
                choose.invoke(host, c.id.value)
                (traceField.get(host) as? app.daiyu.android.diagnostics.SidebarSwitchTrace)
                    ?.takeIf { rich && it !== previousTrace }?.also { current ->
                        current.replayDraw = { at, closed -> afterClose.set(closed); raw.set(at) }
                    }
            }
            try {
                await("switch_draw_missing") { drawn.get() != 0L && main { (selected.get(host) as? Conversation)?.id == c.id } }
            } catch (failure: IllegalStateException) {
                if (rich) main {
                    val runtime = Runtime.getRuntime()
                    val stamp = raw.get()
                    android.util.Log.i("DaiyuMotion", JSONObject().put("kind", "switch_timeout")
                        .put("round", round + 1).put("probe_bound", trace != null)
                        .put("same_trace", trace != null && traceField.get(host) === trace)
                        .put("selected", (selected.get(host) as? Conversation)?.id == c.id)
                        .put("raw_draw_ms", if (stamp > 0) (stamp - requested) / 1_000_000 else -1L)
                        .put("closed_before_draw", afterClose.get()).put("event_seen", drawn.get() != 0L)
                        .put("used", runtime.totalMemory() - runtime.freeMemory()).toString())
                }
                throw failure
            } finally {
                if (trace != null && raw.get() == 0L) main { trace.replayDraw = null }
            }
        }
        if (main { drawer.invoke(host) == true }) segment("drawer_exit", 550) { main { dismiss.invoke(host) } }
        check(main { drawer.invoke(host) == false })
    }
    // Add separate visits without replacing the original travel/velocity controls.
    private fun childChain(round: Int, lane: Int) {
        childVisit = round
        childLane = lane
        fun forward(source: Int, destination: Int, open: () -> Unit) {
            childSource = source; childTarget = destination
            segment("child_enter", 760L) { main { check(readyPage == source); readyPage = 0; open() } }
        }
        fun swipe(source: Int, destination: Int) {
            childSource = source; childTarget = destination
            target = if (source == destination) .40f else .65f
            segment("child_swipe", 800L) { drag(true, false, 340L, target, 150L) }
        }
        try {
            forward(1, 2) { enter.invoke(host, "appearance") }
            forward(2, 3) { checkNotNull(iconEntry).invoke() }
            swipe(3, 3); swipe(3, 2); swipe(2, 2); swipe(2, 1)
            forward(1, 4) { method("modelSettings").invoke(host) }
            swipe(4, 4); swipe(4, 1)
            forward(1, 5) { method("openCompressionSettings").invoke(host) }
            swipe(5, 5); swipe(5, 1)
        } finally {
            WorkflowReplay.navigationDelta = null; outputWindow = null; childSource = 0
        }
    }
    // Diagnostic only: constant stroke count, not a distance-based retry. The
    // normal cycle still enforces its own distance, velocity and paint gates.
    fun isolationCycle(c: Conversation, measure: (Int, () -> Unit) -> Unit) {
        check(rich && !expanded && workflow == null && privateProfile != null)
        measure(1) { switchPane(c, 0, resend = false) }
        await("isolation_focus") { main { resendFocused(c) } }
        repeat(2) { lap ->
            repeat(2) { direction ->
                measure(2 + 5 * lap + direction) {
                    segment(if (direction == 0) "long_older" else "long_newer", 850) {
                        repeat(4) {
                            drag(false, direction == 1, 85L)
                            Thread.sleep(220)
                        }
                    }
                }
                val row = intervals.getJSONObject(intervals.length() - 1)
                check(row.getInt("strokes") == 4 && row.getInt("lane_downs") == 4)
            }
            measure(4 + 5 * lap) {
                segment("settings_enter", 900) { main { settingsReady = false; enter.invoke(host, "settings") } }
            }
            check(main { page.invoke(host) == "settings" })
            measure(5 + 5 * lap) {
                target = .40f
                segment("release", 950) { drag(true, false, 340L, target, 150L) }
            }
            check(main { page.invoke(host) == "settings" })
            measure(6 + 5 * lap) {
                target = .65f
                segment("release", 950) { drag(true, false, 340L, target, 150L) }
            }
            check(main { resendFocused(c) })
        }
    }

    fun cycle(c: Conversation, round: Int, lane: Int) {
        switchPane(c, round, resend = false)
        if (expanded) {
            for (assistant in listOf(true, false)) {
                privateProfile?.stage = if (assistant) 9 else 10
                val popup = PopupReplay(host, driver, collector, assistant)
                popupRows.put(popup.run(round, lane, ::await) {
                    !host.isFinishing && page.invoke(host) == "chat" && drawer.invoke(host) == false &&
                        (selected.get(host) as? Conversation)?.id == c.id
                })
                privateProfile?.stage = 1
            }
        }
        if (rich) {
            if (workflow != null) {
                val probe = workflow
                segment("workflow_live", 0L) {
                    main {
                        // This interval has its own paint evidence and no slow-frame work peak.
                        // Use existing UI calls as boundaries; do not add a gesture/clock fence.
                        frameWork?.pauseWorkflow()
                        try {
                            probe.begin(c, round, lane) {
                                host.hasWindowFocus() && host.window.decorView.isShown && page.invoke(host) == "chat" &&
                                    drawer.invoke(host) == false && (selected.get(host) as? Conversation)?.id == c.id
                            }
                        } catch (failure: Throwable) {
                            frameWork?.resumeWorkflow()
                            throw failure
                        }
                    }
                    // Hands off during this separate sample. No extension of switch, focus or gesture deadlines.
                    try { Thread.sleep(15_000L) } finally { main {
                        try { probe.finish() } finally { frameWork?.resumeWorkflow() }
                    } }
                }
            }
            // Do not turn a slow drag into a fast sample. Repeat short flicks, not scrollTo.
            val h = main { host.window.decorView.height }
            repeat(2) { direction ->
                segment(if (direction == 0) "long_older" else "long_newer", 850) {
                    do {
                        drag(false, direction == 1, 85L)
                        Thread.sleep(220)
                    } while (strokes < 4 || (strokes < 16 && (kotlin.math.abs(distance.get()) < 6_000L * h || times.count { it <= 180L } < 2)))
                }
            }
            segment("settings_enter", 900) { main { settingsReady = false; enter.invoke(host, "settings") } }
            check(main { page.invoke(host) == "settings" })
            if (privateProfile != null && round in listOf(0, 4, 8)) childChain(round, lane)
            val offsets = listOf(round % 8, (round + 4) % 8)
            for (index in offsets) {
                if (main { page.invoke(host) == "chat" }) segment("settings_enter", 900) { main { settingsReady = false; enter.invoke(host, "settings") } }
                target = releases[index]
                segment("release", 950) { drag(true, false, 340L, target, 150L) }
            }
            // Also release with velocity before halfway. Preserve cancellation and completion as separate outcomes.
            if (main { page.invoke(host) == "chat" }) segment("settings_enter", 900) { main { settingsReady = false; enter.invoke(host, "settings") } }
            target = .32f
            segment("release", 950) { drag(true, false, 115L, target) }
            if (main { page.invoke(host) == "settings" }) {
                target = .85f
                segment("release", 950) { drag(true, false, 360L, target, 150L) }
            }
            check(main { page.invoke(host) == "chat" }) { "back_not_completed" }
            return
        }
        repeat(4) { pass ->
            val fast = pass == 1 || pass == 3
            segment(if (fast) "history_fling" else "history_drag", if (fast) 800 else 400) {
                drag(false, pass >= 2, if (fast) 180 else 510)
            }
        }
        segment("settings_enter", 850) { main { enter.invoke(host, "settings") } }
        check(main { page.invoke(host) == "settings" })
        segment("back_slide", 450) {
            drag(true, false, if (round % 2 == 0) 400 else 210)
            await("swipe_return_missing") { main { page.invoke(host) == "chat" } }
        }
    }
    fun verify() {
        if (expanded) {
            val visits = (0 until intervals.length()).count { intervals.getJSONObject(it).getString("kind") == "switch_draw" }
            check(visits > 0 && popupRows.length() == 2 * visits) { "popup_coverage" }
            if (timing != null) for (i in 0 until intervals.length()) {
                val row = intervals.getJSONObject(i)
                check(row.getBoolean("work_owned")) { "replay_work_unowned_$i" }
                if (row.getString("kind") == "switch_draw") {
                    check(row.getJSONObject("completed_text").getJSONArray("MEASURE").getLong(0) > 0L ||
                        drawNames.any { row.getJSONObject("completed_draw").getJSONArray(it).getLong(0) > 0L }) {
                        "replay_switch_work_missing_$i"
                    }
                }
            }
            for (i in 0 until popupRows.length()) {
                val row = popupRows.getJSONObject(i)
                val kind = if (i % 2 == 0) "assistant_picker" else "model_picker"
                check(row.getString("kind") == kind && row.getInt("visit") == i / 2) { "popup_visit_mismatch_$i" }
                check(row.getInt("open_motion_draws") > 0 && row.getInt("exit_motion_draws") > 0) { "popup_no_motion_$i" }
                check(row.getLong("collector_overflow_count") == 0L && row.getLong("framework_dropped_reports") == 0L) {
                    "popup_incomplete_metrics_$i"
                }
                val dialog = row.getJSONObject("dialog")
                check(dialog.getInt("invalid") == 0 && dialog.getJSONObject("open").getInt("frames") > 0 &&
                    dialog.getJSONObject("close").getInt("frames") > 0) { "popup_no_frames_$i" }
            }
        }
        if (rich) {
            val rows = List(intervals.length()) { intervals.getJSONObject(it) }
            if (privateProfile != null) {
                val children = rows.filter { it.has("source") }
                check(children.size == 36 && children.all { it.getInt("lanes") > 0 }) { "child_output_coverage" }
            }
            val ends = rows.filter { it.getString("kind") == "release" }
            check(releases.all { ratio -> ends.any { kotlin.math.abs(it.getDouble("travel") - ratio) < .005 } }) { "missing_release_position" }
            check(ends.any { it.getBoolean("commit") } && ends.any { !it.getBoolean("commit") }) { "release_coverage" }
            for (key in listOf("long_older", "long_newer")) {
                val legs = rows.filter { it.getString("kind") == key }
                val sign = if (key == "long_older") 1 else -1
                check(legs.isNotEmpty() && legs.all { sign * it.getDouble("screens") >= 3.0 }) { "distance_missing_$key" }
                check(legs.all { it.getInt("lane_downs") == it.getInt("strokes") &&
                    it.getInt("shifted_downs") in 0..it.getInt("strokes") }) { "history_origin_missing_$key" }
                check(legs.all { it.getInt("fast_count") >= 2 }) { "fast_flick_missing_$key" }
            }
        }
        check(moves.get() > 0) { "no_history_displacement" }
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            check(collector.framesBetween(row.getLong("start_ns"), row.getLong("end_ns")) > 0) { "motion_no_frames_$i" }
        }
    }
}
