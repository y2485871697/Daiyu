package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.SidebarLandingWork.Detail.Short as ShortEvent
import app.daiyu.android.diagnostics.ScrollTextTiming.Part
import app.daiyu.android.ui.haptics.TouchHaptics
import androidx.compose.ui.platform.LocalView
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.offset
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.MarkdownText
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.Text

/** Shared selectable body; Markdown never loads images, executes HTML or opens a URI on render. */
@Composable
internal fun MessageMarkdown(text: String, modifier: Modifier = Modifier, markdown: Boolean = true) {
    if (markdown) {
        val projection = rememberMarkdownProjection(listOf(text))
        val displayed = projection?.sources?.singleOrNull() ?: text
        ProjectedMessageMarkdown(displayed, projection?.blocks?.get(displayed), modifier,
            generationComplete = displayed == text)
    } else ParsedMessageMarkdown(text, null, modifier)
}

internal val LocalScrollTextOrigin = staticCompositionLocalOf<ScrollTextTiming.Origin?> { null }
internal val LocalMarkdownParser = staticCompositionLocalOf<(String) -> List<MarkdownBlock>> { defaultMarkdownParser }

// A fallback for the next request, not a second source of invalidations
// for the projection just rendered. Advance it only after a successful apply.
private class AppliedProjection {
    var value: Pair<List<MarkdownTypingSource>, MarkdownProjection>? = null
}

/** Parse completed parts normally, including when the live part has identical text. */
@Composable
internal fun rememberReplyBodyProjection(sources: List<MarkdownTypingSource>, streamingTail: Boolean): MarkdownProjection? {
    // A custom parser has no separate streaming mode. Do not move its in-flight work to another slot.
    if (LocalMarkdownParser.current !== defaultMarkdownParser) {
        return rememberMarkdownProjection(sources.map { it.text }, windows = sources.map { it.window })
    }
    val settled = remember(sources, streamingTail) { if (streamingTail) sources.dropLast(1) else sources }
    val tail = sources.lastOrNull()?.takeIf { streamingTail }
    val prefixText = remember(settled) { settled.map { it.text } }
    val prefixWindows = remember(settled) { settled.map { it.window } }
    // Do not launch a projection collector for an empty, unused half. A
    // genuinely empty reply still goes through the normal prefix path. Keep
    // the two call sites distinct so a tail becoming settled is parsed anew.
    val prefix = if (settled.isNotEmpty() || tail == null)
        rememberMarkdownProjection(prefixText, windows = prefixWindows) else null
    val active = if (tail == null) null else {
        val text = remember(tail.text) { listOf(tail.text) }
        val window = remember(tail.window) { listOfNotNull(tail.window) }
        rememberMarkdownProjection(text, streaming = true, windows = window)
    }
    val candidate = remember(prefix, active, tail, settled.size) {
        when {
            settled.isEmpty() && tail != null -> active
            prefix == null || prefix.sources.size != settled.size || tail == null || active?.sources?.size != 1 -> prefix
            else -> prefix.followedBy(active)
        }
    }
    val published = remember { AppliedProjection() }
    // A route or input gate can recompose the whole body without replacing
    // any input. Retest the physical prefix on every new immutable publication,
    // including the first read after SideEffect advanced the applied baseline.
    val applied = published.value
    val projected = remember(NavigationInput(applied), NavigationInput(sources), candidate) {
        val previous = applied?.takeIf { markdownTypingAppends(it.first, sources) }?.second
        // When the tail settles keep its last projection until parsing catches up.
        if (candidate != null && (previous == null || candidate === previous ||
                isMarkdownAppend(previous.sources, candidate.sources))) candidate else previous
    }
    SideEffect {
        if (projected == null) published.value = null
        else if (published.value?.second !== projected) {
            val projectedSources = projected.sources.mapIndexed { index, text ->
                sources[index].copy(text = text, window = projected.windows.getOrNull(index))
            }
            published.value = projectedSources to projected
        }
    }
    return projected
}

@Composable
internal fun rememberMarkdownProjection(sources: List<String>, streaming: Boolean = false,
    windows: List<app.daiyu.android.MarkdownSourceWindow?> = emptyList(),
): MarkdownProjection? {
    val configuredParser = LocalMarkdownParser.current
    val parser = if (streaming && configuredParser === defaultMarkdownParser) streamingMarkdownParser else configuredParser
    val parserIdentity = MarkdownParserIdentity(parser)
    val requestedWindows = windows.takeIf { it.any { window -> window != null } }.orEmpty()
    if (parser === defaultMarkdownParser && sources.isNotEmpty()) {
        LocalSealedBodies.current.firstOrNull { it.sources == sources && it.windows == requestedWindows }?.let {
            ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.PROJECTION_SEALED)
            return it
        }
    }
    val archive = LocalPreparedHistoryMarkdown.current.takeIf { parser === defaultMarkdownParser }
    val plan = if (archive != null) LocalArchivePlan.current else null
    val prepared = remember(archive, sources, requestedWindows, plan) {
        archive?.let { plan?.projection(it, sources, requestedWindows) ?: it.projection(sources, requestedWindows) }
    }
    if (prepared != null) { ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.PROJECTION_ARCHIVE); return prepared }
    val cached = remember(sources, requestedWindows, parserIdentity) {
        markdownProjectionCache.get(sources, parser, requestedWindows) ?: if (requestedWindows.isEmpty())
            markdownProjectionCache.getPrepared(sources, parser)
        else markdownProjectionCache.preparedWholeWindows(sources, parser, requestedWindows)
    }
    ReplayFrameProbe.sink?.event(if (cached != null) ReplayFrameProbe.Event.PROJECTION_CACHE
        else ReplayFrameProbe.Event.PROJECTION_PENDING)
    // A settled exact cache hit already owns every parsed part. No second collector,
    // snapshot subscription or worker is needed for each restored cell. A miss still
    // starts the normal worker; streaming sources keep it for their append baseline.
    if (!streaming && cached != null && parser === defaultMarkdownParser) return cached
    val requested by rememberUpdatedState(MarkdownProjectionRequest(sources, requestedWindows))
    val completed by produceState<MarkdownProjection?>(cached, parserIdentity) {
        collectMarkdownRequests(snapshotFlow { requested }, parser) { value = it }
    }
    if (cached != null) return cached
    val result = completed
    val compatible = remember(result, parserIdentity, NavigationInput(sources), NavigationInput(requestedWindows)) {
        result?.takeIf { it.parser === parser && isMarkdownAppend(it.sources, sources) &&
            markdownWindowsAppend(it.windows, requestedWindows) }
    }
    // A miss at remember-time is NOT necessarily a pending parse now.
    ReplayFrameProbe.sink?.event(when {
        compatible == null -> ReplayFrameProbe.Event.PROJECTION_WAIT
        compatible.sources == sources && compatible.windows == requestedWindows -> ReplayFrameProbe.Event.PROJECTION_CURRENT
        else -> ReplayFrameProbe.Event.PROJECTION_PREFIX
    })
    return compatible
}

private val LocalRestoredBodyInk = staticCompositionLocalOf<MarkdownInk?> { null }
internal val LocalTableSelection = staticCompositionLocalOf<State<Boolean>?> { null }

/** Read animation state at the text leaf, not at the assistant row or its tool cards. */
@Composable
internal fun RevealedMessageMarkdown(text: String, blocks: List<MarkdownBlock>?, reveal: MarkdownPresentation,
    partId: String, modifier: Modifier = Modifier, generationComplete: Boolean = true,
    deferBlockReveal: Boolean = false,
    sourceWindow: app.daiyu.android.MarkdownSourceWindow? = null,
    bodyPaintFeedback: Boolean = false,
) {
    val publication = (reveal as? MarkdownReveal)?.publication
    val sourceReady = reveal.ready(partId, text, sourceWindow) &&
        (reveal !is ArchiveProse.Mount || blocks === reveal.prose.blocks)
    SideEffect {
        publication?.active = true
        if (sourceReady && blocks != null) reveal.presented(partId)
    }
    val ink = rememberPartInk(reveal, partId, bodyPaintFeedback)
    val restored = if (bodyPaintFeedback && generationComplete && sourceReady && blocks != null &&
        LocalStreamingTextClearance.current == null && LocalReplySegments.current != null &&
        ink != null && ink.staticBaseline(reveal.limit(partId), LocalReplyPlayback.current) &&
        ink.covers(MarkdownTypingSource(partId, text, sourceWindow), reveal.limit(partId))) ink else null
    // A different projected source, pending parse or a live final part gets no grant.
    // Never subscribe this parent to cursor steps. Check the ink at placement instead.
    val sealedBody = if (bodyPaintFeedback && sourceReady && blocks != null && sourceWindow == null &&
        reveal is MarkdownReveal && reveal.sealedPart(partId) && ink != null &&
        LocalStreamingTextClearance.current != null && !reveal.renderIsBehindInk(partId, ink)) {
        val length = reveal.limit(partId)
        remember(partId, text, length) { SealedTableBody(MarkdownTypingSource(partId, text), length) }
    } else null
    val cursor = if (bodyPaintFeedback && ink != null && LocalStreamingTextClearance.current != null)
        rememberUpdatedState(LocalReplyCursorDetached.current) else null
    CompositionLocalProvider(LocalMarkdownPaintPublication provides publication, LocalMarkdownInk provides ink,
        LocalRestoredBodyInk provides restored, LocalSealedTableBody provides sealedBody,
        LocalTableCursor provides cursor) {
        val clearance = LocalStreamingTextClearance.current
        val presented = if (ink != null && clearance != null && cursor?.value == true) {
            DisposableEffect(ink, clearance) { onDispose { ink.bodyBelowViewport(false) } }
            // The callback belongs to the ink and clearance, not the latest
            // reveal wrapper. It must read the actual coordinates on every move.
            val position = remember(ink, clearance) {
                Modifier.onGloballyPositioned { body ->
                    ReplayFrameProbe.timed(ReplayFrameProbe.Area.BODY_POSITION) {
                        ink.bodyBelowViewport(clearance.bodyBelowViewport(body))
                    }
                }
            }
            modifier.then(position)
        } else modifier
        if (deferBlockReveal) ProjectedMessageMarkdown(text, blocks, presented,
            generationComplete = generationComplete, visibility = reveal.visibility(partId), sourceWindow = sourceWindow,
            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })
        else ProjectedMessageMarkdown(text, blocks, presented, reveal.limit(partId), generationComplete, sourceWindow = sourceWindow,
            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })
    }
}

@Composable
private fun MarkdownPaintApplied(reveal: MarkdownPresentation, partId: String) {
    val visible = reveal.limit(partId)
    SideEffect { reveal.applied(partId, visible) }
}

private class MarkdownBodyGeometry { var heightPx = 0 }

@Composable
internal fun ProjectedMessageMarkdown(text: String, blocks: List<MarkdownBlock>?, modifier: Modifier = Modifier,
    visibleCharacters: Int = Int.MAX_VALUE,
    generationComplete: Boolean = true,
    visibility: State<Int>? = null,
    sourceWindow: app.daiyu.android.MarkdownSourceWindow? = null,
    onCurrentBodyInstalled: @Composable () -> Unit = {},
) {
    val geometry = remember(MarkdownParserIdentity(LocalMarkdownParser.current)) { MarkdownBodyGeometry() }
    val body = rememberMarkdownBodySnapshot(text, blocks, sourceWindow)
    // Keep the exact projection and ink owner above the lazy boundary. A missing
    // parser result, streaming window or new projection cannot borrow this height.
    val segment = if (LocalEarlierHistory.current && LocalRestoredBodyInk.current != null &&
        generationComplete && sourceWindow == null && body != null && blocks != null &&
        body.blocks === blocks && body.text == text && body.window == null && blocks.isNotEmpty())
        ReplySegment.RestoredBody(ReplySegment.Prose(blocks)) else null
    ReplySegmentSlot(segment) {
    if (body == null) Box(Modifier.height(with(LocalDensity.current) { geometry.heightPx.toDp() }).then(modifier))
    else Box(Modifier.onSizeChanged { geometry.heightPx = it.height }, propagateMinConstraints = true) {
        ParsedMessageMarkdown(body.text, body.blocks, modifier,
            visibleCharacters, generationComplete && body.text == text, visibility)
        if (blocks != null && body.text == text && body.window == sourceWindow) onCurrentBodyInstalled()
    }
    }
}

