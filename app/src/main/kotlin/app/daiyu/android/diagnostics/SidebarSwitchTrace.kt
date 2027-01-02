package app.daiyu.android.diagnostics

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal fun interface SidebarSwitchListDrawObserver {
    operator fun invoke(describe: SidebarSwitchDescription)
}

internal fun interface SidebarSwitchDescription {
    operator fun invoke(trace: SidebarSwitchTrace?): String
    // Passive observers can still read the layout without a selection or a recording sink.
    operator fun invoke(): String = invoke(null)
}

/** Per-selection timer. The worker checks a main-queue pulse even if no frame or ANR is reported. */
internal class SidebarSwitchTrace(private val owner: String, private val mount: Long) {
    private val token = nextToken.incrementAndGet()
    private val started = SystemClock.uptimeMillis()
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean()
    @Volatile private var phase = "click"
    @Volatile private var pendingPulse = NO_PULSE
    private var shownGeneration: Long? = null // main thread only
    // Test-only one shot, bound to this exact selection. Independent of the watchdog's
    // deadline and rate-limited geometry sink. Never acknowledges a timed-out selection.
    internal var replayDraw: ((Long, Boolean) -> Unit)? = null
    private var firstDrawObserved = false
    private var projectionReadyObserved = false
    private var lastPageFlags: Long? = null // main thread only
    private var lastListFlags: Long? = null // main thread only
    private var lastListMissing = -1 // main thread only
    private var lastListHasViewport = false // main thread only
    private var listSamples = 0 // main thread only
    private var motionUntil = 0L // main thread only
    private var nextMotionAt = 0L
    private var motionSamples = 0
    private var lastMotion: String? = null
    private var firstHistorySwipe = -1L
    private var firstHistoryEdge = false
    private var firstHistoryVisible = false
    private var firstHistoryRelease = false
    private var firstHistoryDone = false
    // Passed only to the existing draw observer; skip formatting the full geometry outside its window.
    internal var historyProbeOnly = false
        private set
    internal var captureFirstHistorySwipe = false
        private set
    // One passive probe per authorized selection, not one per changed geometry sample.
    private var replySampleStarted = false
    internal fun beginReplySample(): Long? {
        if (replySampleStarted || !captureGeometry) return null
        replySampleStarted = true
        return token
    }
    private var drawOrdinal = 0
    private var geometrySamples = 0
    private var previousGeometry: List<Pair<String, Any?>>? = null
    internal val captureGeometry: Boolean get() = geometrySamples < GEOMETRY_SAMPLES && ChatGeometryTrace.active
    private var stackSamples = 0 // worker only
    private var nextSampleAt = started
    private val sampleCounts = IntArray(3) // initial placement, aligned, ready
    private var workGroup = 0 // worker only; never retain sampled frames
    private val pulse = Runnable { pendingPulse = NO_PULSE }
    private val watchdog = worker.scheduleWithFixedDelay(::checkMain, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)

    init { log("click") }

    fun stage(name: String, attempt: Int, detail: String = "") {
        if (closed.get()) return
        phase = name
        if (attempt < 2) log(name, "attempt=$attempt $detail")
    }

    @Volatile private var landing: SidebarLandingWork? = null

    fun bindWork(drawnOwner: String?, generation: Long, report: ChatPresentationObserver): ChatPresentationObserver {
        val work = landing ?: return report
        if (drawnOwner != owner || shownGeneration != generation || closed.get()) return report
        return SidebarLandingWork.Progress(work, report)
    }

