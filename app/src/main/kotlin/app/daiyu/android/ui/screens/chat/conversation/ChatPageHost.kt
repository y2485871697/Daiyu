package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.NavigationFrameWork.Phase as NavigationPhase
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxSize
import app.daiyu.android.diagnostics.BackPerformance
import app.daiyu.android.diagnostics.BackPerformanceRecorder.Event as BackEvent
import app.daiyu.android.diagnostics.synchronousTrace
import app.daiyu.android.diagnostics.ChatPresentationPhase
import app.daiyu.android.diagnostics.ChatPresentationObserver
import app.daiyu.android.diagnostics.ChatPresentationSnapshot
import app.daiyu.android.diagnostics.ChatPresentationTrace
import app.daiyu.android.diagnostics.SidebarSwitchListDrawObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.ui.navigation.LocalPageContentActive
import app.daiyu.android.ui.navigation.LocalPageInputOwned

internal val LocalChatPresentationActive = compositionLocalOf { true }
internal val LocalChatPageLanding = compositionLocalOf<ChatPageLanding?> { null }
internal val LocalChatPresentationProgress = compositionLocalOf<ChatPresentationObserver?> { null }

/** Instrumentation can delay a ready page, never grant production readiness. */
internal object ChatPageHostProbe {
    // Synchronous replay-only callbacks. No Snapshot subscription or frame requests.
    var sampleList: ((androidx.compose.foundation.lazy.LazyListState, Int, IndexedChatHistory?, List<ChatTurnUi>, Int, Int, Int, Boolean) -> Unit)? = null
    // Synchronous counters in the synthetic retained-page fixture; no content or row IDs.
    var sampleRebuild: ((String) -> Unit)? = null
    // Only the instrumented host may emulate a higher-density device's velocity cap.
    // No synthetic velocity is injected into the gesture or fling.
    var replayFlingCap: Float? = null
    var sampleAttach: ((Int, Boolean) -> Unit)? = null
    var sampleMotion: ((String, Float, Float, androidx.compose.foundation.lazy.LazyListState) -> Unit)? = null
    class Observer(
        val allowReady: (Any?) -> Boolean = { true },
        val onDraw: (Any?, Any, Any) -> Unit = { _, _, _ -> },
        val onPlaced: (Any?, IntSize) -> Unit = { _, _ -> },
        val onDisposed: (Any) -> Unit = {},
        val waitForFrame: (Any?) -> Boolean = { false },
        // Only the replay may require an extra seek, never waive a placement check.
        val repeatAlignedSeek: () -> Boolean = { false },
        // Isolated replay only: compare a proven stationary end with the repeated
        // seek on the very same full index. Never grant history or draw readiness.
        val indexedSeedOwner: () -> String? = { null },
        val onSeedDecision: ((String?, Boolean, Boolean, Int) -> Unit)? = null,
        val onSeedScroll: ((Float) -> Unit)? = null,
        val onHandoff: (Any?, Boolean) -> Unit = { _, _ -> },
        // Only a replay may test an already-applied layout at coroutine entry.
        val inspectExisting: () -> Boolean = { false },
        val afterTraversal: () -> Boolean = { false },
        val onTraversal: ((Boolean) -> Unit)? = null,
    )
    var observer: Observer? by mutableStateOf(null)
    var drawEpoch by mutableIntStateOf(0)
}

internal val LocalSidebarSwitchListDraw = compositionLocalOf<SidebarSwitchListDrawObserver?> { null }

private typealias PageContent = @Composable (Boolean, (Boolean) -> Unit) -> Unit
private class ChatPageVisit(val owner: Any?, var content: PageContent) {
    var ready by ReplayFrameProbe.tag(ReplayFrameProbe.Source.PAGE, mutableStateOf(false))
    var placed by ReplayFrameProbe.tag(ReplayFrameProbe.Source.PAGE, mutableStateOf(false))
}
// A layer can bridge a retained visit's lifecycle handoff, never authorize it.
// The first live draw after resume always re-records the native content, even
// for identical bounds. An initial (uncommitted) page must remain live too.
internal fun keepWaitingChatLayer(committed: Boolean, previouslyPresented: Boolean,
    presenting: Boolean, sameBounds: Boolean, sameIme: Boolean): Boolean =
    committed && previouslyPresented && !presenting && sameBounds && sameIme

