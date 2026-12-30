package app.daiyu.android

import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ChatGeometryTrace.BodyPace
import app.daiyu.android.diagnostics.ChatGeometryTrace.PaintBinding
import app.daiyu.android.diagnostics.ChatGeometryTrace.PaintStage
import app.daiyu.android.domain.Conversation
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.ToolActivityUi
import app.daiyu.android.ui.screens.chat.conversation.replayPreparing
import org.json.JSONArray
import org.json.JSONObject

/** Main-thread only while sampling. No retained coordinates, text, call names or model output. */
internal class WorkflowPaintProbe(private val conversations: List<Conversation>,
    private val sessions: List<ControlledPerformanceModel.Session>,
    override val expandCards: Boolean = false) : ChatGeometryTrace.WorkflowPaint, AutoCloseable {
    private class Card {
        var open = false
        var closed = false
        var lastHeight = 0
        var shrinking = false
        var chars = 0
        var lastThought: Long? = null
        val advancing = mutableSetOf<Long>()
    }
    private val cards = mutableMapOf<Long, Card>()
    private val advancedInk = mutableSetOf<Long>()
    private var foreground: (() -> Boolean)? = null
    private var flingFocus: (() -> Boolean)? = null
    private var flingRow: String? = null
    @Volatile private var fling: ReplayFlowWindow.Fling? = null
    // Begins after the live window's main-thread finish barrier. The driver
    // only hands off a passive counter; no additional event, invalidation or wait.
    fun beginFling() {
        val focused = flingFocus ?: return
        if (expandCards) fling = ReplayFlowWindow.Fling(lane, sessions[lane], flingRow, focused)
    }
    fun endFling(): JSONObject? {
        val current = fling
        fling = null
        return current?.finish()
    }
    override val sampleHandoffTiming = !expandCards && conversations.size == 5
    private var handoffTiming: WorkflowHandoffTiming? = null
    private var lane = -1
    private var visit = -1
    private var readyStart = 0
    private var dispatchStart = 0
    private var producedStart = 0
    private var roundStart = 0
    // Slots never slide with completed: a later round's draw cannot fill an earlier gap.
    // Six batches cover the two preceding rounds plus this 15 s visit (96 + 32 ticks/round).
    private class PaintPath {
        var retained = 0
        var attached = 0
        var detached = 0
        var placed = 0
        var unlocated = 0
        var empty = 0
        var clipped = 0
        var noInk = 0

        // Masks describe observations, not mutually exclusive states. An earlier
        // clipped draw can coexist with a later qualifying draw of the same item.
        fun report(qualified: Int) = JSONObject(mapOf(
            "at_start" to retained, "attached" to attached, "detached" to detached, "placed" to placed,
            "draw_attempt" to (unlocated or empty or clipped or noInk or qualified),
            "unlocated" to unlocated, "empty_size" to empty, "clipped" to clipped,
            "no_ink" to noInk, "qualified" to qualified))
    }
    private class Preparing(val first: Int) {
        var focusedAtStart = false
        var overflowStart = 0L
        var untrackedAtStart = 0
        val headerPath = PaintPath()
        val thoughtPath = PaintPath()
        var thoughtOpen = 0
        var thoughtBlocked = 0
        var thoughtInk = 0
        fun thoughtBit(round: Int) = if (round - first in 0..5) 1 shl (round - first) else 0
        // Slot (round relative to first, tool index) never moves during a visit.
        // First observations in ms, not receipts. A zero denotes no observation.
        private val times = Array(30) { LongArray(6) }
        fun stamp(bit: Int, phase: Int, startNs: Long) {
            if (bit == 0) return
            val timesForCall = times[Integer.numberOfTrailingZeros(bit)]
            if (timesForCall[phase] == 0L) timesForCall[phase] = 1L + (System.nanoTime() - startNs) / 1_000_000L
        }
        fun timingRows() = JSONArray().apply {
            times.forEachIndexed { slot, ms ->
                if (ms.any { it != 0L }) {
                    val values = JSONArray().put(first + slot / 5).put(slot % 5)
                    for (value in ms) values.put(value)
                    put(values)
                }
            }
        }
        // Same fixed slots as call_phase_ms. Zero = not observed during focus.
        // These observations deliberately never touch the qualified draw masks.
        private val entrance = Array(30) { LongArray(5) }
        fun entrance(bit: Int, stage: PaintStage, startNs: Long) {
            val index = when (stage) {
                PaintStage.PLACED -> 0
                PaintStage.PARENT_CONNECTING -> 1
                PaintStage.PARENT_ZERO_ALPHA -> 2
                PaintStage.PARENT_POSITIVE_ALPHA -> 3
                PaintStage.DETACH -> 4
                else -> return
            }
            val row = entrance[Integer.numberOfTrailingZeros(bit)]
            if (row[index] == 0L) row[index] = 1L + (System.nanoTime() - startNs) / 1_000_000L
        }
        fun entranceRows() = JSONArray().apply {
            entrance.forEachIndexed { slot, row ->
                if (row.any { it != 0L }) {
                    val values = JSONArray().put(first + slot / 5).put(slot % 5)
                    for (ms in row) values.put(ms)
                    put(values)
                }
            }
        }
        var firstBlockedMs = 0L
        var firstOpenMs = 0L
        var firstTickMs = 0L
        var lastTickMs = 0L
        var published = -1 // -1: no projection tap; otherwise a mask, even for non-PREPARING inputs
        var samples = 0
        var runningSamples = 0
        var sourceIncreases = 0
        // Only compare consecutive projections of the same reasoning item.
        // A nonempty first observation is a baseline, not a growth event.
        var sourceOwner: Long? = null
        var lastSource = 0
        var surfaceCalls = 0
        var gateOpen = 0
        var gateBlocked = 0
        var priorBodyUnsettled = 0
        var selectedForHandoff = 0
        var priorReady = 0
        var priorDisplayed = 0
        var priorDrawn = 0
        val frontiers = HashMap<Long, Int>()
        val blockedBy = IntArray(6)
        val textWait = IntArray(7)
        val owners = HashMap<Long, Long>()
        var blockedKey: Long? = null
        var tickCount = 0
        var progressed = 0
        var waitingDraw = 0
        var pausedTicks = 0
        val paceTicks = IntArray(BodyPace.entries.size)
        var maxStep = 0.0
        var spentChars = 0.0
        var maxGapUs = 0L
        var peakRemaining = 0
        var lastRemaining = 0
        var firstLeafStops = -1
        var lastLeafStops = -1
        var reachedLeaves = 0
        var activeSurface = 0
        var closingReason = 0
        var closingText = 0
        var closingExpanded = 0
        var closingMotion = 0
        var closingDone = 0
        var admittedRunning = 0
        var runningWithBatch = 0
        var runningNoTarget = 0
        var readyUndispatched = 0
        var thoughtClipped = 0
        var terminalClipped = 0
        var thoughtDraws = 0
        var firstGrowthMs = 0L
        var lastGrowthMs = 0L
        var firstInkMs = 0L
        var expandedRunning = 0
        var clipped = 0
        var mapped = 0
        var filtered = 0
        var allowed = 0
        var drawn = 0
        var headers = 0
        var clippedHeaders = 0
        var preparingToRunning = 0
        var preparingToResult = 0
        var missingTarget = 0
        var nonTerminal = 0
        var awaitingDispatch = 0
        var raw = 0
        var card = 0
        fun bit(round: Int, index: Int): Int =
            if (round - first in 0..5) 1 shl ((round - first) * 5 + index) else 0
    }
    // Cumulative across the synthetic replay including page transitions and flings.
    // A background owner need not belong to the foreground lane. Never attribute
    // these to a visit or use them in the visibility scorecard.
    private var resumes = 0L
    private var hits = 0L
    private var skipped = 0L
    private var bodySections = 0L
    private var firstHits = 0L
    private var viewportHits = 0L
    private var bodyParts = 0L
    private var keptParts = 0L
    private var keptChars = 0L
    private var restoredParts = 0L
    private var restoredCharsTotal = 0L
    override fun backgroundResume(skipped: Int, bodies: Int, firstInput: Boolean, viewport: Boolean) {
        resumes++
        this.skipped += skipped
        if (bodies > 0) {
            hits++
            bodySections += bodies
            if (firstInput) firstHits++
            if (viewport) viewportHits++
        }
    }
    override fun backgroundBody(retainedChars: Int, restoredChars: Int) {
        bodyParts++
        if (retainedChars > 0) { keptParts++; keptChars += retainedChars }
        if (restoredChars > 0) { restoredParts++; restoredCharsTotal += restoredChars }
    }
    // Cumulative across the replay. An attached binding includes ordinary reopen
    // baselines; the detached delta is only new credit after interlude closure.
    // Neither is a frame, a count of unique characters or a visible paint.
    private var bindingCount = 0L
    private var boundPrefix = 0L
    private var boundDisplay = 0L
    private var detachedMiddle = 0L
    override fun interlude(restored: Int, projected: Int, detached: Boolean) {
        if (detached) detachedMiddle += restored else {
            bindingCount++
            boundPrefix += restored
            boundDisplay += projected
        }
    }
    private fun reportReuse() {
        android.util.Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_reuse_total",
            "bg_resumes" to resumes, "bg_hits" to hits, "bg_sections" to skipped,
            "bg_body_sections" to bodySections, "bg_first_hits" to firstHits, "bg_viewport_hits" to viewportHits,
            "bg_parts" to bodyParts, "bg_kept_parts" to keptParts, "bg_kept_chars" to keptChars,
            "fg_bindings" to bindingCount, "fg_prefix" to boundPrefix, "fg_display" to boundDisplay,
            "bg_interlude" to detachedMiddle, "bg_restored_parts" to restoredParts, "bg_restored_chars" to restoredCharsTotal)).toString())
    }
    private var prep = Preparing(0)
    // Reference identity distinguishes render occurrences of the same fixture slot.
    // The lease rejects late events without keeping a probe alive in a modifier.
    private class Mount(val lease: Any, val lane: Int, val round: Int, val tool: Int?) : PaintBinding {
        var references = 0
    }
    private val mountLease = Any()
    private val mounts = HashSet<Mount>()
    private var mountOverflow = 0L
    private var untracked = 0
    private val number = "(0|[1-9][0-9]{0,9})"
    private val thoughtKey = Regex("wf-thought-$number-$number")
    private val headerKey = Regex("wf-$number-$number-([0-4])")

    override fun bindPaint(key: String, thought: Boolean): PaintBinding? {
        val fields = (if (thought) thoughtKey else headerKey).matchEntire(key)?.groupValues ?: return null
        val owner = fields[1].toIntOrNull() ?: return null
        if (owner !in sessions.indices) return null
        val round = fields[2].toIntOrNull() ?: return null
        return Mount(mountLease, owner, round, if (thought) null else fields[3].toInt())
    }

    private fun slot(mount: Mount, pass: Int): Int {
        if (mount.lane != lane || mount.round !in maxOf(0, pass - 2)..pass) return 0
        return if (mount.tool == null) prep.thoughtBit(mount.round) else prep.bit(mount.round, mount.tool)
    }

    override fun paintStage(binding: PaintBinding, stage: PaintStage) {
        if (binding !is Mount || binding.lease !== mountLease) return
        // Attachments span visits. Count even a dropped binding until its last node
        // detaches, without retaining it or displacing a known mount.
        if (stage == PaintStage.ATTACH) {
            if (binding.references++ == 0) {
                if (mounts.size < 128) mounts.add(binding)
                else { mountOverflow++; untracked++ }
            }
        } else if (stage == PaintStage.DETACH) {
            if (binding.references == 0) return
            if (--binding.references == 0 && !mounts.remove(binding)) untracked--
        }
        val focused = foreground ?: return
        val bit = slot(binding, checkNotNull(sessions[lane].stream).completed.get())
        if (bit == 0 || !focused()) return
        if (binding.tool != null) prep.entrance(bit, stage, windowStart)
        val path = if (binding.tool == null) prep.thoughtPath else prep.headerPath
        when (stage) {
            PaintStage.ATTACH -> path.attached = path.attached or bit
            PaintStage.DETACH -> path.detached = path.detached or bit
            PaintStage.PLACED -> path.placed = path.placed or bit
            PaintStage.UNLOCATED -> path.unlocated = path.unlocated or bit
            PaintStage.EMPTY -> path.empty = path.empty or bit
            PaintStage.CLIPPED -> path.clipped = path.clipped or bit
            PaintStage.NO_INK -> path.noInk = path.noInk or bit
            PaintStage.PARENT_CONNECTING, PaintStage.PARENT_ZERO_ALPHA, PaintStage.PARENT_POSITIVE_ALPHA -> Unit
        }
    }
    private var publicationTap: ObserverHandle? = null
    private var thoughtStart = 0
    private var bodyStart = 0
    private var phaseStart = ""
    private var tickStart = 0
    private var preEntryStart = 0L
    private var phaseStartNs = LongArray(4)
    // Private replay reads this side channel after the finish barrier. No additions
    // to workflow_paint, the scorecard, timing windows or their acceptance logic.
    var privateWaitNs = LongArray(5)
        private set
    private var checkpointStart = LongArray(3)
    // Cumulative counters for all writers during the same visit, not lane latency.
    // Interval counters nest inside the write bucket and must not be summed into it.
    private fun writerCosts() = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.let {
        it.timingSnapshot() + it.writeIntervals()
    }
    private var writersAtStart: LongArray? = null
    private var sinkStart = 0L
    private var windowStart = 0L
    private val ink = mutableMapOf<Long, Int>()
    private val terminalParts = mutableMapOf<Long, Int>()
    private var visibleAdvances = 0
    private var details = 0
    private var command = 0
    private var output = 0
    private val typedLanes = mutableSetOf<Int>()
    private val terminalLanes = mutableSetOf<Int>()
    private var allDetails = 0
    private var detailDraws = 0
    private var terminalDraws = 0
    private var handoffSamples = 0
    private var waitingForText = 0
    private var waitingForReasoning = 0
    private var paintedCount = 0
    private var pixels = 0
    private var following = 0
    private var lastPosition: Pair<Int, Int>? = null
    private var states = 0
    private var received = 0
    private var image = false
    private val running = mutableSetOf<Long>()
    private val changed = mutableSetOf<Long>()
    private val seen = mutableSetOf<Int>()
    private var transitions = 0
    private var autoFollow = 0
    private var thoughtProgress = 0
    private var statusChanges = 0
    private var activities = 0
    private var receipts = 0
    private var png = false
    val rows = JSONArray()
    private val observer = ChatGeometryTrace.observe { row ->
        // Diagnostic only. A source increment or disclosure event is not a visible draw.
        if (row.optString("event") == "workflow_progress_frontier" && foreground?.invoke() == true &&
            row.optBoolean("active") && row.optBoolean("running") && row.optBoolean("expanded")) {
            handoffSamples++
            if (!row.optBoolean("text_settled")) waitingForText++
            if (!row.optBoolean("reasoning_ready")) waitingForReasoning++
        }
        if (row.optString("event") == "chat_list_draw" && foreground?.invoke() == true &&
            row.optBoolean("drawing") && row.optBoolean("page_active") && row.optBoolean("follow_bottom") &&
            !row.optBoolean("dragging") && cards.values.any { it.open && !it.closed }) {
            val position = row.optInt("first_index") to row.optInt("first_offset_px")
            if (lastPosition != null && lastPosition != position) following++
            lastPosition = position
        }
    }
    init {
        check(ChatGeometryTrace.replayWorkflow == null)
        ChatGeometryTrace.replayWorkflow = this
    }
    fun begin(c: Conversation, round: Int, ownerLane: Int, focused: () -> Boolean) {
        check(foreground == null)
        lane = ownerLane
        check(conversations[lane].id == c.id)
        visit = round
        val stream = checkNotNull(sessions[lane].stream)
        windowStart = System.nanoTime(); sinkStart = stream.sinkNs()
        preEntryStart = stream.checkpointClock.beforeEntryNs()
        phaseStartNs = stream.phaseTimes()
        checkpointStart = stream.checkpointClock.snapshot()
        writersAtStart = writerCosts()
        phaseStart = stream.phase; tickStart = stream.bodyTicks
        readyStart = stream.terminalReady.get(); dispatchStart = stream.dispatched.get(); producedStart = stream.produced.get()
        roundStart = stream.completed.get(); thoughtStart = stream.thinking.get(); bodyStart = sessions[lane].emitted.get()
        ink.clear(); advancedInk.clear(); terminalParts.clear(); visibleAdvances = 0; details = 0; command = 0; output = 0
        detailDraws = 0; terminalDraws = 0; handoffSamples = 0; waitingForText = 0; waitingForReasoning = 0
        paintedCount = 0; pixels = 0; following = 0; lastPosition = null
        cards.clear(); running.clear(); changed.clear(); states = 0; received = 0; image = false
        prep = Preparing(maxOf(0, roundStart - 2))
        handoffTiming = if (sampleHandoffTiming) WorkflowHandoffTiming(lane, prep.first, windowStart) else null
        flingRow = null; flingFocus = focused
        foreground = focused
        prep.overflowStart = mountOverflow
        prep.untrackedAtStart = untracked
        prep.focusedAtStart = focused()
        if (prep.focusedAtStart) for (mount in mounts) {
            val bit = slot(mount, roundStart)
            if (bit == 0) continue
            val path = if (mount.tool == null) prep.thoughtPath else prep.headerPath
            path.retained = path.retained or bit
        }
        observePublication()
    }
    // Ordered replies apply withResolvedTerminalCards *before* WorkProcessCard. Sample the
    // same immutable, target-resolved input, not just the survivors. Performance APK only:
    // no production observer, polling, scheduled frames or subscriptions from composition.
    private fun observePublication() {
        if (BuildConfig.APPLICATION_ID != "app.daiyu.android.synthetic") return
        val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MainActivity>().singleOrNull { it.hasWindowFocus() } ?: return
        val state = runCatching {
            MainActivity::class.java.getDeclaredField("chatState\$delegate").apply { isAccessible = true }
                .get(host) as? State<*>
        }.getOrNull() ?: return
        val window = prep
        val thread = Thread.currentThread()
        // Construct only synthetic keys, once per visit. Never retain an incoming step or key.
        val targets = buildMap {
            for (round in window.first..window.first + 5) for (index in 0..4)
                put("wf-$lane-$round-$index", window.bit(round, index))
        }
        window.published = 0
        fun sample() = Snapshot.withoutReadObservation {
            if (prep !== window || foreground?.invoke() != true) return@withoutReadObservation
            val page = state.value as? ChatScreenState ?: return@withoutReadObservation
            if (page.conversationKey != conversations[lane].id.value) return@withoutReadObservation
            val tail = page.turns.lastOrNull() as? ChatTurnUi.Assistant ?: return@withoutReadObservation
            flingRow = tail.listKey
            // Each synthetic batch has its own reasoning segment followed by up to five tools.
            window.samples++
            val work = tail.workProcess ?: return@withoutReadObservation
            if (work.running) window.runningSamples++
            if (sampleHandoffTiming) work.segments.lastOrNull { it.reasoning != null }?.reasoning?.let { thought ->
                handoffTiming?.source(thought.itemId, thought.text.length, thought.activeSinceNanos != null)
            }
            val last = work.segments.lastOrNull() ?: return@withoutReadObservation
            val length = last.reasoning?.text?.length ?: 0
            val sourceOwner = last.reasoning?.let { ChatGeometryTrace.replayOwnerId(it.itemId) }
            if (sourceOwner != null && sourceOwner == window.sourceOwner && length > window.lastSource) {
                val ms = (System.nanoTime() - windowStart) / 1_000_000L + 1
                if (window.sourceIncreases++ == 0) window.firstGrowthMs = ms
                window.lastGrowthMs = ms
            }
            window.sourceOwner = sourceOwner
            window.lastSource = length
            val steps = last.steps
            for (step in steps) {
                val bit = targets[step.toolCallId] ?: continue
                window.published = window.published or bit
                if (step.isVisibleInWorkflow && step.displayActivity == ToolActivityUi.RUNNING) {
                    window.stamp(bit, 3, windowStart)
                    window.admittedRunning = window.admittedRunning or bit
                    if (step.batchPreparationNs != null) window.runningWithBatch = window.runningWithBatch or bit
                }
                if (step.activity == ToolActivityUi.RUNNING && step.awaitingExecutionTarget && !step.awaitingDispatch)
                    window.runningNoTarget = window.runningNoTarget or bit
                if (step.activity == ToolActivityUi.PREPARING && step.awaitingDispatch)
                    window.readyUndispatched = window.readyUndispatched or bit
                step.replayPreparing(this, atCard = false)
            }
        }
        publicationTap = Snapshot.registerApplyObserver { changes, _ ->
            if (Thread.currentThread() === thread && state in changes) sample()
        }
        sample()
    }
    override fun preparing(id: Long, visible: Boolean, terminal: Boolean, missingTarget: Boolean,
        awaitingDispatch: Boolean, raw: Boolean, atCard: Boolean) {
        if (foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        for (round in maxOf(0, pass - 2)..pass) for (index in 0..4) {
            if (ChatGeometryTrace.replayOwnerId("wf-$lane-$round-$index") != id) continue
            val bit = prep.bit(round, index)
            prep.mapped = prep.mapped or bit
            if (visible) prep.allowed = prep.allowed or bit else prep.filtered = prep.filtered or bit
            if (missingTarget) prep.missingTarget = prep.missingTarget or bit
            if (!terminal) prep.nonTerminal = prep.nonTerminal or bit
            if (awaitingDispatch) prep.awaitingDispatch = prep.awaitingDispatch or bit
            if (raw) prep.raw = prep.raw or bit
            if (atCard) prep.card = prep.card or bit
            if (visible) prep.stamp(bit, if (atCard) 1 else 0, windowStart)
            return
        }
    }
    override fun surface(id: Long, running: Boolean, expanded: Boolean, closed: Boolean, header: Int,
        painted: Int, visible: Int, thoughtChars: Int, thoughtId: Long?) {
        if (foreground?.invoke() != true) return
        prep.surfaceCalls++
        if (running && expanded) {
            prep.expandedRunning++
            if (painted <= header || visible <= header) prep.clipped++
        }
        // A pre-existing collapsed card, including an archived receipt, cannot establish live evidence.
        if (running && expanded && painted > header && visible > header) cards.getOrPut(id) { Card() }.open = true
        val card = cards[id] ?: return
        paintedCount++
        pixels = maxOf(pixels, visible)
        if (expanded && running && painted > header && visible > header && thoughtId != null &&
            card.lastThought == thoughtId && card.chars > 0 && thoughtChars > card.chars) card.advancing += thoughtId
        if (expanded) { card.chars = thoughtChars; card.lastThought = thoughtId }
        if (!expanded && painted > header && painted < card.lastHeight) card.shrinking = true
        if (!expanded && closed && painted <= header + 2) card.closed = true
        card.lastHeight = painted
    }
    // A separate owner: a successful send cannot fill gaps in any scored workflow visit.
    private var resendOwner: Long? = null
    private var resendFocus: (() -> Boolean)? = null
    private var firstInk = 0
    var resendInk = 0
        private set
    fun armResend(index: Int, focused: () -> Boolean) {
        check(foreground == null && index == sessions.size && resendOwner == null)
        resendOwner = checkNotNull(ChatGeometryTrace.replayOwnerId("wf-thought-$index-0"))
        resendFocus = focused
    }
    // A clipped draw is diagnostic only. Never count it as ink or a terminal pair.
    // Only frames on the prior section of the current synthetic gate. No retained ink,
    // no new frame, and no credit in the motion, activity or acknowledgement counters.
    override fun bodyOwner(key: Long, owner: Long) {
        if (foreground?.invoke() == true && (prep.owners.size < 64 || key in prep.owners)) prep.owners[key] = owner
    }
    override fun bodyTick(owner: Long, elapsedNs: Long, advanced: Double, pace: BodyPace,
        needsDraw: Boolean, remaining: Int, leafStops: Int, endedLeaf: Boolean) {
        val key = prep.blockedKey ?: return
        if (prep.owners[key] != owner || foreground?.invoke() != true) return
        prep.lastTickMs = 1L + (System.nanoTime() - windowStart) / 1_000_000L
        if (prep.tickCount == 0) prep.firstTickMs = prep.lastTickMs
        prep.tickCount++
        if (advanced > 0.0) prep.progressed++
        if (needsDraw) prep.waitingDraw++
        if (pace == BodyPace.PAUSED) prep.pausedTicks++
        prep.paceTicks[pace.ordinal]++
        prep.maxStep = maxOf(prep.maxStep, advanced)
        prep.spentChars += advanced
        prep.maxGapUs = maxOf(prep.maxGapUs, elapsedNs / 1000L)
        prep.peakRemaining = maxOf(prep.peakRemaining, remaining)
        prep.lastRemaining = remaining
        if (prep.tickCount == 1) prep.firstLeafStops = leafStops
        prep.lastLeafStops = leafStops
        if (endedLeaf) prep.reachedLeaves++
    }
    override fun closeStage(id: Long, finishing: Boolean, reasoningReady: Boolean, textReady: Boolean,
        expanded: Boolean, closing: Boolean) {
        if (id !in cards || foreground?.invoke() != true) return
        when {
            !finishing -> prep.activeSurface++
            !reasoningReady -> prep.closingReason++
            !textReady -> prep.closingText++
            expanded -> prep.closingExpanded++
            closing -> prep.closingMotion++
            else -> prep.closingDone++
        }
    }
    override fun bodyHandoffTiming(key: Long, pendingChars: Int, answerChars: Int, complete: Boolean,
        exact: Boolean, visible: Boolean, settled: Boolean, receivedChars: Int, restoredChars: Int) {
        if (foreground?.invoke() == true) handoffTiming?.body(key, pendingChars, answerChars, complete,
            exact, visible, settled, receivedChars, restoredChars)
    }
    override fun thoughtSurfaceTiming(id: Long, chars: Int, active: Boolean, running: Boolean,
        expanded: Boolean, detailsVisible: Boolean) {
        if (foreground?.invoke() == true) handoffTiming?.surface(id, chars, active, running, expanded, detailsVisible)
    }
    override fun sectionFrontier(key: Long, mask: Int) {
        if (foreground?.invoke() == true) prep.frontiers[key] = mask
    }
    override fun sectionGate(thought: Long, admitted: Boolean, waitingBody: Boolean, priorMask: Int, priorKey: Long?) {
        if (foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        if (ChatGeometryTrace.replayOwnerId("wf-thought-$lane-$pass") != thought) return
        handoffTiming?.gate(thought, admitted, priorKey.takeIf { waitingBody && !admitted })
        prep.blockedKey = priorKey.takeIf { waitingBody && !admitted }
        if (admitted && prep.gateOpen == 0) prep.firstOpenMs = 1L + (System.nanoTime() - windowStart) / 1_000_000L
        if (!admitted && prep.gateBlocked == 0) prep.firstBlockedMs = 1L + (System.nanoTime() - windowStart) / 1_000_000L
        if (admitted) prep.gateOpen++ else prep.gateBlocked++
        if (admitted) prep.thoughtOpen = prep.thoughtOpen or prep.thoughtBit(pass)
        else prep.thoughtBlocked = prep.thoughtBlocked or prep.thoughtBit(pass)
        if (waitingBody) {
            prep.priorBodyUnsettled++
            // Correlate only the preceding section's latest composition in this
            // visit. Multiple conditions may be pending. Never award draw credit.
            val mask = priorKey?.let { prep.frontiers[it] }
            if (mask == null) prep.blockedBy[5]++
            else for (bit in 0..4) if (mask and (1 shl bit) != 0) prep.blockedBy[bit]++
            if (mask != null && mask and (1 shl 12) != 0) prep.selectedForHandoff++
            if (mask != null && mask and 1 != 0) {
                for (i in prep.textWait.indices) if (mask and (1 shl (5 + i)) != 0) prep.textWait[i]++
            }
            if (priorMask and 1 != 0) prep.priorReady++
            if (priorMask and 2 != 0) prep.priorDisplayed++
            if (priorMask and 4 != 0) prep.priorDrawn++
        }
    }
    override fun clippedContent(id: Long, part: Int) {
        if (foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        for (round in maxOf(0, pass - 2)..pass) {
            if (part == 0 && ChatGeometryTrace.replayOwnerId("wf-thought-$lane-$round") == id) {
                prep.thoughtClipped++; return
            }
            if (part in 1..2 && ChatGeometryTrace.replayOwnerId("wf-$lane-$round-2") == id) {
                prep.terminalClipped++; return
            }
        }
    }
    override fun content(id: Long, part: Int, chars: Int) {
        fling?.paint(id, part, chars)
        if (part == 4) return
        if (resendOwner == id && part == 0 && chars > 0 && resendFocus?.invoke() == true) {
            if (firstInk == 0) firstInk = chars
            if (chars > firstInk) resendInk = maxOf(chars, resendInk)
            return
        }
        if ((!expandCards && part != 0) || chars <= 0 || foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        for (round in maxOf(0, pass - 2)..pass) {
            if (part == 0 && ChatGeometryTrace.replayOwnerId("wf-thought-$lane-$round") == id) {
                if (prep.thoughtDraws++ == 0) prep.firstInkMs = (System.nanoTime() - windowStart) / 1_000_000L + 1
                handoffTiming?.ink(id, chars)
                prep.thoughtInk = prep.thoughtInk or prep.thoughtBit(round)
                val previous = ink[id] ?: 0
                if (previous > 0 && chars > previous) visibleAdvances++
                if (previous > 0 && chars > previous) advancedInk += id
                if (chars > previous) ink[id] = chars
                return
            }
            if (part == 3) {
                for (index in 0..4) if (ChatGeometryTrace.replayOwnerId("wf-$lane-$round-$index") == id) {
                    details = details or (1 shl index)
                    return
                }
            } else if (part in 1..2 && ChatGeometryTrace.replayOwnerId("wf-$lane-$round-2") == id) {
                if (part == 1) command = maxOf(command, chars) else output = maxOf(output, chars)
                if (chars >= (if (part == 1) 320 else 2048)) terminalParts[id] = (terminalParts[id] ?: 0) or part
                return
            }
        }
    }
    override fun preparingHeader(id: Long, clipped: Boolean) {
        if (foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        for (round in maxOf(0, pass - 2)..pass) for (index in 0..4) {
            if (ChatGeometryTrace.replayOwnerId("wf-$lane-$round-$index") != id) continue
            val bit = prep.bit(round, index)
            if (!clipped) prep.stamp(bit, 2, windowStart)
            if (clipped) prep.clippedHeaders = prep.clippedHeaders or bit else prep.headers = prep.headers or bit
            return
        }
    }
    override fun step(id: Long, activity: Int, screenshot: Boolean) {
        if (foreground?.invoke() != true) return
        val pass = checkNotNull(sessions[lane].stream).completed.get()
        // Only accept an exact synthetic invocation in this lane. No tool text leaves Compose.
        for (round in maxOf(0, pass - 2)..pass) for (index in 0..4) {
            if (ChatGeometryTrace.replayOwnerId("wf-$lane-$round-$index") != id) continue
            if (activity == ToolActivityUi.PREPARING.ordinal) prep.drawn = prep.drawn or prep.bit(round, index)
            handoffTiming?.step(round, activity)
            detailDraws++
            if (index == 2) terminalDraws++
            states = states or (1 shl activity)
            val bit = prep.bit(round, index)
            if (activity == ToolActivityUi.PREPARING.ordinal) prep.stamp(bit, 4, windowStart)
            if (activity == ToolActivityUi.RUNNING.ordinal) {
                prep.stamp(bit, 5, windowStart)
                running += id
                prep.preparingToRunning = prep.preparingToRunning or (prep.drawn and bit)
            }
            if (activity == ToolActivityUi.SUCCESS.ordinal || activity == ToolActivityUi.FAILED.ordinal) {
                if (id in running) changed += id
                prep.preparingToResult = prep.preparingToResult or (prep.preparingToRunning and bit)
                if (activity == (if (index == 4) ToolActivityUi.FAILED else ToolActivityUi.SUCCESS).ordinal)
                    received = received or (1 shl index)
                if (index == 3 && screenshot) image = true
            }
            return
        }
    }
    fun finish() {
        check(foreground != null)
        foreground = null
        handoffTiming?.report(visit)
        handoffTiming = null
        publicationTap?.dispose(); publicationTap = null
        val opened = cards.size
        val closed = cards.values.count { it.closed }
        val animated = cards.values.count { it.shrinking && it.closed }
        // Both the previous live-surface criterion and a second, strictly later
        // whole-glyph frontier on the SAME thought in this foreground visit.
        val advancing = cards.values.count { card -> card.advancing.any { it in advancedInk } }
        android.util.Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_ink_receipts",
            "lane" to lane, "visit" to visit, "surface_growth" to cards.values.count { it.advancing.isNotEmpty() },
            "glyph_growth" to advancedInk.size, "matched" to advancing, "status_labels" to detailDraws,
            "preparing_mask" to prep.drawn, "running_result" to changed.size)).toString())
        val stream = checkNotNull(sessions[lane].stream)
        if (opened > 0) seen += lane
        if (visibleAdvances >= 2) typedLanes += lane
        if (terminalParts.containsValue(3)) terminalLanes += lane
        allDetails = allDetails or details
        transitions += animated; autoFollow += following; thoughtProgress += advancing
        statusChanges += changed.size; activities = activities or states; receipts = receipts or received; png = png || image
        val checkpoint = stream.checkpointClock.snapshot()
        val preEntryNs = stream.checkpointClock.beforeEntryNs() - preEntryStart
        val sink = stream.sinkNs() - sinkStart
        val window = System.nanoTime() - windowStart
        val atEnd = stream.phaseTimes()
        privateWaitNs = longArrayOf(preEntryNs) + LongArray(4) { atEnd[it] - phaseStartNs[it] }
        val row = JSONObject().put("stage", "workflow_paint").put("lane", lane).put("visit", visit)
            .put("sink_checkpoint_wait_ns", checkpoint[0] - checkpointStart[0])
            .put("sink_checkpoint_held_ns", checkpoint[1] - checkpointStart[1])
            .put("sink_checkpoint_calls", checkpoint[2] - checkpointStart[2])
            .apply {
                val from = writersAtStart
                val to = writerCosts()
                if (from != null && to != null) {
                    val names = listOf("wait", "held", "encode", "enter", "prior", "row", "write", "finish", "publish",
                        "payload", "second", "columns", "update", "verify")
                    val times = JSONObject()
                    names.forEachIndexed { i, name -> times.put(name, to[i] - from[i]) }
                    put("all_writers_us", times)
                }
            }
            .put("phase_start", phaseStart).put("phase_end", stream.phase)
            .put("body_ticks", stream.bodyTicks - tickStart).put("sink_ns", sink).put("window_ns", window)
            .put("draws", paintedCount).put("max_visible_px", pixels).put("opened", opened).put("closed", closed)
            .put("animated_close", animated).put("following", following).put("thought_growth", advancing)
            .put("states", states).put("running_to_result", changed.size).put("receipts", received).put("png", image)
            .put("ink_advances", visibleAdvances).put("ink_max", ink.values.maxOrNull() ?: 0)
            .put("expanded_mask", details).put("command_chars", command).put("output_chars", output)
            .put("terminal_pairs", terminalParts.values.count { it == 3 })
            .put("step_draws", detailDraws).put("terminal_draws", terminalDraws)
            .put("frontiers", handoffSamples).put("waiting_text", waitingForText).put("waiting_reasoning", waitingForReasoning)
            .put("ready_start", readyStart).put("ready_end", stream.terminalReady.get())
            .put("dispatch_start", dispatchStart).put("dispatch_end", stream.dispatched.get())
            .put("produced_start", producedStart).put("produced_end", stream.produced.get())
            .put("verified_start", roundStart)
            .put("new_rounds", stream.completed.get() - roundStart).put("new_reason_deltas", stream.thinking.get() - thoughtStart)
            .put("new_body_deltas", sessions[lane].emitted.get() - bodyStart)
            .put("rounds", stream.completed.get()).put("reason_deltas", stream.thinking.get())
            .put("gate_open", prep.gateOpen).put("gate_blocked", prep.gateBlocked)
            .put("prior_body_unsettled", prep.priorBodyUnsettled)
            .put("prior_text", prep.blockedBy[0]).put("prior_reason", prep.blockedBy[1])
            .put("prior_hidden", prep.blockedBy[2]).put("prior_work", prep.blockedBy[3])
            .put("prior_generation", prep.blockedBy[4]).put("prior_unknown", prep.blockedBy[5])
            .put("prior_ready", prep.priorReady).put("prior_displayed", prep.priorDisplayed).put("prior_drawn", prep.priorDrawn)
            .put("thought_clipped", prep.thoughtClipped).put("terminal_clipped", prep.terminalClipped)
            .put("thought_draws", prep.thoughtDraws).put("first_ink_ms", prep.firstInkMs)
            .put("first_growth_ms", prep.firstGrowthMs).put("last_growth_ms", prep.lastGrowthMs)
            .put("projection_samples", prep.samples).put("projection_running", prep.runningSamples)
            .put("projection_growth", prep.sourceIncreases).put("surface_calls", prep.surfaceCalls)
            .put("surface_open", prep.expandedRunning).put("surface_clipped", prep.clipped)
            .put("projection_attached", if (prep.published >= 0) 1 else 0)
            .put("p_pub", prep.published).put("p_map", prep.mapped).put("p_cut", prep.filtered)
            .put("p_ok", prep.allowed).put("p_draw", prep.drawn).put("p_card", prep.card)
            .put("p_notgt", prep.missingTarget).put("p_nt", prep.nonTerminal)
            .put("p_wait", prep.awaitingDispatch).put("p_raw", prep.raw)
        rows.put(row)
        // Keep per-visit wait diagnostics outside the frozen paint/score schema.
        android.util.Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_sink",
            "lane" to lane, "visit" to visit, "sink_pre_entry_ns" to preEntryNs)).toString())
        android.util.Log.i("DaiyuDbReplay", row.toString())
        // Independent diagnostics, not workflow_paint fields or scorecard input.
        // One bit per thought round, five per tool round. Keep this out of both
        // the scorecard and the already long workflow_wait log line.
        val completeAtStart = prep.focusedAtStart && prep.untrackedAtStart == 0
        val overflowInWindow = mountOverflow - prep.overflowStart
        android.util.Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_visibility",
            "lane" to lane, "visit" to visit, "first_round" to prep.first, "mount_overflow_total" to mountOverflow,
            "focused_at_start" to prep.focusedAtStart, "at_start_complete" to completeAtStart,
            "mount_untracked_at_start" to prep.untrackedAtStart, "mount_overflow_window" to overflowInWindow,
            "mount_incomplete" to (!completeAtStart || overflowInWindow > 0),
            "thought_open" to prep.thoughtOpen, "thought_blocked" to prep.thoughtBlocked,
            // [round, tool, placed, connecting, zero alpha, positive alpha, detached]
            "entry_phase_ms" to prep.entranceRows(), "batch_marker" to prep.runningWithBatch,
            "thought" to prep.thoughtPath.report(prep.thoughtInk),
            "preparing" to prep.headerPath.report(prep.drawn))).toString())
        val waits = prep.textWait
        android.util.Log.i("DaiyuMotion", JSONObject(mapOf("kind" to "workflow_wait", "lane" to lane, "visit" to visit,
            "source_mismatch" to waits[0], "cursor_pending" to waits[1], "ink_incomplete" to waits[2],
            "not_published" to waits[3], "render_pending" to waits[4], "installing" to waits[5], "ink_busy" to waits[6],
            "prior_ticks" to prep.tickCount, "prior_moved" to prep.progressed, "prior_needs_draw" to prep.waitingDraw,
            "first_blocked_ms" to prep.firstBlockedMs, "first_open_ms" to prep.firstOpenMs,
            "first_tick_ms" to prep.firstTickMs, "last_tick_ms" to prep.lastTickMs,
            // [round, index, preparing projection, card, header, running projection, preparing draw, running draw]
            "call_phase_ms" to prep.timingRows(),
            "prior_paused" to prep.pausedTicks, "prior_gap_us" to prep.maxGapUs,
            "prior_peak_left" to prep.peakRemaining, "prior_last_left" to prep.lastRemaining,
            "first_leaf_stops" to prep.firstLeafStops, "last_tick_start_stops" to prep.lastLeafStops,
            "ticks_ending_leaf" to prep.reachedLeaves,
            "active_surface" to prep.activeSurface, "closing_reason" to prep.closingReason,
            "closing_text" to prep.closingText, "closing_expanded" to prep.closingExpanded,
            "closing_motion" to prep.closingMotion, "closing_done" to prep.closingDone,
            "observed_shrink" to cards.values.count { it.shrinking },
            "admitted_running" to prep.admittedRunning, "running_no_target" to prep.runningNoTarget,
            "ready_undispatched" to prep.readyUndispatched, "preparing_headers" to prep.headers,
            "preparing_clipped" to prep.clippedHeaders, "preparing_running" to prep.preparingToRunning,
            "preparing_running_result" to prep.preparingToResult)).toString())
        val pace = JSONObject()
        for (route in BodyPace.entries) pace.put(route.name, prep.paceTicks[route.ordinal])
        android.util.Log.i("DaiyuMotion", JSONObject().put("kind", "workflow_body_pace")
            .put("lane", lane).put("visit", visit).put("frames", prep.tickCount)
            .put("gate_handoff_selected", prep.selectedForHandoff)
            .put("max_step_chars", prep.maxStep).put("advanced_chars", prep.spentChars)
            .put("pace", pace).toString())
        reportReuse()
    }
    override fun close() {
        publicationTap?.dispose(); publicationTap = null
        flingFocus = null; flingRow = null; fling = null
        resendFocus = null
        ChatGeometryTrace.replayWorkflow = null
        mounts.clear()
        observer.close()
        reportReuse()
    }
    // All three sets are independent. Preserve per-lane evidence even if the
    // first assertion in verify() aborts before the remaining assertions run.
    fun reportCoverage(plan: MixedVisitPlan?, log: (String) -> Unit) {
        val targets = plan?.order?.toSet() ?: conversations.indices.toSet()
        for (i in targets.sorted()) {
            val lane = checkNotNull(sessions[i].stream)
            log("coverage_lane=$i coverage_live=${if (i in seen) 1 else 0} " +
                "coverage_ink=${if (i in typedLanes) 1 else 0} coverage_terminal=${if (i in terminalLanes) 1 else 0} " +
                "coverage_rounds=${lane.completed.get()}")
        }
    }
    fun verify(plan: MixedVisitPlan?) {
        val targets = plan?.order?.toSet() ?: conversations.indices.toSet()
        check(seen == targets) { "workflow_live_draw_missing_${seen.size}" }
        check(sessions.all { checkNotNull(it.stream).completed.get() >= 2 }) { "workflow_rounds_missing" }
        check(thoughtProgress > 0 && autoFollow > 0 && transitions > 0) { "workflow_motion_missing" }
        check(statusChanges > 0 && receipts == 31 && png) { "workflow_step_draw_missing" }
        if (expandCards) {
            check(typedLanes == targets) { "thought_ink_missing_${typedLanes.size}" }
            check(terminalLanes == targets) { "expanded_terminal_missing_${terminalLanes.size}" }
            check(allDetails == 31) { "expanded_detail_missing_$allDetails" }
        }
        check(activities and (1 shl ToolActivityUi.PREPARING.ordinal) != 0) { "workflow_preparing_not_visible" }
    }
}
