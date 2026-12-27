package app.daiyu.android

import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.NearDisplaySegments
import app.daiyu.android.storage.MessageDisplayStore
import app.daiyu.android.storage.RecentReadTiming
import app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** Real host, disk and frame clock. The trace is a measurement, NOT a fluency assertion.
 * No user data, model requests, test-clock advances or waits for a page before the first fling. */
@Suppress("DEPRECATION")
class JointHistoryMotionTest : InstrumentationTestCase() {
    fun testSwitchDuringBlockedScanFast500() =
        arm(500, separate = false, burst = true, fast = true, switchDuringScan = true)
    fun testLoad50() = runLoad(50)
    fun testLoad100() = runLoad(100)
    fun testLoad200() = runLoad(200)
    fun testLoad500() = runLoad(500)
    fun testBurst160() = arm(160, separate = false, burst = true)
    fun testBurst500() = arm(500, separate = false, burst = true)

    fun testFastNoSlice500() = arm(500, separate = false, burst = true, fast = true, noSlice = true)
    fun testFastRolling500() = arm(500, separate = false, burst = true, fast = true, rolling = true)
    // Independent cold fixtures. Vary only the first touch packet, never the platform cap,
    // drawer exit, subsequent sprint packets, or the original full-speed arm.
    fun testLegacyCold17() = arm(500, false, burst = true, fast = true, noSlice = true, lead = 17)
    // A second DOWN can cancel an unfinished catch-up. Also let the identical
    // first packet run to rest, including on the preloaded control.
    fun testFastCoast500() = arm(500, false, burst = true, fast = true, noSlice = true, coast = true)
    fun testFastChain500() = arm(500, false, burst = true, fast = true, noSlice = true, chain = true)
    fun testLegacyCold12() = arm(500, false, burst = true, fast = true, noSlice = true, lead = 12)
    fun testLegacyCold30() = arm(500, false, burst = true, fast = true, noSlice = true, lead = 30)
    fun testLegacyCold48() = arm(500, false, burst = true, fast = true, noSlice = true, lead = 48)
    fun testFastBurst160() = arm(160, separate = false, burst = true, fast = true)
    fun testFastBurst500() = arm(500, separate = false, burst = true, fast = true)

