package app.daiyu.android

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.LocalPageEntering
import app.daiyu.android.ui.navigation.PageBackPreviewLayers
import app.daiyu.android.ui.navigation.PageBackGestureHost
import app.daiyu.android.ui.navigation.PageBackHandler
import app.daiyu.android.ui.navigation.pageBackPreviewSource
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.File

/** No Compose rule / virtual clock. All events go only to this synthetic fixture.
 * Window metrics are not SurfaceFlinger presentation receipts. */
@Suppress("DEPRECATION")
class ArchiveMotionFramesTest : InstrumentationTestCase() {
    private val phases = mutableListOf<String>()
    private val captures = mutableListOf<LongArray>()
    private val frames = mutableListOf<LongArray>()
    private val surfaceReports = mutableListOf<LongArray>()
    private val offsets = mutableListOf<LongArray>()
    private val previews = mutableListOf<LongArray>()
    private enum class Probe { ORIGINAL, PREPARED_ENTRY, LIVE, LIVE_CROSSOVER, ENTRY_CROSSOVER }
    private var rich: RichTailMotion? = null
    private var sustained = false
    private var consumedDrag = 0f
    private val travel = mutableListOf<String>()
    // Both ordinary and rich histories must prove any pre-28 asynchronous push fallback.
    // The pixel crossovers still require a real transform on both surfaces.
    private class PushRead(val retained: Boolean, val round: Int) {
        var source: PageBackPreviewLayers.Frame? = null
        var child: LayoutCoordinates? = null
        var submitted = 0L
        var pendingAtApply = 0L
        var firstDraw = 0L
        var returned = 0L
        var entering = false
        var ready = false
        var aligned = false

        fun applied(animated: Boolean) {
            entering = entering || animated
            val frame = source ?: return
            if (pendingAtApply == 0L && frame.navigationFrozen && !frame.canDrawPreview &&
                frame.capture?.isCompleted == false) pendingAtApply = System.nanoTime()
        }
        fun beforeBack() {
            val frame = checkNotNull(source)
            ready = frame.canDrawPreview && frame.readyGeneration == frame.generation &&
                frame.readySize == frame.size && frame.capture?.isCompleted == true
            aligned = child?.let { it.isAttached && it.size == frame.size && it.positionInRoot().x == 0f } == true
            source = null
            child = null
        }
        fun fallback() = submitted > 0L && pendingAtApply >= submitted && returned > pendingAtApply &&
            firstDraw >= pendingAtApply && ready && aligned && !entering
    }
    private val pushes = mutableListOf<PushRead>()
    private val preparedCommits = mutableListOf<String>()
    private var probe = Probe.ORIGINAL
    // Pre-28 can commit an ordinary push before the asynchronous preview exists.
    // The crossover needs real transforms on both arms; use the same preflight as
    // the positive control there. Never treat a fallback as a measured transition.
    private val prepareEntry: Boolean
        get() = probe == Probe.PREPARED_ENTRY || Build.VERSION.SDK_INT < 28 &&
            (probe == Probe.ENTRY_CROSSOVER || probe == Probe.LIVE_CROSSOVER)
    private var roundIndex = -1
    private var retained = false

    // Each crossover changes one surface only, on rounds 0 and 2. If the
    // first fractional transform is the trigger, its cost should move to
    // round 1 in the same renderer. Do not alter the spring or the input.
    private fun place(raw: Float, entry: Boolean, pixels: Float): Float {
        val snap = retained && when (probe) {
            Probe.ORIGINAL, Probe.PREPARED_ENTRY -> false
            Probe.LIVE -> !entry
            Probe.LIVE_CROSSOVER -> !entry && roundIndex != 1
            Probe.ENTRY_CROSSOVER -> entry && roundIndex != 1
        }
        // LIVE uses the host's production result, not a second implementation.
        // ORIGINAL remains a literal no-snap control. The preview stays independent.
        if (!entry) check(pixels == kotlin.math.round(raw))
        val applied = if (snap) pixels else raw
        val log = if (entry) previews else offsets
        if (log.size < 12000) log.add(longArrayOf(System.nanoTime(), raw.toRawBits().toLong(),
            applied.toRawBits().toLong(), if (snap) 1L else 0L, roundIndex.toLong(), if (retained) 1L else 0L))
        return applied
    }
    private val observePlacement: (Float, Float) -> Float = { raw, pixels -> place(raw, false, pixels) }
    private val observePreview: (Float) -> Float = { place(it, true, kotlin.math.round(it)) }

