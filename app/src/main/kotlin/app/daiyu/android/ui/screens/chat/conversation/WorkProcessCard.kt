package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ui.screens.settings.settingsDisclosureRotation
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

// Shared by the isolated replay's unfiltered publication tap and the card's own gate.
// Never infer eligibility from a phase, target or dispatch bit: use the real predicate.
internal fun WorkStepUi.replayPreparing(paint: ChatGeometryTrace.WorkflowPaint, atCard: Boolean) {
    if (displayActivity != ToolActivityUi.PREPARING) return
    val terminal = category == "terminal" || category == "background_job"
    paint.preparing(checkNotNull(ChatGeometryTrace.replayOwnerId(toolCallId)), isVisibleInWorkflow,
        terminal, terminal && executionTargetLabel.isNullOrBlank(), awaitingDispatch,
        activity == ToolActivityUi.PREPARING, atCard)
}

// Per header, per label. Only a text draw nested in this header pass can
// co-sign its status; a previous pass or a different activity cannot do so.
private class ReplayStatusLabel {
    private var node: LayoutCoordinates? = null
    var drawn = false
    val modifier = Modifier.onPlaced { node = it }.drawWithContent {
        drawContent()
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val bounds = node?.takeIf { it.isAttached }?.boundsInWindow()
            drawn = bounds != null && size.width > 0f && size.height > 0f &&
                bounds.height >= size.height * .9f && bounds.width >= size.width * .5f
        }
    }
}

private class WorkflowSurfaceTrace {
    val id = app.daiyu.android.diagnostics.ChatGeometryTrace.newId()
    var kinds = 0
    var coordinates: LayoutCoordinates? = null
}