@Composable
internal fun rememberMarkdownBodySnapshot(text: String, blocks: List<MarkdownBlock>?,
    sourceWindow: app.daiyu.android.MarkdownSourceWindow? = null): MarkdownBodySnapshot? {
    val parser = LocalMarkdownParser.current
    val published = remember(MarkdownParserIdentity(parser)) { MarkdownBodyPublication() }
    // Keep the displayed source and AST together while an appended chunk parses off-thread.
    val body = markdownBodySnapshot(text, blocks, published.body, sourceWindow)
    ReplayFrameProbe.sink?.let { tap ->
        val old = published.body
        tap.event(when {
            old == null -> ReplayFrameProbe.Event.BODY_NEW
            old.text == text -> ReplayFrameProbe.Event.BODY_SAME
            else -> ReplayFrameProbe.Event.BODY_CHANGED
        })
        if (blocks == null && body != null) tap.event(ReplayFrameProbe.Event.BODY_FALLBACK)
        if (blocks != null && old != null) tap.event(if (blocks === old.blocks)
            ReplayFrameProbe.Event.AST_SAME else ReplayFrameProbe.Event.AST_REPLACED)
    }
    SideEffect { published.body = body }
    return body
}

@Composable
internal fun ParsedMessageMarkdown(text: String, blocks: List<MarkdownBlock>?, modifier: Modifier = Modifier,
    visibleCharacters: Int = Int.MAX_VALUE,
    generationComplete: Boolean = true,
    visibility: State<Int>? = null,
) {
    ReplayFrameProbe.point(ReplayFrameProbe.Work.PARSED_BODY)
    val uriHandler = LocalUriHandler.current
    val feedbackView = LocalView.current
    val textClearance = LocalStreamingTextClearance.current
    val openLink: (String) -> Unit = remember(uriHandler, feedbackView, textClearance) { { url ->
        // Recheck at the capability boundary; tolerate a missing external handler.
        if (textClearance?.held != true && MarkdownText.isSafeLink(url)) TouchHaptics.action(feedbackView) { runCatching { uriHandler.openUri(url) } }
        Unit
    } }
    val admitted = visibility ?: rememberUpdatedState(visibleCharacters)
    val ink = LocalMarkdownInk.current
    val fixed = ink?.archiveProse?.takeIf { it.blocks === blocks }
    val plan = if (fixed == null && blocks != null && blocks.size > 1 && ink != null) {
        val committed = remember { AppliedBodyPlan() }
        val next = remember(NavigationInput(blocks)) { bodyRevealPlan(blocks, committed.latest) }
        SideEffect { committed.latest = next }
        next
    } else null
    val leafEnds = fixed?.ends ?: plan?.ends ?: remember(blocks) { blocks?.let(::markdownLeafEnds).orEmpty() }
    val restored = ink != null && ink === LocalRestoredBodyInk.current && ink.baselineEnd == leafEnds.lastOrNull()
    SideEffect { ink?.layoutLeaves(leafEnds) }
    val control = LocalReplyPlayback.current?.control
    // Hand over the *source* at the body, before it fans out into every
    // block, row and cell. Keep observing the new admission even when its
    // first value equals the old one. Never freeze a frontier across stop.
    val currentAdmission = rememberUpdatedState(admitted)
    val visible = remember(ink, control) { derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        val limit = currentAdmission.value.value
        ink?.layoutEnd(limit, control?.stopped == true) ?: limit
    } }
    val clearance = LocalStreamingTextClearance.current
    val painted = if (clearance != null) remember(clearance) { mutableMapOf<Int, TextLayoutResult>() } else null
    val rowOrigin = LocalScrollTextOrigin.current
    rowOrigin?.landing?.body()
    val bodyStartedNs = remember { System.nanoTime() }
    val bodyOrigin = remember(rowOrigin) {
        ScrollTextTiming.Origin(rowOrigin?.kind ?: ScrollTextTiming.RowKind.OTHER, rowOrigin?.rowNs, bodyStartedNs,
            rowOrigin?.landing, rowOrigin?.indexed)
    }
    // A mount can contain many short, repeated cells. Only their uncut wrap probes
    // may share a bounded TextMeasurer. Each cell still owns its plan and BasicText.
    val cellProbes = if (ink != null && !restored && remember(NavigationInput(blocks)) {
        blocks?.any { it is MarkdownBlock.Table } == true
    }) rememberTextMeasurer(cacheSize = 32) else null
    CompositionLocalProvider(LocalMarkdownPaintedText provides painted, LocalScrollTextOrigin provides bodyOrigin,
        LocalTableWrapProbes provides cellProbes) {
      TracedMarkdownSelection(blocks) {
        if (visibility == null && visibleCharacters <= 0) Box(modifier)
        else if (blocks == null) ClearanceText(AnnotatedString(text), 0, modifier, messageBodyStyle())
        else if (blocks.singleOrNull() is MarkdownBlock.Paragraph) {
            // Preserve the existing tagged/selectable text node for ordinary message segments.
            val paragraph = blocks.single() as MarkdownBlock.Paragraph
            val video = paragraph.video
            if (video == null) MarkdownInlineText(paragraph.content, openLink, modifier, visibility = visible)
            else Column(modifier) {
                MarkdownInlineText(paragraph.content, openLink, Modifier, visibility = visible)
                if (generationComplete && visible.value >= markdownInlineLength(paragraph.content)) GeneratedVideoCard(video)
            }
        } else if (ink != null && !restored) {
            // A Column passes the same maxWidth to every direct, unweighted paragraph and
            // heading. Resolve it once, including when an already streaming body remounts.
            // Tables resolve their inner widths per column; lists and quotes have their own constraints.
            BoxWithConstraints(modifier, propagateMinConstraints = true) {
                ScrollTextTiming.active?.inlineWidthComposition()
                val width = constraints.maxWidth
                MarkdownBodyColumn(unbounded = !constraints.hasBoundedHeight) {
                    MarkdownBlocks(blocks, openLink, visible, generationComplete, inlineWidth = width, prepared = plan)
                }
            }
        } else {
            // A live ink/clearance lane must receive every draw. Only the entire, static
            // projection can borrow previous measurements. Keep native selection per body.
            val eligible = clearance == null && generationComplete && leafEnds.size >= 8 &&
                LocalReplySegments.current != null && visible.value >= (leafEnds.lastOrNull() ?: Int.MAX_VALUE)
            if (eligible && restored && LocalReplyPlayback.current == null &&
                (LocalEarlierHistory.current || LocalArchiveTurnCount.current > 0)) {
                WarmRestoredMarkdownTableText(blocks, messageBodyStyle())
            }
            val selection = if (eligible) remember(blocks) { mutableStateOf(false) } else null
            CompositionLocalProvider(LocalTableSelection provides selection) {
                Column(modifier.prepareSegmentSelection(selection), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MarkdownBlocks(blocks, openLink, visible, generationComplete, selection = selection, prepared = plan)
                }
            }
        }
      }
    }
}

private val LocalTableWrapProbes = staticCompositionLocalOf<TextMeasurer?> { null }
internal val LocalMarkdownPaintedText = staticCompositionLocalOf<MutableMap<Int, TextLayoutResult>?> { null }
internal fun TextLayoutResult.completePaintBottom(available: Float, painted: Int): Float {
    if (available <= 0f || painted <= 0 || lineCount == 0 || layoutInput.text.isEmpty()) return 0f
    val last = minOf(getLineForOffset((painted - 1).coerceAtMost(layoutInput.text.length - 1)),
        getLineForVerticalPosition(available.coerceAtMost(size.height.toFloat())))
    for (line in last downTo 0) {
        val bottom = getLineBottom(line)
        if (bottom <= available && getLineEnd(line) <= painted) return bottom
    }
    return 0f
}

// A restored cell normally paints its native BasicText result. Do not allocate two
// paragraph caches for it until a held-back prefix or a future line actually needs one.
// These live on the same UI thread as native measure and the display admission check.
private class ClearanceMeasurements(
    private val resolver: androidx.compose.ui.text.font.FontFamily.Resolver,
    private val density: androidx.compose.ui.unit.Density,
    private val direction: LayoutDirection,
) {
    private var prepared: TextMeasurer? = null
    private var future: TextMeasurer? = null
    fun candidate() = prepared ?: TextMeasurer(resolver, density, direction, cacheSize = 1).also { prepared = it }
    fun nextLine() = future ?: TextMeasurer(resolver, density, direction, cacheSize = 2).also { future = it }
}

private class MarkdownTextFrame(nativeResult: State<TextLayoutResult?>) {
    var coordinates by mutableStateOf<LayoutCoordinates?>(null)
    var availableHeight by mutableStateOf(0f)
    var nextAdvance = 0
    var measureConstraints by mutableStateOf<Constraints?>(null)
    var layout by mutableStateOf<TextLayoutResult?>(null)
    val rendered by nativeResult
    var paintedHere by mutableStateOf(false)
    var drawn by mutableStateOf<TextLayoutResult?>(null)
    var committed by mutableStateOf<TextLayoutResult?>(null)
}

private data class MarkdownAdmissionSample(
    val inkHeight: Int?, val available: Float, val paused: Boolean, val published: Boolean,
)

private class MarkdownAdmissionInputs(
    val read: () -> MarkdownAdmissionSample,
    // A detached leaf or parked row has no placement to refresh and returns null.
    val admit: (Float) -> Unit?,
    val report: (Boolean) -> Unit,
) : State<MarkdownAdmissionInputs> {
    override val value get() = this
}

private data class MarkdownAdmissionObserver(
    val view: View, val inputs: State<MarkdownAdmissionInputs>,
) : ModifierNodeElement<MarkdownAdmissionNode>() {
    override fun create() = MarkdownAdmissionNode(this)
    override fun update(node: MarkdownAdmissionNode) = node.bind(this)
    override fun InspectorInfo.inspectableProperties() { name = "markdownAdmissionObserver" }
}

// Use the layout owner's indexed snapshot observation, not an apply observer/flow per
// condition on every text leaf. Changes between frames only enqueue one re-read. The
// direct placement and draw callbacks still provide the synchronous admission/receipts.
private class MarkdownAdmissionNode(private var observation: MarkdownAdmissionObserver) :
    Modifier.Node(), ObserverModifierNode {
    private var queued = false
    private var last: MarkdownAdmissionSample? = null
    private val onFrame = Runnable {
        queued = false
        if (isAttached) ReplayFrameProbe.timed(ReplayFrameProbe.Area.ADMISSION) { refresh() }
    }

    override fun onAttach() = schedule()
    override fun onObservedReadsChanged() = schedule()
    override fun onReset() = reset()
    override fun onDetach() = reset()

    fun bind(next: MarkdownAdmissionObserver) {
        if (next == observation) return
        reset()
        observation = next
        if (isAttached) schedule()
    }

    private fun reset() {
        if (queued) observation.view.removeCallbacks(onFrame)
        queued = false
        last = null
    }

    private fun schedule() {
        if (!queued) {
            queued = true
            observation.view.postOnAnimation(onFrame)
        }
    }

    private fun refresh() {
        // Re-arm even on equal output: a different branch can read different inputs.
        lateinit var inputs: MarkdownAdmissionInputs
        lateinit var sample: MarkdownAdmissionSample
        observeReads {
            inputs = observation.inputs.value
            sample = inputs.read()
        }
        val previous = last
        last = sample
        Snapshot.withoutReadObservation {
            // Admission changes committed input/reservation or placed space, not native
            // draw receipts. Reassert this sample once even on a geometry-only refresh.
            val admitted = if (previous?.inkHeight != sample.inkHeight || previous?.available != sample.available ||
                previous?.paused != sample.paused) inputs.admit(sample.available) else null
            if (admitted != null || previous?.published != sample.published) inputs.report(sample.published)
        }
    }
}

