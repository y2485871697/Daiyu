package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.domain.ReportedReasoning

internal class WorkflowNarration(val projection: MarkdownProjection?, val reveal: MarkdownReveal,
    val entryVisible: (String) -> Boolean = { true })

/** Kept outside lazy items: an already admitted tool never disappears after remount. */
internal class WorkflowVisualAdmissions private constructor(
    private val historicalOwners: Set<String>,
    private val scopes: MutableMap<String, WorkflowVisualScope>,
) {
    constructor(initialOwners: Set<String>, sentReplyKey: String? = null) : this(
        initialOwners.filterTo(mutableSetOf()) { it != sentReplyKey },
        initialOwners.associateWithTo(linkedMapOf()) { WorkflowVisualScope(it != sentReplyKey) })

    // Never attach a control, insert an owner or retire a row in the table still
    // serving the committed list. Only scopes already admitted for surviving keys
    // are shared; each new historical row seeds its own, as yet private, scope.
    fun forWindow(owners: Set<String>): WorkflowVisualAdmissions =
        WorkflowVisualAdmissions(historicalOwners, scopes.toMutableMap()).also { it.retain(owners) }

    fun scope(owner: String, baseline: Boolean, live: Boolean = true) =
        scopes.getOrPut(owner) { WorkflowVisualScope(baseline || !live) }
    fun attach(owner: String, scope: WorkflowVisualScope) {
        // The retained workflow scope owns live entries, but must not make an
        // already-mounted conversation's initial body look like newly received text.
        if (owner in historicalOwners) scope.seedHistoricalBody(owner)
        scopes[owner] = scope
    }
    fun retain(owners: Set<String>) { scopes.keys.retainAll(owners) }
}

internal val LocalReasoningPaused = compositionLocalOf { false }

internal class WorkflowVisualScope(private val baseline: Boolean) : FollowLayouts {
    val historicalBaseline: Boolean get() = baseline
    val diagnosticId by lazy(LazyThreadSafetyMode.NONE) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    val toolStatusWatch by lazy(LazyThreadSafetyMode.NONE) { WorkflowToolStatusWatch() }
    // A pending invocation and the receipt that replaces it share a render key.
    // Only seed successful deliveries, never all previously painted tools.
    private var deliveredCards: MutableSet<String>? = null
    fun claimDelivery(key: String): Boolean = toolPaintBaselineSeeded &&
        (deliveredCards ?: mutableSetOf<String>().also { deliveredCards = it }).add(key)

    private val paintedToolCards = mutableSetOf<String>()
    private var toolPaintBaselineSeeded = !baseline
    fun seedToolPaint(keys: () -> List<String>) {
        if (toolPaintBaselineSeeded) return
        toolPaintBaselineSeeded = true
        paintedToolCards.addAll(keys())
    }
    fun awaitsToolPaint(key: String) = toolPaintBaselineSeeded && key !in paintedToolCards && key !in backgroundTools
    fun toolPainted(key: String) { paintedToolCards.add(key) }
    private val backgroundTools = mutableSetOf<String>()
    private val backgroundClosures = mutableStateMapOf<String, List<MessageContentUi>>()
    // Both the workflow and its card check the same immutable pair. Always read
    // the observable map, even on hits, to subscribe to a replacement closure.
    private class ClosureCheck(closed: List<MessageContentUi>, shown: List<MessageContentUi>, val matches: Boolean) {
        val left = java.lang.ref.WeakReference(closed)
        val right = java.lang.ref.WeakReference(shown)
    }
    @Volatile private var lastClosure: ClosureCheck? = null
    fun backgroundClosed(owner: String, steps: List<MessageContentUi>): Boolean {
        val closed = backgroundClosures[owner] ?: return false
        if (closed === steps) return true
        if (closed.size != steps.size) return false
        val cached = lastClosure
        if (cached != null && cached.left.get() === closed && cached.right.get() === steps) return cached.matches
        val matches = closed == steps
        lastClosure = ClosureCheck(closed, steps, matches)
        return matches
    }
    fun closeInBackground(owner: String, steps: List<MessageContentUi>) { backgroundClosures[owner] = steps }

    // Closing a card precedes typing its body. Only a completed boundary may admit
    // the next card, and only while the exact ordered prefix still matches.
    private val backgroundBoundaries = mutableStateMapOf<String, AssistantWorkflowContent>()
    fun finishBackgroundSection(key: String, section: AssistantWorkflowContent) {
        backgroundBoundaries[key] = section
    }
    fun backgroundSectionCount(row: String, sections: List<AssistantWorkflowContent>): Int {
        var count = 1
        while (count < sections.size && backgroundBoundaries[workflowSectionKey(row, count - 1)] == sections[count - 1]) {
            count++
        }
        return count
    }