    // Separate from the time-to-fling runs. Same warm database and transaction,
    // alternating order. Compare the former 50-row query to the new candidate scan
    // AND to its complete metadata phase, not to the device's cold wall time.
    private fun scanControl(database: ConversationDatabase, target: Conversation, out: File) {
        val db = database.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            fun wide(): Long {
                val start = System.nanoTime()
                db.rawQuery("SELECT seq,id,run_id,role,status,created_at,error IS NOT NULL," +
                    "EXISTS(SELECT 1 FROM message_display WHERE message_id=messages.id),0 " +
                    "FROM messages WHERE conversation_id=? AND seq<? ORDER BY seq DESC LIMIT ?",
                    arrayOf(target.id.value, Long.MAX_VALUE.toString(), "50")).use { c ->
                    check(c.count == 50)
                    while (c.moveToNext()) { c.getString(4); c.getLong(5); c.getInt(7) }
                }
                return (System.nanoTime() - start) / 1000
            }
            out.bufferedWriter().use { log ->
                log.appendLine("round,wide_us,scan_us,all_metadata_us,rows")
                repeat(6) { round ->
                    val first = if (round % 2 == 0) wide() else null
                    val t = RecentReadTiming()
                    val window = MessageDisplayStore.read(db, target.id, Long.MAX_VALUE, 50,
                        latestRunOnly = true, minimumTailRows = 12, timing = t)
                    check(window.rows.size == 2 && window.deferredRows == 48 && t.scanRows == 50)
                    log.appendLine("$round,${first ?: wide()},${t.scanUs},${t.metadataUs},${window.rows.size}")
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun answer(i: Int, pairs: Int) = "**回答 $i**" + when {
                i >= pairs - 6 -> ""
                i % 8 == 1 -> "\n\n```kt\nval n = $i\n```"
                i % 8 == 3 -> "\n\n|A|B|\n|---|---|\n|1|2|"
                i % 8 == 5 -> "\n\n这是较长的说明段落。".repeat(12)
                else -> ""
            }

    private fun seed(db: ConversationDatabase, mb: Int, pairs: Int, prefix: String = ""): Conversation {
        val c = db.create("default")
        repeat(pairs + 1) { i ->
            val q = Message(MessageId("${prefix}q-$i"), c.id, RunId("${prefix}joint-$i"), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "合成问题 $i")), RunStatus.COMPLETED)
            val text = answer(i, pairs)
            val tools = if (i >= pairs - 6 || i % 8 != 0) emptyList() else listOf(
                MessageBlock.Tool(ToolInvocation(ToolCallId("${prefix}t-$i"), "unknown_tool", "{}"), "{\"ok\":true}"))
            val a = q.copy(id = MessageId("${prefix}a-$i"), role = Message.ASSISTANT_ROLE,
                blocks = tools + MessageBlock.Text("a", text), status = RunStatus.RUNNING)
            db.send(q, a)
            db.save(a.copy(status = RunStatus.COMPLETED))
        }
        // Large, non-displayed protocol receipts. Keep each item under 1 MB and
        // the displayed blocks identical in both representations. Short live tail.
        val sql = db.writableDatabase
        val unit = mb * 1_000_000 / pairs / 16 / 2
        sql.beginTransaction()
        try {
            val padding = List(16) { "hex(zeroblob($unit))" }.joinToString(" || '\",\"' || ")
            repeat(pairs) { i ->
                sql.execSQL("""UPDATE messages SET history_segments='[{"message_id":"${prefix}a-$i","role":"assistant","blocks":' || blocks || ',"protocol":["' || $padding || '"]}]' WHERE id=?""", arrayOf("${prefix}a-$i"))
            }
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        return c
    }

    private fun runLoad(mb: Int) {
        val firstSeparate = mb == 50 || mb == 200
        val errors = mutableListOf<Throwable>()
        for (separate in listOf(firstSeparate, !firstSeparate)) {
            try { arm(mb, separate) }
            catch (e: AssertionError) { errors.add(e) }
            catch (e: Exception) { errors.add(e) }
            finally { NearDisplaySegments.replaySeparateDb = null }
        }
        if (errors.isNotEmpty()) {
            errors.drop(1).forEach { errors.first().addSuppressed(it) }
            throw errors.first()
        }
    }

    private fun arm(mb: Int, separate: Boolean, burst: Boolean = false, fast: Boolean = false,
        switchDuringScan: Boolean = false, noSlice: Boolean = false, rolling: Boolean = false, lead: Int = 60, chain: Boolean = false, coast: Boolean = false) {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChatApplication
        val enabled = HardwareRendererCompat.isDrawingEnabled()
        val pairs = when (mb) { 160 -> 115; 500 -> if (rolling) 224 else 80; else -> 32 }
        lateinit var other: Conversation
        RunControlFixture(context, beforeController = { db, prefs ->
            other = db.create("default")
            val q = Message(MessageId("start-q"), other.id, RunId("start"), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "起始问题")), RunStatus.COMPLETED)
            val answer = q.copy(id = MessageId("start-a"), role = Message.ASSISTANT_ROLE,
                blocks = listOf(MessageBlock.Text("a", "起始回答")), status = RunStatus.RUNNING)
            db.send(q, answer)
            db.save(answer.copy(status = RunStatus.COMPLETED))
            check(prefs.edit().putString("selected", other.id.value).commit())
        }).use { fixture ->
            awaitControl("fixture ready") { fixture.controller.ready }
            val startup = fixture.controller.startupContext
            val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(!ChatOnboarding(startup).needsGuide && !ChatOnboarding(startup).needsMode(false))
            val original = app.controller
            var host: MainActivity? = null
            check(ChatPageHostProbe.replayFlingCap == null)
            try {
                if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
                controlMain {
                    if (fast) ChatPageHostProbe.replayFlingCap = 26250f
                    app.controller = fixture.controller
                }
                val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                host = activity
                val ready = MainActivity::class.java.getDeclaredField("selectionReady").apply { isAccessible = true }
                val selected = MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
                // Wait on the committed visit, not the lifetime of its worker slot or
                // the window focus callback. Input is sent only to this host's root.
                awaitControl("published origin") { ready.getBoolean(activity) && activity.window.decorView.isAttachedToWindow && activity.hasWindowFocus() }
                controlMain { activity.select(other) }
                awaitControl("origin owner") { (selected.get(activity) as? Conversation)?.id == other.id }
                if (separate) NearDisplaySegments.replaySeparateDb = fixture.database.writableDatabase
                val old = if (switchDuringScan) seed(fixture.database, 50, 32, "old-") else null
                val seedStart = System.nanoTime()
                val target = seed(fixture.database, mb, pairs)
                val seedMs = (System.nanoTime() - seedStart) / 1_000_000
                val sql = fixture.database.writableDatabase
                if (noSlice) sql.execSQL("DELETE FROM history_display_slice")
                val sliceCount = sql.compileStatement("SELECT count(*) FROM history_display_slice").use { it.simpleQueryForLong() }
                android.util.Log.i("JointHistory", "seedMs=$seedMs pairs=$pairs slices=$sliceCount")
                val dir = File(context.getExternalFilesDir(null), "visual-diagnostics/joint-$mb/" + if (separate) "separate" else "shared")
                check(dir.mkdirs() || dir.isDirectory)
                repeat(if (lead != 60) 1 else if (switchDuringScan) 6 else 3) { round ->
                    // Alternate order, keeping the last pair as preloaded controls.
                    val lap = if (switchDuringScan) round / 2 else round
                    val flagOnly = switchDuringScan && round in listOf(1, 2, 5)
                    if (round > 0) controlMain { activity.select(other) }
                    controlMain { MainActivity::class.java.getDeclaredMethod("openSidebar").apply { isAccessible = true }.invoke(activity) }
                    Thread.sleep(500)
                    val label = if (flagOnly) "flag-$lap" else lap.toString()
                    measure(activity, target, pairs, lap, File(dir, "$label.csv"), burst, fast, old, flagOnly, lead, chain, coast)
                    check((selected.get(activity) as? Conversation)?.id == target.id)
                }
                if (mb == 160) scanControl(fixture.database, target, File(dir, "scan.csv"))
            } finally {
                try {
                    controlMain { host?.finish() }
                    awaitControl("host destroyed") { host?.isDestroyed != false }
                } finally {
                    controlMain {
                        ChatPageHostProbe.replayFlingCap = null
                        app.controller = original
                    }
                    if (!enabled) HardwareRendererCompat.setDrawingEnabled(false)
                }
            }
        }
    }

