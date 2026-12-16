package app.daiyu.android

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Real Activity and frame clock, isolated synthetic histories. No Compose test scheduler. */
@Suppress("DEPRECATION")
@OptIn(ExperimentalComposeUiApi::class)
class SidebarSwitchReplayTest : InstrumentationTestCase() {
    fun testShortHistory() = replay(false)
    fun testDeferredHistory() = replay(true)

    private fun seed(db: ConversationDatabase, side: Int, deferred: Boolean): Conversation {
        val c = db.create("default")
        // Both cohorts have the same short last exchange. Only the previous turn is
        // over the speculative neighbour budget. No model, network or tool execution.
        val count = if (deferred) 25 else 1
        repeat(count) { index ->
            val age = count - index - 1
            val key = "fixture-$side-$age"
            val user = Message(MessageId("q-$key"), c.id, RunId(key), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "合成问题 $side / $age")), RunStatus.COMPLETED)
            val tools = if (age != 1) emptyList() else List(4) { n ->
                MessageBlock.Tool(ToolInvocation(ToolCallId("item-$key-$n"), "unknown_tool", "{}"),
                    "{\"ok\":true,\"data\":\"" + "x".repeat(70_000 + n) + "\"}")
            }
            val answer = user.copy(id = MessageId("a-$key"), role = Message.ASSISTANT_ROLE,
                blocks = tools + MessageBlock.Text("a", "**合成回复** $side / $age。"), status = RunStatus.RUNNING)
            db.send(user, answer)
            db.save(answer.copy(status = RunStatus.COMPLETED))
        }
        db.rename(c.id, "回放 $side")
        return c
    }

    // Resolve the current focused Compose window each time, not a cached coordinate.
    private data class Hit(val view: View, val x: Float, val y: Float, val selected: Boolean?)

    private var discovery = "unobserved"

    private fun hit(host: MainActivity, id: String): Hit? {
        val results = mutableListOf<Hit>()
        var roots = 0
        var rows = 0
        val decor = host.window.decorView
        fun visit(view: View) {
            if (view is ViewRootForTest && view.isShown && view.isAttachedToWindow) {
                roots++
                for (node in view.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)) {
                    val tag = node.config.getOrNull(SemanticsProperties.TestTag) ?: continue
                    if (tag.startsWith("drawer-conversation:")) rows++
                    if (tag != "drawer-conversation:$id" || !node.layoutInfo.isPlaced ||
                        !node.layoutInfo.coordinates.isAttached) continue
                    val r = node.boundsInRoot
                    if (r.width > 0f && r.height > 0f && r.center.x >= 0f && r.center.x < view.width &&
                        r.center.y >= 0f && r.center.y < view.height) results += Hit(view, r.center.x, r.center.y,
                            node.config.getOrNull(SemanticsProperties.Selected))
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(decor)
        discovery = "focus=${decor.hasWindowFocus()} roots=$roots rows=$rows matches=${results.size} " +
            "selected=${results.singleOrNull()?.selected}"
        return results.singleOrNull()?.takeIf { it.view.hasWindowFocus() }
    }

    private fun tap(host: MainActivity, id: String) {
        lateinit var point: Hit
        var down = 0L
        fun send(action: Int) {
            check(point.view.isAttachedToWindow && point.view.hasWindowFocus())
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(point.view.dispatchTouchEvent(event)) { "touch rejected: $action" } }
            finally { event.recycle() }
        }
        awaitControl("unselected drawer row") {
            val current = hit(host, id) ?: return@awaitControl false
            check(current.selected == false) { "not a distinct destination" }
            point = current
            down = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN)
            true
        }
        Thread.sleep(32)
        controlMain { send(MotionEvent.ACTION_UP) }
    }

    private class Visit(val owner: String, ordinal: Int) {
        val row = JSONObject().put("ordinal", ordinal).put("warmup", ordinal < 2)
        val done = CountDownLatch(1)
        fun mark(key: String, time: Long = System.nanoTime()) {
            if (!row.has(key)) row.put(key, time)
        }
        fun observe(event: JSONObject) {
            val ns = event.getLong("at_ns")
            when (event.optString("event")) {
                "sidebar_input" -> if (event.optString("surface") == "selection") {
                    when (event.optString("phase")) {
                        "row_click" -> mark("click", ns)
                        "accepted" -> mark("accepted", ns)
                        "published" -> mark("published", ns)
                        "not_published" -> { mark("not_published", ns); done.countDown() }
                        "first_draw" -> {
                            mark("first_draw", ns)
                            row.put("open", event.getBoolean("drawer_open"))
                            done.countDown()
                        }
                    }
                }
                "sidebar_switch_history" -> if (row.has("accepted")) {
                    val token = event.getLong("switch")
                    if (event.optString("stage") == "recent") {
                        mark("recent", ns)
                        row.put("switch", token).put("rows", event.getInt("source_rows"))
                            .put("deferred", event.getInt("deferred_rows"))
                    } else if (token == row.optLong("switch", -1L)) {
                        when (event.optString("stage")) {
                            "index" -> mark("index", ns)
                            "expanded" -> mark("expanded", ns)
                        }
                    }
                }
                "sidebar_switch_draw" -> if (event.getLong("switch") == row.optLong("switch", -1L))
                    mark("list_draw", ns)
            }
        }
    }

    private fun measure(host: MainActivity, fixture: RunControlFixture, pair: List<Conversation>, deferred: Boolean) {
        val output = File(checkNotNull(host.getExternalFilesDir(null)), "visual-diagnostics/sidebar-switch/$name")
        check(output.mkdirs() || output.isDirectory)
        val visits = JSONArray()
        val frames = mutableListOf<LongArray>()
        val worker = HandlerThread("sidebar-replay-metrics").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, m, drops ->
            // Copy scalars in the callback. Frame delivery time is NOT the time of the frame.
            if (frames.size < 16384) frames += longArrayOf(m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                m.getMetric(FrameMetrics.TOTAL_DURATION), m.getMetric(FrameMetrics.FIRST_DRAW_FRAME), drops.toLong(),
                m.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION), m.getMetric(FrameMetrics.ANIMATION_DURATION),
                m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION), m.getMetric(FrameMetrics.DRAW_DURATION),
                if (Build.VERSION.SDK_INT >= 31) m.getMetric(FrameMetrics.GPU_DURATION) else -1L)
        }
        val selectionJob = MainActivity::class.java.getDeclaredField("paneSelectionJob").apply { isAccessible = true }
        var target: Visit? = null // Main thread only. No conversation identifiers written to disk.
        val previous = ChatPageHostProbe.observer
        val lease = ChatGeometryTrace.observe { target?.observe(it) }
        val before = ChatGeometryTrace.droppedRows()
        var attached = false
        try {
            controlMain {
                check(previous == null)
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer(
                    allowReady = { owner -> target?.takeIf { it.owner == owner }?.mark("ready"); true },
                    onPlaced = { owner, size -> if (size.width > 0 && size.height > 0)
                        target?.takeIf { it.owner == owner }?.mark("placed") },
                    onDraw = { owner, _, _ -> target?.takeIf { it.owner == owner }?.mark("owner_draw") })
                host.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper))
                attached = true
            }
            // Setup only. Avoid depending on an icon's description or a global window scan.
            awaitControl("restored initial selection") {
                selectionJob.get(host) == null && host.hasWindowFocus() &&
                    fixture.controller.preferences.getString("selected", null) == pair.first().id.value
            }
            controlMain {
                MainActivity::class.java.getDeclaredMethod("openSidebar").apply { isAccessible = true }.invoke(host)
            }
            awaitControl("both rows visible, first restored") {
                hit(host, pair[0].id.value)?.selected == true && hit(host, pair[1].id.value)?.selected == false
            }
            Thread.sleep(500) // drawer entrance, outside all measured intervals
            repeat(32) { ordinal ->
                val visit = Visit(pair[1 - ordinal % 2].id.value, ordinal)
                visits.put(visit.row)
                controlMain { target = visit }
                tap(host, visit.owner)
                check(visit.done.await(14, TimeUnit.SECONDS)) { "missing endpoint at $ordinal" }
                awaitControl("selection drained, correct page and sidebar at $ordinal") {
                    selectionJob.get(host) == null && visit.row.has("owner_draw") &&
                        fixture.controller.preferences.getString("selected", null) == visit.owner &&
                        hit(host, visit.owner)?.selected == true
                }
                controlMain {
                    target = null
                    val row = visit.row
                    check(row.optBoolean("open") && !row.has("not_published"))
                    check(row.getInt("rows") == 2 && row.getInt("deferred") == if (deferred) 48 else 0)
                    check(listOf("click", "accepted", "published", "recent", "list_draw", "first_draw", "owner_draw")
                        .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                    row.put("verified", true)
                }
                Thread.sleep(300) // outside switch; let asynchronous presents arrive
            }
            check(fixture.opens.get() == 0)
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; $discovery; initiated=${visits.length()}", e)
        } finally {
            lease.close()
            controlMain {
                target = null
                ChatPageHostProbe.observer = previous
                if (attached) host.window.removeOnFrameMetricsAvailableListener(listener)
            }
            worker.quitSafely()
            worker.join(5000)
            File(output, "visits.json").writeText(JSONObject().put("visits", visits)
                .put("geometry_drops", ChatGeometryTrace.droppedRows() - before)
                .put("api", Build.VERSION.SDK_INT).toString())
            check(!worker.isAlive)
            File(output, "frames.tsv").bufferedWriter().use { out ->
                out.write("vsync_ns\ttotal_ns\tfirst\tdrops\tdelay_ns\tanimation_ns\tlayout_ns\tdraw_ns\tgpu_ns\n")
                frames.forEach { out.write(it.joinToString("\t") + "\n") }
            }
        }
        check(frames.isNotEmpty() && frames.size < 16384)
    }

    private fun replay(deferred: Boolean) {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChatApplication
        val enabled = HardwareRendererCompat.isDrawingEnabled()
        val pair = mutableListOf<Conversation>()
        val existing = linkedSetOf<MainActivity>()
        controlMain {
            val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
            androidx.test.runner.lifecycle.Stage.values().filter { it != androidx.test.runner.lifecycle.Stage.DESTROYED }
                .forEach { existing.addAll(monitor.getActivitiesInStage(it).filterIsInstance<MainActivity>()) }
            existing.forEach { it.finish() }
        }
        awaitControl("previous hosts finished") { existing.all { it.isDestroyed } }
        RunControlFixture(context, beforeController = { db, prefs ->
            repeat(2) { pair += seed(db, it, deferred) }
            check(prefs.edit().putString("selected", pair.first().id.value).commit())
        }).use { fixture ->
            awaitControl("fixture controller ready") { fixture.controller.ready }
            val original = app.controller
            var host: MainActivity? = null
            try {
                if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
                controlMain { app.controller = fixture.controller }
                val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                host = activity
                measure(activity, fixture, pair, deferred)
            } finally {
                try {
                    controlMain { host?.finish() }
                    awaitControl("replay host destroyed") { host?.isDestroyed != false }
                } finally {
                    controlMain { app.controller = original }
                    if (!enabled) HardwareRendererCompat.setDrawingEnabled(false)
                }
            }
        }
    }
}
