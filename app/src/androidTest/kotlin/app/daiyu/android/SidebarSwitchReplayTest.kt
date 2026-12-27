package app.daiyu.android

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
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
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Real Activity and frame clock, isolated synthetic histories. No Compose test scheduler. */
@Suppress("DEPRECATION")
@OptIn(ExperimentalComposeUiApi::class)
class SidebarSwitchReplayTest : InstrumentationTestCase() {
    fun testShortHistory() = replay(false)
    fun testDeferredHistory() = replay(true)
    fun testRunningSidebarSwitch() = replay(deferred = false, running = true)
    fun testRunningHandoffPairs() = replay(deferred = false, running = true, compareHandoff = true)
    fun testCommittedTailDuringWrite() = replay(deferred = false, contention = true)
    fun testRunningTraversalPairs() = replay(deferred = false, running = true, compareTraversal = true)
    fun testRunningPlacementAndIndex() = replay(deferred = false, running = true, compareLanding = true)

    // One complete window, two factors. Delay the return of the ALREADY READ
    // index, never a database operation, an incomplete window or the main thread.
    private enum class Landing(val now: Boolean, val late: Boolean) {
        FRAME(false, false), NOW(true, false), LATE(false, true), BOTH(true, true)
    }
    fun testRunningDrawerTravel() = replay(deferred = false, running = true, drawerTravel = true)
    fun testRunningSeedPlacementPairs() = replay(deferred = false, running = true, compareSeed = true)
    fun testDeferredIndexedSeedPairs() = replay(deferred = true, compareSeed = true)
    fun testDeferredHandoffPairs() = replay(deferred = true, compareHandoff = true)
    fun testDeferredDrawOrder() = replay(deferred = true, compareOrder = true)

    // One B,A pair per arm in each six-tap block. Rotate the starting arm, so
    // every arm occupies each slot five times and visits each target 15 times.
    private enum class Order { NATURAL, LATE_WINDOW, LATE_INDEX }

    private class ReadPoint {
        private val requested = AtomicLong()
        private val started = AtomicLong()

        fun enter(gate: CountDownLatch?) {
            check(Looper.myLooper() != Looper.getMainLooper())
            check(requested.compareAndSet(0, System.nanoTime()))
            if (gate != null) check(gate.await(15, TimeUnit.SECONDS)) { "reader gate expired" }
            started.set(System.nanoTime())
        }

        fun record(row: JSONObject, key: String) {
            row.put("${key}_request", requested.get()).put("${key}_start", started.get())
        }
    }

    private class Trial(ordinal: Int) {
        val order = Order.values()[(ordinal / 6 + ordinal / 2 % 3) % 3]
        val drawn = CountDownLatch(1)
        val index = ReadPoint()
        val window = ReadPoint()

        fun verify(row: JSONObject) {
            index.record(row, "index")
            window.record(row, "window")
            check(listOf("recent", "index_request", "index_start", "index", "window_request",
                "window_start", "expanded").map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
            val ownerDraw = row.getLong("owner_draw")
            if (order == Order.LATE_INDEX) check(row.getLong("index_start") >= ownerDraw)
            if (order != Order.NATURAL) check(row.getLong("window_start") >= ownerDraw)
            check(row.getInt("draw_number") == 1)
            check(row.getInt("expanded_rows") == 50 && row.getInt("remaining") == 0)
        }
    }