    fun resumeBackgroundAt(row: String, sections: List<AssistantWorkflowContent>): Int {
        val first = backgroundSectionCount(row, sections) - 1
        var index = first
        while (backgroundBoundaries.remove(workflowSectionKey(row, index)) != null) index++
        return first
    }

    // Foreground section admission survives a lane reset; it is not by itself proof
    // that this background owner spent the ink. Retain only its contiguous run.
    private var retainedPrefix: BackgroundPrefix? = null
    fun backgroundPrefix(control: ReplyPresentationControl, parser: MarkdownParserIdentity, epoch: Long): BackgroundPrefix =
        retainedPrefix?.takeIf { it.control === control && it.parser == parser && it.epoch == epoch }
            ?: BackgroundPrefix(control, parser, epoch).also { retainedPrefix = it }

    private class CompletedBody(val section: AssistantWorkflowContent, val lane: ReplyTypingLane,
        val parts: List<Pair<MarkdownTypingSource, Int>>) {
        // The mounted row can replace an ink while the collector is absent.
        fun intact() = parts.all { (source, length) ->
            val ink = lane.inks[source.id]
            ink != null && !ink.hasRemaining && ink.covers(source, length)
        }
    }

    inner class BackgroundPrefix(val control: ReplyPresentationControl, val parser: MarkdownParserIdentity, val epoch: Long) {
        private var row: String? = null
        private val completed = mutableListOf<CompletedBody>()

        fun resume(rowKey: String, sections: List<AssistantWorkflowContent>): Int {
            if (row != rowKey) {
                row = rowKey
                completed.clear()
            }
            val limit = minOf(completed.size, resumeBackgroundAt(rowKey, sections))
            var first = 0
            while (first < limit) {
                val body = completed[first]
                if (body.section != sections[first] || !body.intact()) break
                // Restoring another snapshot can replace the closure while this worker is absent.
                if (body.section.steps.isNotEmpty() &&
                    !backgroundClosed(workflowSectionKey(rowKey, first), body.section.steps)) break
                first++
            }
            if (first < completed.size) completed.subList(first, completed.size).clear()
            return first
        }

        fun complete(index: Int, section: AssistantWorkflowContent, lane: ReplyTypingLane,
            parts: List<Pair<MarkdownTypingSource, Int>>) {
            if (index != completed.size || section.pending.isNotEmpty() || section.work?.running == true) return
            val key = workflowSectionKey(row ?: return, index)
            if (section.steps.isNotEmpty() && (!backgroundClosed(key, section.steps) ||
                    owners[key]?.settled(section.steps) != true)) return
            if (section.steps.any { it is MessageContentUi.Tool &&
                    (it.step.state == WorkStepState.PENDING || it.step.state == WorkStepState.AWAITING_EXIT) }) return
            completed.add(CompletedBody(section, lane, parts))
        }
    }