private val plainWrapStyle = androidx.compose.ui.text.ParagraphStyle()

private fun TextLayoutResult?.measureInputChange(input: AnnotatedString): ScrollTextTiming.InputChange = when {
    this == null -> ScrollTextTiming.InputChange.FIRST_LAYOUT
    layoutInput.text == input -> ScrollTextTiming.InputChange.SAME_TEXT
    else -> ScrollTextTiming.InputChange.CHANGED_TEXT
}

@Composable
internal fun ClearanceText(text: AnnotatedString, paintOffset: Int?, modifier: Modifier, style: TextStyle,
    softWrap: Boolean = true, nextLineText: AnnotatedString? = null, trailingHiddenChars: Int = 0) {
    val clearance = LocalStreamingTextClearance.current
    val lane = LocalMarkdownInk.current.takeIf { paintOffset != null || LocalInkOffset.current >= 0 }
    val inkControl = LocalReplyPlayback.current?.control
    val inkOffset = paintOffset ?: LocalInkOffset.current
    // Only unprotected, non-animated text has no outstanding draw receipt.
    if (clearance == null && lane == null) {
        val viewport = LocalMarkdownTableViewport.current
        val leaf = modifier.traceSelectionLeaf(text, paintOffset, "static")
        if (viewport != null && text.length in 1..8192 && nextLineText == null && trailingHiddenChars == 0 &&
            text.getLinkAnnotations(0, text.length).isEmpty() && LocalRowPlan.current == null)
            RetainedParagraph(viewport, text, leaf, style, softWrap)
        else BasicText(text, leaf, style, softWrap = softWrap)
        return
    }
    val origin = LocalScrollTextOrigin.current
    if (clearance == null && lane != null && lane === LocalRestoredBodyInk.current &&
        inkOffset >= 0 && inkOffset <= lane.baselineEnd - text.length && nextLineText == null && trailingHiddenChars == 0) {
        val ink = lane.drawing
        // The full native layout is the visible layout. Keep selection, links, timing and
        // real draw receipts, without a second layout callback or grapheme cursor per cell.
        val measured = remember(text, style, softWrap) { booleanArrayOf(false) }
        val native = modifier.layout { measurable, constraints ->
            val child = ScrollTextTiming.timedMeasure(ScrollTextTiming.MeasurePath.INK_ONLY, text.length,
                constraints.maxWidth, inkOffset, origin, { if (measured[0]) ScrollTextTiming.InputChange.SAME_TEXT
                    else ScrollTextTiming.InputChange.FIRST_LAYOUT }) { measurable.measure(constraints) }
            measured[0] = true
            layout(child.width, child.height) { child.placeRelative(0, 0) }
        }.drawWithContent {
            ScrollDrawTiming.timed(ScrollDrawTiming.Kind.COMPLETE_INK) {
                drawContent()
                ink.baselineDraw(inkOffset, text.length)
            }
        }
        val viewport = LocalMarkdownTableViewport.current
        val leaf = native.traceSelectionLeaf(text, paintOffset, "restored")
        if (viewport != null && text.length in 1..8192 && text.getLinkAnnotations(0, text.length).isEmpty() &&
            LocalRowPlan.current == null) RetainedParagraph(viewport, text, leaf, style, softWrap,
                reusePaint = true)
        else BasicText(text, leaf, style, softWrap = softWrap)
        return
    }
    val thought = if (replayWorkflowSampling) LocalReplayThought.current else null
    val drawCursor = remember(lane, inkOffset, thought) {
        lane?.let { MarkdownInkDrawCursor(it, inkOffset, thought?.let(::ReplayThoughtLeaf)) }
    }
    // Admission and measurement have only a read view. The native draw cursor
    // above owns the write path for this exact lane and offset.
    val ink: MarkdownLeafInk? = lane
    val hasMoreText by rememberUpdatedState(nextLineText != null)
    // A prefix ending at a hard break creates a native empty line before any ink reaches it.
    fun inkHeight(layout: TextLayoutResult): Int = when {
        ink == null -> layout.size.height
        inkControl?.stopped == true -> ink.visibleHeight(layout, inkOffset, true)
        hasMoreText -> layout.markdownPrefixHeight()
        else -> layout.size.height
    }
    // Releasing the viewport guard retires its admission state, not the native text node.
    // BasicText need not send another layout callback when the input is unchanged.
    val nativeResult = remember { mutableStateOf<TextLayoutResult?>(null) }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val nativeInput: AnnotatedString
    val nativeModifier: Modifier
    if (clearance == null) {
        nativeInput = text
        val result by nativeResult
        nativeModifier = modifier.layout { measurable, constraints ->
            val child = ScrollTextTiming.timedMeasure(ScrollTextTiming.MeasurePath.INK_ONLY, text.length, constraints.maxWidth, inkOffset, origin,
                { androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { result.measureInputChange(text) } }) {
                measurable.measure(constraints)
            }
            val height = result?.takeIf { it.layoutInput.text == text }?.let(::inkHeight) ?: if (ink == null) child.height else 0
            layout(child.width, constraints.constrainHeight(height)) { child.placeRelative(0, 0) }
        }.drawWithContent {
            val layout = result?.takeIf { it.layoutInput.text == text }
            drawMarkdownInk(layout, ink, inkOffset, inkControl?.stopped == true, drawCursor, trailingHiddenChars, origin)
        }
    } else {
        val painted = LocalMarkdownPaintedText.current ?: remember(clearance) { mutableMapOf<Int, TextLayoutResult>() }
        val frame = remember(clearance, paintOffset) {
            MarkdownTextFrame(nativeResult).apply {
                // Seed both histories from the same receipt. Reading committed here would
                // subscribe composition directly to the first placement's write, bypassing
                // the native-input decision below even when BasicText already has that text.
                val restored = paintOffset?.let { painted[it] }?.takeIf { previous ->
                    val input = previous.layoutInput
                    input.style == style && input.softWrap == softWrap && text.length >= input.text.length &&
                        text.subSequence(0, input.text.length) == input.text
                }
                committed = restored
                drawn = restored
            }
        }
        val playback = LocalReplyPlayback.current
        val followIntent = LocalChatBottomFollowIntent.current
        val resolver = LocalFontFamilyResolver.current
        val measurements = remember(resolver, density, direction) { ClearanceMeasurements(resolver, density, direction) }
        val publication = LocalMarkdownPaintPublication.current
        val latestCandidateText by rememberUpdatedState(text)
        val displayedText by remember(frame, playback, measurements, style, softWrap, ink, inkOffset, inkControl, paintOffset,
            density.density, density.fontScale, direction) {
            val candidate = MarkdownCandidateFit {
                frame.measureConstraints?.let { constraints ->
                    val measurer = measurements.candidate()
                    val prepared = ScrollTextTiming.timed(Part.PREPARE) {
                        measurer.measure(latestCandidateText, style, softWrap = softWrap,
                            constraints = constraints.copy(minHeight = 0))
                    }
                    inkHeight(prepared)
                }
            }
            derivedStateOf {
                if (playback?.paused == true) frame.drawn?.layoutInput?.text ?: AnnotatedString("")
                else {
                    // Without a different fallback the two branches below return the
                    // same native input. Avoid a coordinate walk and a paragraph layout
                    // per settled cell. Actual placement, clipping and paint receipts
                    // still check the current viewport and native layout independently.
                    val fallback = frame.committed?.layoutInput?.text
                    if (fallback == null || fallback === latestCandidateText) return@derivedStateOf latestCandidateText
                    // Restored native layouts can hold an equal, independently built AnnotatedString.
                    // Both outcomes would pass exactly this input to BasicText, including spans
                    // and links. Do not reuse the old layout or grant any paint from equality.
                    if (fallback == latestCandidateText) return@derivedStateOf latestCandidateText
                    // A silent fill can reveal later paragraphs at the same time as it
                    // extends this one. The previous location belongs to the short version;
                    // measuring the old prefix beside the new paragraphs leaves a hole.
                    // Earlier leaves are strictly behind both cursors. The final leaf
                    // can end exactly there only after a timed silent fill. Otherwise
                    // moving a following viewport to the new end exposes the blank
                    // after the old BasicText. Placement and draw still own admission.
                    if (ink != null && inkControl?.stopped != true && paintOffset != null &&
                        !ink.detached && latestCandidateText.length > fallback.length &&
                        (ink.pastSpentRange(inkOffset, latestCandidateText.length) ||
                            ink.atDrainedEnd(inkOffset, latestCandidateText.length)) &&
                        latestCandidateText.text.startsWith(fallback.text)) return@derivedStateOf latestCandidateText
                    // The old leaf's height is not the space available after placement.
                    // For a plain, scheduled terminal batch, prepare BasicText in the
                    // same pass as its candidate. Placement still selects the prefix;
                    // if it does not fit, only previously painted complete lines draw.
                    if (ink != null && inkControl?.stopped != true && paintOffset != null &&
                        ink.pendingDrainBatch(inkOffset + latestCandidateText.length) &&
                        latestCandidateText.length > fallback.length &&
                        latestCandidateText.text.startsWith(fallback.text) &&
                        // StreamingWordWrap marks each locked line with an empty
                        // ParagraphStyle. Keep those cuts and still reject rich text.
                        latestCandidateText.spanStyles.isEmpty() &&
                        latestCandidateText.paragraphStyles.all { it.item == plainWrapStyle } &&
                        latestCandidateText.getLinkAnnotations(0, latestCandidateText.length).isEmpty() &&
                        latestCandidateText.subSequence(0, fallback.length) == fallback) {
                        return@derivedStateOf latestCandidateText
                    }
                    val coordinates = frame.coordinates?.takeIf { it.isAttached }
                    val available = clearance.availableHeight(coordinates)
                    // Only choose the native input. Placement and draw still recheck live geometry.
                    if (candidate.fits(available, coordinates != null)) latestCandidateText else fallback
                }
            }
        }
        val candidateText = if (playback?.paused == true) displayedText else text
        val owner = remember(frame) { StreamingTextClearance.LineReservation(clearance) }
        fun published(available: Float? = null): Boolean = latestCandidateText.isEmpty() ||
            frame.paintedHere && frame.drawn?.let { actual ->
                actual.layoutInput.text == latestCandidateText && frame.layout?.let { actual.canPaintPrefixOf(it) } == true &&
                    inkHeight(actual) <= (available ?: clearance.availableHeight(frame.coordinates)) + .01f
            } == true || frame.layout?.let { candidate ->
                candidate.layoutInput.text == latestCandidateText && clearance.whollyAboveViewport(frame.coordinates,
                    maxOf(candidate.size.height, frame.coordinates?.size?.height ?: 0))
            } == true
        fun prepareNextLine() {
            if (playback?.paused == true) return
            if (frame.nextAdvance <= 0) { owner.update(0); return }
            val candidate = frame.layout
            val drawn = frame.drawn?.takeIf {
                candidate != null && it.canPaintPrefixOf(candidate) && it.layoutInput.text.isNotEmpty()
            }
            // Finish the current native line before reserving the following one.
            if (candidate == null || drawn == null || inkHeight(candidate) > inkHeight(drawn)) {
                owner.update(0)
                return
            }
            owner.update(markdownLineSpace(frame.nextAdvance,
                clearance.bodyEndInLeaf(frame.coordinates), inkHeight(drawn).toFloat()))
        }
        // A refresh has just read this height on the same thread. Never
        // carry a projection across a callback or into the draw pass.
        fun admitAt(coordinates: LayoutCoordinates, sampled: Float?) = ReplayFrameProbe.timed<Unit>(ReplayFrameProbe.Area.TEXT_POSITION) {
            if (frame.coordinates !== coordinates) frame.coordinates = coordinates
            val available = sampled ?: clearance.availableHeight(coordinates)
            if (frame.availableHeight != available) frame.availableHeight = available
            frame.layout?.let { candidate ->
                val committed = frame.committed
                val previous = committed ?: paintOffset?.let { painted[it] }
                val accepted = when {
                    playback?.paused == true -> frame.drawn
                    // Its own prefix on either side of the fence. Space, future line
                    // reservation and publication still need this placement.
                    committed === candidate -> return@let
                    inkHeight(candidate) <= available + .01f -> candidate
                    previous?.canPaintPrefixOf(candidate) == true -> previous
                    else -> null
                }
                if (committed !== accepted && (committed?.layoutInput != accepted?.layoutInput || committed?.size != accepted?.size))
                    frame.committed = accepted
            }
            prepareNextLine()
            // Only direct placement lacks an observer sample. Draw also rechecks independently.
            if (sampled == null) publication?.setPending(owner, !published(available))
        }
        fun placed(coordinates: LayoutCoordinates) = admitAt(coordinates, null)
        // The observer reads live layout, text and playback state itself. Don't invalidate
        // it just because composition allocated a fresh set of identical callbacks. The
        // frame already identifies the clearance, paint offset and line reservation.
        val admission = rememberUpdatedState(
            remember(frame, playback, publication, ink, inkOffset, NavigationInput(painted)) {
                MarkdownAdmissionInputs(
                    read = {
                        val available = clearance.availableHeight(frame.coordinates)
                        MarkdownAdmissionSample(frame.layout?.let(::inkHeight), available, playback?.paused == true,
                            publication == null || published(available))
                    },
                    admit = { space -> frame.coordinates?.takeIf { it.isAttached }?.let { admitAt(it, space) } },
                    report = { publication?.setPending(owner, !it) },
                )
            }
        )
        SideEffect { publication?.setPending(owner, !published()) }
        DisposableEffect(clearance, publication, owner) { onDispose {
            owner.update(0)
            publication?.setPending(owner, false)
        } }
        nativeInput = displayedText
        nativeModifier = modifier.layout { measurable, constraints ->
            val textConstraints = constraints.copy(minHeight = 0)
            // BasicText lays out this same input in the common case. Reuse its native result instead of a
            // second full paragraph layout per measure; only a held-back display needs its own candidate.
            val committed = ScrollTextTiming.timedMeasure(ScrollTextTiming.MeasurePath.CLEARANCE, nativeInput.length,
                textConstraints.maxWidth, inkOffset, origin, { androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    frame.rendered.measureInputChange(nativeInput)
                } }) { measurable.measure(textConstraints) }
            val native = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { frame.rendered }?.takeIf { result ->
                val input = result.layoutInput
                input.text == candidateText && input.style == style && input.softWrap == softWrap &&
                    input.constraints.maxWidth == textConstraints.maxWidth && input.constraints.maxHeight == textConstraints.maxHeight &&
                    input.density.density == density.density && input.density.fontScale == density.fontScale && input.layoutDirection == direction
            }
            val candidate = native ?: ScrollTextTiming.timed(Part.CANDIDATE) {
                val measurer = measurements.candidate()
                measurer.measure(candidateText, style, softWrap = softWrap, constraints = textConstraints) }
            val previous = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { frame.layout }
            if (previous == null || previous.multiParagraph !== candidate.multiParagraph ||
                previous.layoutInput != candidate.layoutInput || previous.size != candidate.size)
                frame.layout = candidate
            frame.measureConstraints = textConstraints
            // The viewport only consumes this reservation while following the tail. Observe the intent
            // in measure so a return to the bottom re-arms it without recomposing the text leaf.
            val future = nextLineText?.takeIf { followIntent.value && playback?.paused != true }?.let {
                val lineMeasurer = measurements.nextLine()
                ScrollTextTiming.timed(Part.NEXT_LINE) { lineMeasurer.measureMarkdownNextLine(candidate, it) }
            }
            frame.nextAdvance = future?.let { (inkHeight(it) - inkHeight(candidate)).coerceAtLeast(0) } ?: 0
            if (playback?.paused != true) {
                if (frame.nextAdvance == 0) owner.update(0)
                else {
                    val drawn = Snapshot.withoutReadObservation { frame.drawn }
                        ?.takeIf { it.canPaintPrefixOf(candidate) && it.layoutInput.text.isNotEmpty() }
                    if (drawn == null || inkHeight(candidate) > inkHeight(drawn)) owner.update(0)
                }
            }
            layout(constraints.constrainWidth(maxOf(candidate.size.width, committed.width)),
                constraints.constrainHeight(if (ink == null) maxOf(candidate.size.height, committed.height) else inkHeight(candidate))) {
                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    frame.coordinates?.let(::placed)
                }
                committed.placeRelative(0, 0)
            }
        }.onPlaced { coordinates ->
            // Admission also runs from its own observers; paint receipts must not reschedule placement.
            androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { placed(coordinates) }
        }.onGloballyPositioned { coordinates ->
            // Same synchronous admission as onPlaced. The observer node and
            // draw still read live geometry in their own observation scopes.
            Snapshot.withoutReadObservation { placed(coordinates) }
        }.drawWithContent {
            val available = minOf(frame.availableHeight, clearance.availableHeight(frame.coordinates))
            val frozen = playback?.paused == true
            val selected = if (frozen) frame.drawn else frame.committed
            val actual = frame.rendered?.takeIf { result ->
                result.layoutInput.text == selected?.layoutInput?.text ||
                    (!frozen && selected?.let { result.canPaintPrefixOf(it) } == true)
            }
            val completePaint = actual != null && frame.layout?.let { actual.canPaintPrefixOf(it) } == true &&
                inkHeight(actual) <= available + .01f && (!frozen || actual.layoutInput.text == frame.drawn?.layoutInput?.text)
            if (ink != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    if (ink.dynamicPlayback && ink.feedbackFrontier < ink.position) {
                        app.daiyu.android.diagnostics.ChatGeometryTrace.sample("reply_pending_leaf",
                            "goal" to ink.position.toInt(), "offset" to inkOffset,
                            "candidate" to candidateText.length, "native" to frame.rendered?.layoutInput?.text?.length,
                            "selected" to selected?.layoutInput?.text?.length, "paint" to completePaint,
                            "available" to available.toInt(), "height" to frame.layout?.let(::inkHeight))
                    }
                }
            }
            // A pending tail line must not erase earlier, already painted lines when the edge moves.
            if (!completePaint) {
                val previous = frame.drawn
                val native = frame.rendered
                if (previous != null && native != null && previous.canPaintPrefixOf(native) &&
                    frame.layout?.let { native.canPaintPrefixOf(it) } == true) {
                    val limit = minOf(previous.layoutInput.text.length, ink?.paintedLength(inkOffset) ?: Int.MAX_VALUE)
                    val bottom = native.completePaintBottom(available, limit)
                    if (bottom > 0f) clipRect(bottom = bottom) { this@drawWithContent.drawContent() }
                }
            }
            if (completePaint && actual != null) {
                drawMarkdownInk(actual, ink, inkOffset, inkControl?.stopped == true, drawCursor,
                    trailingHiddenChars = if (actual.layoutInput.text == text) trailingHiddenChars else 0, origin = origin)
                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    frame.drawn = actual
                    prepareNextLine()
                    frame.paintedHere = true
                    if (paintOffset != null) painted[paintOffset] = actual
                }
            }
            androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                publication?.setPending(owner, !published(available))
            }
        }.graphicsLayer().then(MarkdownAdmissionObserver(LocalView.current, admission))
    }
    // Keep the native layout and paint history across a selection-only rebind.
    val selectionEpoch = LocalSelectionSignal.current?.recovery?.epoch
    key(style, softWrap, density.density, density.fontScale, direction, selectionEpoch) {
        BasicText(nativeInput, nativeModifier.traceSelectionLeaf(nativeInput, paintOffset,
            if (clearance == null) "ink" else "clearance", if (clearance == null) nativeResult else null).then(drawCursor?.receipt?.placement ?: Modifier),
            style, softWrap = softWrap, onTextLayout = { nativeResult.value = it })
    }
}