    private fun seed(db: ConversationDatabase, side: Int, deferred: Boolean, tool: Boolean = false): Conversation {
        val c = db.create("default")
        // Both cohorts have the same short last exchange. Only the previous turn is
        // over the speculative neighbour budget. No model, network or tool execution.
        val count = if (deferred) 25 else 1
        repeat(count) { index ->
            val age = count - index - 1
            val key = "fixture-$side-$age"
            val user = Message(MessageId("q-$key"), c.id, RunId(key), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "合成问题 $side / $age")), RunStatus.COMPLETED)
            val tools = if (tool) listOf(MessageBlock.Tool(
                ToolInvocation(ToolCallId("item-$key"), "unknown_tool", "{}"), "{}"))
            else if (age != 1) emptyList() else List(4) { n ->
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

    // A separate real list gesture, not a row tap and not a programmatic scroll.
    private class Drawer(val view: View, val x: Float, val top: Float, val height: Float,
        val position: () -> Float)

    private fun drawer(view: View): Drawer? {
        if (view is ViewRootForTest && view.isAttachedToWindow && view.isShown && view.hasWindowFocus()) {
            for (node in view.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)) {
                if (node.config.getOrNull(SemanticsProperties.TestTag) != "drawer-list" ||
                    !node.layoutInfo.isPlaced || !node.layoutInfo.coordinates.isAttached) continue
                val axis = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: continue
                val r = node.boundsInRoot
                if (r.height > 100f && r.width > 50f && axis.maxValue() > 0f)
                    return Drawer(view, r.center.x, r.top, r.height) { axis.value() }
            }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) drawer(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun travel(host: MainActivity, visits: JSONArray, fixture: RunControlFixture, pair: List<Conversation>) {
        // Exclude the two warmups and all release/settle time. 64 x 32 x 16ms
        // gives >= 32s of actual finger travel even on a fast renderer.
        repeat(66) { n ->
            lateinit var area: Drawer
            val row = JSONObject().put("ordinal", n).put("warmup", n < 2)
            visits.put(row)
            val up = n % 2 == 0
            var down = 0L
            var previous = 0f
            var advances = 0
            fun send(action: Int, ratio: Float) {
                check(area.view.hasWindowFocus() && area.view.isAttachedToWindow)
                val y = area.top + area.height * (if (up) .82f - ratio * .64f else .18f + ratio * .64f)
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, area.x, y, 0)
                    .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { check(area.view.dispatchTouchEvent(event)) } finally { event.recycle() }
                val current = area.position()
                if (if (up) current > previous else current < previous) advances++
                previous = current
            }
            controlMain {
                area = checkNotNull(drawer(host.window.decorView))
                previous = area.position()
                row.put("start", System.nanoTime()).put("before", previous.toDouble())
                down = SystemClock.uptimeMillis()
                send(MotionEvent.ACTION_DOWN, 0f)
            }
            repeat(32) { step ->
                Thread.sleep(16)
                controlMain { send(MotionEvent.ACTION_MOVE, (step + 1) / 32f) }
            }
            controlMain { send(MotionEvent.ACTION_UP, 1f); row.put("up", System.nanoTime()) }
            Thread.sleep(650)
            controlMain {
                val after = checkNotNull(drawer(host.window.decorView)).position().toDouble()
                row.put("end", System.nanoTime()).put("after", after).put("advances", advances)
                check(advances >= 2 && if (up) after > row.getDouble("before") else after < row.getDouble("before"))
                check(fixture.controller.preferences.getString("selected", null) == pair.first().id.value)
                check(fixture.controller.activeFor(pair[1].id)?.status == RunStatus.RUNNING)
                row.put("verified", true)
            }
        }
    }

    // Calibrate *after* the untouched real gesture run, in the same window with the
    // same metrics listener and renderer. No list, Compose or touch dispatch. Never
    // add these frames to the drawer count or subtract them from the measured cost.
    private fun surfaceControl(host: MainActivity, output: File) {
        val done = CountDownLatch(1)
        val sample = JSONObject()
        controlMain {
            host.setContentView(object : View(host) {
                private val paint = android.graphics.Paint().apply { color = android.graphics.Color.BLUE }
                private var start = 0L
                private var draws = 0
                override fun onDraw(canvas: android.graphics.Canvas) {
                    val now = System.nanoTime()
                    if (draws == 12) start = now
                    val y = (draws * 5 % height.coerceAtLeast(1)).toFloat()
                    canvas.drawColor(android.graphics.Color.WHITE)
                    canvas.drawRect(0f, y, width.toFloat(), y + 48f, paint)
                    draws++
                    if (start == 0L || now - start < TimeUnit.SECONDS.toNanos(30)) {
                        postInvalidateOnAnimation()
                    } else if (done.count > 0L) {
                        sample.put("start_ns", start).put("end_ns", now).put("draws", draws - 12)
                            .put("width", width).put("height", height).put("hardware", canvas.isHardwareAccelerated)
                        done.countDown()
                    }
                }
            })
        }
        check(done.await(50, TimeUnit.SECONDS)) { "surface control did not finish" }
        check(sample.getBoolean("hardware") && sample.getInt("draws") > 1)
        File(output, "surface-control.json").writeText(sample.toString())
        Thread.sleep(400) // drain in-flight reports, excluded from both windows
        clockControl(host, output)
    }

    // Same foreground window, after both the real list and the drawing control.
    // Do not request invalidation or infer any presented frames from these ticks.
    private fun clockControl(host: MainActivity, output: File) {
        val done = CountDownLatch(1)
        val ticks = LongArray(2 * 8192)
        val warmup = 12
        val firstCallback = 2 * warmup + 1
        var count = 0
        var lostFocus = false
        val callback = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val now = System.nanoTime()
                ticks[2 * count] = frameTimeNanos
                ticks[2 * count + 1] = now
                count++
                lostFocus = !host.hasWindowFocus()
                if (count * 2 >= ticks.size || lostFocus ||
                    (count > warmup && now - ticks[firstCallback] >= TimeUnit.SECONDS.toNanos(30))) {
                    done.countDown()
                } else android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
        controlMain { android.view.Choreographer.getInstance().postFrameCallback(callback) }
        try {
            check(done.await(50, TimeUnit.SECONDS)) { "clock control did not finish" }
        } finally {
            controlMain { android.view.Choreographer.getInstance().removeFrameCallback(callback) }
        }
        check(!lostFocus && count > warmup + 1 && count * 2 < ticks.size && ticks[2 * count - 1] - ticks[firstCallback] >= 30_000_000_000L)
        File(output, "clock-control.csv").bufferedWriter().use { out ->
            out.write("warmup,frame_time_ns,callback_ns\n")
            repeat(count) { i -> out.write("${i < warmup},${ticks[2 * i]},${ticks[2 * i + 1]}\n") }
        }
    }

    // One warmup block then 20 measured blocks. Each has both B,A directions
    // twice; reverse the order of the two policies on every other block.
    private enum class Handoff { FRAME, CURRENT }

    private class Visit(val owner: String, ordinal: Int, val trial: Trial?, val handoff: Handoff?) {
        val row = JSONObject().put("ordinal", ordinal).put("warmup", ordinal < when {
            handoff != null -> 4
            trial != null -> 6
            else -> 2
        })
        init {
            if (trial != null) row.put("arm", trial.order.name)
            if (handoff != null) row.put("arm", handoff.name)
        }
        val done = CountDownLatch(1)
        val ownerDrawn = CountDownLatch(1)
        var landing: Landing? = null
        val readDone = AtomicLong()
        val indexReturn = AtomicLong()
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
                "sidebar_switch_read" -> if (row.has("accepted")) {
                    for (key in listOf("read_only", "attempt", "dispatch_us", "read_us", "begin_us",
                        "draft_wait_us", "conversation_us", "memory_hit", "rebuild_us", "prepare_us",
                        "timeline_us", "markdown_us", "receipts_us", "model_us", "return_us", "publish_us",
                        "metadata_us", "metadata_cpu_us", "scan_us", "scan_rows", "sizes_us", "sizes_rows",
                        "admission_us", "selected_us", "timeline_version_us", "timeline_anchors_us", "timeline_query_us"))
                        row.put(key, event.get(key))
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
                            "expanded" -> {
                                mark("expanded", ns)
                                if (trial != null) row.put("expanded_rows", event.getInt("source_rows"))
                                    .put("remaining", event.getInt("deferred_rows"))
                            }
                        }
                    }
                }
                "sidebar_switch_draw" -> if (event.getLong("switch") == row.optLong("switch", -1L)) {
                    if (!row.has("list_draw")) {
                        row.put("running", event.opt("running"))
                            .put("streaming", event.opt("streaming"))
                            .put("first_indexed", event.opt("first_indexed"))
                            .put("prefix", event.opt("history_prefix"))
                            .put("first_live", event.opt("live_turns"))
                            .put("gap_px", event.opt("top_gap_px"))
                            .put("pending", event.opt("pending_settled"))
                            .put("pending_running", event.opt("pending_running"))
                            .put("draw_number", event.opt("draw"))
                    }
                    mark("list_draw", ns)
                    // Secondary observation only. Do not force another rendering pass.
                    if (trial != null && row.has("expanded")) {
                        mark("after_expanded_draw", ns)
                        row.put("last_live", event.opt("live_turns"))
                            .put("last_pending", event.opt("pending_settled"))
                            .put("last_gap_px", event.opt("top_gap_px"))
                    }
                    if (trial != null && row.has("expanded") && event.optInt("live_turns") > 2 &&
                        event.optInt("pending_settled", -1) == 0 && event.optInt("top_gap_px", -1) in 0..1)
                        mark("filled_draw", ns)
                }
            }
        }
    }

    private fun saveWindow(host: MainActivity, dir: File, stem: String) {
        val result = java.util.concurrent.CompletableFuture<android.graphics.Bitmap>()
        controlMain {
            val decor = host.window.decorView
            check(host.hasWindowFocus() && decor.isAttachedToWindow)
            val image = android.graphics.Bitmap.createBitmap(decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888)
            android.view.PixelCopy.request(host.window, image, { code ->
                if (code == android.view.PixelCopy.SUCCESS) result.complete(image)
                else {
                    image.recycle()
                    result.completeExceptionally(IllegalStateException("window copy: $code"))
                }
            }, Handler(Looper.getMainLooper()))
        }
        val image = result.get(8, TimeUnit.SECONDS)
        try {
            File(dir, "$stem.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    private fun measure(host: MainActivity, fixture: RunControlFixture, pair: List<Conversation>,
        deferred: Boolean, compareOrder: Boolean, running: Boolean, compareHandoff: Boolean,
        contention: Boolean, drawerTravel: Boolean, compareSeed: Boolean, compareTraversal: Boolean,
        compareLanding: Boolean) {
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
                if (Build.VERSION.SDK_INT >= 31) m.getMetric(FrameMetrics.GPU_DURATION) else -1L,
                m.getMetric(FrameMetrics.INPUT_HANDLING_DURATION), m.getMetric(FrameMetrics.SYNC_DURATION),
                m.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION), m.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION),
                if (Build.VERSION.SDK_INT >= 31) m.getMetric(FrameMetrics.DEADLINE) else -1L,
                if (Build.VERSION.SDK_INT >= 36) m.getMetric(FrameMetrics.FRAME_TIMELINE_VSYNC_ID) else -1L,
                m.getMetric(FrameMetrics.VSYNC_TIMESTAMP))
        }
        val selectionJob = MainActivity::class.java.getDeclaredField("paneSelectionJob").apply { isAccessible = true }
        val stateField = MainActivity::class.java.getDeclaredField("chatState\$delegate").apply { isAccessible = true }
        var target: Visit? = null // Main thread only. No conversation identifiers written to disk.
        val previous = ChatPageHostProbe.observer
        val readIndex = host.paneHistoryIndexReader
        val readWindow = host.paneDisplayWindowReader
        val lease = ChatGeometryTrace.observe { target?.observe(it) }
        val before = ChatGeometryTrace.droppedRows()
        var attached = false
        try {
            controlMain {
                check(previous == null)
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer(
                    allowReady = { owner -> target?.takeIf { it.owner == owner }?.mark("ready"); true },
                    waitForFrame = { owner -> target?.let { it.owner == owner && it.handoff == Handoff.FRAME } == true },
                    afterTraversal = { target?.row?.optString("arm") == "POST" },
                    inspectExisting = {
                        val visit = target
                        if (compareLanding && visit != null) visit.mark("position_start")
                        visit?.landing?.now == true
                    },
                    onTraversal = { ready ->
                        target?.row?.put(if (compareLanding) "existing_layout" else "posted_layout", ready)
                    },
                    indexedSeedOwner = { if (deferred && compareSeed) target?.owner else null },
                    repeatAlignedSeek = {
                        val current = target
                        if (current == null) false else {
                            current.mark("eligible")
                            current.row.optString("arm") == "REPEAT"
                        }
                    },
                    onSeedDecision = { blocked, indexed, reused, overflow ->
                        if (compareSeed || compareTraversal || compareLanding) target?.let { visit ->
                            visit.row.put("seed_attempts", visit.row.optInt("seed_attempts") + 1)
                                .put("seed_block", blocked ?: "none").put("seed_index", indexed)
                                .put("seed_reused", reused).put("seed_overflow", overflow)
                        }
                    },
                    onSeedScroll = { consumed ->
                        if (compareSeed || compareTraversal || compareLanding) target?.row?.put("seed_consumed", consumed.toDouble())
                    },
                    onHandoff = { owner, direct ->
                        target?.takeIf { it.owner == owner && !it.row.has("handoff") }?.let {
                            it.mark("handoff")
                            it.row.put("direct", direct)
                        }
                    },
                    onPlaced = { owner, size -> if (size.width > 0 && size.height > 0)
                        target?.takeIf { it.owner == owner }?.mark("placed") },
                    onDraw = { owner, _, _ ->
                        target?.takeIf { it.owner == owner }?.let { visit ->
                            visit.mark("owner_draw")
                            visit.ownerDrawn.countDown()
                            if (visit.trial != null && visit.row.has("first_draw") && visit.row.has("list_draw") &&
                                visit.row.optBoolean("open")) visit.trial.drawn.countDown()
                            Unit
                        }
                    })
                host.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper))
                attached = true
            }
            // Setup only. Avoid depending on an icon's description or a global window scan.
            awaitControl("restored initial selection") {
                val idle = selectionJob.get(host) == null
                val focus = host.hasWindowFocus()
                val saved = fixture.controller.preferences.getString("selected", null) == pair.first().id.value
                val state = (stateField.get(host) as androidx.compose.runtime.MutableState<*>).value as ChatScreenState
                val restored = state.conversationKey == pair.first().id.value
                discovery = "idle=$idle focus=$focus saved=$saved restored=$restored"
                idle && focus && saved && restored
            }
            controlMain {
                MainActivity::class.java.getDeclaredMethod("openSidebar").apply { isAccessible = true }.invoke(host)
            }
            awaitControl("both rows visible, first restored") {
                hit(host, pair[0].id.value)?.selected == true && hit(host, pair[1].id.value)?.selected == false
            }
            Thread.sleep(500) // drawer entrance, outside all measured intervals
            if (drawerTravel) travel(host, visits, fixture, pair)
            if (drawerTravel) saveWindow(host, output, "drawer")
            val count = when {
                drawerTravel -> 0
                compareLanding -> 200 // 8 warmups, 24 blocks of four policies x two directions
                contention -> 4
                compareSeed || compareTraversal -> 104 // four warmups, then 25 blocks with each policy in both directions
                compareHandoff -> 84
                compareOrder -> 96
                else -> 32
            }
            repeat(count) { ordinal ->
                val trial = if (compareOrder) Trial(ordinal) else null
                val handoff = if (compareHandoff) Handoff.values()[(ordinal / 4 + ordinal / 2) % 2]
                    else if (deferred && compareSeed) Handoff.CURRENT else null
                val visit = Visit(pair[1 - ordinal % 2].id.value, ordinal, trial, handoff)
                if (compareSeed) {
                    val repeat = (ordinal / 4 + ordinal / 2) % 2 == 0
                    visit.row.put("warmup", ordinal < 4).put("arm", if (repeat) "REPEAT" else "MEASURED")
                }
                if (compareTraversal) {
                    val frame = (ordinal / 4 + ordinal / 2) % 2 == 0
                    visit.row.put("warmup", ordinal < 4).put("arm", if (frame) "FRAME" else "POST")
                }
                val landing = if (compareLanding) Landing.values()[(ordinal / 8 + ordinal / 2) % 4] else null
                if (landing != null) {
                    visit.landing = landing
                    visit.row.put("warmup", ordinal < 8).put("arm", landing.name)
                }
                visits.put(visit.row)
                controlMain {
                    target = visit
                    if (landing != null) host.paneHistoryIndexReader = { id, beforeRow, timestamps, preview ->
                        check(Looper.myLooper() != Looper.getMainLooper() && preview == null && id.value == visit.owner)
                        readIndex(id, beforeRow, timestamps, preview).also { full ->
                            check(!full.preview && full.prefixSize(beforeRow) == 0)
                            check(visit.readDone.compareAndSet(0L, System.nanoTime()))
                            if (landing.late) check(visit.ownerDrawn.await(12, TimeUnit.SECONDS)) { "empty prefix gate expired" }
                            visit.indexReturn.set(System.nanoTime())
                        }
                    }
                    if (trial != null) {
                        // Capture this visit, not mutable target. The natural arm takes
                        // the same probes but never waits. Both call the real readers.
                        host.paneHistoryIndexReader = { id, beforeRow, timestamps, preview ->
                            check(id.value == visit.owner)
                            trial.index.enter(if (trial.order == Order.LATE_INDEX) trial.drawn else null)
                            readIndex(id, beforeRow, timestamps, preview)
                        }
                        host.paneDisplayWindowReader = { id ->
                            check(id.value == visit.owner)
                            trial.window.enter(if (trial.order == Order.LATE_WINDOW) trial.drawn else null)
                            readWindow(id)
                        }
                    }
                }
                // On supported WAL devices, hide the entire target inside an uncommitted
                // transaction owned by this instrumentation thread. Never unblock the writer
                // until both the selection and the destination's *actual draw* have arrived.
                val sql = if (contention) fixture.database.writableDatabase else null
                val held = if (Build.VERSION.SDK_INT >= 35) sql else null
                if (held != null) {
                    check(held.isWriteAheadLoggingEnabled && !held.inTransaction())
                    held.beginTransactionNonExclusive()
                }
                try {
                    if (held != null) {
                        check(held.delete("messages", "conversation_id=?", arrayOf(visit.owner)) == 2)
                        visit.mark("writer_held")
                    }
                    tap(host, visit.owner)
                    check(visit.done.await(14, TimeUnit.SECONDS)) { "missing endpoint at $ordinal: ${visit.row}" }
                    if (contention) {
                        check(visit.ownerDrawn.await(8, TimeUnit.SECONDS)) { "owner did not draw: ${visit.row}" }
                        controlMain {
                            val state = (stateField.get(host) as androidx.compose.runtime.MutableState<*>).value as ChatScreenState
                            val side = 1 - ordinal % 2
                            check(state.conversationKey == visit.owner)
                            check(state.turns.filterIsInstance<ChatTurnUi.User>().single().text == "合成问题 $side / 0")
                            val answer = state.turns.filterIsInstance<ChatTurnUi.Assistant>().single()
                            check(answer.ownerMessageId == "a-fixture-$side-0" && answer.finalText.contains("$side / 0。"))
                            check(visit.row.getBoolean("read_only") == (held != null))
                            visit.mark("content_verified")
                        }
                    }
                } finally {
                    if (held != null) {
                        visit.mark("writer_release")
                        held.endTransaction() // rollback, including all invalidation triggers
                    }
                }
                awaitControl("selection drained, correct page and sidebar at $ordinal") {
                    selectionJob.get(host) == null && visit.row.has("owner_draw") &&
                        fixture.controller.preferences.getString("selected", null) == visit.owner &&
                        hit(host, visit.owner)?.selected == true
                }
                // Keep listening passively after the selection job drains. A missing
                // post-expansion draw is reported as missing, never as zero latency.
                if (compareOrder) Thread.sleep(300)
                controlMain {
                    val row = visit.row
                    check(row.optBoolean("open") && !row.has("not_published"))
                    check(row.getInt("rows") == 2 && row.getInt("deferred") == if (deferred) 48 else 0)
                    check(listOf("click", "accepted", "published", "recent", "list_draw", "first_draw", "owner_draw")
                        .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                    if (running) {
                        val live = ordinal % 2 == 0
                        check(row.getBoolean("running") == live && row.getInt("draw_number") == 1)
                        check(fixture.controller.activeFor(pair[1].id)?.status == RunStatus.RUNNING)
                        if (handoff != null) {
                            check(row.getBoolean("streaming") == live && row.getInt("pending") == 0)
                            check(!live || row.getInt("gap_px") in 0..1)
                            check(listOf("recent", "placed", "ready", "handoff", "list_draw")
                                .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                            // A changed body may legitimately take the slower path. Keep it in its planned arm.
                            check(handoff != Handoff.FRAME || !row.getBoolean("direct"))
                        }
                    }
                    // Inspect state only after the passive interval. An installed prefix or
                    // window is not a draw, and identical geometry need not be logged twice.
                    val state = (stateField.get(host) as androidx.compose.runtime.MutableState<*>).value as ChatScreenState
                    check(state.conversationKey == visit.owner && state.scrollRequest?.allowPendingProjection == true)
                    if (compareTraversal) {
                        check(row.getString("arm") == "POST" || !row.has("posted_layout"))
                        check(listOf("recent", "placed", "ready", "handoff", "list_draw")
                            .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                    }
                    if (landing != null) {
                        row.put("read_done", visit.readDone.get()).put("index_return", visit.indexReturn.get())
                        check(listOf("recent", "read_done", "index_return", "index")
                            .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b }) { "invalid index: $row" }
                        check(listOf("recent", "placed", "ready", "handoff", "list_draw", "first_draw", "owner_draw")
                            .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                        check(!landing.late || row.getLong("index_return") >= row.getLong("owner_draw"))
                        check(landing.now || !row.has("existing_layout"))
                        check(!row.optBoolean("existing_layout") || row.getLong("position_start") >= row.getLong("placed"))
                        check(state.indexedHistory != null && state.indexedPrefixSize == 0 && row.has("position_start"))
                    }
                    if ((!deferred && compareSeed) || (compareTraversal || compareLanding) && !row.getBoolean("warmup")) {
                        if (row.optBoolean("seed_reused") && row.optInt("seed_overflow") > 0) {
                            check(row.getBoolean("running") && row.getDouble("seed_consumed") > 0.0)
                        } else check(!row.has("seed_consumed"))
                        check(row.getInt("pending") == 0 && row.getBoolean("streaming") == row.getBoolean("running"))
                        val live = ordinal % 2 == 0
                        val user = state.turns.filterIsInstance<ChatTurnUi.User>().single()
                        val reply = state.turns.filterIsInstance<ChatTurnUi.Assistant>().single()
                        if (live) {
                            check(user.text == "合成运行中问题" && row.getInt("gap_px") in 0..1)
                            check(reply.status == RunStatus.RUNNING)
                        } else {
                            check(user.text == "合成问题 0 / 0" && reply.ownerMessageId == "a-fixture-0-0")
                            check(reply.finalText.contains("0 / 0。"))
                        }
                        visit.mark("content_verified")
                    }
                    if (deferred && handoff != null) {
                        val side = 1 - ordinal % 2
                        check(listOf("recent", "placed", "ready", "handoff", "list_draw")
                            .map { row.getLong(it) }.zipWithNext().all { (a, b) -> a <= b })
                        check(row.getInt("draw_number") == 1 && !row.getBoolean("running"))
                        if (row.getBoolean("direct")) {
                            check(handoff == Handoff.CURRENT && row.getLong("index") <= row.getLong("handoff"))
                            check(row.getBoolean("first_indexed") && row.getInt("prefix") == 48 &&
                                row.getInt("first_live") == 2 && row.getInt("pending") == 0)
                        }
                        // Inspect settled content separately. This is not proof of a presented first frame.
                        check(state.turns.size == 50 && state.indexedPrefixSize == 0)
                        val reply = state.turns.last() as ChatTurnUi.Assistant
                        check(reply.ownerMessageId == "a-fixture-$side-0" && reply.finalText.contains("$side / 0。"))
                        check((state.turns[48] as ChatTurnUi.User).text == "合成问题 $side / 0")
                        visit.mark("content_verified")
                    }
                    if (trial != null) {
                        check(state.indexedHistory != null && state.indexedPrefixSize == 0 && state.turns.size > 2)
                        row.put("installed_turns", state.turns.size)
                        trial.verify(row)
                    }
                    row.put("verified", true)
                    target = null
                }
                if (!compareOrder) Thread.sleep(300) // outside switch; let asynchronous presents arrive
                if (deferred && handoff != null && ordinal >= count - 4) {
                    val label = if (compareSeed) visit.row.getString("arm") else handoff.name
                    saveWindow(host, output, "settled-$label-${ordinal % 2}")
                }
            }
            if (deferred && compareHandoff) {
                val measured = (4 until visits.length()).map { visits.getJSONObject(it) }
                check(measured.count { it.getString("arm") == "FRAME" } == 40)
                for (direction in 0..1) {
                    val current = measured.filter { it.getString("arm") == "CURRENT" && it.getInt("ordinal") % 2 == direction }
                    check(current.size == 20 && current.count { it.getBoolean("direct") } >= 16) {
                        "indexed handoff not exercised in direction $direction"
                    }
                }
            }
            if (compareTraversal) {
                val rows = (4 until visits.length()).map { visits.getJSONObject(it) }
                for (live in listOf(false, true)) {
                    val direction = rows.filter { it.getBoolean("running") == live }
                    check(direction.size == 50 && direction.count { it.getString("arm") == "POST" } == 25)
                    check(direction.count { it.optBoolean("posted_layout") && it.optBoolean("seed_reused") } >= 20)
                }
            }
            if (compareLanding) {
                controlMain { host.paneHistoryIndexReader = readIndex }
                val measured = (8 until visits.length()).map { visits.getJSONObject(it) }
                for (arm in Landing.values()) for (live in listOf(false, true)) {
                    val group = measured.filter { it.getString("arm") == arm.name && it.getBoolean("running") == live }
                    check(group.size == 24 && group.all { it.getBoolean("verified") && it.has("content_verified") })
                }
            }
            if (deferred && compareSeed) {
                val rows = (4 until visits.length()).map { visits.getJSONObject(it) }
                for (arm in listOf("REPEAT", "MEASURED")) for (direction in 0..1) {
                    val group = rows.filter { it.getString("arm") == arm && it.getInt("ordinal") % 2 == direction }
                    check(group.size == 25 && group.all { it.getBoolean("verified") && it.has("content_verified") })
                    // Keep misses. No timing claim can be made for an ineligible placement.
                    for (row in group) {
                        check(row.getInt("seed_attempts") > 0 && row.getInt("pending") == 0 && !row.has("seed_consumed"))
                        val eligible = row.getString("seed_block") == "none"
                        if (eligible) check(row.has("eligible") && row.getBoolean("seed_index") && row.getInt("seed_overflow") == 0)
                        check(row.getBoolean("seed_reused") == (eligible && arm == "MEASURED"))
                    }
                }
            }
            if (!deferred && (compareSeed || compareTraversal || compareLanding)) {
                // Separate from the timing loop. Capture the actual, uncovered last target,
                // not the generic startup screenshot from the smoke runner.
                controlMain {
                    MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(host)
                }
                awaitControl("drawer hidden after measured visits") { hit(host, pair[0].id.value) == null && host.hasWindowFocus() }
                Thread.sleep(450)
                saveWindow(host, output, "last-target")
                // No visit or timing callbacks during this extra uncovered pixel check.
                controlMain {
                    check(target == null)
                    MainActivity::class.java.getDeclaredMethod("openSidebar").apply { isAccessible = true }.invoke(host)
                }
                awaitControl("reopen for live target") { hit(host, pair[1].id.value)?.selected == false }
                Thread.sleep(500)
                tap(host, pair[1].id.value)
                awaitControl("live target selected") {
                    val state = (stateField.get(host) as androidx.compose.runtime.MutableState<*>).value as ChatScreenState
                    selectionJob.get(host) == null && state.conversationKey == pair[1].id.value &&
                        state.turns.filterIsInstance<ChatTurnUi.Assistant>().singleOrNull()?.status == RunStatus.RUNNING &&
                        hit(host, pair[1].id.value)?.selected == true
                }
                controlMain { MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(host) }
                awaitControl("live drawer hidden") { hit(host, pair[1].id.value) == null && host.hasWindowFocus() }
                Thread.sleep(600)
                saveWindow(host, output, "live-target")
            }
            if (!deferred && compareSeed) for (arm in listOf("REPEAT", "MEASURED")) {
                val rows = (0 until visits.length()).map { visits.getJSONObject(it) }
                    .filter { !it.getBoolean("warmup") && it.getString("arm") == arm }
                check(rows.size == 50 && rows.count { it.getBoolean("running") } == 25)
                check(rows.any { it.has("eligible") }) { "no measured landing in $arm" }
                for (live in listOf(false, true)) {
                    check(rows.count { it.getBoolean("running") == live && it.has("eligible") &&
                        it.getInt("seed_attempts") == 1 && (it.getInt("seed_overflow") > 0) == live &&
                        it.getBoolean("seed_reused") == (arm == "MEASURED") } >= 20) {
                        "too few actual landings in $arm live=$live"
                    }
                }
                check(rows.all { it.optInt("seed_attempts") >= 1 })
                check(rows.none { it.getBoolean("seed_reused") &&
                    (arm == "REPEAT" || !it.has("eligible") || it.getString("seed_block") != "none") })
                check(rows.any { it.has("eligible") && it.getBoolean("seed_index") &&
                    it.getBoolean("seed_reused") == (arm == "MEASURED") }) { "no indexed landing in $arm" }
            }
            if (drawerTravel) {
                val travelNs = (2 until visits.length()).sumOf { n ->
                    val row = visits.getJSONObject(n)
                    row.getLong("up") - row.getLong("start")
                }
                check(travelNs >= TimeUnit.SECONDS.toNanos(30))
            }
            check(fixture.opens.get() == if (running) 1 else 0)
            if (drawerTravel) surfaceControl(host, output)
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; $discovery; initiated=${visits.length()}", e)
        } finally {
            lease.close()
            controlMain {
                target?.trial?.drawn?.countDown()
                target?.ownerDrawn?.countDown()
                target = null
                if (compareOrder || compareLanding) {
                    host.paneHistoryIndexReader = readIndex
                    host.paneDisplayWindowReader = readWindow
                }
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
                out.write("vsync_ns\ttotal_ns\tfirst\tdrops\tdelay_ns\tanimation_ns\tlayout_ns\tdraw_ns\tgpu_ns\tinput_ns\tsync_ns\tcommands_ns\tswap_ns\tdeadline_ns\tsurface_token\tactual_vsync_ns\n")
                frames.forEach { out.write(it.joinToString("\t") + "\n") }
            }
        }
        check(frames.isNotEmpty() && frames.size < 16384)
    }

    private fun replay(deferred: Boolean, compareOrder: Boolean = false, running: Boolean = false,
        compareHandoff: Boolean = false, contention: Boolean = false, drawerTravel: Boolean = false,
        compareSeed: Boolean = false, compareTraversal: Boolean = false, compareLanding: Boolean = false) {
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
            if (drawerTravel) repeat(48) { seed(db, it + 2, false) }
            pair += seed(db, 0, deferred, contention)
            if (!running) pair += seed(db, 1, deferred, contention)
            if (contention) {
                // Deliberately invalid disposable projection, not an invalid canonical row.
                db.writableDatabase.execSQL("INSERT OR REPLACE INTO message_display(message_id,payload) VALUES('a-fixture-1-0','{}')")
            }
            check(prefs.edit().putString("selected", pair.first().id.value).commit())
        }).use { fixture ->
            awaitControl("fixture controller ready") { fixture.controller.ready }
            // This isolated install represents a returning user, not the first-mode dialog.
            val startup = fixture.controller.startupContext
            val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(startup.getSharedPreferences("release-reminders", 0).edit()
                .putBoolean("auto_check_releases", false).commit())
            // Only stage the synthetic background run after the API 26 window has a
            // surface. A cold traversal can outlive a separate transient Toast surface.
            // Keep the send, held reply, focus and selection checks outside the timed visits.
            val afterWindow = running && Build.VERSION.SDK_INT == 26
            fun openRun() {
                check(Looper.myLooper() != Looper.getMainLooper())
                val session = fixture.session(holdSeconds = 240)
                val other = checkNotNull(fixture.controller.send(null, "合成运行中问题")) { "synthetic send not accepted" }
                check(other.id != pair.first().id)
                check(session.entered.await(15, TimeUnit.SECONDS)) { "synthetic session did not open" }
                checkNotNull(session.sink.get())(ModelEvent.TextDelta("body", "合成回复，保留运行状态。\n".repeat(80)))
                awaitControl("synthetic reply active") {
                    fixture.controller.activeFor(other.id)?.status == RunStatus.RUNNING
                }
                pair += other
                check(fixture.controller.preferences.edit().putString("selected", pair.first().id.value).commit())
                // Fixture.close releases its held sessions on every exit, after host teardown.
            }
            if (running && !afterWindow) openRun()
            val original = app.controller
            var host: MainActivity? = null
            try {
                if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
                controlMain { app.controller = fixture.controller }
                val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                host = activity
                if (afterWindow) {
                    awaitControl("initial window before held reply") {
                        val decor = activity.window.decorView
                        decor.isAttachedToWindow && decor.isLaidOut && decor.hasWindowFocus() && decor.width > 0
                    }
                    instrumentation.waitForIdleSync()
                    openRun()
                }
                measure(activity, fixture, pair, deferred, compareOrder, running, compareHandoff, contention, drawerTravel,
                    compareSeed, compareTraversal, compareLanding)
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