    fun published(generation: Long, attempt: Int) {
        shownGeneration = generation
        landing = ScrollTextTiming.replay?.let { SidebarLandingWork(it, closed) }
            ?: if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && replayDraw != null)
                SidebarLandingWork(null, closed) else null
        stage("published", attempt)
    }

    // The drawer may already be closed. Keep the accepted read and first draw
    // on the selection's clock independently of the open-drawer geometry probe.
    fun readPublished(timing: app.daiyu.android.storage.RecentReadTiming, attempt: Int,
        imageWrites: Long, videoWrites: Long) {
        if (closed.get()) return
        if (ScrollTextTiming.replay != null) with(timing) {
            log("recent_cost", "attempt=$attempt draft=$draftUs conversation=$conversationUs open=$openUs " +
                "begin=$beginUs tracked=$tracked service=$serviceUs checkpoint=$checkpointUs archive=$archiveUs " +
                "lookup=$lookupUs memory=$memoryHit metadata=$metadataUs scan=$scanUs sizes=$sizesUs " +
                "hits=$hits hit=$hitUs rebuilds=$rebuilds rebuild=$rebuildUs finish=$finishUs end=$endUs total=$totalUs ${sources()}")
        }
        if (!ChatGeometryTrace.active) return
        ChatGeometryTrace.sample("sidebar_switch_read", "switch" to token, "attempt" to attempt,
            "since_click_ms" to SystemClock.uptimeMillis() - started, "read_us" to timing.totalUs,
            "read_only" to timing.readOnly, "dispatch_us" to timing.dispatchUs,
            "prepare_us" to timing.prepareUs, "timeline_us" to timing.timelineUs,
            "markdown_us" to timing.markdownUs, "receipts_us" to timing.receiptsUs,
            "model_us" to timing.modelUs, "return_us" to timing.returnUs, "publish_us" to timing.publishUs,
            "draft_wait_us" to timing.draftUs, "conversation_us" to timing.conversationUs,
            "open_us" to timing.openUs, "begin_us" to timing.beginUs, "lookup_us" to timing.lookupUs,
            "memory_hit" to timing.memoryHit, "metadata_us" to timing.metadataUs,
            "metadata_cpu_us" to timing.metadataCpuUs, "scan_us" to timing.scanUs, "scan_rows" to timing.scanRows,
            "sizes_us" to timing.sizesUs, "sizes_rows" to timing.sizesRows,
            "admission_us" to timing.admissionUs, "selected_us" to timing.selectedUs,
            "timeline_version_us" to timing.timelineVersionUs, "timeline_anchors_us" to timing.timelineAnchorsUs,
            "timeline_query_us" to timing.timelineQueryUs,
            "hit_rows" to timing.hits, "hit_us" to timing.hitUs,
            "rebuild_rows" to timing.rebuilds, "rebuild_us" to timing.rebuildUs,
            "finish_us" to timing.finishUs, "end_us" to timing.endUs,
            "image_write_attempts" to imageWrites, "video_write_attempts" to videoWrites)
    }

    // Index and expanded-window commits can follow firstDraw (which stops the watchdog),
    // or coalesce before a single draw. Keep these sparse main-thread events separate.
    internal fun historyPublished(drawnOwner: String?, generation: Long, stage: String,
        rows: Int?, deferred: Int?, prefix: Int, turns: Int) {
        if (drawnOwner != owner || shownGeneration != generation || !ChatGeometryTrace.active) return
        val elapsed = SystemClock.uptimeMillis() - started
        if (elapsed >= LIMIT_MS || closed.get() && !firstDrawObserved) return
        ChatGeometryTrace.sample("sidebar_switch_history", "switch" to token, "since_click_ms" to elapsed,
            "stage" to stage, "after_first_draw" to firstDrawObserved, "source_rows" to rows,
            "deferred_rows" to deferred, "history_prefix" to prefix, "turn_count" to turns)
    }

    internal enum class HistoryWork {
        NEAR_ALIGNED, NEAR_EMPTY, NEAR_AMBIGUOUS, NEAR_FAILURE, NEAR_DISCONTINUOUS,
        QUEUED, LOCK_WAIT, NEAR_INDEX_SCAN, NEAR_INDEX_READY, NEAR_UNAVAILABLE, INDEX_SCAN, INDEX_READY, NEAR_CONTENT, NEAR_MARKDOWN, NEAR_MEDIA,
        NEAR_PREPARED, OLDER_CONTENT, OLDER_MARKDOWN, OLDER_MEDIA, FULL_CONTENT, FULL_MARKDOWN,
        FULL_MEDIA, READ_READY, READ_FAILED, NEAR_ATTACHED, INDEX_ATTACHED, NEAR_REJECTED, INDEX_REJECTED,
        EXPANSION_WAIT, EXPANSION_READ, EXPANSION_READY, EXPANSION_FAILED, EXPANSION_ATTACHED
    }

    // The draw watchdog stops at first paint; deferred history has a separate clock window.
    // Only fixed stage names, ordinal attempts and optional numbers are recorded.
    internal fun historyWork(stage: HistoryWork, attempt: Int, rows: Int? = null,
        indexStats: app.daiyu.android.storage.IndexReadStats? = null) {
        if (attempt !in 0..1) return
        val elapsed = SystemClock.uptimeMillis() - started
        if (elapsed >= HISTORY_WORK_LIMIT_MS) return
        // The first-draw watchdog may already be closed, and ordinary Release has no frame sink.
        when (stage) {
            HistoryWork.QUEUED, HistoryWork.LOCK_WAIT, HistoryWork.NEAR_INDEX_SCAN,
            HistoryWork.NEAR_EMPTY, HistoryWork.NEAR_AMBIGUOUS, HistoryWork.NEAR_FAILURE, HistoryWork.NEAR_DISCONTINUOUS,
            HistoryWork.NEAR_INDEX_READY, HistoryWork.NEAR_UNAVAILABLE, HistoryWork.NEAR_PREPARED,
            HistoryWork.NEAR_ATTACHED, HistoryWork.NEAR_REJECTED,
            HistoryWork.INDEX_SCAN, HistoryWork.INDEX_READY, HistoryWork.INDEX_ATTACHED,
            HistoryWork.INDEX_REJECTED, HistoryWork.READ_READY, HistoryWork.READ_FAILED,
            HistoryWork.EXPANSION_ATTACHED, HistoryWork.EXPANSION_FAILED ->
                log("history_work", "stage=${stage.name} attempt=$attempt rows=$rows" +
                    if (stage == HistoryWork.NEAR_INDEX_READY && indexStats != null)
                        indexStats.diagnosticFields().joinToString(" ", prefix = " ") { "${it.first}=${it.second}" }
                    else "")
            else -> Unit
        }
        if (!ChatGeometryTrace.active) return
        ChatGeometryTrace.sample("sidebar_history_work", "switch" to token, "attempt" to attempt,
            "since_click_ms" to elapsed, "stage" to stage.name, "rows" to rows,
            *(indexStats?.diagnosticFields() ?: emptyArray()))
    }

    fun presentation(drawnOwner: String?, generation: Long, kind: ChatPresentationPhase, snapshot: ChatPresentationSnapshot) {
        if (drawnOwner != owner || shownGeneration != generation) return
        val flags = snapshot.flags
        fun bit(mask: Long) = flags and mask != 0L
        val closedBeforeDraw = closed.get() && !firstDrawObserved
        // A committed sidebar page may draw before its visible Markdown projections finish.
        // Observe the existing list readiness signal without requesting layout or another draw.
        if (!closedBeforeDraw && !projectionReadyObserved && kind == ChatPresentationPhase.LIST &&
            SystemClock.uptimeMillis() - started < LIMIT_MS && snapshot.width > 0 && snapshot.height > 0 &&
            bit(1) && !bit(2) && !bit(4) && bit(8) && bit(16) && bit(32) && bit(128) &&
            (bit(64) || bit(512)) && snapshot.missing == 0) {
            projectionReadyObserved = true
            log("visible_projection_ready", "rows=${snapshot.rows} empty=${bit(64)} afterFirstDraw=$firstDrawObserved")
        }
        if (closed.get()) return
        when (kind) {
            ChatPresentationPhase.PAGE -> {
                if (flags == lastPageFlags) return
                lastPageFlags = flags
                landing?.pageReady = bit(32)
                landing?.mark(if (bit(128)) "commit" else if (bit(32)) "ready" else if (bit(64)) "placed" else "page")
                phase = "page_handoff"
                log(phase, "laidOut=${bit(64)} ready=${bit(32)} committed=${bit(128)} inputOwned=${bit(16)} " +
                    "active=${bit(4)} parentReady=${bit(8)} routeVisible=${bit(256)} resumed=${bit(512)}")
            }
            ChatPresentationPhase.LIST -> {
                val hasViewport = snapshot.width > 0 && snapshot.height > 0
                if (flags == lastListFlags && snapshot.missing == lastListMissing && hasViewport == lastListHasViewport) return
                lastListFlags = flags
                lastListMissing = snapshot.missing
                lastListHasViewport = hasViewport
                phase = "list_readiness"
                if (listSamples >= 16) return
                listSamples++
                landing?.mark(if (bit(4)) "pending" else "position", snapshot.missing)
                log(phase, "historyReady=${bit(1)} retaining=${bit(2)} positionPending=${bit(4)} " +
                    "active=${bit(8)} resumed=${bit(32)} empty=${bit(64)} scrollSettled=${bit(128)} " +
                    "visible=${bit(512)} projectionMissing=${snapshot.missing} rows=${snapshot.rows} " +
                    "viewport=${snapshot.width}x${snapshot.height} historyGap=${snapshot.historyGap}" +
                    (landing?.let { " " + it.costs() } ?: ""))
            }
            else -> Unit
        }
    }

    private val swipeWindow = SidebarSwipeWindow()
    internal fun captureSplice(gesture: Long) = captureFirstHistorySwipe && gesture == firstHistorySwipe &&
        !firstHistoryDone && swipeWindow.open && ChatGeometryTrace.active

    internal fun spliceDraw(draw: SidebarSwipeDraw) {
        swipeWindow.accept(draw) { reason, before, after ->
            val from = before.toString()
            val to = after.toString()
            // Keep logcat independent of the shared per-second detail budget on busy frames.
            log("history_splice", "gesture=$firstHistorySwipe reason=$reason before=$from after=$to")
            ChatGeometryTrace.sample("sidebar_history_splice", "switch" to token, "gesture" to firstHistorySwipe,
                "reason" to reason, "gap_ns" to after.ns - before.ns, "before" to from, "after" to to)
        }
    }

    // Sparse milestones from frames actually drawn, not an assertion that the physical edge was hit.
    internal fun firstHistoryFrame(gesture: Long, towardOlder: Boolean, pressed: Boolean,
        scrolling: Boolean, canBack: Boolean, prefix: Int, archive: String, exposed: Boolean,
        index: Int, offset: Int, pointerY: Int, innerOffset: Int) {
        if (firstHistorySwipe == -1L && !towardOlder) return
        if (firstHistorySwipe != -1L && gesture != firstHistorySwipe) {
            firstHistoryDone = true
            return
        }
        val first = firstHistorySwipe == -1L
        firstHistorySwipe = gesture
        val edge = !canBack && !firstHistoryEdge
        val visible = exposed && !firstHistoryVisible
        val release = !pressed && !firstHistoryRelease
        if (!(first || edge || visible || release)) return
        firstHistoryEdge = firstHistoryEdge || edge
        firstHistoryVisible = firstHistoryVisible || visible
        firstHistoryRelease = firstHistoryRelease || release
        firstHistoryDone = firstHistoryEdge && firstHistoryVisible && firstHistoryRelease
        log("first_history_swipe", "gesture=$gesture start=$first edgeFrame=$edge oldVisible=$visible " +
            "release=$release pressed=$pressed scrolling=$scrolling canBack=$canBack archive=$archive " +
            "prefix=$prefix first=$index:$offset dy=$pointerY innerOffset=$innerOffset")
    }

    /** Starts in the authorized list draw, before the host acknowledges that same frame. */
    fun listDraw(drawnOwner: String?, generation: Long, describe: SidebarSwitchDescription) {
        if (drawnOwner != owner || shownGeneration != generation) return
        val now = SystemClock.uptimeMillis()
        if (motionUntil == 0L) {
            if (closed.get()) return
            motionUntil = now + MOTION_WINDOW_MS
        }
        val motionOpen = now <= motionUntil
        captureFirstHistorySwipe = firstDrawObserved && !firstHistoryDone && now - started <= FIRST_SWIPE_WINDOW_MS
        // Keep detailed logcat throttled; only the sparse probe outlives that draw window.
        val skipLog = !motionOpen || motionSamples >= MOTION_SAMPLES || now < nextMotionAt
        historyProbeOnly = skipLog && (!motionOpen || !captureGeometry)
        if (historyProbeOnly && !captureFirstHistorySwipe) return
        if (!historyProbeOnly) drawOrdinal++
        val details = describe(this)
        if (skipLog) return
        nextMotionAt = now + MOTION_INTERVAL_MS
        if (details == lastMotion) return
        lastMotion = details
        motionSamples++
        log("list_draw_geometry", details)
    }

    // Called only inside the admitted draw, under Snapshot.withoutReadObservation. Compare
    // adjacent draws only: A -> B -> A must retain both the excursion and the return.
    internal fun recordSwitchGeometry(vararg fields: Pair<String, Any?>) {
        if (!captureGeometry || previousGeometry == fields.asList()) return
        previousGeometry = fields.asList()
        geometrySamples++
        ChatGeometryTrace.sample("sidebar_switch_draw", "switch" to token, "draw" to drawOrdinal,
            "sample" to geometrySamples, "since_click_ms" to (SystemClock.uptimeMillis() - started), *fields)
    }

    fun firstDraw(drawnOwner: String?, generation: Long, sidebarOpen: Boolean): Boolean {
        if (drawnOwner != owner || shownGeneration != generation) return false
        replayDraw?.let { report ->
            replayDraw = null
            report(System.nanoTime(), closed.get())
        }
        if (closed.get()) return false
        if (sidebarOpen && motionUntil == 0L) motionUntil = SystemClock.uptimeMillis() + MOTION_WINDOW_MS
        firstDrawObserved = finish("first_draw", "drawerOpen=$sidebarOpen")
        if (firstDrawObserved) landing?.let { work ->
            work.mark("draw")
            log("landing_cost", work.costs())
            if (ScrollTextTiming.replay != null) log("landing_work", work.describe())
        }
        if (firstDrawObserved && ChatGeometryTrace.active) ChatGeometryTrace.sample("sidebar_switch_first_draw",
            "switch" to token, "since_click_ms" to SystemClock.uptimeMillis() - started, "drawer_open" to sidebarOpen)
        return firstDrawObserved
    }

    /** Submission after the Compose draw, not proof of which pixels the display showed. */
    fun observeWindowSubmission(view: View, stillSelectedWithDrawerOpen: () -> Boolean) {
        if (Build.VERSION.SDK_INT < 29 || !view.isHardwareAccelerated || !view.isAttachedToWindow) {
            log("window_submission_unavailable")
            return
        }
        val tree = view.viewTreeObserver
        if (!tree.isAlive) return
        val awaiting = AtomicBoolean(true)
        val callback = Runnable {
            val committedAt = SystemClock.uptimeMillis() - started
            main.post {
                if (awaiting.compareAndSet(true, false)) log("window_submitted",
                    "submittedMs=$committedAt sameSelectionAndDrawer=${stillSelectedWithDrawerOpen()}")
            }
        }
        tree.registerFrameCommitCallback(callback)
        // Do not request another draw: doing so could hide a missing invalidation.
        main.postDelayed({
            if (awaiting.compareAndSet(true, false)) {
                if (tree.isAlive) tree.unregisterFrameCommitCallback(callback)
                log("window_submission_unobserved", "sameSelectionAndDrawer=${stillSelectedWithDrawerOpen()}")
            }
        }, 2_000L)
    }

    fun finish(reason: String, detail: String = ""): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        watchdog.cancel(false)
        main.removeCallbacks(pulse)
        log(reason, "lastStage=$phase $detail")
        return true
    }

    // Coarse samples, not wall time attribution. No stack, class name, row or
    // user-supplied text is copied into the replay or the watchdog log.
    private fun stallKind(stack: Array<StackTraceElement>, state: Thread.State): String {
        if (landing?.detail != null) workGroup = sampledWork(stack)
        if (state == Thread.State.BLOCKED) return "monitor"
        if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return "waiting"
        for (i in 0 until minOf(stack.size, 18)) {
            val frame = stack[i]
            val name = frame.className
            when {
                name.startsWith("android.database.") || name.contains(".storage.") -> return "storage"
                name.startsWith("android.text.") || name.contains(".text.") || name.contains("Markdown") -> return "text"
                name.contains(".LazyList") || name.contains(".LazyLayout") -> return "lazy"
                name.contains(".history.") || name.contains("History") -> return "history"
                frame.methodName.startsWith("measure") || frame.methodName.startsWith("place") -> return "layout"
                name.startsWith("androidx.compose.runtime.") -> return "compose"
                name.startsWith("android.graphics.") || frame.methodName.startsWith("draw") -> return "draw"
            }
        }
        return "other"
    }

    // Classify the nearest known app frame, independently of the top framework frame.
    // 0 unknown (including stripped names); 1 indexed, 2 archive, 3 text, 4 workflow,
    // 5 list, 6 page, 7 storage, 8 activity. Only the integer leaves this worker.
    private fun sampledWork(stack: Array<StackTraceElement>): Int {
        for (i in 0 until minOf(stack.size, 128)) {
            val name = stack[i].className
            if (!name.startsWith("app.daiyu.android.")) continue
            when {
                name.contains(".IndexedHistory") -> return 1
                name.contains(".Archive") || name.contains(".ReplySegment") -> return 2
                name.contains("Markdown") || name.contains(".WindowedTable") -> return 3
                name.contains("Workflow") || name.contains(".WorkProcess") || name.contains("Reasoning") -> return 4
                name.contains(".ChatMessageList") || name.contains(".StreamingTail") -> return 5
                name.contains(".ChatPage") || name.contains(".ChatScreen") -> return 6
                name.contains(".storage.") || name.contains(".context.") -> return 7
                name.contains(".MainActivity") -> return 8
            }
        }
        return 0
    }

    private fun checkMain() {
        if (closed.get()) return
        val now = SystemClock.uptimeMillis()
        val sent = pendingPulse
        val waiting = if (sent == NO_PULSE) 0L else now - sent
        val work = landing
        val slot = if (work?.detail != null) work.sampleStage() else -1
        val coarse = waiting >= STALL_MS && stackSamples < 2
        // The first two samples keep the ordinary cap. Only the isolated replay
        // can spend another two slots per stage. Never take two stacks per tick.
        val extra = waiting >= STALL_MS && stackSamples < 8 && slot >= 0 && sampleCounts[slot] < 2
        if ((coarse || extra) && now >= nextSampleAt && now - started < LIMIT_MS) {
            val kind = stallKind(main.looper.thread.stackTrace, main.looper.thread.state)
            if (pendingPulse == sent && !closed.get()) {
                stackSamples++
                nextSampleAt = now + STALL_MS
                if (slot >= 0) sampleCounts[slot]++
                val group = if (slot >= 0 && work === landing && work?.sampleStage() == slot) {
                    "workStage=$slot workGroup=$workGroup "
                } else ""
                Log.w(TAG, "mount=$mount switch=$token phase=main_stall stage=$phase ms=${now - started} " +
                    "mainQueueWaitMs=$waiting stallKind=$kind " + group + work?.placement().orEmpty())
            }
        }
        if (now - started >= LIMIT_MS) {
            finish("no_first_draw", "mainQueueWaitMs=$waiting stallSamples=$stackSamples " + landing?.placement().orEmpty())
        } else if (sent == NO_PULSE && !closed.get()) {
            pendingPulse = now
            main.post(pulse)
            if (closed.get()) main.removeCallbacks(pulse)
        }
    }

    private fun log(event: String, detail: String = "") {
        Log.i(TAG, "mount=$mount switch=$token phase=$event ms=${SystemClock.uptimeMillis() - started} $detail")
    }

    private companion object {
        const val TAG = "DaiyuChatSwitch"
        const val NO_PULSE = -1L
        const val TICK_MS = 250L
        const val STALL_MS = 750L
        const val LIMIT_MS = 12_000L
        const val HISTORY_WORK_LIMIT_MS = 60_000L
        const val MOTION_WINDOW_MS = 1_200L
        const val FIRST_SWIPE_WINDOW_MS = 12_000L
        const val MOTION_INTERVAL_MS = 32L
        const val MOTION_SAMPLES = 24
        const val GEOMETRY_SAMPLES = 96
        val nextToken = AtomicLong()
        val worker = ScheduledThreadPoolExecutor(1) { action -> Thread(action, "daiyu-chat-switch") }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }
}