    private fun measure(host: MainActivity, target: Conversation, pairs: Int, lap: Int, file: File, burst: Boolean, fast: Boolean,
        old: Conversation?, flagOnly: Boolean, lead: Int, chain: Boolean, coast: Boolean) {
        val events = ConcurrentLinkedQueue<String>()
        val start = System.nanoTime()
        fun mark(item: String) { events.add("${(System.nanoTime() - start) / 1000},$item") }
        val reader = host.paneHistoryIndexReader
        val prior = ChatPageHostProbe.observer
        var drawn = false
        var full = false
        var drawnAll = false
        val worker = java.util.concurrent.atomic.AtomicBoolean()
        val blocked = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        val interrupted = java.util.concurrent.atomic.AtomicBoolean()
        val aborted = java.util.concurrent.atomic.AtomicBoolean()
        val staleBatches = java.util.concurrent.atomic.AtomicInteger()
        val staleOffers = java.util.concurrent.atomic.AtomicInteger()
        val inOldReader = ThreadLocal<Boolean>()
        val coastStop = java.util.concurrent.CountDownLatch(1)
        var height = 0
        var peak = 0f
        var consumed = 0f
        val root = host.window.decorView
        try {
            controlMain {
                check(prior == null && ChatPageHostProbe.sampleList == null && ChatPageHostProbe.sampleMotion == null)
                ChatPageHostProbe.sampleAttach = { count, preview -> mark("attach,$count,$preview") }
                NearDisplaySegments.onPhase = { phase, wall, cpu ->
                    if (inOldReader.get() == true) {
                        if (phase == "index" && blocked.count != 0L) {
                            // Inside the real preparation lock, after SQLite has closed its transaction.
                            // Model a blocking reader that consumes the interrupt instead of propagating it.
                            mark("old_blocked")
                            blocked.countDown()
                            try { released.await(15, java.util.concurrent.TimeUnit.SECONDS) }
                            catch (_: InterruptedException) {
                                interrupted.set(!Thread.currentThread().isInterrupted)
                                mark("old_interrupt_consumed")
                            }
                        }
                        if (phase == "batch") staleBatches.incrementAndGet()
                    } else mark("work,$phase,$wall,$cpu")
                }
                NearDisplaySegments.onReuse = { mark("reuse") }
                host.paneHistoryIndexReader = history@{ id, before, timestamps, preview ->
                    if (id == old?.id) {
                        inOldReader.set(true)
                        try {
                            fun readOld() = reader(id, before, timestamps, preview?.let { offer -> { page ->
                                staleOffers.incrementAndGet()
                                offer(page)
                            } })
                            // Same interrupt, lock and SQL. Only the old reader ignores job cancellation
                            // in this diagnostic arm. Selection/publication guards remain in force.
                            if (!flagOnly) return@history readOld()
                            val independent = kotlinx.coroutines.Job()
                            try {
                                return@history app.daiyu.android.storage.HistoryReadStop.during(independent) { readOld() }
                            } finally { independent.cancel() }
                        } catch (e: java.util.concurrent.CancellationException) {
                            aborted.set(true)
                            mark("old_cancelled")
                            throw e
                        } finally { inOldReader.remove() }
                    }
                    mark("read")
                    reader(id, before, timestamps, preview?.let { offer -> { page ->
                        mark("ready,${page.prefixSize(before)}")
                        offer(page)
                    } }).also {
                        mark("done,${it.prefixSize(before)}")
                        worker.set(it.index.rows.size == pairs * 2 + 2)
                    }
                }
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer(onDraw = { owner, _, _ ->
                    if (owner == target.id.value && !drawn) { drawn = true; mark("owner") }
                })
                ChatPageHostProbe.sampleMotion = { phase, used, rest, state ->
                    // Outer nested connections may both report the same delta. Use only
                    // the list-adjacent drag and the single native fling scope.
                    if (phase == "listDrag" || phase == "step" || phase == "resume") consumed += used
                    if (phase == "start") peak = maxOf(peak, used)
                    if (coast && phase == "stop" && peak > 0f) coastStop.countDown()
                    if (phase == "start" || phase == "edge" || phase == "resume") {
                        val layout = state.layoutInfo
                        val first = layout.visibleItemsInfo.firstOrNull { it.index == 0 }
                        mark("margin,$phase,${first?.let { -it.offset }},${layout.totalItemsCount}")
                    }
                    mark("$phase,$used,$rest,${state.layoutInfo.totalItemsCount},${state.firstVisibleItemIndex}," +
                        "${state.firstVisibleItemScrollOffset},${state.canScrollBackward}")
                }
                val offsets = HashMap<Any, Int>()
                var priorTravel = 0f
                var priorPrefix = -1
                ChatPageHostProbe.sampleList = { state, prefix, history, turns, top, bottom, pending, draw ->
                    if (turns.lastOrNull()?.ownerMessageId == "a-$pairs") {
                        val layout = state.layoutInfo
                        val visible = layout.visibleItemsInfo
                        val missing = visible.count { it.index < prefix && (history?.content(it.index)?.turns.isNullOrEmpty() ||
                            history?.index?.rows?.getOrNull(it.index)?.key != it.key) }
                        if (draw) {
                            val travel = consumed - priorTravel
                            val shifts = visible.mapNotNull { row -> offsets[row.key]?.let { row.offset - it } }
                            val mismatch = visible.count { row ->
                                if (row.index >= prefix) false else {
                                    val id = history?.index?.rows?.getOrNull(row.index)?.id.orEmpty()
                                    val i = id.substringAfter('-').toIntOrNull()
                                    val text = history?.content(row.index)?.copyText?.values.orEmpty()
                                    i == null || text.none { value -> if (id.startsWith("q-")) value == "合成问题 $i"
                                        else value == answer(i, pairs) }
                                }
                            }
                            mark("geometry,$priorPrefix,$prefix,$travel,${shifts.size},${shifts.minOrNull()},${shifts.maxOrNull()},$mismatch")
                            priorPrefix = prefix
                            offsets.clear()
                            visible.forEach { offsets[it.key] = it.offset }
                            priorTravel = consumed
                        }
                        val gap = ((visible.firstOrNull()?.offset ?: bottom) - top).coerceAtLeast(0)
                        val rt = Runtime.getRuntime()
                        val count = layout.totalItemsCount
                        val kind = if (draw) "draw" else "frame"
                        val stage = when (history?.preview) { true -> "near"; false -> "final"; null -> "tail" }
                        height = bottom - top
                        if (count == pairs * 2 + 2) {
                            if (draw) drawnAll = true
                            if (stage == "final") full = true
                        }
                        mark("$kind,$prefix,$count,${state.firstVisibleItemIndex},${state.firstVisibleItemScrollOffset}," +
                            "${state.canScrollBackward},${state.isScrollInProgress},$height,$gap,$missing,$stage,$consumed," +
                            "${rt.totalMemory() - rt.freeMemory()},${android.os.Debug.getNativeHeapAllocatedSize()},$pending")
                    }
                }
                if (old != null) {
                    MainActivity::class.java.getDeclaredMethod("selectPaneConversation", String::class.java)
                        .apply { isAccessible = true }.invoke(host, old.id.value)
                }
            }
            if (old != null) check(blocked.await(15, java.util.concurrent.TimeUnit.SECONDS)) { "old scan not exercised" }
            controlMain {
                mark("select")
                MainActivity::class.java.getDeclaredMethod("selectPaneConversation", String::class.java)
                    .apply { isAccessible = true }.invoke(host, target.id.value)
            }
            val selected = MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
            awaitControl("target published") { (selected.get(host) as? Conversation)?.id == target.id }
            controlMain {
                mark("close")
                MainActivity::class.java.getDeclaredMethod("onDrawerDismissed").apply { isAccessible = true }.invoke(host)
            }
            awaitControl("list visible") { height > 0 }
            if (lap == 2) awaitControl("fully loaded control") { worker.get() && drawnAll && full }
            Thread.sleep(310) // drawer exit; do not wait for index or scroll idle in the measured arms
            val speeds = if (coast) intArrayOf(60) else if (chain) IntArray(10) { 60 } else intArrayOf(lead, 30, 25, -15, 20, 15, 10, 5, 60, 60)
            for (speed in speeds) {
                var h = 0
                controlMain { h = minOf(height, (root.height * .72f).toInt()) }
                run {
                    val distance = h * .78f * if (speed > 0) 1 else -1
                    // Five equal 2 ms intervals fit a full-speed drag in the 320x640 AVD.
                    // Keep the distance, reversal, spacing and preloaded control unchanged.
                    val sprint = fast && speed == 60
                    val steps = if (sprint) 5 else 7
                    val duration = if (sprint) 10 else (780 / kotlin.math.abs(speed)).coerceAtLeast(12)
                    val down = SystemClock.uptimeMillis()
                    mark("input,$speed,$distance,$duration,$h")
                    // A slow UI runner can take half a second to execute eight
                    // separate posts. Also measure a queued, full-rate touch packet
                    // with the same event times; don't grant the reader that head start.
                    if (burst) Thread.sleep(duration.toLong())
                    fun dispatch(i: Int) {
                        val action = when (i) { 0 -> MotionEvent.ACTION_DOWN; steps -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                        val at = down + duration * i / steps
                        run {
                            val event = MotionEvent.obtain(down, at, action, root.width * .52f,
                                root.height * .48f + distance * (i / steps.toFloat() - .5f), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                            try {
                                if (i == 0) mark("down,$speed")
                                if (!root.dispatchTouchEvent(event)) mark("rejected,$i")
                            } finally { event.recycle() }
                        }
                    }
                    if (burst) controlMain { for (i in 0..steps) dispatch(i) }
                    else for (i in 0..steps) {
                        val delay = down + duration * i / steps - SystemClock.uptimeMillis()
                        if (delay > 0) Thread.sleep(delay)
                        controlMain { dispatch(i) }
                    }
                }
                Thread.sleep(if (speed == 25 || speed == 5) 480 else 175)
            }
            if (coast) {
                check(coastStop.await(40, java.util.concurrent.TimeUnit.SECONDS)) { "Missing uninterrupted stop" }
                mark("coasted")
            }
            Thread.sleep(1000)
            awaitControl("full list draw") { worker.get() && drawnAll }
            mark("complete,$full,$drawnAll")
            if (fast && lap == 0 && !flagOnly) {
                // Capture only the synthetic emulator window, after timed input.
                instrumentation.uiAutomation.takeScreenshot()?.let { screen ->
                    try {
                        File(file.parentFile, "after.png").outputStream().use { out ->
                            screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                        }
                    } finally { screen.recycle() }
                }
            }
            if (fast && !flagOnly && lead == 60) {
                val first = events.first { it.substringAfter(',').startsWith("start,") }.split(',')
                check(first[2].toFloat() >= 26000f) { "First fling below test floor: $first" }
            }
            if (fast && lead == 60) check(peak >= 26000f) { "High speed not exercised: $peak" }
            if (lead != 60) {
                val packet = events.dropWhile { !it.contains(",down,") }.drop(1).takeWhile { !it.contains(",down,") }
                check(packet.any { it.substringAfter(',').startsWith("start,") && it.split(',')[2].toFloat() > 0f })
            }
            check(consumed > 0f) { "No forward travel into archive" }
            if (old != null) {
                mark("handoff,${interrupted.get()},${aborted.get()},${staleBatches.get()},${staleOffers.get()}")
                check(interrupted.get()) { "Lost interrupt not exercised" }
                if (flagOnly) {
                    check(staleBatches.get() > 0 && staleOffers.get() > 0) { "Control did not reproduce stale work" }
                } else {
                    check(aborted.get() && staleBatches.get() == 0 && staleOffers.get() == 0) { "Stale worker continued" }
                }
            }
        } finally {
            released.countDown()
            controlMain {
                ChatPageHostProbe.sampleAttach = null
                NearDisplaySegments.onPhase = null
                NearDisplaySegments.onReuse = null
                host.paneHistoryIndexReader = reader
                ChatPageHostProbe.observer = prior
                ChatPageHostProbe.sampleMotion = null
                ChatPageHostProbe.sampleList = null
            }
            file.bufferedWriter().use { writer -> events.forEach { writer.appendLine(it) } }
            android.util.Log.i("JointHistory", "lap=$lap pairs=$pairs events=${events.size} travel=$consumed full=$full")
        }
    }
}