internal fun TextLayoutResult.markdownPrefixHeight(): Int {
    val text = layoutInput.text.text
    if (!text.endsWith('\n')) return size.height
    val lastGlyph = text.indexOfLast { it != '\n' && it != '\r' }
    return if (lastGlyph < 0) 0 else kotlin.math.ceil(getLineBottom(getLineForOffset(lastGlyph))).toInt()
}

internal fun TextMeasurer.measureMarkdownNextLine(candidate: TextLayoutResult, text: AnnotatedString): TextLayoutResult? {
    val input = candidate.layoutInput
    if (!text.text.startsWith(input.text.text)) return null
    fun measurePrefix(prefix: AnnotatedString, maxLines: Int = Int.MAX_VALUE) = measure(prefix, input.style,
        softWrap = input.softWrap, maxLines = maxLines, constraints = input.constraints.copy(minHeight = 0),
        density = input.density, layoutDirection = input.layoutDirection, fontFamilyResolver = input.fontFamilyResolver)
    val nextLine = if (input.text.text.endsWith('\n')) candidate.lineCount - 1 else candidate.lineCount
    val probe = measurePrefix(text, maxLines = nextLine + 1)
    if (probe.lineCount <= nextLine) return null
    val start = probe.getLineStart(nextLine)
    var end = probe.getLineEnd(nextLine)
    if (end > start && text[end - 1] == '\n') {
        end--
        if (end > start && text[end - 1] == '\r') end--
    }
    val prefixEnd = maxOf(input.text.length, end)
    return measurePrefix(text.subSequence(0, prefixEnd)).takeIf { it.lineCount > nextLine }
}

// Space below the leaf (card padding, border, later steps) moves down with the new line; it never pays for it.
internal fun markdownLineSpace(nextAdvance: Int, bodyEnd: Float?, drawnBottom: Float?): Int =
    if (bodyEnd == null || drawnBottom == null) 0 else nextAdvance

internal fun TextLayoutResult.canPaintPrefixOf(candidate: TextLayoutResult): Boolean {
    if (this === candidate) return true
    val previous = layoutInput
    val current = candidate.layoutInput
    if (previous.text.length > current.text.length ||
        previous.constraints.maxWidth != current.constraints.maxWidth || previous.style != current.style ||
        previous.softWrap != current.softWrap ||
        previous.density.density != current.density.density ||
        previous.density.fontScale != current.density.fontScale || previous.layoutDirection != current.layoutDirection) return false
    if (previous.text.length == current.text.length) return previous.text == current.text
    if (!current.text.text.startsWith(previous.text.text)) return false
    val prefix = current.text.subSequence(0, previous.text.length)
    return previous.text == prefix
}

@Composable
private fun messageBodyStyle(): TextStyle = MiuixTheme.textStyles.body1.copy(
    color = conversationColors().text, fontSize = 16.sp, lineHeight = 26.sp,
)

@Composable
private fun rememberInlineBody(content: List<MarkdownInline>, openLink: (String) -> Unit): AnnotatedString {
    val linkColor = conversationColors().accent
    return remember(content, linkColor, openLink) {
        val plain = content.singleOrNull() as? MarkdownInline.Text
        if (plain != null) AnnotatedString(plain.text)
        else annotateMarkdownSpans(MarkdownText.renderInline(content), linkColor, openLink)
    }
}