private class PageFrame {
    var recorded = false
    var imeBottom = Int.MIN_VALUE
    var presentedLayer = false

    // RECORD and DRAW sample independently. Reuse only the immutable numbers,
    // never the decision to record the layer or report a presented draw.
    private var lastSample: ChatPresentationSnapshot? = null
    fun sample(flags: Long, width: Int, height: Int, parent: Long, epoch: Int): ChatPresentationSnapshot {
        val previous = lastSample
        if (previous != null && previous.flags == flags && previous.width == width &&
            previous.height == height && previous.parent == parent && previous.epoch == epoch) return previous
        return ChatPresentationSnapshot(flags, width = width, height = height, parent = parent, epoch = epoch)
            .also { lastSample = it }
    }
}

// A retained page is activated before its LifecycleOwner resumes. Keep that second
// notification in a separate restart scope, not in the chat body or list provider.
@Composable
private fun ReportChatPage(
    lifecycleState: State<Boolean>, flags: Long, activityVisit: Long,
    presentationTrace: ChatPresentationTrace, requested: Boolean, onPresentationProgress: ChatPresentationObserver?,
) {
    val resumed = lifecycleState.value
    SideEffect {
        val snapshot = ChatPresentationSnapshot(flags or (if (resumed) 512L else 0L),
            parent = activityVisit, epoch = presentationTrace.epoch)
        presentationTrace.record(ChatPresentationPhase.PAGE, snapshot)
        if (requested) onPresentationProgress?.invoke(ChatPresentationPhase.PAGE, snapshot)
    }
}

