package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val LocalThoughtInk = androidx.compose.runtime.staticCompositionLocalOf { false }
internal val LocalReasoningSourceWindows = androidx.compose.runtime.staticCompositionLocalOf<Map<String, app.daiyu.android.MarkdownSourceWindow>> { emptyMap() }

private const val ReasoningDisclosureDurationMillis = 220

/** Independent disclosure: collapse never hides or rewrites the answer, images or tool card. */
@Composable
internal fun ReportedReasoningCard(
    ownerKey: String,
    reported: List<ReportedReasoning>,
    allowLiveTiming: Boolean = false,
    generationComplete: Boolean = !isReportedReasoningActive(reported),
    stopped: Boolean = false,
    embedded: Boolean = false,
    nanoTime: () -> Long = System::nanoTime,
    revealResetEpoch: Long = 0L,
    parentExpanded: Boolean = true,
    onVisibleAdvance: () -> Unit = {},
    onHandoffReady: (Boolean) -> Unit = {},
    appearance: WorkflowToolAppearance? = null,
    modifier: Modifier = Modifier,
    replyKey: String = ownerKey,
    leadingIndicator: (@Composable (Boolean) -> Unit)? = null,
) {
    val summaries = reported.filter { hasReportedReasoningText(it.text) }
    val isThinking = !stopped && !generationComplete && isReportedReasoningActive(reported)
    // Observe the spring's last frame in composition. A read only inside SideEffect
    // cannot invalidate this card when the next workflow entry is waiting for it.
    val appearanceSettled = appearance?.settled != false
    if (summaries.isEmpty() && !isThinking) { SideEffect { onHandoffReady(appearanceSettled) }; return }
    val hasSummary = summaries.isNotEmpty()
    val arrived = appearance?.arrived != false
    val visualScope = LocalWorkflowVisualScope.current
    val handoff = remember(visualScope, replyKey) { visualScope?.handoff(replyKey, reported) }
    val detached = LocalReplyCursorDetached.current || !LocalChatPresentationActive.current
    val paused = LocalReasoningPaused.current || LocalReplyPlayback.current?.paused == true
    val colors = conversationColors()
    var observedLive by rememberSaveable(ownerKey) { mutableStateOf(isThinking) }
    SideEffect { if (isThinking) observedLive = true }
    var expandedOverride by rememberSaveable(ownerKey, stopped) { mutableStateOf<Boolean?>(null) }
    var overridePhase by rememberSaveable(ownerKey) { mutableStateOf(isThinking) }
    var overrideStopped by rememberSaveable(ownerKey) { mutableStateOf(stopped) }
    val currentOverride = expandedOverride.takeIf { overridePhase == isThinking && overrideStopped == stopped }
    val manuallyCollapsed = currentOverride == false
    val staticExpansion = !isThinking && currentOverride == true
    val detailIds = reported.map { it.itemId }
    // The deadline belongs to the segment, not to the network snapshot or popup.
    val draining = !isThinking && !stopped && arrived && parentExpanded && !manuallyCollapsed &&
        !staticExpansion && !paused && !detached
    var filled by remember(ownerKey, detailIds, revealResetEpoch, isThinking) { mutableStateOf(false) }
    val summaryDisplays = reported.map { summary ->
        key(ownerKey, summary.itemId) {
            val text = summary.text.takeIf(::hasReportedReasoningText).orEmpty()
            // Keep the parser lane and reveal owner through thought/tool/terminal transitions.
            val streamingProjection = remember(ownerKey, summary.itemId) { !generationComplete }
            val sourceWindow = LocalReasoningSourceWindows.current[summary.itemId]
            val projection = rememberMarkdownProjection(listOf(text), streaming = streamingProjection, windows = listOf(sourceWindow))
            val revealGate = parentExpanded && !manuallyCollapsed && (!stopped || currentOverride == true)
            val presentationLane = reasoningPresentationLane(replyKey, summary.itemId)
            val playback = LocalReplyPlayback.current
            // A hidden foreground composition may coexist with the detached cursor owner.
            SideEffect {
                if (!detached && (!revealGate || staticExpansion || filled)) playback?.control?.skipLane(presentationLane,
                    if (staticExpansion) ReplyLaneSkip.REASONING_STATIC else ReplyLaneSkip.REASONING_HIDDEN)
            }
            val restored = visualScope?.reopenedThought(replyKey, summary.itemId)
            val restoredSource = restored?.let { MarkdownTypingSource(it.reported.itemId, it.reported.text, it.markdownWindow) }
            // Only the same ended source can arrive already collapsed. A thought that ended or
            // changed after entry retains its normal reveal and disclosure exit.
            val completedAtEntry = summary.activeSinceNanos == null && restored != null &&
                restored.reported.activeSinceNanos == null && restored.reported.text == text &&
                restored.markdownWindow == sourceWindow
            val completedOffscreen = handoff?.completedInBackground(summary, sourceWindow, revealResetEpoch) == true
            val settledBeforeEntry = completedOffscreen || completedAtEntry
            val ticket = remember(visualScope, replyKey, summary.itemId) {
                ReasoningRevealTicket(visualScope?.claimReasoning(replyKey, summary.itemId) == true)
            }
            val firstPresentation = remember(ticket, revealGate, revealResetEpoch) {
                ticket.take() && revealGate && !stopped
            } && !settledBeforeEntry
            val revealEnabled = !settledBeforeEntry && arrived && revealGate && !staticExpansion && hasReportedReasoningText(text) &&
                (isThinking || observedLive || firstPresentation || currentOverride == true)
            // Saveable: a row recreated after scrolling back must keep typing feedback for the unrevealed tail.
            var observedDisplayLive by rememberSaveable(revealGate, revealResetEpoch) { mutableStateOf(isThinking) }
            SideEffect { if (isThinking) observedDisplayLive = true }
            val hasDisplayText = hasReportedReasoningText(text)
            var queuedEmptyBaseline by remember(revealGate, revealResetEpoch) {
                mutableStateOf(revealGate && isThinking && !arrived && !hasDisplayText)
            }
            SideEffect { if (hasDisplayText || !isThinking) queuedEmptyBaseline = false }
            val reveal = key(revealGate, staticExpansion) {
                key(firstPresentation || hasDisplayText || queuedEmptyBaseline && arrived) {
                    rememberMarkdownReveal(
                        listOf(MarkdownTypingSource(summary.itemId, text, sourceWindow)), projection,
                        streaming = isThinking && revealEnabled && !paused, terminal = !isThinking,
                        resetEpoch = revealResetEpoch,
                        onVisibleAdvance = onVisibleAdvance,
                        enabled = revealEnabled && !paused && !filled,
                        allowBaselinePrefix = false,
                        live = isThinking || firstPresentation,
                        paceTerminal = firstPresentation,
                        initialBaseline = if (firstPresentation || queuedEmptyBaseline) emptyList() else null,
                        presentationLane = presentationLane.takeIf { revealGate && !staticExpansion && !filled },
                        awaitPaintAdmission = true,
                        streamSnapshot = true,
                        reopenedSources = listOfNotNull(restoredSource),
                    )
                }
            }
            var displayedCompletion by remember(ownerKey, summary.itemId, text, sourceWindow,
                MarkdownParserIdentity(LocalMarkdownParser.current), revealResetEpoch, isThinking) { mutableStateOf(false) }
            val fullyDisplayed = !isThinking && !paused && revealEnabled && reveal.publication.active && reveal.settled
            // Shrinking the disclosure must not invalidate text already fully drawn for this source.
            SideEffect { if (fullyDisplayed) displayedCompletion = true }
            val displaySettled = filled || settledBeforeEntry || staticExpansion || displayedCompletion || reveal.settled
            ReasoningSummaryDisplay(summary, projection, reveal, firstPresentation, displaySettled, completedOffscreen, completedAtEntry,
                waitingForReveal = !filled && !staticExpansion && (firstPresentation && projection?.sources != listOf(text) ||
                    revealEnabled && (observedDisplayLive || firstPresentation) && !displaySettled))
        }
    }
    val settled = summaryDisplays.all { it.displaySettled }
    val presenting = observedLive || summaryDisplays.any { it.firstPresentation }
    val waitingForReveal = summaryDisplays.any { it.waitingForReveal }
    val needsDrain = draining && presenting && (!settled || waitingForReveal)
    if (needsDrain) LaunchedEffect(ownerKey, detailIds, revealResetEpoch) {
        delay(REPLY_DRAIN_MS)
        filled = true
    }
    val displayThinking = isThinking || (observedLive && !stopped && !paused && parentExpanded &&
        !manuallyCollapsed && arrived && waitingForReveal)
    val displayPaused = paused
    val backgroundCompletion = !isThinking && hasSummary && summaryDisplays.all {
        !hasReportedReasoningText(it.reported.text) || it.completedOffscreen || it.completedAtEntry
    }
    val keepOpen = embedded && replayExpandedCards && parentExpanded && !stopped
    val disclosureExpanded = currentOverride ?: (keepOpen ||
        (!stopped && !backgroundCompletion && (isThinking || presenting && (!settled || waitingForReveal))))
    val expanded = hasSummary && disclosureExpanded && summaryDisplays.any { display ->
        display.projection?.sources?.any(::hasReportedReasoningText) == true
    } && arrived
    val detailItems = reported.map { it.itemId }
    // Background ink already settled. Discard any retained exit height before the resume alignment
    // measures the row. Manual toggles keep the same transition for this background receipt.
    val visibility = remember(ownerKey, stopped, detailItems, backgroundCompletion) { MutableTransitionState(expanded) }
    visibility.targetState = expanded
    val detailPublication = remember(ownerKey, stopped, detailItems, backgroundCompletion) { ReasoningDetailPublication() }
    val currentDetail = ReasoningDetailSnapshot(summaryDisplays, staticExpansion || filled)
    val sharedReader = LocalReasoningReader.current
    val reader = sharedReader ?: remember(ownerKey) { ReasoningReader() }
    if (sharedReader == null) reader.Window()
    val latestDetail = rememberUpdatedState(currentDetail)
    val latestStatus = rememberUpdatedState(when {
        stopped -> "已停止"
        paused -> "已暂停"
        isThinking || needsDrain -> "正在思考…"
        else -> "已思考"
    })
    val page = remember(ownerKey, detailIds, revealResetEpoch) {
        derivedStateOf {
            val state = latestStatus.value
            val body = latestDetail.value.summaries.mapNotNull { display ->
                val item = display.reported
                if (!hasReportedReasoningText(item.text)) return@mapNotNull null
                if (state == "已思考" || state == "已停止" || display.displaySettled) {
                    val exact = display.projection?.takeIf { it.sources.singleOrNull() == item.text }
                    ThoughtPart(item.text, markdown = true, blocks = exact?.blocksAt(0))
                } else {
                    // The layout limit can already include the entire network buffer.
                    // Use the acknowledged ink offset in its *projected* string, not raw Markdown.
                    val text = display.reveal.displayText(item.itemId)
                    val cursor = display.reveal.existingInk(item.itemId)?.diagnosticDrawCursor ?: 0.0
                    val visible = text.take(MarkdownTextBoundaries(text).floor(cursor.toInt()))
                    if (visible.isEmpty()) null else ThoughtPart(visible, markdown = false)
                }
            }
            ThoughtPage(body, state)
        }
    }
    // Closing changes the reveal lane immediately, but its last body must finish the exit.
    val drawnDetail = if (expanded || filled) currentDetail else detailPublication.body ?: currentDetail
    SideEffect {
        detailPublication.body = drawnDetail.takeIf { expanded || visibility.currentState || !visibility.isIdle }
    }
    val disclosure = rememberWorkflowDisclosureMotion(ownerKey, visibility)
    val manualExpansion = currentOverride == true || keepOpen
    val handoffReady = stopped || !presenting || !paused && !isThinking && settled && !waitingForReveal &&
        (manualExpansion || visibility.isIdle && !visibility.currentState && !visibility.targetState)
    SideEffect {
        onHandoffReady(appearanceSettled && handoffReady)
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (trace.active) disclosure.trace("reasoning_disclosure_state",
            "row" to trace.replayOwnerId(replyKey), "scope" to visualScope?.diagnosticId,
            "active" to !detached, "arrived" to arrived, "retires_in_background" to backgroundCompletion,
            "ended_summaries" to summaryDisplays.count { it.reported.activeSinceNanos == null },
            "background_receipts" to summaryDisplays.count { it.completedOffscreen },
            "reopened_ended_summaries" to summaryDisplays.count { it.completedAtEntry },
            "waiting_summaries" to summaryDisplays.count { it.waitingForReveal },
            "first_presentation_summaries" to summaryDisplays.count { it.firstPresentation },
            "thinking" to isThinking, "expanded" to expanded, "manual_override" to currentOverride,
            "static" to staticExpansion, "parent_expanded" to parentExpanded, "paused" to paused,
            "current" to visibility.currentState, "target" to visibility.targetState, "idle" to visibility.isIdle,
            "handoff_ready" to handoffReady, "source_count" to summaries.size,
            "source_chars" to summaries.sumOf { it.text.length },
            "reveal_owners" to summaryDisplays.joinToString(",") { it.reveal.diagnosticOwner.toString() })
    }
    val chevronRotation = animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(ReasoningDisclosureDurationMillis, easing = FastOutSlowInEasing),
        label = "reported-reasoning-chevron"
    )
    // Handoff, completion, manual expansion and the entrance clock stay outside this slot.
    val summary = reported.singleOrNull()
    val segment = if (embedded && LocalSegmentedTimeline.current && !expanded && !displayThinking &&
        summary != null && summary.activeSinceNanos == null && !visibility.currentState && visibility.isIdle &&
        handoffReady && appearance?.settled == true &&
        LocalWorkflowNodeMotions.current?.terminalSeen("reasoning:${summary.itemId}") == true)
        ReplySegment.Thought(summary.elapsedMillis, hasSummary) else null
    ReplySegmentSlot(segment) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    leadingIndicator?.invoke(displayThinking)
    Column(Modifier.weight(1f).testTag("reported-reasoning:$ownerKey").then(disclosure.containerModifier)
        .then(if (embedded) Modifier else Modifier.streamingWorkflowSurface(colors.surface, colors.line, 14.dp))) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (embedded) 44.dp else 35.dp).testTag("reported-reasoning-header:$ownerKey").workflowInkClearance().workflowToolAppearance(appearance).then(disclosure.headerModifier)
            .then(if (hasSummary) Modifier.conversationClickable(
                onClickLabel = if (expanded) "收起思考摘要" else "展开思考摘要"
            ) {
                disclosure.toggle(opening = !disclosureExpanded)
                overridePhase = isThinking; overrideStopped = stopped; expandedOverride = !disclosureExpanded
            }.semantics {
                stateDescription = if (expanded) "已展开" else "已折叠"
            } else Modifier.semantics(mergeDescendants = true) {})
            .padding(horizontal = if (embedded) 0.dp else 11.dp, vertical = if (embedded) 5.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (embedded) 6.dp else 7.dp)) {
            Icon(ChatPreviewIcons.Thought, null, Modifier.size(if (embedded) 18.dp else 14.dp), tint = colors.accent)
            Text(reasoningDisplayLabel(displayThinking, displayPaused), Modifier.weight(1f), color = if (embedded) colors.text else colors.accent,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium))
            ReasoningElapsedTime(ownerKey, rememberReasoningTiming(reported), isThinking && allowLiveTiming && !paused, nanoTime, embedded)
            if (hasSummary) {
                Icon(ChatPreviewIcons.Chevron,
                    if (expanded) "收起模型已报告的思考 / 摘要" else "展开模型已报告的思考 / 摘要",
                    Modifier.size(if (embedded) 14.dp else 10.dp).graphicsLayer { rotationZ = chevronRotation.value }, tint = colors.muted)
            }
        }
        WorkflowAnimatedDetail(visibility, disclosure, animateOpening = manualExpansion) {
            Column(Modifier.fillMaxWidth()) {
                if (!embedded) HorizontalDivider(thickness = 1.dp, color = colors.line)
                Column(Modifier.fillMaxWidth().testTag("reported-reasoning-content:$ownerKey")
                    .conversationClickable(onClickLabel = "查看思考全文") { reader.page = page }
                    .padding(start = if (embedded) 0.dp else 11.dp, end = if (embedded) 0.dp else 11.dp, top = 8.dp, bottom = 10.dp).thoughtPreview(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    drawnDetail.summaries.filter { it.projection?.sources?.any(::hasReportedReasoningText) == true }.forEach { display ->
                        key(ownerKey, display.reported.itemId) {
                            val summary = display.reported
                            val projection = display.projection
                            val displayed = projection?.sources?.singleOrNull() ?: summary.text
                            if (drawnDetail.staticExpansion) {
                                CompositionLocalProvider(LocalStreamingTextClearance provides null) {
                                    ProjectedMessageMarkdown(displayed, projection?.blocksAt(0), Modifier.fillMaxWidth(),
                                        generationComplete = displayed == summary.text,
                                        sourceWindow = projection?.windows?.singleOrNull() ?: LocalReasoningSourceWindows.current[summary.itemId])
                                }
                            } else {
                                val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
                                ReplayThoughtBody(summary.itemId) { receipt ->
                                    val bodyModifier = Modifier.fillMaxWidth().then(receipt).then(if (!trace.active) Modifier else Modifier.drawWithContent {
                                        drawContent()
                                        val reveal = display.reveal
                                        val ink = reveal.publication.inks[summary.itemId]
                                        trace.sample("reply_text_draw", "owner" to reveal.diagnosticOwner, "part" to 0,
                                            "row" to trace.replayOwnerId(replyKey),
                                            "lane" to "reasoning", "draw_source" to replyDrawSourceId(replyKey, "reasoning", summary.itemId),
                                            "source_chars" to summary.text.length, "parsed_chars" to displayed.length,
                                            "visible_chars" to reveal.limit(summary.itemId), "ink_cursor_chars" to ink?.position,
                                            "detached_cursor" to ink?.detached)
                                    })
                                    CompositionLocalProvider(LocalThoughtInk provides true) {
                                    RevealedMessageMarkdown(
                                        displayed, projection?.blocksAt(0), display.reveal, summary.itemId, bodyModifier,
                                        generationComplete = generationComplete && projection != null && displayed == summary.text,
                                        deferBlockReveal = true, bodyPaintFeedback = (displayThinking || display.firstPresentation) && !paused && !stopped && parentExpanded && !manuallyCollapsed &&
                                            reasoningPaintFeedback(summary.activeSinceNanos != null && !generationComplete,
                                                observedLive || display.firstPresentation, display.waitingForReveal, manualExpansion),
                                        sourceWindow = projection?.windows?.singleOrNull() ?: LocalReasoningSourceWindows.current[summary.itemId],
                                    )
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
}

private class ReasoningRevealTicket(private var unused: Boolean) {
    fun take(): Boolean = unused.also { unused = false }
}

// Only a naturally unfolding, once-live summary may finish ticking after transport ends.
internal fun reasoningPaintFeedback(active: Boolean, sawLive: Boolean, awaitingDraw: Boolean, manual: Boolean) =
    active || sawLive && awaitingDraw && !manual

private class ReasoningDetailPublication { var body: ReasoningDetailSnapshot? = null }

private data class ReasoningDetailSnapshot(
    val summaries: List<ReasoningSummaryDisplay>,
    val staticExpansion: Boolean,
)

private data class ReasoningSummaryDisplay(
    val reported: ReportedReasoning,
    val projection: MarkdownProjection?,
    val reveal: MarkdownReveal,
    val firstPresentation: Boolean,
    val displaySettled: Boolean,
    val completedOffscreen: Boolean,
    val completedAtEntry: Boolean,
    val waitingForReveal: Boolean,
)

/** Text and block positions do not change the elapsed-time producer's identity. */
@Composable
internal fun rememberReasoningTiming(reported: List<ReportedReasoning>): List<ReportedReasoning> {
    val timing = reported.map { ReportedReasoning(it.itemId, "", it.elapsedMillis, it.activeSinceNanos) }
    return remember(timing) { timing }
}

@Composable
internal fun rememberReasoningElapsed(reported: List<ReportedReasoning>, live: Boolean, nanoTime: () -> Long): androidx.compose.runtime.State<Long?> {
    fun elapsed(now: Long): Long? {
        if (reported.any { it.elapsedMillis == null }) return null
        return reported.fold(0L) { total, item ->
            total + checkNotNull(item.elapsedAt(now)).coerceAtMost(Long.MAX_VALUE - total)
        }
    }
    return produceState(elapsed(nanoTime()), reported, live, nanoTime) {
        value = elapsed(nanoTime())
        if (live) {
            while (true) {
                delay(100L)
                value = elapsed(nanoTime())
            }
        }
    }
}

/** The elapsed-time sampler is independent of Markdown reveal frames. */
@Composable
private fun ReasoningElapsedTime(
    ownerKey: String,
    reported: List<ReportedReasoning>,
    live: Boolean,
    nanoTime: () -> Long,
    embedded: Boolean
) {
    val millis by rememberReasoningElapsed(reported, live, nanoTime)
    millis?.let { duration ->
        WorkflowElapsedTime(duration, Modifier.testTag("reported-reasoning-duration:$ownerKey"), embedded)
    }
}

@Composable
internal fun WorkflowElapsedTime(duration: Long, modifier: Modifier, embedded: Boolean = true,
    color: Color = conversationColors().text) {
    Text("${duration / 1_000}.${duration / 100 % 10}s", modifier, color = color,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = if (embedded) 12.sp else 11.sp,
            lineHeight = if (embedded) 17.sp else 16.sp))
}

// Some streams persist a keepalive as a timed summary. Only a whole status message
// is empty: quotations, code and real summaries mentioning the phrase are content.
internal fun hasReportedReasoningText(text: String): Boolean {
    if (text.none { !it.isWhitespace() && it != '.' && it != '…' }) return false
    val start = text.indexOfFirst { !it.isWhitespace() }
    val status = "仍在推理中，请稍候"
    if (!text.startsWith(status, start)) return true
    for (index in start + status.length until text.length) {
        val ch = text[index]
        if (!ch.isWhitespace() && ch != '.' && ch != '…') return true
    }
    return false
}

internal fun isReportedReasoningActive(reported: List<ReportedReasoning>): Boolean =
    reported.any { it.activeSinceNanos != null }

@Composable
internal fun ReasoningStepRow(
    ownerKey: String,
    reported: ReportedReasoning,
    showConnector: Boolean = false,
    allowLiveTiming: Boolean = false,
    generationComplete: Boolean = reported.activeSinceNanos == null,
    stopped: Boolean = false,
    revealResetEpoch: Long = 0L,
    parentExpanded: Boolean = true,
    onVisibleAdvance: () -> Unit = {},
    onHandoffReady: (Boolean) -> Unit = {},
) {
    val colors = conversationColors()
    val lineMotion = LocalWorkflowLineMotion.current
    val displayPaused = LocalReasoningPaused.current || LocalReplyPlayback.current?.paused == true
    val appearance = rememberWorkflowToolAppearance("reasoning:${reported.itemId}")
    ReportedReasoningCard("$ownerKey:reasoning:${reported.itemId}", listOf(reported),
        allowLiveTiming = allowLiveTiming, generationComplete = generationComplete, stopped = stopped, embedded = true,
        revealResetEpoch = revealResetEpoch, parentExpanded = parentExpanded,
        onVisibleAdvance = onVisibleAdvance, onHandoffReady = onHandoffReady, appearance = appearance, replyKey = ownerKey,
        modifier = Modifier.testTag("work-reasoning:${reported.itemId}").drawBehind {
            if (showConnector) drawLine(colors.line, Offset(5.dp.toPx(), 27.dp.toPx()),
                Offset(5.dp.toPx(), minOf(size.height,
                    27.dp.toPx() + (size.height + lineMotion.spacingAfter.toPx() - 27.dp.toPx()) * (lineMotion.outgoing?.fraction() ?: 1f))), 1.dp.toPx())
        },
        leadingIndicator = { displayThinking ->
            Box(Modifier.padding(top = 17.dp).width(12.dp)) {
                val complete = (generationComplete || reported.activeSinceNanos == null) && !displayThinking
                val spinning = displayThinking && !stopped && !displayPaused && LocalWorkflowNodeMotionEnabled.current && !LocalReasoningPaused.current
                Box(Modifier.size(10.dp).workflowInkClearance().testTag("reasoning-step-state:${reported.itemId}")
                    .semantics { stateDescription = reasoningDisplayLabel(displayThinking, displayPaused).removeSuffix("…") }
                    .workflowCompletion("reasoning:${reported.itemId}", complete, appearance = appearance)
                    .clip(CircleShape).then(when {
                        complete -> Modifier.background(colors.success)
                        spinning -> Modifier
                        else -> Modifier.border(1.5.dp, colors.accent, CircleShape)
                    }), contentAlignment = Alignment.Center) {
                    if (spinning) WorkflowWaitingIndicator("reasoning:${reported.itemId}", colors.accent)
                    else if (complete) Icon(DaiyuIcons.Check, "思考完成", Modifier.size(8.dp), tint = Color.White)
                }
            }
        })
}