@Composable
internal fun WorkProcessCard(work: WorkProcessUi, ownerKey: String, modifier: Modifier = Modifier, allowLiveTiming: Boolean = false, generationComplete: Boolean = !work.running, stopped: Boolean = false, revealResetEpoch: Long = 0L, onVisibleAdvance: () -> Unit = {}, handoff: ReasoningHandoff? = null, onDisclosureHandoffReady: (Boolean) -> Unit = {}, onExpandedChange: (Boolean) -> Unit = {}, answerPending: Boolean = false, workflowTextSettled: Boolean = true, requireClose: Boolean = false, closeForQueuedUser: Boolean = false, content: (@Composable (Boolean) -> Unit)? = null, nodeMotions: WorkflowNodeMotions? = null, motionItems: List<MessageContentUi>? = null, deferredArchive: WorkflowVisualScope? = null, toolContent: @Composable (WorkStepUi) -> Unit = {}) {
    val replay = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        ChatGeometryTrace.replayWorkflow else null
    val observeCard = replay != null && LocalChatPresentationActive.current
    val displayedWork = remember(work) {
        if (observeCard && replay != null) androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            for (segment in work.segments) for (step in segment.steps) step.replayPreparing(replay, atCard = true)
        }
        work.withResolvedTerminalCards()
    } ?: return
    ChatPageHostProbe.sampleRebuild?.invoke("card")
    val segments = displayedWork.segments
    val reasoning = segments.mapNotNull { it.reasoning }
    val visualScope = LocalWorkflowVisualScope.current
    val sequence = handoff ?: remember(ownerKey, visualScope) {
        visualScope?.handoff(ownerKey, reasoning) ?: ReasoningHandoff(reasoning)
    }
    val reasoningReady = stopped || sequence.ready(reasoning)
    val finishing = !work.running || answerPending || requireClose
    val finished = finishing && reasoningReady && workflowTextSettled
    var expandedOverride by rememberSaveable(ownerKey, finishing, stopped) { mutableStateOf<Boolean?>(null) }
    var overrideFinished by rememberSaveable(ownerKey) { mutableStateOf(finishing) }
    var overrideStopped by rememberSaveable(ownerKey) { mutableStateOf(stopped) }
    val sectionInteraction = LocalSectionInteraction.current
    val currentOverride = expandedOverride.takeIf { overrideFinished == finishing && overrideStopped == stopped }
    var automaticallyClosed by rememberSaveable(ownerKey, finishing, stopped) { mutableStateOf(false) }
    // The queue's receipt can disappear a frame before this same workflow is sealed.
    // Remember its automatic closure by card, not by that transient finishing phase.
    var closedForQueuedUser by rememberSaveable(ownerKey) { mutableStateOf(false) }
    androidx.compose.runtime.SideEffect { if (finished) automaticallyClosed = true }
    androidx.compose.runtime.SideEffect { if (finished && closeForQueuedUser) closedForQueuedUser = true }
    val expanded = currentOverride?.takeUnless { requireClose && finished }
        ?: ((replayExpandedCards && generationComplete && !requireClose && !stopped) ||
            (!stopped && !finished && !automaticallyClosed && !closedForQueuedUser))
    // A collapsed timeline reached offscreen must not replay its exit on the returning window.
    val backgroundClosed = visualScope?.backgroundClosed(ownerKey, motionItems.orEmpty()) == true
    val visibility = remember(ownerKey, backgroundClosed) { MutableTransitionState(expanded) }
    val detailExtent = remember(ownerKey, backgroundClosed) { WorkflowCardExtent(expanded) }
    visibility.targetState = detailExtent.keepsContent(expanded)
    val disclosure = rememberWorkflowDisclosureMotion(ownerKey, visibility, collapseUp = true,
        targetExpanded = expanded, animationIdle = detailExtent.idle(expanded),
        pendingCardHeight = remember(detailExtent) { detailExtent::pendingHeight })
    val fullyClosed = visibility.isIdle && !visibility.currentState && !visibility.targetState
    var contentMounted by remember(ownerKey) { mutableStateOf(false) }
    // Only skip the detail machinery of a settled archive. A restored open
    // card, reversal or exiting child still owns the original transition.
    val dormant = deferredArchive != null && fullyClosed && !contentMounted
    if (dormant) ChatPageHostProbe.sampleRebuild?.invoke("foldedArchive")
    if (!dormant) LaunchedEffect(detailExtent, expanded, if (expanded) detailExtent.fullHeight else 0) {
        detailExtent.animate(expanded, disclosure.closingDetailHeight, disclosure.upwards) { from, to ->
            val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
            if (trace.active) disclosure.trace("workflow_extent_animation_start", "row" to trace.replayOwnerId(ownerKey),
                "scope" to visualScope?.diagnosticId, "expanded" to expanded, "from_px" to from, "to_px" to to)
        }
    }
    val paused = work.controlActivity == ToolActivityUi.PAUSED || work.controlActivity == ToolActivityUi.PAUSING
    val disclosureHandoffReady = reasoningReady && fullyClosed && !contentMounted && !(work.running && paused)
    androidx.compose.runtime.SideEffect {
        onDisclosureHandoffReady(disclosureHandoffReady); onExpandedChange(expanded)
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) disclosure.trace("workflow_disclosure_state",
            "row" to app.daiyu.android.diagnostics.ChatGeometryTrace.replayOwnerId(ownerKey),
            "running" to work.running, "finished" to finished, "expanded" to expanded,
            "fully_closed" to fullyClosed, "content_mounted" to contentMounted,
            "handoff_ready" to disclosureHandoffReady, "reasoning_ready" to reasoningReady,
            "background_closed" to backgroundClosed, "retained_scope" to visualScope?.diagnosticId,
            "reveal_epoch" to revealResetEpoch, "step_count" to segments.sumOf { it.steps.size },
            "text_settled" to workflowTextSettled, "paused" to paused,
            "queue_close_requested" to closeForQueuedUser, "closed_for_queue" to closedForQueuedUser)
    }
    val manuallyClosed = currentOverride == false && fullyClosed
    androidx.compose.runtime.SideEffect {
        if (stopped) reasoning.forEach(sequence::complete)
        else if (manuallyClosed) reasoning.filter { it.activeSinceNanos == null }.forEach(sequence::complete)
    }
    val reasoningState = rememberSaveableStateHolder()
    // Inner cards keep their disclosure in this holder only while the detail is shown. Once the whole
    // workflow has closed, reopening it starts every inner card from its default collapsed state.
    androidx.compose.runtime.SideEffect { if (fullyClosed && !contentMounted) reasoningState.removeState("ordered-content") }
    val items = motionItems ?: segments.flatMap { segment ->
        listOfNotNull(segment.reasoning?.let { MessageContentUi.Reasoning(it) }) + segment.steps.map { MessageContentUi.Tool(it) }
    }
    // Visibility is the source of truth: a restored open card needs its baseline on
    // the first frame, and an exiting detail keeps the same owner until disposal.
    val motions = when {
        deferredArchive == null -> nodeMotions ?: remember(ownerKey) { WorkflowNodeMotions(items) }
        fullyClosed && !contentMounted -> null
        else -> deferredArchive.motions(ownerKey, items, running = false)
    }
    if (deferredArchive == null) androidx.compose.runtime.SideEffect {
        if (!expanded || stopped) motions?.suppress(items)
    }
    val colors = conversationColors()
    val headerHeight = remember(ownerKey) { androidx.compose.runtime.mutableIntStateOf(0) }
    val surfaceTrace = remember(ownerKey) { WorkflowSurfaceTrace() }
    val boundary = LocalCompressionBoundary.current
    val boundaryCard = if (boundary == null) null else remember(surfaceTrace) {
        CompressionBoundaryTrace.Card(surfaceTrace.id) { surfaceTrace.coordinates }
    }
    if (boundary != null && boundaryCard != null) DisposableEffect(boundary, boundaryCard) {
        boundary.cards.add(boundaryCard)
        onDispose { boundary.cards.remove(boundaryCard) }
    }
    val timelineGeometry = remember(ownerKey) { WorkflowTimelineGeometry() }
    val title = work.title
    val progressSummary = displayedWork.progressSummary
    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
    val diagnosticsEnabled = RuntimeDiagnostics.enabled
    // A closed card has no detail watch. Keep the replay observer subscribed to
    // route changes, but don't rebuild every retained header just to log activity.
    val watchDetails = diagnosticsEnabled && expanded && !paused && !stopped && contentMounted && items.isNotEmpty()
    val presentationActive = (watchDetails || (diagnosticsEnabled || trace.active) && trace.replayWorkflow != null) &&
        LocalChatPresentationActive.current
    val replyTraceId = if (diagnosticsEnabled) LocalReplyPlayback.current?.control?.diagnosticId else null
    val detailWatch = if (watchDetails && presentationActive) {
        val watchScope = rememberCoroutineScope()
        remember(surfaceTrace, watchScope) {
            WorkflowDetailWatch(watchScope) {
                RuntimeDiagnostics.enabled && surfaceTrace.coordinates?.takeIf { it.isAttached }
                    ?.boundsInWindow()?.let { it.width > 0f && it.height >= headerHeight.intValue } == true
            }
        }
    } else null
    if (trace.active) {
        val completedSteps = displayedWork.completedStepCount
        val totalSteps = segments.sumOf { it.steps.size }
        val admitted = motionItems?.let { visualScope?.admittedWorkflowSteps(ownerKey, it) }
        WorkflowFrontierTrace { presentationActive ->
            // Counts change with source updates and visual gates independently. No trace per draw.
            DisposableEffect(ownerKey, visualScope, presentationActive, completedSteps, totalSteps, admitted,
                reasoningReady, workflowTextSettled, expanded, work.running) {
                trace.sample("workflow_progress_frontier", "row" to trace.replayOwnerId(ownerKey),
                    "scope" to visualScope?.diagnosticId, "active" to presentationActive,
                    "header_completed" to completedSteps, "header_total" to totalSteps, "admitted_entries" to admitted,
                    "reasoning_ready" to reasoningReady, "text_settled" to workflowTextSettled,
                    "expanded" to expanded, "running" to work.running)
                onDispose { }
            }
        }
    }
    CompositionLocalProvider(LocalWorkflowDisclosureParent provides disclosure,
        LocalWorkflowNodeMotions provides motions,
        LocalWorkflowMotionOwner provides ownerKey,
        LocalWorkflowTimelineGeometry provides timelineGeometry,
        LocalWorkflowNodeMotionEnabled provides (expanded && !stopped && work.controlActivity != ToolActivityUi.PAUSED && work.controlActivity != ToolActivityUi.PAUSING),
        LocalReasoningPaused provides (work.controlActivity == ToolActivityUi.PAUSED || work.controlActivity == ToolActivityUi.PAUSING)) {
    Column(modifier.fillMaxWidth().then(disclosure.containerModifier)
        .onGloballyPositioned {
            surfaceTrace.coordinates = it
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) app.daiyu.android.diagnostics.ChatGeometryTrace.record("card",
                "bottom" to (it.positionInWindow().y + it.size.height), "height" to it.size.height)
        }
        .streamingWorkflowSurface(colors.surface, colors.line, 12.dp,
            if (colors.dark) Color(0x05FFFFFF) else Color(0x40FFFFFF), headerHeight = { headerHeight.intValue },
            diagnosticMotion = disclosure,
            afterSurfacePaint = if (!presentationActive || trace.replayWorkflow == null) null else { header, painted ->
                val node = surfaceTrace.coordinates?.takeIf { it.isAttached }
                if (node != null) {
                    val bounds = node.boundsInWindow()
                    val y = node.positionInWindow().y
                    val visible = minOf(y + painted, bounds.bottom) - maxOf(y, bounds.top)
                    if (bounds.width >= node.size.width * .5f && visible >= header * .9f) {
                        trace.replayWorkflow?.surface(surfaceTrace.id, work.running, expanded,
                            fullyClosed && !contentMounted && finished, header, painted, visible.toInt(),
                            reasoning.lastOrNull()?.text?.length ?: 0, trace.replayOwnerId(reasoning.lastOrNull()?.itemId))
                        replay?.closeStage(surfaceTrace.id, finishing, reasoningReady, workflowTextSettled,
                            expanded, !fullyClosed || contentMounted)
                        if (replay?.sampleHandoffTiming == true) reasoning.lastOrNull()?.let { thought ->
                            replay.thoughtSurfaceTiming(checkNotNull(trace.replayOwnerId(thought.itemId)),
                                thought.text.length, thought.activeSinceNanos != null, work.running, expanded,
                                painted > header && visible > header)
                        }
                    }
                }
            },
            observeOrdinarySurface = detailWatch?.let { { it.watching } },
            surfaceDiagnostic = { kind, layout, header, painted, available ->
                val idle = detailExtent.idle(expanded)
                val fullDetail = detailExtent.fullHeight
                val mounted = contentMounted
                val measured = timelineGeometry.measuredItems
                val allocated = timelineGeometry.fullyAllocatedItems
                val natural = timelineGeometry.naturalHeight
                val extent = timelineGeometry.railExtent
                fun report(phase: String?) = RuntimeDiagnostics.workflowSurfaceGeometry(surfaceTrace.id,
                    kind, layout, header, painted, available, fullDetail, expanded, stopped, idle,
                    items.size, mounted, work.running, measured, allocated, natural, extent,
                    trace.replayOwnerId(ownerKey), replyTraceId, phase)
                // Keep the first observation, but don't mistake a single entrance frame for a stall.
                if (kind > 0 && (kind <= 2 || expanded && items.isNotEmpty() && (idle || kind == 4))) {
                    val token = 1 shl ((kind - 1) + if (stopped) 4 else 0)
                    if ((surfaceTrace.kinds and token) == 0) {
                        surfaceTrace.kinds = surfaceTrace.kinds or token
                        report(null)
                    }
                }
                if (detailWatch != null) {
                    if (kind in 3..4 && measured > 0) detailWatch.blank { report(it) }
                    else if (detailWatch.watching) detailWatch.end(visible = kind == 0 && painted > header) { report(it) }
                }
            })
        .testTag("work-process-surface")) {
        // Disclosure ownership and its real handoff stay outside the measured header.
        // Switching to expanded forces the same header slot, never a second click target.
        // A whole bundle is composed before any of its children are measured. A cold
        // negative hint taken at composition would miss every preceding sibling.
        // Opt in only within an independently eligible static section. The session
        // still checks the exact text pair and constraints at measure, never a hash.
        val earlier = LocalEarlierHistory.current
        val shared = dormant && !earlier && LocalArchiveTurnCount.current >= 8 &&
            LocalReplySegments.current?.shareFoldedHeaders == true && sectionInteraction != null &&
            !sectionInteraction.value && boundary == null && title.length <= 80
        val header = if (deferredArchive != null && (earlier || shared) && finished &&
            !expanded && fullyClosed && !contentMounted && progressSummary.length <= 160)
            ReplySegment.WorkflowHeader(title, progressSummary) else null
        ReplySegmentSlot(header, sectionDirect = if (shared && header != null) false else null) {
            if (earlier && header != null && trace.active) DisposableEffect(ownerKey) {
                trace.sample("earlier_workflow_header_mount", "row" to trace.replayOwnerId(ownerKey))
                onDispose { }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().onSizeChanged { headerHeight.intValue = it.height }) {
                // This is a separate subcomposition during measure, not part of
                // the outer card's initial composition or its text layout.
                val timing = ScrollTextTiming.active?.draws
                val start = if (timing != null) System.nanoTime() else 0L
                val summaryWidth = maxWidth * .56f
                val stacked = maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.2f
                Row(Modifier.fillMaxWidth().testTag("work-process-header").workflowInkClearance().then(disclosure.headerModifier).heightIn(min = 44.dp).conversationClickable {
                    if (requireClose && finished) return@conversationClickable
                    sectionInteraction?.value = true
                    disclosure.toggle(opening = !expanded)
                    overrideFinished = finishing; overrideStopped = stopped; expandedOverride = !expanded
                }
                    .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(ToolOperationIcons.operation("chain"),
                        null, Modifier.size(18.dp).testTag("work-process-icon"), tint = colors.accent)
                    Column(Modifier.weight(1f).then(boundaryCard?.titleProbe ?: Modifier)) {
                        Text(title, Modifier.fillMaxWidth(), color = colors.text,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (stacked) Text(progressSummary, Modifier.fillMaxWidth(), color = colors.muted,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp))
                    }
                    if (!stacked) Text(progressSummary, Modifier.widthIn(max = summaryWidth),
                        color = colors.muted, style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp))
                    Icon(DaiyuIcons.ChevronRight,
                        if (expanded) "收起$title" else "展开$title", Modifier.size(14.dp).settingsDisclosureRotation(expanded), tint = colors.muted)
                }
                timing?.add(ScrollDrawTiming.Kind.CARD_HEADER, start, System.nanoTime())
            }
        }
        if (!dormant) AnimatedVisibility(visibility, enter = fadeIn(), exit = ExitTransition.None) {
            DisposableEffect(ownerKey) {
                contentMounted = true
                onDispose { contentMounted = false }
            }
            Column(Modifier.clipToBounds().layout { measurable, constraints ->
                val detail = measurable.measure(constraints)
                detailExtent.fullHeight = detail.height
                val height = detailExtent.measure(expanded, disclosure.closingDetailHeight)
                if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) disclosure.trace("extent",
                    "full" to detail.height, "shown" to height, "offset" to detailExtent.contentOffset,
                    "expanded" to expanded, "closing_limit_px" to disclosure.closingDetailHeight)
                layout(detail.width, height) {
                    detail.placeRelative(0, detailExtent.contentOffset)
                    // The clipped outer bounds can already be zero while the inner offset is still settling.
                    detailExtent.placed(height)
                }
            }) {
                HorizontalDivider(thickness = 1.dp, color = colors.line)
                Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 3.dp, bottom = 4.dp)) {
                    if (content != null) reasoningState.SaveableStateProvider("ordered-content") { content(expanded) }
                    else {
                        var precedingReady = true
                        segments.forEachIndexed { segmentIndex, segment ->
                            if (!precedingReady) return@forEachIndexed
                            if (!segment.narration.isNullOrBlank()) {
                                val narrationConnector = segments.take(segmentIndex).any { it.steps.isNotEmpty() || it.reasoning != null } &&
                                    segments.drop(segmentIndex).any { it.steps.isNotEmpty() || it.reasoning != null }
                                Text(segment.narration, Modifier.fillMaxWidth().drawBehind {
                                    if (narrationConnector) drawLine(colors.line, Offset(5.dp.toPx(), 0f),
                                        Offset(5.dp.toPx(), size.height), 1.dp.toPx())
                                }.padding(start = if (narrationConnector) 18.dp else 0.dp), color = colors.muted,
                                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 22.sp))
                            }
                            segment.reasoning?.let { reported ->
                                key(ownerKey, "reasoning", reported.itemId) {
                                    reasoningState.SaveableStateProvider(reported.itemId) {
                                        WorkTimelineEntry(leadingConnector = segments.take(segmentIndex)
                                            .any { it.steps.isNotEmpty() || it.reasoning != null }) {
                                            ReasoningStepRow(ownerKey, reported,
                                                showConnector = segment.steps.isNotEmpty() || segments.drop(segmentIndex + 1)
                                                    .any { it.steps.isNotEmpty() || it.reasoning != null },
                                                allowLiveTiming = allowLiveTiming, generationComplete = generationComplete, stopped = stopped,
                                                revealResetEpoch = revealResetEpoch, parentExpanded = expanded,
                                                onVisibleAdvance = { if (expanded) onVisibleAdvance() },
                                                onHandoffReady = { if (it) sequence.complete(reported) })
                                        }
                                    }
                                }
                            }
                            if (!stopped && segment.reasoning?.let { !sequence.ready(it) } == true) precedingReady = false
                            if (precedingReady) segment.steps.forEachIndexed { index, step ->
                                key(ownerKey, step.renderKey) {
                                    val laterStep = index < segment.steps.lastIndex ||
                                        segments.drop(segmentIndex + 1).any { it.steps.isNotEmpty() || it.reasoning != null }
                                    WorkTimelineEntry(leadingConnector = index > 0 || segment.reasoning != null ||
                                        segments.take(segmentIndex).any { it.steps.isNotEmpty() || it.reasoning != null }) {
                                        WorkStepRow(step, showConnector = laterStep, toolContent = toolContent, flowRunning = work.running)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

// The frontier sample still records every activation and revocation, including
// for closed cards. No cached read of the gate in a delayed callback.
@Composable
private fun WorkflowFrontierTrace(content: @Composable (Boolean) -> Unit) {
    content(LocalChatPresentationActive.current)
}

/** A single compact timeline row shared by work summaries and ordered mixed content. */
// Only pending paint receipts need a new host callback, not the whole assistant row.
internal val LocalToolCardPaintFeedback = compositionLocalOf<((String, LayoutCoordinates) -> Boolean)?> { null }

internal fun interface ArchivedToolDetailLoader { suspend fun load(key: String): WorkStepUi? }
internal val LocalArchivedToolDetail = staticCompositionLocalOf<ArchivedToolDetailLoader?> { null }

private class ToolCardPaintFrame(var coordinates: LayoutCoordinates? = null)

// The live batch can finish preparation while the incoming edge still owns
// the rail. Keep the actual entrance label for that fade, not a second timer.
// No new dispatch, delayed receipt or change to the tool/detail model. Losing
// visibility, changing owner, pausing or any result immediately ends the handoff.
@Composable
private fun rememberToolHeaderActivity(step: WorkStepUi, flowRunning: Boolean,
    appearance: WorkflowToolAppearance?, line: WorkflowLineMotion): ToolActivityUi {
    val current = step.displayActivity
    if (appearance == null || appearance.settled || line.incoming == null || !flowRunning ||
        !LocalChatPresentationActive.current || !LocalWorkflowNodeMotionEnabled.current ||
        step.owner == null || step.awaitingDispatch || step.awaitingExecutionTarget ||
        step.state != WorkStepState.PENDING || step.toolName == app.daiyu.android.integration.tools.WaitSecondsTool.NAME ||
        (current != ToolActivityUi.PREPARING && current != ToolActivityUi.RUNNING)) return current
    val enteredPreparing = remember(appearance, step.owner, step.renderKey, step.toolCallId, step.toolName) {
        (!appearance.arrived && current == ToolActivityUi.PREPARING) ||
            (!appearance.arrived && line.preparingAtGate)
    }
    return if (enteredPreparing) ToolActivityUi.PREPARING else current
}

@Composable
private fun Modifier.replayStepPaint(step: WorkStepUi, activity: ToolActivityUi, mount: ReplayMount?,
    label: ReplayStatusLabel?): Modifier {
    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
    if (trace.replayWorkflow == null || !LocalChatPresentationActive.current) return this
    val frame = remember(step.renderKey) { ToolCardPaintFrame() }
    val preparing = activity == ToolActivityUi.PREPARING
    if (preparing) androidx.compose.runtime.SideEffect {
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            trace.replayWorkflow?.preparingHeader(checkNotNull(trace.replayOwnerId(step.toolCallId)), clipped = false)
        }
    }
    return then(mount ?: Modifier).onPlaced {
        frame.coordinates = it
        mount?.observe(ChatGeometryTrace.PaintStage.PLACED)
    }.drawWithContent {
        label?.drawn = false
        drawContent()
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val node = frame.coordinates?.takeIf { it.isAttached }
            if (node != null) {
                val bounds = node.boundsInWindow()
                if (size.width > 0f && size.height > 0f && bounds.height >= size.height * .9f && bounds.width >= size.width * .5f) {
                    if (label?.drawn == true) trace.replayWorkflow?.step(checkNotNull(trace.replayOwnerId(step.toolCallId)),
                        activity.ordinal, step.hasScreenScreenshot)
                    else mount?.observe(ChatGeometryTrace.PaintStage.NO_INK)
                } else if (preparing) {
                    mount?.missed(located = true, sized = size.width > 0f && size.height > 0f)
                    trace.replayWorkflow?.preparingHeader(checkNotNull(trace.replayOwnerId(step.toolCallId)), clipped = true)
                }
            } else mount?.observe(ChatGeometryTrace.PaintStage.UNLOCATED)
        }
    }
}

@Composable
internal fun Modifier.toolCardPaintFeedback(step: WorkStepUi): Modifier {
    val scope = LocalWorkflowVisualScope.current ?: return this
    if (!scope.awaitsToolPaint(step.renderKey)) return this
    val report = LocalToolCardPaintFeedback.current ?: return this
    val frame = remember(scope, step.renderKey) { ToolCardPaintFrame() }
    return onPlaced { frame.coordinates = it }.drawWithContent {
        drawContent()
        if (scope.awaitsToolPaint(step.renderKey) && frame.coordinates?.let { report(step.toolCallId, it) } == true) {
            scope.toolPainted(step.renderKey)
        }
    }
}

@Composable
internal fun WorkStepRow(step: WorkStepUi, showConnector: Boolean = false, flowRunning: Boolean = false, toolContent: @Composable (WorkStepUi) -> Unit = {}) {
    if (!step.isVisibleInWorkflow) return
    val colors = conversationColors()
    val lineMotion = LocalWorkflowLineMotion.current
    val appearance = rememberWorkflowToolAppearance("tool:${step.renderKey}")
    var expanded by rememberSaveable(step.renderKey) { mutableStateOf(replayExpandedCards) }
    val visibility = remember(step.renderKey) { MutableTransitionState(expanded) }
    visibility.targetState = expanded
    val disclosure = rememberWorkflowDisclosureMotion(step.renderKey, visibility)
    val activity = rememberToolHeaderActivity(step, flowRunning, appearance, lineMotion)
    // Both observations belong to the same render occurrence. Parent paint can
    // precede a nonzero appearance alpha; it is never a header draw receipt.
    val preparingMount = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" &&
        activity == ToolActivityUi.PREPARING && LocalChatPresentationActive.current) {
        remember(step.renderKey, step.toolCallId) {
            ChatGeometryTrace.replayWorkflow?.bindPaint(step.toolCallId, thought = false)?.let(::ReplayMount)
        }
    } else null
    if (RuntimeDiagnostics.enabled && LocalChatPresentationActive.current) {
        LocalWorkflowVisualScope.current?.let { scope ->
            val mount = remember(scope, step.renderKey) { Any() }
            val epoch = RuntimeDiagnostics.currentEpoch()
            androidx.compose.runtime.SideEffect {
                if (RuntimeDiagnostics.enabled && RuntimeDiagnostics.currentEpoch() == epoch) {
                    scope.toolStatusWatch.observe(epoch, step.renderKey, mount, step.state, activity)?.let {
                        RuntimeDiagnostics.workflowToolStatusChange(scope.diagnosticId, it, flowRunning, epoch)
                    }
                }
            }
        }
    }
    val running = activity == ToolActivityUi.RUNNING || activity == ToolActivityUi.PREPARING ||
        activity == ToolActivityUi.PAUSING || activity == ToolActivityUi.PAUSED
    val tint = when {
        step.state == WorkStepState.FAILED -> colors.error
        step.state == WorkStepState.OK -> colors.success
        running -> colors.accent
        activity == ToolActivityUi.WAITING || activity == ToolActivityUi.UNKNOWN -> colors.warning
        else -> colors.muted
    }
    val stateLabel = when (activity) {
        ToolActivityUi.STOPPING -> "所属运行停止中"
        ToolActivityUi.STOPPED -> "所属运行已停止"
        ToolActivityUi.INTERRUPTED -> "所属运行已中断"
        else -> activity.label
    }
    val isWait = step.toolName == app.daiyu.android.integration.tools.WaitSecondsTool.NAME
    val disclosureLabel = if (expanded) "已展开" else "已折叠"
    // Keep disclosure and status ownership even when the static, folded row has no pixels here.
    val segment = if (LocalSegmentedTimeline.current && !expanded && visibility.isIdle &&
        !visibility.currentState && !isWait && step.name.length <= 256 && appearance?.settled == true &&
        (step.state == WorkStepState.OK || step.state == WorkStepState.FAILED) &&
        LocalWorkflowNodeMotions.current?.terminalSeen("tool:${step.renderKey}", step.state == WorkStepState.FAILED) == true)
        ReplySegment.Tool(step.name, stateLabel, step.category == "terminal" || step.category == "background_job") else null
    ReplySegmentSlot(segment) {
    Row(Modifier.fillMaxWidth().testTag("tool-step:${step.toolCallId}").then(disclosure.containerModifier).drawBehind {
        if (preparingMount != null) androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            preparingMount.observe(when {
                appearance == null || appearance.progress.value > 0f -> ChatGeometryTrace.PaintStage.PARENT_POSITIVE_ALPHA
                !appearance.arrived && (lineMotion.incoming?.fraction() ?: 1f) < 1f -> ChatGeometryTrace.PaintStage.PARENT_CONNECTING
                else -> ChatGeometryTrace.PaintStage.PARENT_ZERO_ALPHA
            })
        }
        if (showConnector) drawLine(colors.line,
            Offset(5.dp.toPx(), 27.dp.toPx()), Offset(5.dp.toPx(), minOf(size.height,
                27.dp.toPx() + (size.height + lineMotion.spacingAfter.toPx() - 27.dp.toPx()) * (lineMotion.outgoing?.fraction() ?: 1f))), 1.dp.toPx())
    }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.padding(top = 17.dp).width(12.dp), contentAlignment = Alignment.TopStart) {
            val terminal = step.state == WorkStepState.OK || step.state == WorkStepState.FAILED
            val spinning = flowRunning && !terminal && LocalWorkflowNodeMotionEnabled.current && activity in setOf(ToolActivityUi.PENDING,
                ToolActivityUi.QUEUED, ToolActivityUi.PREPARING, ToolActivityUi.RUNNING, ToolActivityUi.WAITING,
                ToolActivityUi.PAUSING, ToolActivityUi.STOPPING)
            val ring = running && !terminal
            Box(Modifier.size(10.dp).workflowInkClearance().workflowCompletion("tool:${step.renderKey}", step.state == WorkStepState.OK,
                failed = step.state == WorkStepState.FAILED, appearance = appearance).clip(CircleShape).then(when {
                    spinning -> Modifier
                    ring -> Modifier.border(1.5.dp, tint, CircleShape)
                    else -> Modifier.background(tint)
                }), contentAlignment = Alignment.Center) {
                if (spinning) WorkflowWaitingIndicator("tool:${step.renderKey}", tint)
                else if (step.state == WorkStepState.OK) Icon(DaiyuIcons.Check, null, Modifier.size(8.dp), tint = Color.White)
                else if (step.state == WorkStepState.FAILED) Icon(DaiyuIcons.Close, "执行失败", Modifier.size(8.dp), tint = Color.White)
            }
        }
        Column(Modifier.weight(1f).testTag("tool-step-body:${step.toolCallId}").workflowToolAppearance(appearance)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 280.dp || LocalDensity.current.fontScale >= 1.2f
                val label = if (ChatGeometryTrace.replayWorkflow != null && LocalChatPresentationActive.current)
                    remember(step.toolCallId, activity, stacked) { ReplayStatusLabel() } else null
                // A header can first draw below the editor. Moving its cached layer into
                // view does not rerun the child draw that asks the host for a receipt.
                // Keep pending headers on the real clearance/paint path until accepted.
                val awaitingPaint = LocalWorkflowVisualScope.current?.awaitsToolPaint(step.renderKey) == true
                Row(Modifier.fillMaxWidth().testTag("tool-step-header:${step.toolCallId}")
                    .workflowInkClearance(cacheInk = !awaitingPaint).then(disclosure.headerModifier).heightIn(min = 44.dp).conversationClickable {
                    disclosure.toggle(opening = !expanded); expanded = !expanded
                }
                    .semantics { stateDescription = if (isWait || stateLabel.isEmpty()) disclosureLabel else "$stateLabel · $disclosureLabel" }
                    .padding(vertical = 5.dp).toolCardPaintFeedback(step).replayStepPaint(step, activity, preparingMount, label), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(ToolOperationIcons.operation(step.operationGlyph), null, Modifier.size(18.dp).testTag("tool-operation-icon:${step.toolCallId}"), tint = colors.accent)
                    Column(Modifier.weight(1f)) {
                        Text(toolHeaderText(step.name, step.category in setOf("terminal", "background_job")), color = colors.text,
                            inlineContent = toolHeaderInlineContent(colors.text),
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!isWait && stacked && stateLabel.isNotEmpty()) Text(stateLabel, Modifier.fillMaxWidth().then(label?.modifier ?: Modifier), color = tint,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp))
                    }
                    if (!isWait && !stacked && stateLabel.isNotEmpty()) Text(stateLabel, Modifier.widthIn(max = 88.dp).width(IntrinsicSize.Max).then(label?.modifier ?: Modifier), color = tint,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp))
                    if (isWait) WaitStepElapsedTime(step)
                    Icon(DaiyuIcons.ChevronRight,
                        if (expanded) "收起操作详情" else "展开操作详情", Modifier.size(14.dp).settingsDisclosureRotation(expanded), tint = colors.muted)
                }
            }
            WorkflowAnimatedDetail(visibility, disclosure, springMotion = true) {
                val loader = LocalArchivedToolDetail.current
                var detail by remember(loader, step.renderKey) { mutableStateOf<WorkStepUi?>(null) }
                var failed by remember(loader, step.renderKey) { mutableStateOf(false) }
                var retry by remember(loader, step.renderKey) { mutableStateOf(0) }
                LaunchedEffect(loader, step.renderKey, expanded, retry) {
                    if (loader == null || !expanded || detail != null) return@LaunchedEffect
                    failed = false
                    detail = loader.load(step.renderKey)
                    failed = detail == null
                }
                if (loader != null && detail == null) {
                    if (failed) ConversationTextButton("操作详情读取失败，重试", onClick = { retry++ })
                    else Text("正在读取操作详情", color = colors.muted, style = MiuixTheme.textStyles.footnote1)
                    return@WorkflowAnimatedDetail
                }
                val body = detail ?: step
                // Match the title actually on screen. The underlying tool model is unchanged.
                CompositionLocalProvider(LocalToolOutputContext provides ToolOutputContext(step.name, stateLabel),
                    LocalReplayTool provides step.toolCallId.takeIf { replayExpandedCards }) {
                    Column(Modifier.padding(bottom = 4.dp).replayContentPaint(step.toolCallId, 3) { 1 }.then(
                        if (body.categoryDetails != null) Modifier.testTag("tool-category:${step.category}") else Modifier
                    ), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        body.categoryDetails?.let { ToolCategoryContent(step.category, it) }
                        if (body.categoryDetails?.rich?.bodyRestricted != true) toolContent(body)
                        if (body.categoryDetails == null) {
                            body.sections.forEach { section -> ToolDetailSection(section, step.category in setOf("terminal", "background_job", "files")) }
                        }
                        if (body.categoryDetails == null && body.sections.isEmpty() && body.detail.isNotBlank()) ToolDetailSection(ToolDetailSectionUi("详情", body.detail), false)
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun ToolDetailSection(section: ToolDetailSectionUi, code: Boolean) =
    ToolDocument(ToolDisclosureUi(section.title, section.text, code))