    // This is a presentation baseline, never a visible tool-card receipt.
    fun advanceBackgroundEntry(ownerKey: String, steps: List<MessageContentUi>, through: Int) {
        val prefix = steps.take(through)
        owner(ownerKey, steps, running = true).admit(prefix.mapIndexed { index, item -> item.workflowKey(index) })
        motions(ownerKey, steps, running = true).suppressBackground(prefix)
        prefix.filterIsInstance<MessageContentUi.Tool>().forEach {
            backgroundTools.add(it.step.renderKey)
            if (it.step.deliveredFiles.isNotEmpty()) claimDelivery(it.step.renderKey)
        }
        if (prefix.isNotEmpty()) replyEntrances.add(ReplyEntrancePart.FirstWorkflow)
    }
    // Reopening a chat displays already accepted steps without replaying entrances.
    // Keep the live tail open; completed earlier sections already crossed a prose boundary.
    fun restoreWorkflowSnapshot(row: String, snapshot: AssistantWorkflowContent): FollowLayout {
        val sections = snapshot.presentationSections()
        sections.forEachIndexed { index, section ->
            val key = workflowSectionKey(row, index)
            val steps = section.withResolvedTerminalCards().steps
            if (steps.isNotEmpty()) advanceBackgroundEntry(key, steps, through = steps.size)
            val reasoning = steps.filterIsInstance<MessageContentUi.Reasoning>()
            if (reasoning.isEmpty()) reopenedThoughts.remove(key)
            else reopenedThoughts[key] = reasoning.associateBy { it.reported.itemId }
            val sealed = section.delivery != null ||
                (index < sections.lastIndex && section.body.isNotEmpty() && section.pending.isEmpty())
            if (sealed && section.work?.running == false && reasoning.all { it.reported.activeSinceNanos == null }) {
                // The next section already exists. Restore this earlier card closed with its
                // prose admitted, without waiting for an exit animation or faking a draw receipt.
                val ended = reasoning.map { it.reported }
                val sequence = handoff(key, ended)
                ended.forEach(sequence::complete)
                closeInBackground(key, steps)
                rememberReleasedBody(key)
            }
            // A live tail can be received while the card still owns the screen. Only
            // admitted prose is a silent prefix; retained ink owns any real progress.
            val body = section.bodyTypingSources()
            if (body.isEmpty()) reopenedBodies.remove(key) else reopenedBodies[key] = body
            // The explicit live snapshot, not the first mount's possibly longer or
            // rewritten sources, bounds restoration even when history seeded this row.
            historicalBodies[key] = false
        }
        return ReopenedLayout(sections.size).also { reopenedLayouts[row] = it }
    }
    // Two visits can have the same section count but different live tails.
    class ReopenedLayout(val count: Int) : FollowLayout {
        // A retained row can publish a valid receipt for its old prefix in the
        // same commit that installs this layout. Only this instance can release it.
        private val positioned = androidx.compose.runtime.mutableStateOf(false)
        override val placementPending get() = !positioned.value
        fun confirmPlacement() { positioned.value = true }
    }
    private val reopenedLayouts = mutableStateMapOf<String, ReopenedLayout>()
    override fun reopenedLayout(row: String): ReopenedLayout? = reopenedLayouts[row]
    fun receivedThoughts(key: String) = reopenedThoughts[key].orEmpty()
    private val reopenedThoughts = mutableStateMapOf<String, Map<String, MessageContentUi.Reasoning>>()
    fun reopenedThought(key: String, itemId: String): MessageContentUi.Reasoning? = reopenedThoughts[key]?.get(itemId)
    private val reopenedBodies = mutableStateMapOf<String, List<MarkdownTypingSource>>()
    fun reopenedBody(key: String): List<MarkdownTypingSource> = reopenedBodies[key].orEmpty()
    private val replyEntrances = mutableSetOf<ReplyEntrancePart>()
    fun claimReplyEntrance(part: ReplyEntrancePart) = !baseline && replyEntrances.add(part)
    private var replyControl: ReplyPresentationControl? = null
    fun retainReplyControl(control: ReplyPresentationControl) { replyControl = control }
    fun replyPlayback(current: ReplyPlayback?): ReplyPlayback? =
        current ?: replyControl?.let { ReplyPlayback(it, runtimePaused = false) }
    private val reasoningClaims = mutableSetOf<Pair<String, String>>()
    private val handoffs = mutableMapOf<String, ReasoningHandoff>()
    fun claimReasoning(owner: String, itemId: String): Boolean = reasoningClaims.add(owner to itemId) && !baseline
    fun handoff(owner: String, initial: List<ReportedReasoning>) = handoffs.getOrPut(owner) {
        ReasoningHandoff(if (baseline) initial else emptyList())
    }
    private val releasedLeading = mutableSetOf<String>()
    fun leadingAlreadyReleased(key: String) = baseline || key in releasedLeading
    fun releaseLeading(key: String) { releasedLeading.add(key) }
    private val detachedAnswers = mutableStateMapOf<String, Boolean>()
    fun rememberReleasedBody(key: String) { detachedAnswers[key] = true }
    fun bodyWasReleased(key: String) = detachedAnswers[key] == true
    private val presentedBodies = mutableMapOf<String, List<MarkdownTypingSource>>()
    // A retained control can be attached while composing a candidate window.
    // Keep its first-live vs historical decision in that same Compose snapshot.
    private val historicalBodies by lazy(LazyThreadSafetyMode.NONE) { mutableStateMapOf<String, Boolean>() }
    fun seedHistoricalBody(key: String) {
        // Once read (also by the background lane), the live/historical choice is fixed.
        historicalBodies.putIfAbsent(key, true)
    }
    fun bodyBaseline(key: String, sources: List<MarkdownTypingSource>): List<MarkdownTypingSource> =
        if (historicalBodies.getOrPut(key) { baseline }) sources.toList() else presentedBodies[key].orEmpty()
    fun bodyPresented(key: String, sources: List<MarkdownTypingSource>) { presentedBodies[key] = sources }
    private val owners = mutableMapOf<String, WorkflowVisualAdmission>()
    private val motions = mutableMapOf<String, WorkflowNodeMotions>()
    fun admittedWorkflowSteps(key: String, steps: List<MessageContentUi>): Int? = owners[key]?.admittedCount(steps)
    fun motions(key: String, steps: List<MessageContentUi>, running: Boolean) = motions.getOrPut(key) {
        WorkflowNodeMotions(if (baseline || !running) steps else emptyList())
    }
    fun owner(key: String, steps: List<MessageContentUi>, running: Boolean) = owners.getOrPut(key) {
        WorkflowVisualAdmission(if (baseline || !running) steps.mapIndexed { index, item -> item.workflowKey(index) }
            else emptyList(), animateFirstNarration = !baseline && running)
    }
}