    private fun writeOffsets(file: File, entries: List<LongArray>) {
        file.writeText("at_ns,raw_px,applied_px,pixel_probe,round,retained\n" + entries.joinToString("\n") {
            "${it[0]},${Float.fromBits(it[1].toInt())},${Float.fromBits(it[2].toInt())},${it[3] == 1L},${it[4]},${it[5] == 1L}"
        })
    }

    // Keep the 37.2 listener out of the lower-API class verification path. These
    // reports are a separate source, never fabricated from the frame clock.
    @android.annotation.SuppressLint("NewApi")
    private object SurfaceReports {
        fun register(view: android.view.View, handler: Handler, out: MutableList<LongArray>): AutoCloseable? {
            val registration = view.rootSurfaceControl?.registerOnJankDataListener({ task -> handler.post(task) }) { reports ->
                for (report in reports) if (out.size < 12000) {
                    out.add(longArrayOf(report.vsyncId, report.presentTimeNanos, report.jankType.toLong(),
                        report.scheduledAppFrameTimeNanos, report.actualAppFrameTimeNanos))
                }
            } ?: return null
            // The platform handle isn't Closeable. Flush is best-effort: a late or
            // missing classification must never be treated as a presented frame.
            return AutoCloseable {
                try { registration.flush() } finally { registration.removeAfter(0L) }
            }
        }
    }
    private var page by mutableStateOf(false)
    private var idle: Boolean? = null
    private var mounted = 0
    private var released: Boolean? = null
    private var reads = 0
    private val count = 160
    private fun mark(name: String) {
        rich?.mark(name)
        val heap = Runtime.getRuntime()
        phases.add("$name,${System.nanoTime()},${heap.totalMemory() - heap.freeMemory()},${android.os.Debug.getNativeHeapAllocatedSize()}")
    }
    private fun prepare(db: SQLiteDatabase): IndexedChatHistory {
        val rows = List(count) { i -> ChatHistoryIndex.Row(i.toLong(), "answer-$i", "run-$i", "assistant", 0L, emptyList(), "row-$i") }
        db.execSQL("CREATE TABLE body(i INTEGER PRIMARY KEY, payload TEXT NOT NULL)")
        db.beginTransaction()
        try {
            for (row in rows) {
                val text = "Row **${row.seq}**\n\n" + "Read the full paragraph. ".repeat(1 + (row.seq % 5).toInt()) + "End ${row.seq}"
                val item = IndexedChatHistory.Content(listOf(ChatTurnUi.Assistant(row.id, finalText = text)),
                    emptyList(), emptyMap(), emptyList(), 2048L)
                db.execSQL("INSERT INTO body VALUES (?,?)", arrayOf<Any>(row.seq, PreparedHistoryCodec.encode(item)))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        mark("prepare")
        return IndexedChatHistory.prepare(ChatHistoryIndex(ConversationId("frame-probe"), rows), count, {}, load = { row ->
            reads++
            db.rawQuery("SELECT payload FROM body WHERE i=?", arrayOf(row.seq.toString())).use {
                check(it.moveToFirst())
                PreparedHistoryCodec.decode(it.getString(0))
            }
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> null })
    }
    private fun exercise(host: MainActivity, history: IndexedChatHistory, retain: Boolean) {
        val tag = if (retain) "retained_" else ""
        var chatMounts = 0
        val root = host.window.decorView
        val actions = ChatScreenActions()
        val work = rich
        val tail = listOf(ChatTurnUi.User("recent", "Recent"))
        val richTail = work?.let { it.Visit() }
        var push: PushRead? = null
        var stack: app.daiyu.android.ui.navigation.PageBackStackPath? = null
        var prepared: PageBackPreviewLayers.Frame? = null
        val request = ChatScrollRequest(1L)
        controlMain {
            check(!page)
            retained = retain
            roundIndex = -1
            idle = null
            mounted = 0
            richTail?.attach()
            mark(tag + "attach")
            host.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    val child = page
                    val chat: @Composable (Boolean) -> Unit = { _ ->
                        DisposableEffect(Unit) {
                            chatMounts++
                            onDispose { }
                        }
                        Box(Modifier.fillMaxSize().pageBackPreviewSource()) {
                            ChatMessageList(richTail?.turns ?: tail, actions, scrollRequest = request, indexedHistory = history,
                                indexedPrefixSize = count, onTurnComposed = { mounted++ })
                        }
                    }
                    PageBackGestureHost(if (child) "child" else "chat", child, true, false,
                        dispatchBack = { host.onBackPressedDispatcher.onBackPressed() },
                        backTargetKey = if (child) "chat" else null,
                        captureFromContent = !child, previewScopeKey = retain,
                        retainedRootKey = if (retain) "chat" else null,
                        retainedRootVisible = !child, retainedRootActive = !child,
                        liveReturnProbe = observePlacement, enterPreviewProbe = observePreview,
                        retainedRootIdentityKey = "chat", retainedRootContent = if (retain) chat else null,
                        // Measure the same freeze read, not a second capture. No extra frame callback.
                        previewCapture = { frame ->
                            val start = System.nanoTime()
                            if (prepareEntry && frame.key == "chat") prepared = frame
                            val read = push?.takeIf { frame.key == "chat" }
                            read?.let {
                                check(it.submitted == 0L)
                                it.source = frame
                                it.submitted = start
                            }
                            var returned = false
                            try {
                                frame.layer.toImageBitmap().also { returned = true }
                            } finally {
                                val end = System.nanoTime()
                                if (returned) read?.returned = end
                                captures.add(longArrayOf(start, end, if (returned) 1L else 0L))
                            }
                        }, onTransitionIdle = {
                            idle = child
                            if (!child) richTail?.onChatIdle()
                        }) {
                        if (!child && prepareEntry) {
                            val path = app.daiyu.android.ui.navigation.LocalPageBackStackPath.current
                            SideEffect { stack = path }
                        }
                        PageBackHandler(enabled = child) {
                            richTail?.commit(tag + "commit$roundIndex")
                            page = false
                        }
                        if (child) {
                            val read = push
                            val body = Modifier.fillMaxSize().background(Color.Blue)
                            if (read == null) Box(body) else {
                                val animated = LocalPageEntering.current
                                SideEffect { read.applied(animated) }
                                Box(body.onGloballyPositioned { read.child = it }.drawWithContent {
                                    drawContent()
                                    if (read.firstDraw == 0L) read.firstDraw = System.nanoTime()
                                })
                            }
                        } else if (!retain) chat(true)
                    }
                }
            }
        }
        if (work == null) {
            awaitControl("chat content attached") { idle == false && mounted > 1 && root.hasWindowFocus() }
        } else {
            awaitControl("rich tail prefix drawn") {
                idle == false && mounted > 0 && root.hasWindowFocus() && richTail?.prefixDrawn() == true
            }
        }
        Thread.sleep(450)
        fun drag(name: String, horizontal: Boolean, from: Float, to: Float, steps: Int, delay: Long) {
            var down = 0L
            fun event(action: Int, fraction: Float) = controlMain {
                check(root.isAttachedToWindow && root.hasWindowFocus())
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) { down = now; mark(tag + name) }
                if (action == MotionEvent.ACTION_UP) mark(tag + "${name}_up")
                val motion = MotionEvent.obtain(down, now, action, root.width * (if (horizontal) fraction else .55f),
                    root.height * (if (horizontal) .57f else fraction), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { check(root.dispatchTouchEvent(motion)) } finally { motion.recycle() }
            }
            event(MotionEvent.ACTION_DOWN, from)
            for (i in 1..steps) {
                Thread.sleep(delay)
                event(MotionEvent.ACTION_MOVE, from + (to - from) * i / steps)
            }
            event(MotionEvent.ACTION_UP, to)
        }
        if (retain && sustained) {
            // Independent clock window. Only finger-down intervals count; no settle,
            // navigation, host replacement or warmup frames go into these samples.
            val delivered = mounted
            repeat(66) { n ->
                val older = n % 2 == 0
                val first = if (older) .18f else .82f
                controlMain { consumedDrag = 0f }
                drag("travel$n", false, first, 1f - first, 32, 16L)
                controlMain {
                    travel += "$n,${n < 2},$older,$consumedDrag"
                    check(if (older) consumedDrag > 0f else consumedDrag < 0f) { "travel $n consumed $consumedDrag" }
                }
                Thread.sleep(650)
            }
            controlMain { check(mounted > delivered && !page && root.hasWindowFocus()) }
            // Keep the reference navigation workload in its own test, with the same
            // initial scroll position. This case only measures the archive gesture.
            return
        }
        repeat(3) { round ->
            controlMain { roundIndex = round }
            val initial = mounted
            val beforeScroll = work?.distance ?: 0f
            drag("older$round", false, .12f, .88f, 7, 10)
            Thread.sleep(900)
            val afterOlder = work?.distance ?: 0f
            drag("newer$round", false, .88f, .12f, 7, 10)
            Thread.sleep(900)
            controlMain {
                // A long single item can move without attaching another LazyColumn item.
                if (work == null) check(mounted > initial)
                else check(afterOlder > beforeScroll && work.distance < afterOlder) {
                    "${tag}round=$round missing consumed scroll: $beforeScroll $afterOlder ${work.distance}"
                }
                if ((work != null || probe == Probe.ORIGINAL) && Build.VERSION.SDK_INT < 28) {
                    push = PushRead(retain, round).also { pushes.add(it) }
                }
                if (prepareEntry) {
                    // Independent positive control for asynchronous renderers. Submit the real
                    // navigation copy before changing the route. No invented pixels or offsets.
                    prepared = null
                    mark(tag + "prepare_entry$round")
                    checkNotNull(stack).registry.freezeCurrent(listOf("child"))
                } else {
                    mark(tag + "enter$round"); idle = null; page = true
                }
            }
            if (prepareEntry) {
                awaitControl("final image for entry $round") {
                    prepared?.let { it.navigationFrozen && it.canDrawPreview && it.readyGeneration == it.generation &&
                        it.readySize == it.size && it.capture?.isCompleted == true } == true
                }
                controlMain {
                    val source = checkNotNull(prepared)
                    val pixels = checkNotNull(source.image)
                    val copy = checkNotNull(source.capture)
                    check(!page && source.key == "chat" && source.navigationFrozen && source.holdingForChild &&
                        source.readyGeneration == source.generation && source.readySize == source.size &&
                        source.canDrawPreview && copy.isCompleted && !copy.isCancelled)
                    // Check the *original* hold before committing. Re-arming a vetoed
                    // change must not let an intermediate live draw pass this probe.
                    val before = source.childChangeCaptured
                    preparedCommits.add("$retain,$round,$before,${source.generation},${System.nanoTime()}")
                    check(before == true) { "lost original hold: retained=$retain round=$round" }
                    checkNotNull(stack).registry.freezeCurrent(listOf("child"))
                    check(source.capture === copy && source.image === pixels && source.childChangeCaptured == true)
                    mark(tag + "enter$round"); idle = null; page = true
                }
            }
            awaitControl("entry complete") { idle == true && page }
            Thread.sleep(150)
            for (commit in listOf(false, true)) {
                controlMain {
                    released = null; idle = null
                    // The original cancellation has settled. No waiting or extra frame.
                    if (commit) push?.beforeBack()
                    if (commit && round == 1) richTail?.queueAppend()
                }
                drag(if (commit) "back$round" else "cancel$round", true, .05f, if (commit) .82f else .23f,
                    if (commit) 12 else 16, if (commit) 16L else 24L)
                awaitControl("release commit=$commit round=$round") { released == commit && page != commit && idle == page }
                Thread.sleep(180)
                // Do not attribute a delayed first layout to the next unchanged scroll.
                if (commit && round == 1 && richTail != null) {
                    awaitControl("appended final leaf drawn after idle") { richTail.suffixDrawn() }
                    controlMain { work?.mark(tag + "append_drawn") }
                }
            }
            controlMain {
                // Verify the actual lifetime rather than inferring it from the test label.
                check(chatMounts == (if (retain) 1 else round + 2)) { "${tag}round=$round mounts=$chatMounts" }
                mark(tag + "end$round")
            }
        }
        if (richTail != null) controlMain { richTail.verify() }
        check(reads == count)
    }
    fun testRealClockArchiveAndNavigation() = recordMotion(Probe.ORIGINAL)
    fun testRealClockPreparedEntry() = recordMotion(Probe.PREPARED_ENTRY)
    fun testRealClockSustainedHistory() {
        val previous = ChatGeometryTrace.replayScroll
        try {
            sustained = true
            ChatGeometryTrace.replayScroll = { dy, touch -> if (touch) consumedDrag += dy }
            recordMotion(Probe.ORIGINAL)
        } finally {
            ChatGeometryTrace.replayScroll = previous
            sustained = false
        }
    }
    fun testRealClockRetainedPixelProbe() = recordMotion(Probe.LIVE)
    fun testRealClockLiveCrossover() = recordMotion(Probe.LIVE_CROSSOVER)
    fun testRealClockEntryCrossover() = recordMotion(Probe.ENTRY_CROSSOVER)

