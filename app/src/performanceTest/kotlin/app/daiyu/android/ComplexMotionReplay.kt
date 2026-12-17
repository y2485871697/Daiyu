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
    private val collector: SyntheticFrameCollector) : AutoCloseable {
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
    override fun close() = observer.close()
    private fun await(label: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!ready()) { check(System.nanoTime() < deadline) { label }; Thread.sleep(16) }
    }
    private fun segment(kind: String, settle: Long, action: () -> Unit) {
        collector.scenario(kind)
        val hz = main { host.window.decorView.display.refreshRate }
        val start = System.nanoTime()
        val before = moves.get()
        action()
        val returned = System.nanoTime()
        Thread.sleep(settle)
        val end = System.nanoTime()
        val row = JSONObject().put("kind", kind).put("start_ns", start).put("end_ns", end)
            .put("returned_ns", returned).put("hz", hz).put("moving_draws", moves.get() - before)
        if (kind == "switch_draw") row.put("draw_ns", drawn.get())
        intervals.put(row)
        android.util.Log.i("DaiyuMotion", row.toString())
    }
    private fun drag(horizontal: Boolean, reverse: Boolean, duration: Long) {
        val view = main { host.window.decorView }
        val start = SystemClock.uptimeMillis()
        var active = false
        fun send(action: Int, fraction: Float) = main {
            check(view.isAttachedToWindow && host.hasWindowFocus() && !host.isFinishing)
            val x = if (horizontal) .055f + .84f * fraction else .47f
            val y = if (horizontal) .57f else if (reverse) .71f - .42f * fraction else .29f + .42f * fraction
            val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, view.width * x, view.height * y, 0)
            e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        try {
            active = send(MotionEvent.ACTION_DOWN, 0f)
            check(active) { "motion_down_not_consumed" }
            do {
                Thread.sleep(9)
                val f = ((SystemClock.uptimeMillis() - start).toFloat() / duration).coerceAtMost(1f)
                send(MotionEvent.ACTION_MOVE, f)
            } while (f < 1f)
            active = false
            send(MotionEvent.ACTION_UP, 1f)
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
        check(moves.get() > 0) { "no_history_displacement" }
        for (i in 0 until intervals.length()) {
            val row = intervals.getJSONObject(i)
            check(collector.framesBetween(row.getLong("start_ns"), row.getLong("end_ns")) > 0) { "motion_no_frames_$i" }
        }
    }
}