internal val LocalWorkflowVisualScope = staticCompositionLocalOf<WorkflowVisualScope?> { null }

// Page-owned, not retained by the LRU or the playback control. A tail at entry
// is ambiguous: even a completed request cannot prove it was inter-step prose.
// Only an actual successor in the same section partition can disambiguate it.
internal class ReopenedInterlude private constructor(
    private val key: String,
    private val prior: AssistantWorkflowContent,
    private val received: List<MarkdownTypingSource>,
) {
    companion object {
        fun capture(row: String, snapshot: AssistantWorkflowContent): ReopenedInterlude? {
            val sections = snapshot.presentationSections()
            val section = sections.last()
            if (section.work?.running != true || section.steps.isEmpty() || section.body.isNotEmpty() ||
                section.pending.isEmpty() || section.pending.any { it !is MessageContentUi.Text } ||
                section.steps.any { item -> when (item) {
                    is MessageContentUi.Reasoning -> item.reported.activeSinceNanos != null
                    is MessageContentUi.Tool -> item.step.state == WorkStepState.PENDING ||
                        item.step.state == WorkStepState.AWAITING_EXIT || item.step.activity.inFlight ||
                        item.step.awaitingDispatch || item.step.awaitingExecutionTarget
                    else -> false
                } }) return null
            val received = section.pending.map {
                it as MessageContentUi.Text
                MarkdownTypingSource(it.itemId, it.text, it.markdownWindow)
            }
            if (received.none { it.text.isNotBlank() }) return null
            return ReopenedInterlude(workflowSectionKey(row, sections.lastIndex), section, received)
        }
    }

    fun prefix(row: String, current: AssistantWorkflowContent, hasSuccessor: Boolean): List<MarkdownTypingSource>? {
        if (!hasSuccessor || row != key || current.work?.running != false || current.pending.isNotEmpty() ||
            current.steps != prior.steps || current.leading != prior.leading || current.body.size < received.size ||
            current.body.any { it !is MessageContentUi.Text }) return null
        val ids = mutableSetOf<String>()
        for (item in current.leading + current.body) if (item is MessageContentUi.Text && !ids.add(item.itemId)) return null
        val parts = received.indices.map { index ->
            val before = prior.pending[index] as MessageContentUi.Text
            val after = current.body[index] as MessageContentUi.Text
            if (before.replyImageOwner != after.replyImageOwner) return null
            MarkdownTypingSource(after.itemId, after.text, after.markdownWindow)
        }
        if (!markdownTypingAppends(received, parts)) return null
        // Map the captured markdown, never the newly appended suffix. The normal
        // closure and ink/draw gates still control when this text is displayed.
        return prior.bodyTypingSources() + received
    }
}

// A route return can change this once after the old parts have been drawn.
// Only readers of the received prefix should restart, not the whole reply.
internal val LocalReopenedInterlude = compositionLocalOf<ReopenedInterlude?> { null }

internal class WorkflowVisualAdmission(initial: List<String>, private var animateFirstNarration: Boolean) {
    private val admitted = mutableStateMapOf<String, Unit>().apply { initial.forEach { put(it, Unit) } }
    fun contains(key: String) = admitted.containsKey(key)
    fun admittedCount(steps: List<MessageContentUi>): Int =
        steps.withIndex().count { (index, item) -> contains(item.workflowKey(index)) }
    fun liveBaseline(sources: List<MarkdownTypingSource>) = if (animateFirstNarration) emptyList() else sources.toList()
    fun admit(keys: List<String>) { keys.forEach { admitted[it] = Unit } }
    fun settled(steps: List<MessageContentUi>) = steps.withIndex().all { (index, item) -> contains(item.workflowKey(index)) }
    fun initialBaseline(sources: List<MarkdownTypingSource>, baselineOnly: Boolean): List<MarkdownTypingSource> {
        val animate = animateFirstNarration && !baselineOnly
        animateFirstNarration = false
        return if (animate) emptyList() else sources.toList()
    }
    fun blockedText(steps: List<MessageContentUi>): Set<String> = buildSet {
        var blocked = false
        steps.forEachIndexed { index, item ->
            if (blocked && item is MessageContentUi.Text && !this@WorkflowVisualAdmission.contains(item.workflowKey(index))) add(item.itemId)
            if (!this@WorkflowVisualAdmission.contains(item.workflowKey(index))) blocked = true
        }
    }
}