@Composable
private fun MarkdownInlineText(
    content: List<MarkdownInline>,
    openLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = messageBodyStyle(),
    visibleCharacters: Int = Int.MAX_VALUE,
    visibility: State<Int>? = null,
    paintOffset: Int = 0,
    inlineWidth: Int? = null,
    tableCell: Boolean = false,
) {
    val shown = if (visibility == null) visibleCharacters > 0 else
        remember(visibility) { derivedStateOf { visibility.value > 0 } }.value
    if (!shown) { Box(modifier); return }
    val body = rememberInlineBody(content, openLink)
    val ink: MarkdownWrapInput? = LocalMarkdownInk.current
    val needsWordLayout = remember(ink, paintOffset, body) {
        ink != null && paintOffset + body.length > ink.baselineEnd
    }
    if (ink != null && needsWordLayout) {
        if (inlineWidth != null) {
            Box(modifier, propagateMinConstraints = true) {
                PlannedMarkdownInline(ink, inlineWidth, body, visibility, visibleCharacters, paintOffset, style, tableCell)
            }
        } else BoxWithConstraints(modifier, propagateMinConstraints = true) {
            ScrollTextTiming.active?.inlineWidthComposition()
            PlannedMarkdownInline(ink, constraints.maxWidth, body, visibility, visibleCharacters, paintOffset, style, tableCell)
        }
    } else if (ink != null) {
        // Keep the same single-child Box constraints/alignment for the painted baseline, but
        // there is no size-dependent plan to build until the text extends past that baseline.
        Box(modifier, propagateMinConstraints = true) {
            MarkdownInlinePrefix(body, visibility, visibleCharacters, paintOffset, Modifier, style)
        }
    } else MarkdownInlinePrefix(body, visibility, visibleCharacters, paintOffset, modifier, style)
}

// One fallback per mounted leaf, not per probe. A later lock, suffix or rich
// input can need it even if the same leaf first used only the shared cache.
internal class MarkdownInlineWrapProbe(
    private val resolver: FontFamily.Resolver,
    private val density: androidx.compose.ui.unit.Density,
    private val direction: LayoutDirection,
) {
    private var privateMeasurer: TextMeasurer? = null
    val hasPrivateMeasurer: Boolean get() = privateMeasurer != null

    fun measure(input: AnnotatedString, body: AnnotatedString, probes: TextMeasurer?, style: TextStyle,
        constraints: Constraints): TextLayoutResult {
        if (probes != null && input === body && input.length in 1..96 && input.spanStyles.isEmpty() &&
            input.paragraphStyles.isEmpty() && input.getLinkAnnotations(0, input.length).isEmpty()) {
            return probes.measure(input, style, constraints = constraints, density = density,
                layoutDirection = direction, fontFamilyResolver = resolver)
        }
        val local = privateMeasurer ?: TextMeasurer(resolver, density, direction, cacheSize = 1).also { privateMeasurer = it }
        return local.measure(input, style, constraints = constraints)
    }
}

@Composable
private fun PlannedMarkdownInline(ink: MarkdownWrapInput, width: Int, body: AnnotatedString, visibility: State<Int>?,
    visibleCharacters: Int, paintOffset: Int, style: TextStyle, tableCell: Boolean) {
    val probes = if (tableCell) LocalTableWrapProbes.current else null
    val resolver = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    val density = LocalDensity.current
    // Leave the non-table path and its native cache unchanged.
    val tableProbe = if (tableCell) remember(resolver, density, direction) {
        MarkdownInlineWrapProbe(resolver, density, direction)
    } else null
    val measurer = if (tableCell) null else rememberTextMeasurer(cacheSize = 1)
    val plan = remember(ink, width, style, direction, density.density, density.fontScale, tableProbe ?: measurer) { StreamingWordWrap() }
    val planned = remember(plan, body, probes) {
        ScrollTextTiming.timed(Part.WORD_WRAP) {
            val replay = ScrollTextTiming.replay
            val start = if (replay != null) System.nanoTime() else 0L
            var measures = 0
            var lines = 0
            val output = plan.plan(body, kotlin.math.ceil(ink.paintPositionForWrap(paintOffset)).toInt()) {
                val constraints = Constraints(maxWidth = width)
                val result = if (tableProbe != null) tableProbe.measure(it, body, probes, style, constraints)
                    else checkNotNull(measurer).measure(it, style, constraints = constraints)
                if (replay != null) { measures++; lines = result.lineCount }
                result
            }
            replay?.wrapCompleted(tableCell, measures, lines, body.spanStyles.isEmpty() &&
                body.paragraphStyles.isEmpty() && body.getLinkAnnotations(0, body.length).isEmpty(), System.nanoTime() - start)
            output
        }
    }
    val wrapEnds = plan.lineBreaks
    SideEffect { ink.measuredLines(paintOffset, body.length, wrapEnds) }
    // Changing the admitted prefix must invalidate only the native text leaf,
    // not the scope that owns its width and wrap plan.
    MarkdownInlinePrefix(planned, visibility, visibleCharacters, paintOffset, Modifier, style)
}

@Composable
private fun MarkdownInlinePrefix(body: AnnotatedString, visibility: State<Int>?, visibleCharacters: Int,
    paintOffset: Int, modifier: Modifier, style: TextStyle) {
    val limit = visibility?.value ?: visibleCharacters
    val end = if (limit >= body.length) body.length else {
        val boundaries = remember(body.text) { MarkdownTextBoundaries(body.text) }
        boundaries.end(limit)
    }
    val visible = remember(body, end) { if (end == body.length) body else body.subSequence(0, end) }
    val nextLineText = if (end < body.length) body else null
    if (remember(body) { body.getLinkAnnotations(0, body.length).isEmpty() }) {
        ClearanceText(visible, paintOffset, modifier, style, nextLineText = nextLineText)
        return
    }
    val originalConfiguration = LocalViewConfiguration.current
    val preciseLinkConfiguration = remember(originalConfiguration) {
        object : ViewConfiguration by originalConfiguration {
            override val minimumTouchTargetSize: DpSize = DpSize.Zero
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides preciseLinkConfiguration) {
        ClearanceText(visible, paintOffset, modifier, style, nextLineText = nextLineText)
    }
}

@Composable
private fun MarkdownBlocks(blocks: List<MarkdownBlock>, openLink: (String) -> Unit, visibility: State<Int>,
    generationComplete: Boolean = true,
    paintOffset: Int = 0,
    inlineWidth: Int? = null,
    selection: State<Boolean>? = null,
    prepared: BodyRevealPlan? = null,
) {
    val fixed = LocalMarkdownInk.current?.archiveProse?.takeIf { it.blocks === blocks && it.slots.isNotEmpty() }
    val slots = fixed?.slots ?: prepared?.slots ?: rememberMarkdownBlockSlots(blocks)
    if (fixed == null && prepared != null) {
        for (group in prepared.groups) MarkdownBlockGroup(group.slots, openLink, visibility,
            generationComplete, paintOffset, inlineWidth, selection)
    } else MarkdownBlockGroup(slots, openLink, visibility, generationComplete, paintOffset, inlineWidth, selection)
}

// A new suffix replaces only its group. Every unchanged group keeps the exact
// same immutable list and visibility owner; leaf budgets still invalidate on
// reveal, rewind and selection. No Column around a group (no extra spacing).
@Composable
private fun MarkdownBlockGroup(slots: List<Triple<MarkdownBlock, Int, Int>>, openLink: (String) -> Unit,
    visibility: State<Int>, generationComplete: Boolean, paintOffset: Int, inlineWidth: Int?, selection: State<Boolean>?,
) {
    for ((block, offset, length) in slots) {
        val budget = rememberMarkdownVisibility(visibility, offset, length)
        if (selection != null && (block is MarkdownBlock.Paragraph || block is MarkdownBlock.Heading)) {
            ReplySegmentSlot(remember(NavigationInput(block)) { ReplySegment.Prose(block) }, force = selection.value) {
                MarkdownBlockBody(block, openLink, budget, generationComplete, paintOffset + offset, inlineWidth)
            }
        } else MarkdownBlockBody(block, openLink, budget, generationComplete, paintOffset + offset, inlineWidth)
    }
}

@Composable
private fun rememberMarkdownBlockSlots(blocks: List<MarkdownBlock>): List<Triple<MarkdownBlock, Int, Int>> {
    val slots = remember(NavigationInput(blocks)) {
        var offset = 0
        blocks.map { block ->
            val length = markdownBlockLength(block)
            Triple(block, offset, length).also { offset += length }
        }
    }
    return slots
}

@Composable
private fun MarkdownBlockBody(block: MarkdownBlock, openLink: (String) -> Unit, visibility: State<Int>,
    generationComplete: Boolean,
    paintOffset: Int,
    inlineWidth: Int?,
) {
    val shown = remember(visibility) { derivedStateOf { visibility.value > 0 } }
    if (!shown.value) return
    when (block) {
        is MarkdownBlock.Paragraph -> MarkdownInlineText(block.content, openLink, visibility = visibility,
            paintOffset = paintOffset, inlineWidth = inlineWidth)
        is MarkdownBlock.Heading -> {
            val size = headingSize(block.level)
            MarkdownInlineText(block.content, openLink, style = messageBodyStyle().copy(
                fontWeight = FontWeight.Bold, fontSize = size.sp, lineHeight = (size + 8).sp,
            ), visibility = visibility, paintOffset = paintOffset, inlineWidth = inlineWidth)
        }
        is MarkdownBlock.Code -> CompositionLocalProvider(LocalInkOffset provides paintOffset) {
            MarkdownCodeBlock(block, visibility.value, generationComplete)
        }
        is MarkdownBlock.Quote -> {
            val ruleColor = MiuixTheme.colorScheme.primary.copy(alpha = 0.5f)
            Column(Modifier.fillMaxWidth().drawBehind {
                val width = 3.dp.toPx()
                drawRect(ruleColor, Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width, 0f),
                    Size(width, size.height))
            }.padding(start = 15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MarkdownBlocks(block.blocks, openLink, visibility, generationComplete, paintOffset)
            }
        }
        is MarkdownBlock.Items -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val lengths = remember(block) { block.items.map { markdownBlocksLength(it.blocks).coerceAtLeast(1) } }
            var offset = 0
            for ((index, item) in block.items.withIndex()) {
                MarkdownListItem(item, block.ordered, block.start + index, openLink,
                    rememberMarkdownVisibility(visibility, offset, lengths[index]), generationComplete, paintOffset + offset)
                offset += lengths[index]
            }
        }
        is MarkdownBlock.Table -> MarkdownTable(block, openLink, visibility, paintOffset = paintOffset,
            bodyWidth = inlineWidth)
        MarkdownBlock.Rule -> {
            val ink = LocalMarkdownInk.current?.drawing
            val control = LocalReplyPlayback.current?.control
            // A rule occupies one reveal slot but has no text node to acknowledge it.
            // Wait for the real rule draw at its end before allowing the following leaf to start.
            val ready = remember(ink, paintOffset) { derivedStateOf { ink?.ruleReady(paintOffset) == true } }
            Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp)
                .drawWithContent {
                    drawContent()
                    if (ready.value && control?.stopped != true) ink?.ruleDraw(paintOffset)
                }
                .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.5f)))
        }
    }
}

