package app.daiyu.android

import android.app.Instrumentation
import android.os.SystemClock
import android.view.MotionEvent
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.Conversation
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Isolated performance APK only. Events stay inside this Activity; no system input injection.
 * Score by intended vsync within explicit intervals, never by callback labels. */
internal class ComplexMotionReplay(private val host: MainActivity, private val driver: Instrumentation,
    private val collector: SyntheticFrameCollector, private val rich: Boolean) : AutoCloseable {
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
    private val drawn = AtomicLong()
    private val moves = AtomicLong()
    private var previous: Pair<Int, Int>? = null
    val intervals = JSONArray()
    private val observer = ChatGeometryTrace.observe { row ->
        when (row.optString("event")) {
            "sidebar_switch_first_draw" -> drawn.compareAndSet(0L, row.getLong("at_ns"))
            "chat_list_draw" -> if (row.optBoolean("drawing") && !row.isNull("first_offset_px")) {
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
    private var elapsed = 0L
    private val times = mutableListOf<Long>()
    private val releases = listOf(.12f, .25f, .40f, .48f, .52f, .65f, .80f, .90f)
    @Volatile private var released: Triple<Float, Float, Boolean>? = null
    init {
        if (rich) {
            ChatGeometryTrace.replayScroll = { y, fromFinger ->
                distance.addAndGet((y * 1000).toLong())
                if (!fromFinger) inertia.addAndGet((y * 1000).toLong())
            }
            ChatGeometryTrace.replayRelease = { ratio, speed, commit -> released = Triple(ratio, speed, commit) }
        }
    }
    override fun close() {
        if (rich) {
            ChatGeometryTrace.replayScroll = null
            ChatGeometryTrace.replayRelease = null
        }
        observer.close()
    }
    private fun await(label: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!ready()) { check(System.nanoTime() < deadline) { label }; Thread.sleep(16) }
    }
    private fun segment(kind: String, settle: Long, action: () -> Unit) {
        collector.scenario(kind)
        val hz = main { host.window.decorView.display.refreshRate }
        val height = main { host.window.decorView.height }.also { check(it > 0) }
        distance.set(0L); inertia.set(0L); released = null; strokes = 0; elapsed = 0L; times.clear()
        val start = System.nanoTime()
        val before = moves.get()
        action()
        val returned = System.nanoTime()
        Thread.sleep(settle)
        val end = System.nanoTime()
        val row = JSONObject().put("kind", kind).put("start_ns", start).put("end_ns", end)
            .put("returned_ns", returned).put("hz", hz).put("moving_draws", moves.get() - before)
        if (kind == "switch_draw") row.put("draw_ns", drawn.get())
        if (kind.startsWith("long_")) row.put("screens", distance.get() / (1000.0 * height))
            .put("inertia_screens", inertia.get() / (1000.0 * height)).put("strokes", strokes).put("touch_ms", elapsed).put("stroke_ms", JSONArray(times))
            .put("fast_count", times.count { it <= 180L })
        if (kind == "release") {
            row.put("touch_ms", elapsed)
            val result = checkNotNull(released) { "back_not_claimed" }
            row.put("target", target).put("travel", result.first).put("speed", result.second)
                .put("commit", result.third).put("chat", main { page.invoke(host) == "chat" })
            check(kotlin.math.abs(result.first - target) < .005f) { "back_release_position_mismatch" }
            check(row.getBoolean("chat") == result.third) { "back_outcome_mismatch" }
        }
        intervals.put(row)
        android.util.Log.i("DaiyuMotion", row.toString())
    }
    private fun drag(horizontal: Boolean, reverse: Boolean, duration: Long, travel: Float = .84f, hold: Long = 0L) {
        val view = main { host.window.decorView }
        if (rich) await("motion_focus_not_restored") { main {
            check(view.isAttachedToWindow && !host.isFinishing) { "motion_window_closed" }
            host.hasWindowFocus()
        } }
        var start = 0L
        var up = 0L
        var active = false
        fun send(action: Int, fraction: Float) = main {
            check(view.isAttachedToWindow) { "motion_detached" }
            check(!host.isFinishing) { "motion_finishing" }
            check(host.hasWindowFocus()) { "motion_no_focus_$action" }
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) start = now
            if (action == MotionEvent.ACTION_UP) up = now
            val x = if (horizontal) .055f + travel * fraction else .47f
            val y = if (horizontal) .57f else if (rich) { if (reverse) .775f - .57f * fraction else .205f + .57f * fraction } else if (reverse) .71f - .42f * fraction else .29f + .42f * fraction
            val e = MotionEvent.obtain(start, now, action, view.width * x, view.height * y, 0)
            e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        try {
            active = send(MotionEvent.ACTION_DOWN, 0f)
            check(active) { "motion_down_not_consumed" }
            var steps = 0
            do {
                Thread.sleep(9)
                val f = ((SystemClock.uptimeMillis() - start).toFloat() / duration).coerceAtMost(if (rich) minOf(1f, ++steps / (if (horizontal) 4f else 3f)) else 1f)
                send(MotionEvent.ACTION_MOVE, f)
            } while (f < 1f)
            if (hold > 0L) {
                // Some velocity trackers ignore ACTION_UP. Supply a stationary sample after the pause.
                Thread.sleep(hold)
                send(MotionEvent.ACTION_MOVE, 1f)
            }
            active = false
            send(MotionEvent.ACTION_UP, 1f)
            strokes++
            times.add(up - start)
            elapsed += times.last()
        } finally { if (active && main { host.hasWindowFocus() }) send(MotionEvent.ACTION_CANCEL, 0f) }
    }
    fun cycle(c: Conversation, round: Int) {
        check(main { page.invoke(host) == "chat" })
        segment("drawer_enter", 550) { main { open.invoke(host) } }
        check(main { drawer.invoke(host) == true }) { "drawer_not_open" }
        segment("switch_draw", 360) {
            main { drawn.set(0L); choose.invoke(host, c.id.value) }
            await("switch_draw_missing") { drawn.get() != 0L && main { (selected.get(host) as? Conversation)?.id == c.id } }
        }
        if (main { drawer.invoke(host) == true }) segment("drawer_exit", 550) { main { dismiss.invoke(host) } }
        check(main { drawer.invoke(host) == false })
        if (rich) {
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
            segment("settings_enter", 900) { main { enter.invoke(host, "settings") } }
            check(main { page.invoke(host) == "settings" })
            val offsets = listOf(round % 8, (round + 4) % 8)
            for (index in offsets) {
                if (main { page.invoke(host) == "chat" }) segment("settings_enter", 900) { main { enter.invoke(host, "settings") } }
                target = releases[index]
                segment("release", 950) { drag(true, false, 340L, target, 150L) }
            }
            // Also release with velocity before halfway. Preserve cancellation and completion as separate outcomes.
            if (main { page.invoke(host) == "chat" }) segment("settings_enter", 900) { main { enter.invoke(host, "settings") } }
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
        if (rich) {
            val rows = List(intervals.length()) { intervals.getJSONObject(it) }
            val ends = rows.filter { it.getString("kind") == "release" }
            check(releases.all { ratio -> ends.any { kotlin.math.abs(it.getDouble("travel") - ratio) < .005 } }) { "missing_release_position" }
            check(ends.any { it.getBoolean("commit") } && ends.any { !it.getBoolean("commit") }) { "release_coverage" }
            for (key in listOf("long_older", "long_newer")) {
                val legs = rows.filter { it.getString("kind") == key }
                val sign = if (key == "long_older") 1 else -1
                check(legs.isNotEmpty() && legs.all { sign * it.getDouble("screens") >= 3.0 }) { "distance_missing_$key" }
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