    // Independent of the archive controls and the multi-lane acceptance workload.
    fun testRealClockRichTailWork() {
        val work = RichTailMotion()
        val previousScroll = ChatGeometryTrace.replayScroll
        work.start()
        try {
            rich = work
            ChatGeometryTrace.replayScroll = { delta, _ -> work.scroll(delta) }
            recordMotion(Probe.LIVE)
        } finally {
            ChatGeometryTrace.replayScroll = previousScroll
            rich = null
            work.finish(File(instrumentation.targetContext.getExternalFilesDir(null), "visual-diagnostics/motion"))
        }
        work.verify()
    }

    private fun recordMotion(mode: Probe) {
        probe = mode
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChatApplication
        val enabled = HardwareRendererCompat.isDrawingEnabled()
        val dir = File(context.getExternalFilesDir(null), "visual-diagnostics/motion").apply { check(isDirectory || mkdirs()) }
        val file = File.createTempFile("motion-", ".db", context.cacheDir)
        val history = try { SQLiteDatabase.openOrCreateDatabase(file, null).use { prepare(it) } }
            finally { SQLiteDatabase.deleteDatabase(file) }
        mark("prepared")
        RunControlFixture(context).use { fixture ->
            awaitControl("fixture ready") { fixture.controller.ready }
            val original = app.controller
            val worker = HandlerThread("motion-metrics").apply { start() }
            val listener = Window.OnFrameMetricsAvailableListener { _, f, drops ->
                if (frames.size < 12000) frames.add(longArrayOf(f.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    f.getMetric(FrameMetrics.TOTAL_DURATION), if (Build.VERSION.SDK_INT >= 31) f.getMetric(FrameMetrics.DEADLINE) else -1L,
                    f.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION), f.getMetric(FrameMetrics.ANIMATION_DURATION),
                    f.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION), f.getMetric(FrameMetrics.DRAW_DURATION),
                    f.getMetric(FrameMetrics.SYNC_DURATION), f.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                    f.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION), drops.toLong(), f.getMetric(FrameMetrics.FIRST_DRAW_FRAME),
                    if (Build.VERSION.SDK_INT >= 36) f.getMetric(FrameMetrics.FRAME_TIMELINE_VSYNC_ID) else -1L,
                    if (Build.VERSION.SDK_INT >= 31) f.getMetric(FrameMetrics.GPU_DURATION) else -1L,
                    f.getMetric(FrameMetrics.INPUT_HANDLING_DURATION), f.getMetric(FrameMetrics.VSYNC_TIMESTAMP)))
            }
            var host: MainActivity? = null
            var attached = false
            var surfaceRegistration: AutoCloseable? = null
            val priorRelease = ChatGeometryTrace.replayRelease
            try {
                if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
                controlMain { app.controller = fixture.controller }
                val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                host = activity
                controlMain {
                    activity.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper))
                    attached = true
                    if (Build.VERSION.SDK_INT >= 37 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
                        surfaceRegistration = SurfaceReports.register(activity.window.decorView, Handler(worker.looper), surfaceReports)
                    }
                    ChatGeometryTrace.replayRelease = { _, _, commit -> released = commit }
                }
                // Same input, host, capture source, scale and gesture sequence. Production
                // keeps its chat root mounted; a replaced root is a separate control.
                exercise(activity, history, retain = true)
                if (!sustained) exercise(activity, history, retain = false)
            } finally {
                ChatGeometryTrace.replayRelease = priorRelease
                try {
                    controlMain {
                        surfaceRegistration?.close()
                        if (attached) host?.window?.removeOnFrameMetricsAvailableListener(listener)
                        host?.finish()
                    }
                    awaitControl("motion host destroyed") { host?.isDestroyed != false }
                } finally {
                    controlMain { app.controller = original }
                    if (!enabled) HardwareRendererCompat.setDrawingEnabled(false)
                    worker.quitSafely(); worker.join(5000)
                    check(!worker.isAlive)
                    if (sustained) File(dir, "history-travel.csv").writeText(
                        "index,warmup,older,consumed_px\n" + travel.joinToString("\n"))
                    writeOffsets(File(dir, "live-offsets.csv"), offsets)
                    writeOffsets(File(dir, "preview-offsets.csv"), previews)
                    if (preparedCommits.isNotEmpty()) File(dir, "prepared-entries.csv").writeText(
                        "retained,round,preflight_held,generation,commit_ns\n" + preparedCommits.joinToString("\n"))
                    if (pushes.isNotEmpty()) File(dir, "entry-gates.csv").writeText(
                        "retained,round,submitted_ns,pending_at_apply_ns,first_draw_ns,returned_ns,ready,aligned,entering,fallback\n" +
                            pushes.joinToString("\n") { p -> with(p) {
                                "$retained,$round,$submitted,$pendingAtApply,$firstDraw,$returned,$ready,$aligned,$entering,${fallback()}"
                            } })
                    File(dir, "surface-reports.csv").writeText("surface_token,present_ns,jank_type,scheduled_app_ns,app_frame_ns\n" +
                        surfaceReports.joinToString("\n") { it.joinToString(",") })
                    File(dir, "captures.csv").writeText("start_ns,end_ns,returned\n" +
                        captures.joinToString("\n") { it.joinToString(",") })
                    File(dir, "phases.csv").writeText("phase,start_ns,java_bytes,native_bytes\n" + phases.joinToString("\n"))
                    File(dir, "frames.csv").writeText("vsync_ns,total,deadline,delay,animation,layout,draw,sync,commands,swap,lost,first,surface_token,gpu,input,actual_vsync_ns\n" +
                        frames.joinToString("\n") { it.joinToString(",") })
                }
            }
            check(frames.any { it[0] > 0L && it[1] > 0L })
            check(surfaceReports.size < 12000)
            if (sustained) {
                val times = phases.associate { it.substringBefore(',') to it.split(',')[1].toLong() }
                check(travel.size == 66 && frames.size < 12000)
                val duration = (2..65).sumOf { n ->
                    val begin = times.getValue("retained_travel$n")
                    val end = times.getValue("retained_travel${n}_up")
                    check(end > begin && frames.any { it[0] in begin until end && it[1] > 0L })
                    end - begin
                }
                check(duration >= 30_000_000_000L)
                return@use
            }
            if (prepareEntry) {
                check(preparedCommits.size == 6)
                for (held in 0L..1L) for (round in 0L..2L) {
                    val steps = previews.filter { it[5] == held && it[4] == round }.map { Float.fromBits(it[2].toInt()) }
                    val snapped = held == 1L && mode == Probe.ENTRY_CROSSOVER && round != 1L
                    check(steps.distinct().size >= 2 && (if (snapped) steps.all { it == kotlin.math.round(it) }
                        else steps.any { it != kotlin.math.round(it) })) {
                        "no actual prepared transition: retained=$held round=$round"
                    }
                }
            }
            for (log in listOf(offsets, previews)) {
                if (log === previews && log.isEmpty() && (rich != null || mode == Probe.ORIGINAL) &&
                    Build.VERSION.SDK_INT < 28) {
                    // Match PageEnterActivityTest's pre-28 branch, but prove the pending
                    // read, final pixels and unmoved destination on every visit first.
                    check(pushes.size == 6 && pushes.all { it.fallback() }) { "unproven push fallback; see entry-gates.csv" }
                    for (retain in listOf(true, false)) check(pushes.filter { it.retained == retain }.map { it.round } == listOf(0, 1, 2))
                    continue
                }
                check(log.isNotEmpty() && log.size < 12000) {
                    "missing/overflowed transforms: live=${offsets.size} entry=${previews.size} mode=$mode"
                }
                for (entry in log) {
                    val raw = Float.fromBits(entry[1].toInt())
                    val actual = Float.fromBits(entry[2].toInt())
                    check(actual.isFinite() && kotlin.math.abs(actual - raw) <= 0.5f)
                    check(if (entry[3] == 1L) actual == kotlin.math.round(raw) else actual == raw)
                    check(entry[5] == 1L || entry[3] == 0L)
                }
                for (round in 0L..2L) {
                    val rows = log.filter { it[5] == 1L && it[4] == round }
                    val snapped = if (log === offsets) mode == Probe.LIVE ||
                        mode == Probe.LIVE_CROSSOVER && round != 1L else mode == Probe.ENTRY_CROSSOVER && round != 1L
                    check(rows.any { val raw = Float.fromBits(it[1].toInt()); raw != kotlin.math.round(raw) })
                    check(rows.all { (it[3] == 1L) == snapped })
                }
            }
        }
    }
}