@Composable
private fun MarkdownListItem(item: MarkdownBlock.Item, ordered: Boolean, number: Int,
    openLink: (String) -> Unit, visibility: State<Int>, generationComplete: Boolean, paintOffset: Int,
) {
    val shown = remember(visibility) { derivedStateOf { visibility.value > 0 } }
    if (!shown.value) return
    val bullet = when (item.checked) {
        true -> "☑"; false -> "☐"
        null -> if (ordered) "$number." else "•"
    }
    val marker: @Composable () -> Unit = {
        ClearanceText(AnnotatedString(if (item.showMarker) bullet else ""), null,
            Modifier.widthIn(min = 24.dp).padding(end = 6.dp), messageBodyStyle())
    }
    if (item.blocks.none { it is MarkdownBlock.Code }) {
        Row {
            marker()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MarkdownBlocks(item.blocks, openLink, visibility, generationComplete, paintOffset)
            }
        }
        return
    }
    // Keep the original reveal slots. Only a continuation card can use the marker gutter;
    // a first-line card still shares its row with the bullet/number. Quotes keep their own inset.
    Layout(modifier = Modifier.fillMaxWidth(), content = {
        marker()
        MarkdownBlocks(item.blocks, openLink, visibility, generationComplete, paintOffset)
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val label = children.first().measure(loose)
        val gap = 6.dp.roundToPx()
        val starts = IntArray(children.size - 1)
        val tops = IntArray(starts.size)
        var height = 0
        var width = label.width
        val blocks = List(starts.size) { index ->
            val child = children[index + 1]
            val span = child.layoutId == MarkdownCodeCardId && (index > 0 || !item.showMarker)
            val start = if (span) 0 else label.width
            if (index > 0) height += gap
            starts[index] = start
            tops[index] = height
            val block = child.measure(loose.offset(horizontal = -start, vertical = -height))
            width = maxOf(width, start + block.width)
            height += if (index == 0 && item.showMarker) maxOf(label.height, block.height) else block.height
            block
        }
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
            if (item.showMarker) label.placeRelative(0, 0)
            blocks.forEachIndexed { index, block -> block.placeRelative(starts[index], tops[index]) }
        }
    }
}

// The paired remount probe also runs the original constraint-based plan in the same window.
internal val LocalShareTableInlineWidth = staticCompositionLocalOf { true }
// The paired cold-entry test can keep the previous per-row plan for a settled last reply.
internal val LocalCompactSettledTable = staticCompositionLocalOf { true }
// The pixel oracle can switch back to the old shared recording on the same window.
internal val LocalStreamRowLayers = staticCompositionLocalOf { true }

// One id per actual table layout, not per effect key. No source, owner or row keys.
private class TableMeasureProbe {
    val id = app.daiyu.android.diagnostics.ChatGeometryTrace.newId()
    private var measured = false
    val modifier = Modifier.layout { child, constraints ->
        val first = !measured && !isLookingAhead
        val start = if (first) System.nanoTime() else 0L
        val result = child.measure(constraints)
        if (first) {
            measured = true
            val elapsed = System.nanoTime() - start
            app.daiyu.android.diagnostics.ChatGeometryTrace.sample("markdown_table_first_measure",
                "layout" to id, "measure_us" to elapsed / 1_000L,
                "width_px" to result.width, "height_px" to result.height)
        }
        layout(result.width, result.height) { result.placeRelative(0, 0) }
    }
}

/** Header widths and row-major reveal offsets do not move when body rows are appended. */
@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, openLink: (String) -> Unit,
    visibility: State<Int>, cellOffsets: List<List<Int>>? = null, paintOffset: Int = 0, bodyWidth: Int? = null,
) {
    // Offsets and reveal budgets must agree. Walk each cell's inline tree only once.
    val plan = if (cellOffsets == null && table.header.size in 1..32 && table.rows.size in 1..127) {
        val committed = remember { AppliedTableRows() }
        val next = remember(NavigationInput(table)) { tableRevealRows(table, committed.latest) }
        SideEffect { committed.latest = next }
        next
    } else null
    val cellLengths = plan?.lengths ?: remember(table) { markdownTableCellLengths(table) }
    val offsets = cellOffsets ?: plan?.offsets ?: remember(table) { markdownTableCellOffsets(table, cellLengths) }
    val shown = remember(visibility, offsets) { derivedStateOf { visibility.value > offsets[0][0] } }
    if (!shown.value) return
    if (table.header.size > 32) {
        val groups = remember(table) { table.header.indices.chunked(32).map { columns ->
            table.copy(header = columns.map { table.header[it] },
                rows = table.rows.map { row -> columns.map { row[it] } },
                alignment = columns.map { table.alignment[it] },
                widthHeader = table.widthHeader?.let { header -> columns.map { header[it] } })
        } }
        val groupOffsets = remember(offsets) { table.header.indices.chunked(32).map { columns ->
            offsets.map { row -> columns.map { row[it] } }
        } }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            groups.forEachIndexed { index, group ->
                MarkdownTable(group, openLink, visibility, groupOffsets[index], paintOffset)
            }
        }
        return
    }
    val style = messageBodyStyle()
    val columnEms = remember(table.widthHeader ?: table.header) { MarkdownText.tableColumnWidthEms(table.widthHeader ?: table.header) }
    val em = with(LocalDensity.current) { style.fontSize.toDp() }
    val minimumWidths = remember(columnEms, em) { columnEms.map { (em * it + 24.dp).coerceIn(120.dp, 248.dp) } }
    val gridColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val gridWidth = 0.5.dp
    val tableShape = RoundedCornerShape(8.dp)
    val gridStroke = with(LocalDensity.current) { markdownTableGridStrokePx(gridWidth.toPx()) }
    val gridInset = with(LocalDensity.current) { gridStroke.toDp() }
    val innerShape = RoundedCornerShape((8.dp - gridInset).coerceAtLeast(0.dp))
    val headerBackground = MiuixTheme.colorScheme.surfaceVariant
    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
    val probe = if (trace.active) remember { TableMeasureProbe() } else null
    val gridContent: @Composable (Constraints) -> Unit = { constraints ->
        val maxWidth = with(LocalDensity.current) { constraints.maxWidth.toDp() }
        val minimumWidth = minimumWidths.fold(0.dp) { total, width -> total + width }
        val extra = if (constraints.hasBoundedWidth)
            (maxWidth - gridInset * 2 - minimumWidth).coerceAtLeast(0.dp) / minimumWidths.size else 0.dp
        val widths = remember(minimumWidths, extra) { minimumWidths.map { it + extra } }
        // Same geometry and typography down a column. Share only immutable inputs,
        // never the selectable text node, draw receipt, or a measured paragraph.
        val density = LocalDensity.current
        val shareWidth = LocalShareTableInlineWidth.current
        val columns = remember(widths, style, table.alignment, density.density, shareWidth) {
            val padding = 10.dp
            widths.mapIndexed { index, width ->
                val alignment = table.alignment[index]
                // horizontalScroll leaves each Row unbounded horizontally. Its children have
                // fixed widths. Match width() then padding(): round both sides separately.
                val innerPx = if (!shareWidth) null else with(density) {
                    (width.roundToPx() - 2 * padding.roundToPx()).coerceAtLeast(0)
                }
                MarkdownTableColumn(Modifier.width(width).padding(horizontal = padding, vertical = 7.dp), innerPx,
                    markdownTableCellStyle(style, alignment, header = true),
                    markdownTableCellStyle(style, alignment, header = false))
            }
        }
        val outerWidth = constraints.maxWidth
        val selection = LocalTableSelection.current.takeIf { cellOffsets == null && table.rows.size >= 3 }
        val identity = if (selection != null) remember(NavigationInput(table)) { ReplySegment.Prose(table) } else null
        val session = LocalReplySegments.current
        // A settled last reply is not an archive, even on a cold switch back to it.
        // LocalTableSelection certifies a complete, admitted projection; the ink must
        // independently attest its exact, static baseline (not just a terminal status).
        val baseline = LocalRestoredBodyInk.current
        val complete = identity != null && session != null && table.headerVisible && table.widthHeader == null &&
            baseline != null && LocalMarkdownInk.current === baseline
        val restored = complete && (LocalEarlierHistory.current || LocalArchiveTurnCount.current > 0) &&
            LocalReplyPlayback.current == null
        val compact = restored || (complete && LocalCompactSettledTable.current)
        // With no row measurements, every slot would immediately subcompose. Measure the
        // real rows directly instead. Keep the chosen tree stable through selection and resize.
        val direct = remember(session, identity, compact) {
            compact && session != null && identity != null && !session.sizes.hasTableRows(identity, outerWidth)
        }
        if (probe != null && selection != null) {
            val archiveNs = LocalScrollTextOrigin.current?.indexed?.lookupNs
            DisposableEffect(identity, session, direct, compact, archiveNs) {
                trace.sample("history_table_mount", "rows" to table.rows.size, "columns" to table.header.size,
                    "layout" to probe.id, "restored" to restored, "compact" to compact, "direct" to direct,
                    "archive_ns" to archiveNs)
                onDispose { }
            }
        }
        val viewport = LocalMarkdownTableViewport.current
        val forceRows = LocalSelectionSignal.current?.allTableRows
        val currentInk = LocalMarkdownInk.current
        val guard: TableViewportBounds? = LocalStreamingTextClearance.current
        val playback = LocalReplyPlayback.current
        // Only whole, plain cells with a known wrapping width. Never move a reveal
        // boundary, grouped columns or a continuation into the placement window.
        val canWindow = viewport != null && forceRows != null && currentInk != null &&
            cellOffsets == null && table.headerVisible && table.widthHeader == null &&
            table.rows.size >= 3 && table.rows.size <= 512 && columns.all { (it.innerPx ?: 0) > 0 } &&
            constraints.hasBoundedWidth && remember(table) { plainWindowRows(table) }
        val end = if (canWindow) offsets.last().last() + cellLengths.last().last() else 0
        val fullyShown = if (!canWindow) false else remember(visibility, end) {
            derivedStateOf { visibility.value >= end }
        }.value
        // A historical workflow can end a separate text part exactly on the last
        // cell without a restored-body owner. Keep its endpoint mounted for the
        // real draw receipt; only the strictly earlier rows may leave the tree.
        val boundary = fullyShown && !compact && paintOffset.toLong() + end == checkNotNull(currentInk).baselineEnd.toLong()
        val historyEndpoint = boundary && (LocalTableHistory.current || LocalArchiveTurnCount.current > 0)
        val pinned = historyEndpoint && playback == null && guard == null &&
            checkNotNull(currentInk).let { it.staticBaseline(it.baselineEnd, null) && !it.hasRemaining }
        // Decide once on mount / full admission, not on every ink tick. A table
        // newly traversed on screen keeps its existing native selection tree.
        val spentPrefix = fullyShown && guard != null && table.rows.size in 3..127 &&
            paintOffset.toLong() + end >= checkNotNull(currentInk).baselineEnd &&
            remember(currentInk, paintOffset, end) {
                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    checkNotNull(currentInk).pastTable(paintOffset, end)
                }
            }
        val beforeBaseline = fullyShown && paintOffset.toLong() + end < checkNotNull(currentInk).baselineEnd
        val windowed = fullyShown && (compact || pinned || spentPrefix || beforeBaseline)
        // Only full plain rows strictly behind BOTH cursors. No promotion when
        // the live cursor crosses a mounted table, no dependency on later ticks.
        val spentRows = if (windowed && guard != null && (spentPrefix || beforeBaseline) &&
            columns.size in 1..32 && LocalReplayThought.current == null &&
            remember(currentInk, paintOffset, end) {
                Snapshot.withoutReadObservation { checkNotNull(currentInk).pastTable(paintOffset, end) }
            }) currentInk else null
        // Earlier cells may also window during a live reply. Only borrow geometry for
        // a static baseline using the same fully admitted native plain-cell path.
        val stableShort = windowed && table.rows.size in 3..127 && (compact || pinned) &&
            guard == null && playback == null && paintOffset >= 0 && checkNotNull(currentInk).let {
                paintOffset.toLong() + end <= it.baselineEnd && it.staticBaseline(it.baselineEnd, null) && !it.hasRemaining
            }
        // Count existing short-group decisions separately from actual admitted mounts. No
        // probing of playback, parsing of cells or subscriptions to additional state.
        val shortOrigin = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" &&
            table.rows.size < 128) LocalScrollTextOrigin.current else null
        val shortTrace = shortOrigin?.landing?.takeIf { it.collecting() }
        if (shortTrace != null) {
            val rows = table.rows.size + if (table.headerVisible) 1 else 0
            shortTrace.short(ShortEvent.TABLE)
            shortTrace.short(ShortEvent.ROWS, rows)
            shortTrace.short(ShortEvent.CELLS, rows * columns.size)
            if (shortOrigin?.kind == ScrollTextTiming.RowKind.TAIL) shortTrace.short(ShortEvent.TAIL)
            if (guard != null) shortTrace.short(ShortEvent.GUARDED)
            if (canWindow) shortTrace.short(ShortEvent.CAN)
            if (fullyShown) shortTrace.short(ShortEvent.FULL)
            if (spentPrefix) shortTrace.short(ShortEvent.SPENT_PREFIX)
            shortTrace.short(when {
                windowed -> ShortEvent.WINDOW
                viewport == null -> ShortEvent.NO_VIEW
                forceRows == null -> ShortEvent.NO_FORCE
                currentInk == null -> ShortEvent.NO_INK
                cellOffsets != null -> ShortEvent.GROUP
                !table.headerVisible -> ShortEvent.HIDDEN
                table.widthHeader != null -> ShortEvent.WIDTH_HEADER
                table.rows.size < 3 -> ShortEvent.TINY
                !constraints.hasBoundedWidth || columns.any { (it.innerPx ?: 0) <= 0 } -> ShortEvent.WIDTH
                !canWindow -> ShortEvent.NOT_PLAIN
                !fullyShown -> ShortEvent.PARTIAL
                !boundary -> ShortEvent.PAST
                playback != null -> ShortEvent.END_PLAY
                guard != null -> ShortEvent.END_GUARD
                !historyEndpoint -> ShortEvent.END_LIVE
                else -> ShortEvent.END_INK
            })
        }
        if (table.rows.size >= 128) ScrollTextTiming.replay?.let { replay ->
            // No content, ids, coordinates or additional playback state reads.
            val reason = when {
                viewport == null -> 9
                forceRows == null -> 10
                currentInk == null -> 11
                cellOffsets != null -> 12
                !table.headerVisible -> 13
                table.widthHeader != null -> 14
                table.rows.size > 512 -> 15
                !constraints.hasBoundedWidth || columns.any { (it.innerPx ?: 0) <= 0 } -> 16
                !canWindow -> 17
                windowed -> 18
                !fullyShown -> 19
                paintOffset.toLong() + end == currentInk.baselineEnd.toLong() -> 20
                else -> 21
            }
            replay.tableDecision(reason, table.rows.size)
            if (!windowed && baseline != null && currentInk === baseline) replay.tableDecision(22, table.rows.size)
            if (boundary) replay.tableDecision(when {
                pinned -> 23
                playback != null -> 24
                guard != null -> 25
                !historyEndpoint -> 26
                else -> 27
            }, table.rows.size)
        }
        // Only short, unsplit live tables. Keep the native cells, guard, scroll clip,
        // selection and cursor observers; never cache a bitmap or manufacture a draw.
        val layerRows = !windowed && !compact && guard != null && currentInk != null &&
            cellOffsets == null && table.headerVisible && table.widthHeader == null &&
            table.rows.size in 3..16 && columns.size in 1..8 &&
            // Static prefix tables do not need ink isolation. Use immutable offsets,
            // never the current cursor, so advancing ink cannot rebuild the row tree.
            paintOffset.toLong() + offsets.last().last() + cellLengths.last().last() > currentInk.baselineEnd &&
            LocalStreamRowLayers.current
        val tableScroll = rememberScrollState()
        val horizontal = if (windowed && table.rows.size in 3..127 && columns.size in 1..32 &&
            (stableShort || spentRows != null || (beforeBaseline || compact) && guard == null))
            remember(tableScroll, outerWidth, gridStroke, gridColor, headerBackground) {
                ShortTableColumns(tableScroll, outerWidth, TablePaint(gridStroke, gridColor, headerBackground))
            } else null
        // For a direct grid the geometry tap is a zero-offset layout on
        // the same frame. A Box here would hide its parent data from the
        // body during tracing. Nested grids still measure their own box.
        val firstMeasure = if (bodyWidth != null && probe != null) probe.modifier else Modifier
        val frame = Modifier.fillMaxWidth().testTag("markdown-table")
            .then(firstMeasure)
            .border(gridWidth, gridColor, tableShape).clip(tableShape).padding(gridInset).clip(innerShape)
            .markdownTableScroll(tableScroll)
        if (windowed) {
            // Only pinned, plain, fully admitted history cells have an independent
            // static end here. Keep this proof local to the table, not the reply.
            // ClearanceText still acknowledges each real native draw, including the last.
            // A reparse can allocate the entire equal grid. Stabilize just
            // the immutable row payload AFTER checking the current admission;
            // the original segment identity, offsets and live ink still apply.
            val grid = rememberEqualNavigationInput(NavigationInput(table))
            CompositionLocalProvider(LocalRestoredBodyInk provides (if (pinned) currentInk else baseline)) {
                WindowedTableRows(grid, widths, columns, checkNotNull(viewport), checkNotNull(forceRows),
                    visibility, offsets, end, guard, playback, pinned, stableShort, paintOffset, horizontal,
                    directInk = spentRows, rowTrace = shortTrace,
                    directStatic = stableShort && shortTrace == null, frame = frame,
                    directInset = if (bodyWidth != null) gridStroke else -1) { rowIndex ->
                    val row = if (rowIndex == 0) grid.header else grid.rows[rowIndex - 1]
                    MarkdownTableRow(row, rowIndex, offsets[rowIndex], cellLengths[rowIndex], columns, widths,
                        visibility, openLink, gridStroke, gridColor, headerBackground,
                        firstVisibleRow = rowIndex == 0, paintOffset = paintOffset,
                        // Retractions, pauses and the active endpoint keep their ordinary leaves.
                        modifier = Modifier, restored = compact || pinned || spentPrefix || beforeBaseline,
                        shortTrace = shortTrace, spentInk = spentRows)
                }
            }
        } else Column(frame) {
            for (rowIndex in (if (table.headerVisible) 0 else 1)..table.rows.size) {
                val row = if (rowIndex == 0) table.header else table.rows[rowIndex - 1]
                val segment = identity?.let { ReplySegment.TableRow(it, rowIndex, outerWidth) }
                val record = if (direct && session != null && segment != null) Modifier.layout { measurable, incoming ->
                    val child = measurable.measure(incoming)
                    if (!isLookingAhead) session.sizes.record(segment, incoming,
                        androidx.compose.ui.unit.IntSize(child.width, child.height))
                    layout(child.width, child.height) { child.placeRelative(0, 0) }
                } else Modifier
                val render: @Composable () -> Unit = {
                    MarkdownTableRow(row, rowIndex, offsets[rowIndex], cellLengths[rowIndex], columns, widths,
                        visibility, openLink, gridStroke, gridColor, headerBackground,
                        firstVisibleRow = rowIndex == if (table.headerVisible) 0 else 1, paintOffset = paintOffset,
                        modifier = if (layerRows) record.graphicsLayer() else record,
                        restored = compact, shortTrace = shortTrace)
                }
                if (!direct && segment != null && selection != null) {
                    ReplySegmentSlot(segment, force = selection.value, content = render)
                } else render()
            }
        }
    }
    // In the live body's unweighted Column every direct child receives the
    // body's maxWidth and zero minima. The grid frame itself fills that
    // width with or without the measurement observer. Nested tables,
    // quotes and groups still have to obtain their own constraints.
    if (bodyWidth != null) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.BODY_TABLE_WIDTH)
        val bounds = Constraints(maxWidth = bodyWidth)
        gridContent(bounds)
    } else BoxWithConstraints(Modifier.fillMaxWidth().then(probe?.modifier ?: Modifier)) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.LOCAL_TABLE_WIDTH)
        gridContent(constraints)
    }
}