/** Draw the real chat on entry; when switching owners, keep the previous page until the target is ready. */
@Composable
internal fun ChatPageHost(
    owner: Any?,
    modifier: Modifier = Modifier,
    motionInsets: WindowInsets = WindowInsets.ime,
    routeVisible: Boolean = true,
    activityVisit: Long = 0,
    exposeInitialChrome: Boolean = false,
    onPresentedDraw: (() -> Unit)? = null,
    onPresentationProgress: ChatPresentationObserver? = null,
    onSidebarSwitchListDraw: SidebarSwitchListDrawObserver? = null,
    completeSidebarWindow: Boolean = false,
    coveredEditor: Long? = null,
    landing: ChatPageLanding? = null,
    content: PageContent,
) {
    val hostStart = ReplayFrameProbe.beginSample()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Only the resumed edge affects draw eligibility. A retained owner can
    // cross CREATED and STARTED in the same apply. Deliver its actual edge
    // synchronously, without waiting for a second flow collection / redraw.
    // Never infer resume from navigation or from having a layer available.
    val lifecycleState = remember(lifecycle) {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> lifecycleState.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> lifecycleState.value = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        lifecycleState.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycle.removeObserver(observer) }
    }
    ReplayFrameProbe.sink?.source(ReplayFrameProbe.Source.LIFECYCLE, lifecycleState)
    val density = LocalDensity.current
    val active = LocalPageContentActive.current
    val parentInputOwned = LocalPageInputOwned.current
    val frameHost = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(androidx.compose.ui.platform.LocalView.current.context)
    val timing = frameHost?.navigationWork
    val parentAuthorized = LocalChatPresentationActive.current
    val rootToken = remember { Any() }
    var committed by remember { mutableStateOf<ChatPageVisit?>(null) }
    val candidate = remember(owner) { ChatPageVisit(owner, content) }
    val retained = committed
    val wanted = retained?.takeIf { it.owner == owner } ?: candidate
    val currentWanted by rememberUpdatedState(wanted)
    // History and layout own the handoff; optional pixels never hold a page.
    val allowed = wanted.ready &&
        (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)
    // The ready signal already invalidated this composition. Use that pass only for
    // an unchanged sidebar visit with a complete window or confirmed index.
    // Never advance a rebound body, cold entry or inactive page on a previous layout.
    val direct = completeSidebarWindow && retained != null && retained !== wanted &&
        active && parentAuthorized && routeVisible && allowed && wanted.placed &&
        wanted.content === content && lifecycleState.value &&
        ChatPageHostProbe.observer?.waitForFrame?.invoke(owner) != true
    val front = if (direct) wanted else retained
    // Only an already committed, completely unplaced chat can keep its first
    // inactive binding. Never keep a visible, switching, or input-owning page.
    // Use the live lambda in the very composition which uncovers the root.
    val bound = if (coveredEditor != null && owner != null && !routeVisible && !active &&
        !parentInputOwned && front === wanted && wanted.ready && wanted.placed) {
        remember(wanted, coveredEditor) { content }
    } else content
    SideEffect {
        wanted.content = bound
        // Persist only after successful apply. An abandoned composition cannot evict the old visit.
        if (direct) committed = wanted
        if (front === wanted && active && parentAuthorized) {
            if (routeVisible && frameHost != null && lifecycleState.value)
                BackPerformance.safely { BackPerformance.recorder.chatHandoff(frameHost, BackEvent.CHAT_FRONT_APPLIED) }
            ChatPageHostProbe.observer?.onHandoff?.invoke(owner, direct)
        }
    }
    // A retained front is already committed. Cover/resume changes its gates,
    // not its identity; only a first mount or an actual switch needs a handoff.
    if (!direct && retained !== wanted) LaunchedEffect(wanted, allowed, wanted.placed, active) {
        if (!active || !allowed || !wanted.placed || wanted === committed) return@LaunchedEffect
        withFrameNanos { }
        if (currentWanted === wanted && wanted.ready && wanted.placed &&
            (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)) committed = wanted
    }
    // Preserve the exact content identity check above for a sidebar handoff. Only
    // the live body reads updates; rebuilding a message must not replace the
    // surrounding page layout, draw modifiers and input gates. The outgoing visit
    // always uses its own last applied content, not the new owner's state.
    val live = remember(wanted) {
        mutableStateOf(bound, androidx.compose.runtime.referentialEqualityPolicy())
    }.apply { value = bound }
    ReplayFrameProbe.sink?.let { probe ->
        probe.source(ReplayFrameProbe.Source.VISIT_CONTENT, live)
        // Compare with the last applied binding, not a read of the mutable live cell.
        if (retained === wanted) ReplayFrameProbe.point(ReplayFrameProbe.Work.VISIT_RETAINED)
        ReplayFrameProbe.point(ReplayFrameProbe.binding(retained === wanted, wanted.content === bound))
    }
    val visits = remember(front, wanted) {
        if (front != null && front !== wanted) listOf(front, wanted) else listOf(wanted)
    }
    Layout(modifier = modifier.fillMaxSize().clipToBounds(), content = {
        visits.forEach { visit -> key(visit) {
            val drawn = visit === (front ?: wanted)
            val requested = visit === wanted
            val authorized = visit === front && requested && active && parentAuthorized
            val exposeSemantics = authorized || front == null && requested && routeVisible && exposeInitialChrome
            val inputOwned = visit === front && requested && parentInputOwned
            val report = remember(visit) { { value: Boolean -> visit.ready = value } }
            val layer = rememberGraphicsLayer()
            val frame = remember { PageFrame() }
            val presentationTrace = remember(visit) { ChatPresentationTrace(System.identityHashCode(visit)) }
            DisposableEffect(lifecycle, presentationTrace) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) presentationTrace.nextEpoch()
                }
                lifecycle.addObserver(observer)
                onDispose { lifecycle.removeObserver(observer) }
            }
            // PAGE bits: drawn/requested/active/parent/input/ready/placed/committed/route/resumed.
            val presentationFlags = (if (drawn) 1L else 0L) or (if (requested) 2L else 0L) or
                (if (active) 4L else 0L) or (if (parentAuthorized) 8L else 0L) or
                (if (inputOwned) 16L else 0L) or (if (visit.ready) 32L else 0L) or
                (if (visit.placed) 64L else 0L) or
                (if (visit === front) 128L else 0L) or (if (routeVisible) 256L else 0L)
            ReportChatPage(lifecycleState, presentationFlags, activityVisit, presentationTrace, requested, onPresentationProgress)
            DisposableEffect(visit) { onDispose { ChatPageHostProbe.observer?.onDisposed?.invoke(visit) } }
            // Only the draw pass consumes this diagnostic callback. Its identity must not
            // change on lifecycle events, and a paused or covered visit must not report.
            val listDraw: SidebarSwitchListDrawObserver? = if (!authorized || !routeVisible || onSidebarSwitchListDraw == null) null
                else remember<SidebarSwitchListDrawObserver>(lifecycleState, onSidebarSwitchListDraw) {
                    SidebarSwitchListDrawObserver { describe ->
                        if (lifecycleState.value) onSidebarSwitchListDraw(describe)
                    }
                }
            CompositionLocalProvider(
                LocalChatPresentationActive provides authorized,
                LocalChatPageLanding provides (if (authorized && routeVisible && visit.ready && visit.placed) landing else null),
                LocalPageInputOwned provides inputOwned,
                LocalChatPresentationProgress provides onPresentationProgress.takeIf { requested },
                LocalSidebarSwitchListDraw provides listDraw,
            ) {
                Box(Modifier.fillMaxSize().onPlaced {
                    visit.placed = true
                    ChatPageHostProbe.observer?.onPlaced?.invoke(visit.owner, it.size)
                }.focusProperties { canFocus = inputOwned }.onPreviewKeyEvent { !authorized }
                    .then(if (exposeSemantics) Modifier else Modifier.clearAndSetSemantics {})
                    .pointerInput(authorized) {
                        if (!authorized) awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }.drawWithContent {
                        ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_WRAPPER) {
                            @Suppress("UNUSED_VARIABLE") val epoch = ChatPageHostProbe.drawEpoch
                            val resumed = lifecycleState.value
                            val drawFlags = presentationFlags or (if (resumed) 512L else 0L)
                            if (drawn) {
                                val presenting = authorized && routeVisible && resumed && size.width > 0f && size.height > 0f
                                val imeBottom = motionInsets.getBottom(density)
                                // Retain the old page, not a frozen keyboard position during its handoff.
                                val keepWaiting = requested && frame.recorded && !presenting &&
                                    keepWaitingChatLayer(visit === front, frame.presentedLayer, presenting,
                                        layer.size.width == size.width.toInt() && layer.size.height == size.height.toInt(),
                                        frame.imeBottom == imeBottom)
                                if (!frame.recorded || routeVisible && (requested && !keepWaiting ||
                                    active && parentAuthorized && frame.imeBottom != imeBottom)) {
                                    val recordWork = timing?.begin(NavigationStage.RECORD)
                                    traceReturnPage("daiyu.chat.page-record") {
                                        val detail = if (NavigationFrameWork.capture == null) null else
                                            NavigationFrameWork.layerKind(requested, presenting, frame.recorded)
                                        NavigationFrameWork.timed(NavigationPhase.CHAT_LAYER_RECORD, detail) {
                                            layer.record { this@drawWithContent.drawContent() }
                                        }
                                    }
                                    recordWork?.finish()
                                    if (presenting && frameHost != null) BackPerformance.safely {
                                        BackPerformance.recorder.chatHandoff(frameHost, BackEvent.CHAT_LAYER_RECORDED)
                                    }
                                    frame.recorded = true
                                    frame.presentedLayer = false
                                    frame.imeBottom = imeBottom
                                    presentationTrace.record(ChatPresentationPhase.RECORD,
                                        frame.sample(drawFlags or 1024L, size.width.toInt(), size.height.toInt(),
                                            activityVisit, presentationTrace.epoch))
                                }
                                if (frame.recorded) {
                                    ReplayFrameProbe.timed(ReplayFrameProbe.Area.LAYER_SUBMIT) { drawLayer(layer) }
                                    if (presenting) {
                                        frame.presentedLayer = true
                                        if (frameHost != null) BackPerformance.safely {
                                            BackPerformance.recorder.chatHandoff(frameHost, BackEvent.CHAT_AUTHORIZED_DRAW)
                                        }
                                        onPresentedDraw?.invoke()
                                    }
                                    ChatPageHostProbe.observer?.onDraw?.invoke(visit.owner, rootToken, visit)
                                }
                            }
                            presentationTrace.record(ChatPresentationPhase.DRAW,
                                frame.sample(drawFlags or (if (frame.recorded) 1024L else 0L),
                                    size.width.toInt(), size.height.toInt(), activityVisit, presentationTrace.epoch))
                        }
                    }) {
                    ChatVisitBody(visit, if (requested) live else null, authorized, report)
                }
            }
        } }
    }) { measurables, constraints ->
        require(constraints.hasBoundedWidth && constraints.hasBoundedHeight)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val measureWork = timing?.begin(NavigationStage.MEASURE)
        if (measurables.size == 1) {
            val page = traceReturnPage("daiyu.chat.page-measure") {
                measurables.single().measure(Constraints.fixed(width, height))
            }
            measureWork?.finish()
            layout(width, height) { page.placeRelative(0, 0) }
        } else {
            // During handoff visits are [front, wanted]. Measure in composition
            // order and place the front last, without retaining either visit here.
            val pages = traceReturnPage("daiyu.chat.page-measure") {
                measurables.map { it.measure(Constraints.fixed(width, height)) }
            }
            measureWork?.finish()
            layout(width, height) {
                for (it in pages.lastIndex downTo 0) pages[it].placeRelative(0, 0)
            }
        }
    }
    ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.HOST, hostStart)
}