internal fun workflowBlockedTextSources(steps: List<MessageContentUi>, reasoningReady: (ReportedReasoning) -> Boolean): Set<String> {
    var ready = true
    return buildSet {
        steps.forEach { item ->
            if (item is MessageContentUi.Reasoning && !reasoningReady(item.reported)) ready = false
            if (!ready && item is MessageContentUi.Text) add(item.itemId)
        }
    }
}

/** Confirmed narration owns its budget separately from the final answer. */
@Composable
internal fun WorkflowNarrationContent(
    steps: List<MessageContentUi>,
    plainText: Boolean,
    sources: List<MarkdownTypingSource>,
    running: Boolean,
    paused: Boolean,
    expanded: Boolean,
    stopped: Boolean,
    revealResetEpoch: Long,
    reasoningReady: (ReportedReasoning) -> Boolean,
    onVisibleAdvance: () -> Unit,
    admission: WorkflowVisualAdmission? = null,
    exiting: Boolean = false,
    content: @Composable (WorkflowNarration) -> Unit,
) {
    run {
        val playback = LocalReplyPlayback.current
        val cursorDetached = LocalReplyCursorDetached.current
        val displayPaused = paused || exiting || playback?.paused == true
        val texts = remember(sources) { sources.map { it.text } }
        val projection = rememberMarkdownProjection(texts, streaming = running, windows = sources.map { it.window })
        val displayExpanded = expanded || exiting
        val baselineOnly = !displayExpanded || stopped || playback?.control?.finished == true
        SideEffect { if (!cursorDetached && baselineOnly && admission != null) playback?.control?.skipLane(admission, ReplyLaneSkip.NARRATION_BASELINE) }
        val blocked = workflowBlockedTextSources(steps, reasoningReady) +
            if (baselineOnly) emptySet() else admission?.blockedText(steps).orEmpty()
        // Reopening is a silent baseline; reasoning handoff never resets this owner.
        val reveal = key(displayExpanded, stopped) {
            val baseline = remember(admission, revealResetEpoch, cursorDetached) {
                if (cursorDetached && !baselineOnly) admission?.liveBaseline(sources)
                else admission?.initialBaseline(sources, baselineOnly)
            }
            rememberMarkdownReveal(sources, projection, streaming = running && !displayPaused,
                terminal = !running && projection?.sources == texts, resetEpoch = revealResetEpoch, onVisibleAdvance = onVisibleAdvance,
                enabled = expanded && !stopped && !paused, allowBaselinePrefix = false, blockedSources = blocked, live = running,
                initialBaseline = baseline, presentationLane = admission.takeUnless { baselineOnly }, awaitPaintAdmission = true)
        }
        val keys = remember(steps) { steps.mapIndexed { index, item -> item.workflowKey(index) } }
        // Admit through the first outstanding narration, including that text so it can draw.
        // Existing keys are never withdrawn when a newer snapshot appends to the text.
        val waitFor = if (admission == null || baselineOnly || displayPaused || admission.settled(steps)) -1 else
            steps.indexOfFirst { it is MessageContentUi.Text && it.text.isNotBlank() &&
                !reveal.wasDrawn(it.itemId, it.text, it.markdownWindow) }
        SideEffect {
            if (!cursorDetached && !paused && !exiting && playback?.paused != true) admission?.admit(if (waitFor < 0) keys else keys.take(waitFor + 1))
        }
        if (waitFor >= 0 && waitFor < steps.lastIndex) {
            val text = steps[waitFor] as MessageContentUi.Text
            RecordReplyUiWait(admission, text.itemId, reveal.waitStage(text))
        }
        val entryVisible = remember(admission, baselineOnly) {
            { key: String -> baselineOnly || admission?.contains(key) != false }
        }
        CompositionLocalProvider(LocalReasoningPaused provides paused) {
            content(remember(projection, reveal, entryVisible) { WorkflowNarration(projection, reveal, entryVisible) })
        }
    }
}