internal class MarkdownTableColumn(val modifier: Modifier, val innerPx: Int?, val header: TextStyle, val body: TextStyle)

@Composable
private fun MarkdownTableRow(row: List<List<MarkdownInline>>, rowIndex: Int, offsets: List<Int>, lengths: List<Int>,
    columns: List<MarkdownTableColumn>, widths: List<androidx.compose.ui.unit.Dp>, visibility: State<Int>,
    openLink: (String) -> Unit, gridStroke: Int, gridColor: Color, headerBackground: Color,
    firstVisibleRow: Boolean, paintOffset: Int, modifier: Modifier, restored: Boolean,
    shortTrace: app.daiyu.android.diagnostics.SidebarLandingWork.Detail?,
    spentInk: MarkdownInk? = null,
) {
    val shown = remember(visibility, offsets) { derivedStateOf { visibility.value > offsets[0] } }
    if (!shown.value) return
    if (shortTrace != null) DisposableEffect(shortTrace) {
        shortTrace.short(ShortEvent.MOUNT)
        onDispose { }
    }
    val gridTap = ScrollTextTiming.replay?.measureTap
    val full = if (spentInk == null) false else remember(visibility, offsets, lengths) {
        derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
            visibility.value - offsets.last() >= lengths.last()
        }
    }.value
    val spent = if (spentInk != null && full)
        rememberSpentRow(spentInk, row, columns, offsets, paintOffset, rowIndex == 0) else null
    val mask = if (restored && columns.size in 4..32) LocalNativeColumns.current else -1
    if (mask != -1 && spent != null) SideEffect { spent.omitted(mask) }
    val plan = if (restored && paintOffset >= 0) LocalRowPlan.current else null
    // A clock handoff can invalidate admission without invalidating any paragraph.
    // Never authorize from a remembered layout. Keep the font observer independent.
    if (plan != null && plan.admitted(spent != null)) {
        val prepared = remember(plan, rowIndex, mask) {
            plan.observedLine(rowIndex, mask)
        }.value
        if (prepared != null) {
            plan.Row(rowIndex, prepared, modifier, spent)
            return
        }
    }
    Row(modifier.drawWithCache {
        val grid = markdownTableGridRects(widths.map { it.roundToPx() }, size.height.toInt(),
            gridStroke, drawTop = !firstVisibleRow, rtl = layoutDirection == LayoutDirection.Rtl)
        onDrawBehind {
            if (rowIndex == 0) drawRect(headerBackground)
            grid.forEach { rect ->
                drawRect(gridColor, Offset(rect.left.toFloat(), rect.top.toFloat()),
                    Size((rect.right - rect.left).toFloat(), (rect.bottom - rect.top).toFloat()))
            }
            gridTap?.tableGridDrawn(paintOffset + offsets[0])
        }
    }.then(spent?.admission() ?: Modifier)) {
        row.forEachIndexed { column, cell ->
            // Retain logical positions and selectable node identity through expansion.
            // A spacer supplies width only; a real tallest cell still sizes each Row.
            key(column) {
                if ((mask and (1 shl column)) == 0) Spacer(Modifier.width(widths[column]))
                else {
                    val spec = columns[column]
                    val cellStyle = if (rowIndex == 0) spec.header else spec.body
                    val plain = if (restored) cell.singleOrNull() as? MarkdownInline.Text else null
                    if (plain != null && plain.text.isNotEmpty() && visibility.value - offsets[column] >= lengths[column]) {
                        // width + padding already give BasicText the exact inner width. No extra
                        // Box or fillMaxWidth node per fully restored plain cell on a cold mount.
                        if (spent == null) ClearanceText(remember(plain.text) { AnnotatedString(plain.text) },
                            paintOffset + offsets[column], spec.modifier, cellStyle)
                        else spent.Cell(column, remember(plain.text) { AnnotatedString(plain.text) },
                            paintOffset + offsets[column], spec.modifier, cellStyle)
                    } else if (restored && plain == null && cell.isNotEmpty() &&
                        visibility.value - offsets[column] >= lengths[column] &&
                        (LocalRestoredBodyInk.current?.baselineEnd ?: 0) - paintOffset - offsets[column] >= lengths[column]) {
                        // Cold history can mount several tables in one measure. The entire styled
                        // cell is already admitted: no per-cell reveal state or nested layout Boxes.
                        // Keep native spans and the same precise link touch targets as normal prose.
                        MarkdownInlinePrefix(rememberInlineBody(cell, openLink), null, lengths[column],
                            paintOffset + offsets[column], spec.modifier, cellStyle)
                    } else {
                        // Keep the container for partial prefixes, empty cells and live ink.
                        Box(spec.modifier) {
                            val budget = rememberMarkdownVisibility(visibility, offsets[column], lengths[column])
                            MarkdownInlineText(cell, openLink, Modifier.fillMaxWidth(), cellStyle,
                                tableCell = true, inlineWidth = spec.innerPx, visibility = budget, paintOffset = paintOffset + offsets[column])
                        }
                    }
                }
            }
        }
    }
}