// Keep these two bounded phase totals after compiler sampling stops, not on normal scrolls.
private inline fun <T> traceReturnPage(name: String, block: () -> T): T {
    if (ReplayFrameProbe.sink != null) return synchronousTrace(name, block = block)
    val token = try { BackPerformance.recorder.compositionToken() } catch (_: Throwable) { null }
        ?: return block()
    return synchronousTrace(name, token, block)
}

// Only used *inside* an already keyed visit. The host still compares the original
// PageContent, never this relay, to authorize a handoff. Keep the shell mounted while
// replacing the live Column content synchronously. A different editor gets a new cell.
@Composable
internal fun <S> rememberChatVisitColumn(owner: String?, generation: Long,
    content: @Composable S.() -> Unit,
): @Composable S.() -> Unit {
    val current = remember(owner, generation) {
        mutableStateOf(content, androidx.compose.runtime.referentialEqualityPolicy())
    }
    current.value = content
    val pane: @Composable S.() -> Unit = remember(current) { { current.value.invoke(this) } }
    return pane
}

@Composable
private fun ChatVisitBody(visit: ChatPageVisit, live: State<PageContent>?, authorized: Boolean,
    report: (Boolean) -> Unit,
) {
    val visitStart = ReplayFrameProbe.beginSample()
    val body = live?.value ?: visit.content
    ReplayFrameProbe.point(if (live == null) ReplayFrameProbe.Work.VISIT_FROZEN else ReplayFrameProbe.Work.VISIT_LIVE)
    val cap = ChatPageHostProbe.replayFlingCap
    if (cap == null) body(authorized, report) else {
        val platform = androidx.compose.ui.platform.LocalViewConfiguration.current
        val config = remember(platform, cap) {
            object : androidx.compose.ui.platform.ViewConfiguration by platform {
                override val maximumFlingVelocity: Float = requireNotNull(cap)
            }
        }
        CompositionLocalProvider(androidx.compose.ui.platform.LocalViewConfiguration provides config) {
            body(authorized, report)
        }
    }
    ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.VISIT, visitStart)
}