// A closed row has no future line, fractional glyph or feedback tick to schedule.
// It still owes one native draw per cell. All cells in this path are top-aligned
// with the same 7.dp padding; the tallest one must NOT block its shorter siblings.
private class SpentRow(
    private val ink: MarkdownInk, private val guard: TableViewportBounds,
    private val publication: MarkdownPaintPublication?, private val playback: ReplyPlayback?,
    private val painted: MutableMap<Int, TextLayoutResult>, private val inset: Int, count: Int,
    private val seat: ShortRowSeat?,
) : ShortRowSeat.Owner, RowAdmission {
    private var parked by mutableStateOf(false)

    override fun setAside(hidden: Boolean) {
        // A skipped slot is not a draw. Its suffix already has a blocker or
        // its entire bottom is above the list. Re-arm before the blocker can
        // retire; even unchanged layouts need fresh, independent cell draws.
        parked = hidden
        drawn.fill(null)
        coordinates = null
        placedSpace = 0f
        drawingSpace = 0f
        publication?.setPending(this, !hidden)
    }

    private val native = arrayOfNulls<TextLayoutResult>(count)
    private val drawn = arrayOfNulls<TextLayoutResult>(count)
    private var coordinates by mutableStateOf<LayoutCoordinates?>(null)
    private var placedSpace by androidx.compose.runtime.mutableFloatStateOf(0f)
    private var drawingSpace = 0f

    fun omitted(mask: Int) {
        // No stale acknowledgements when the scroll direction changes. Keep
        // painted[] solely for the ordinary, already-drawn prefix fallback.
        for (column in native.indices) if ((mask and (1 shl column)) == 0) {
            native[column] = null
            drawn[column] = null
        }
        publication?.setPending(this, true)
    }

    private fun available(): Float {
        val here = coordinates?.takeIf { it.isAttached } ?: return 0f
        return (guard.availableHeight(here) - inset).coerceIn(0f, here.size.height.toFloat())
    }

    private fun published(space: Float): Boolean {
        var bottom = 0
        var complete = true
        for (i in native.indices) {
            val layout = native[i] ?: return false
            val height = layout.size.height
            bottom = maxOf(bottom, height)
            if (drawn[i] !== layout || height > space + .01f) complete = false
        }
        // Same upper-edge exemption as ClearanceText. This is publication
        // only: no advance of painted ends, feedback, or the draw cursor.
        return complete || guard.whollyAboveViewport(coordinates, inset + bottom)
    }

    private fun placed(here: LayoutCoordinates) = ReplayFrameProbe.timed<Unit>(ReplayFrameProbe.Area.ROW_POSITION) {
        Snapshot.withoutReadObservation {
            if (parked) return@withoutReadObservation
            coordinates = here
            val space = available()
            placedSpace = space
            publication?.setPending(this, !published(space))
        }
    }

    // One coordinator on the outside of the row layer. Keep both callbacks:
    // onPlaced precedes first paint, global also catches ancestor-only motion.
    // Binding/reset never publishes a previous row's coordinates to another seat.
    private data class Position(val row: SpentRow) : ModifierNodeElement<PositionNode>() {
        override fun create() = PositionNode(row)
        override fun update(node: PositionNode) { node.row = row }
        override fun InspectorInfo.inspectableProperties() { name = "spentRowPosition" }
    }
    private class PositionNode(var row: SpentRow) : Modifier.Node(), LayoutAwareModifierNode,
        GlobalPositionAwareModifierNode {
        override fun onPlaced(coordinates: LayoutCoordinates) = row.placed(coordinates)
        override fun onGloballyPositioned(coordinates: LayoutCoordinates) = row.placed(coordinates)
    }

    // A spent row has one binding for its entire lifetime. The reads *inside*
    // the callbacks (including the actual coordinates) remain snapshot reads.
    // Live prose can replace its input set and still uses its mutable State.
    private val inputs = MarkdownAdmissionInputs(
        read = {
            val space = available()
            MarkdownAdmissionSample(coordinates?.size?.height, space, playback?.paused == true,
                publication == null || published(space))
        },
        admit = { space ->
            if (!parked && coordinates?.isAttached == true)
                ReplayFrameProbe.timed<Unit>(ReplayFrameProbe.Area.ROW_POSITION) { placedSpace = space }
            else null
        },
        report = { if (!parked) publication?.setPending(this, !it) },
    )

    @Composable override fun admission(): Modifier {
        DisposableEffect(this) {
            seat?.bind(this@SpentRow)
            ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.MOUNT)
            publication?.setPending(this@SpentRow, true)
            if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
                app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.spentTableRow(native.size)
            onDispose {
                ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.DISPOSE)
                publication?.setPending(this@SpentRow, false)
                seat?.unbind(this@SpentRow)
            }
        }
        val view = LocalView.current
        return remember(this, view) {
            Position(this@SpentRow).graphicsLayer().drawWithContent {
                if (parked) return@drawWithContent
                ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_ADMISSION) {
                    drawingSpace = minOf(placedSpace, available())
                    drawContent()
                    Snapshot.withoutReadObservation { publication?.setPending(this@SpentRow, !published(drawingSpace)) }
                }
            }.then(MarkdownAdmissionObserver(view, inputs))
        }
    }

    override fun bind(column: Int, result: TextLayoutResult) { native[column] = result }

    override fun paint(scope: androidx.compose.ui.graphics.drawscope.DrawScope, column: Int, input: AnnotatedString,
        offset: Int, origin: ScrollTextTiming.Origin?, originX: Float, originY: Float,
        drawContent: () -> Unit) {
        with(scope) {
            val actual = native[column] ?: return@with
            if (actual.layoutInput.text != input) return@with
            if (playback?.paused == true || playback?.control?.stopped == true ||
                actual.size.height > drawingSpace + .01f) {
                // A guard can move between placement and draw. Never reveal an
                // unpainted glyph or give a clipped cell a new draw receipt.
                val old = drawn[column] ?: painted[offset]
                if (old != null && old.canPaintPrefixOf(actual)) {
                    val limit = minOf(old.layoutInput.text.length, ink.paintedLength(offset))
                    val bottom = actual.completePaintBottom(drawingSpace, limit)
                    if (bottom > 0f) clipRect(left = originX, top = originY, right = originX + actual.size.width, bottom = originY + bottom) { drawContent() }
                }
                return@with
            }
            ScrollDrawTiming.timed(ScrollDrawTiming.Kind.COMPLETE_INK) {
                drawContent()
                ink.spentCellDraw(offset, input.length)
                if (origin != null) ScrollTextTiming.replay?.measureTap?.drawn(origin.kind, offset, input.length)
            }
            if (drawn[column] !== actual) {
                drawn[column] = actual
                painted[offset] = actual
            }
        }
    }

    @Composable fun Cell(column: Int, input: AnnotatedString, offset: Int, modifier: Modifier, style: TextStyle) {
        val origin = LocalScrollTextOrigin.current
        val epoch = LocalSelectionSignal.current?.recovery?.epoch
        val leaf = modifier.layout { measurable, constraints ->
            val child = ScrollTextTiming.timedMeasure(ScrollTextTiming.MeasurePath.CLEARANCE, input.length,
                constraints.maxWidth, offset, origin, { native[column].measureInputChange(input) }) {
                measurable.measure(constraints)
            }
            layout(child.width, child.height) { child.placeRelative(0, 0) }
        }.drawWithContent {
            paint(this, column, input, offset, origin) { drawContent() }
        }
        key(this, epoch) {
            BasicText(input, leaf.traceSelectionLeaf(input, offset, "clearance"), style,
                onTextLayout = { native[column] = it })
        }
    }
}

// Inputs shared by every fully admitted plain row of one exact table. No native
// row, selection controller, layout or draw receipt is stored in this factory.
internal class SpentRowFactory(
    private val ink: MarkdownInk, private val guard: TableViewportBounds,
    private val publication: MarkdownPaintPublication, private val playback: ReplyPlayback,
    private val painted: MutableMap<Int, TextLayoutResult>, private val inset: Int, private val columns: Int,
) {
    @Composable
    fun Render(plan: MovingTable, index: Int, mask: Int, seat: ShortRowSeat, line: MovingLine) {
        val row = remember(this, plan, index, seat) {
            SpentRow(ink, guard, publication, playback, painted, inset, columns, seat)
        }
        if (mask != -1) SideEffect { row.omitted(mask) }
        plan.Row(index, line, Modifier, row)
    }
}

@Composable
private fun rememberSpentRow(ink: MarkdownInk, row: List<List<MarkdownInline>>, columns: List<MarkdownTableColumn>,
    offsets: List<Int>, paintOffset: Int, header: Boolean): SpentRow? {
    val guard: TableViewportBounds = LocalStreamingTextClearance.current ?: return null
    val painted = LocalMarkdownPaintedText.current ?: return null
    val playback = LocalReplyPlayback.current
    if (playback?.paused == true || playback?.control?.stopped == true) return null
    val publication = LocalMarkdownPaintPublication.current
    val density = LocalDensity.current
    val seat = LocalShortRowSeat.current
    return remember(ink, guard, publication, playback, painted, row, columns, offsets, paintOffset, header, seat,
        density.density, density.fontScale, LocalLayoutDirection.current, LocalFontFamilyResolver.current) {
        SpentRow(ink, guard, publication, playback, painted, with(density) { 7.dp.roundToPx() }, row.size, seat)
    }
}

private fun headingSize(level: Int): Int = when (level) { 1 -> 24; 2 -> 22; 3 -> 20; 4 -> 18; else -> 17 }

/** Compatibility entry point also used to verify the Android span -> Compose range bridge. */
internal fun annotateMessageMarkdown(
    source: String,
    linkColor: Color,
    onOpenLink: (String) -> Unit,
): AnnotatedString = annotateMarkdownSpans(MarkdownText.render(source), linkColor, onOpenLink)

internal fun annotateMarkdownSpans(
    rendered: CharSequence,
    linkColor: Color,
    onOpenLink: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    append(rendered.toString())
    if (rendered is Spanned) rendered.getSpans(0, rendered.length, Any::class.java).forEach { span ->
        val start = rendered.getSpanStart(span)
        val end = rendered.getSpanEnd(span)
        if (start >= 0 && end > start && end <= length) when (span) {
            is StyleSpan -> addStyle(SpanStyle(
                fontWeight = if (span.style and Typeface.BOLD != 0) FontWeight.Bold else null,
                fontStyle = if (span.style and Typeface.ITALIC != 0) FontStyle.Italic else null,
            ), start, end)
            is TypefaceSpan -> if (span.family == "monospace") {
                addStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp,
                    background = linkColor.copy(alpha = 0.07f)), start, end)
            }
            is StrikethroughSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, end)
            is MarkdownText.HeadingSpan -> addStyle(SpanStyle(fontWeight = FontWeight.Bold,
                fontSize = headingSize(span.level).sp), start, end)
            is URLSpan -> if (MarkdownText.isSafeLink(span.url)) {
                // Give the measurer and BasicText the same styled input. A link's own
                // TextLinkStyles would add a span only inside BasicText before layout.
                addStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline), start, end)
                addLink(LinkAnnotation.Url(
                    span.url,
                    linkInteractionListener = { link ->
                        val url = (link as? LinkAnnotation.Url)?.url
                        if (url != null && MarkdownText.isSafeLink(url)) onOpenLink(url)
                    },
                ), start, end)
            }
        }
    }
}
