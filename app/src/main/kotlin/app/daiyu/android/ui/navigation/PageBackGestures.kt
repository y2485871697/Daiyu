package app.daiyu.android.ui.navigation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.NavigationFrameWork.Phase as NavigationPhase
import android.os.Build
import app.daiyu.android.diagnostics.synchronousTrace
import app.daiyu.android.diagnostics.BackPerformance
import app.daiyu.android.diagnostics.BackPerformanceRecorder
import android.os.SystemClock
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import top.yukonga.miuix.kmp.nav.runtime.NavProgrammaticEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import top.yukonga.miuix.kmp.squircle.absoluteSquircleClip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun rememberPageImeVisible(insets: WindowInsets = WindowInsets.ime): Boolean {
    val density = LocalDensity.current
    val visible by remember(insets, density) { derivedStateOf { insets.getBottom(density) > 0 } }
    return visible
}

internal class PageBackGestureState(val predictiveEnabled: Boolean, val resumed: Boolean, val returnDirection: Float,
    private val scope: kotlinx.coroutines.CoroutineScope,
    val diagnosticOwner: Any,
    private val beginPreview: () -> Boolean,
    val commit: PageBackGestureState.(Float, Boolean, Float, Float, Boolean, () -> Unit) -> Unit) {
    var predictiveGeneration = 0L
    var alive = true
    var transitionBlocked = false
    var interruptEnterMotion: () -> Unit = {}
    private var previewBlockers by mutableIntStateOf(0)
    fun blockPreview() { previewBlockers++; refreshPreview() }
    fun unblockPreview() { previewBlockers-- }
    var gesturePreviewReady by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableStateOf(true))
        private set
    private var previewStarted = false
    private var predictiveMotion: VelocityTracker? = null
    val previewAllowed get() = gesturePreviewReady && previewBlockers == 0
    fun restorePreview() { gesturePreviewReady = true }
    fun refreshPreview() {
        if (!previewAllowed) {
            settleJob?.cancel()
            settleJob = null
            progress = 0f
            releaseMotion = null
            visualProgress = 0f
            gestureVisualActive = false
            swipeCommit = null
        }
    }
    var diagnosticToken: BackPerformanceRecorder.Token? = null
        private set
    fun startDiagnostic(kind: BackPerformanceRecorder.Kind) {
        diagnosticToken = BackPerformance.start(diagnosticOwner, kind)
    }
    fun releaseDiagnostic(predictive: Boolean = false) {
        val host = (diagnosticOwner as? BackPerformanceRecorder.Owner)?.host
        (host as? app.daiyu.android.diagnostics.WindowFramePerformance)?.navigationWork?.begin(NavigationStage.RELEASE)?.finish()
        BackPerformance.mark(
            if (predictive) BackPerformanceRecorder.Event.PREDICTIVE_COMPLETE else BackPerformanceRecorder.Event.RELEASE,
            diagnosticToken)
    }
    var committing = false
        private set

    var ordinaryReturn: ((() -> Unit) -> Unit)? = null

    fun commitBack(back: () -> Unit) {
        if (!alive || (toolbarPending && !toolbarDispatching) || (transitionBlocked && swipeCommit == null) || committing) return
        BackPerformance.safely {
            if (diagnosticToken == null || diagnosticToken != BackPerformance.recorder.token()) {
                startDiagnostic(BackPerformanceRecorder.Kind.BACK_PRESS)
            }
            BackPerformance.commit(diagnosticOwner)
        }
        val visual = swipeCommit
        swipeCommit = null
        if (visual == null && progress == 0f && !predictive && previewAllowed && !toolbarDispatching) {
            ordinaryReturn?.let { it(back); return }
        }
        committing = true
        val velocity = visual?.velocity ?: if (predictive) (predictiveMotion?.calculateVelocity()?.x ?: 0f) / 1000f else 0f
        try { synchronousTrace("daiyu.back.callback-commit") {
            commit(if (previewAllowed) visual?.progress ?: progress else 0f,
                visual?.predictive ?: predictive, visual?.direction ?: direction, velocity, previewAllowed, back)
        } }
        finally { scope.launch { try { withFrameNanos { } } finally { committing = false } } }
    }
    private class SwipeCommit(val progress: Float, val predictive: Boolean, val direction: Float, val velocity: Float)
    private var swipeCommit: SwipeCommit? = null
    var toolbarReturnJob: Job? = null
    var toolbarPending = false
    var toolbarDispatching = false
    var dispatching = false
        private set

    fun dispatchBack(velocity: Float = 0f, back: () -> Unit) {
        if (!alive || toolbarPending || transitionBlocked || committing || dispatching) return
        swipeCommit = SwipeCommit(progress, predictive, direction, velocity)
        dispatching = true
        try { synchronousTrace("daiyu.back.custom-up-dispatch") { back() } }
        finally { swipeCommit = null; dispatching = false }
    }
    private var owner: Any? = null
    private var settleJob: Job? = null
    // Input callbacks and the UP snapshot read this value synchronously. Publishing
    // it as a second Compose float for each move does not drive any layer.
    var progress = 0f
        private set
    /**
     * The visual value is read only from graphicsLayer/draw lambdas below. Keeping it separate
     * from the logical progress prevents every pointer move from re-entering the page content.
     */
    private var dragProgress by ReplayFrameProbe.tag(ReplayFrameProbe.Source.MOTION, mutableFloatStateOf(0f))
    private var releaseMotion by ReplayFrameProbe.tag(ReplayFrameProbe.Source.MOTION, mutableStateOf<PageBackReleaseMotion?>(null))
    var visualProgress: Float
        get() = releaseMotion?.animation?.value ?: dragProgress
        private set(value) { dragProgress = value }

    fun followRelease(motion: PageBackCompletionMotion) { releaseMotion = motion }

    fun rollBackRelease(motion: PageBackCompletionMotion) {
        if (releaseMotion !== motion) return
        val displayed = visualProgress
        releaseMotion = null
        visualProgress = displayed
        reset()
    }
    var gestureVisualActive by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableStateOf(false))
        private set
    var active by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableStateOf(false))
    var predictive by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableStateOf(false))
    var direction by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableFloatStateOf(1f))

    fun update(owner: Any, value: Float, predictive: Boolean, direction: Float = 1f) {
        val newOwner = this.owner !== owner
        if (newOwner) {
            releaseMotion = null
            previewStarted = false
            predictiveMotion = null
        }
        if (!previewStarted && value > 0f) {
            gesturePreviewReady = beginPreview()
            previewStarted = true
        }
        if (predictive) {
            val tracker = predictiveMotion ?: VelocityTracker().also { predictiveMotion = it }
            tracker.addPosition(SystemClock.uptimeMillis(), Offset(value * 1000f, 0f))
        }
        // Both input paths keep their mode and direction for the pointer session.
        // Only a takeover needs to detach the previous cancel job and publish mode.
        if (newOwner) {
            this.owner = owner
            this.predictive = predictive
            this.direction = direction
            settleJob?.cancel()
            settleJob = null
            active = true
        }
        val nextProgress = if (previewAllowed) value.coerceIn(0f, 0.999f) else 0f
        progress = nextProgress
        visualProgress = nextProgress
        gestureVisualActive = nextProgress > 0f
    }

    fun reset(owner: Any? = null, immediate: Boolean = false, releaseVelocity: Float = 0f) {
        synchronousTrace("daiyu.back.reset") {
            if (owner != null && this.owner !== owner) return
            BackPerformance.safely {
                if (diagnosticToken != null && diagnosticToken == BackPerformance.recorder.token()) {
                    BackPerformance.reset(diagnosticOwner)
                }
            }
            diagnosticToken = null
            this.owner = null
            active = false
            predictive = false
            predictiveMotion = null
            progress = 0f
            // Pointer/session cleanup relinquishes input, not the prepared departure's clock.
            if (owner != null && releaseMotion != null && alive && !immediate && previewAllowed) return
            val start = visualProgress
            releaseMotion = null
            if (immediate || !alive || start <= 0f || !previewAllowed) {
                settleJob?.cancel()
                settleJob = null
                visualProgress = 0f
                gestureVisualActive = false
                return
            }
            // Preserve the old cancel spring without making the page host observe every animation tick.
            gestureVisualActive = true
            // Revoke the previous owner's cleanup before cancellation can run it
            // inline. Subscribe to the next Compose frame inside the UP dispatch.
            val previous = settleJob
            settleJob = null
            previous?.cancel()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                settleJob = currentCoroutineContext()[Job]
                // No per-tick copy into dragProgress. A new owner detaches this clock
                // before cancelling its job, even if cancellation runs cleanup inline.
                val rebound = PageBackReleaseMotion(start)
                val settle = rebound.animation
                releaseMotion = rebound
                try {
                    settle.animateTo(0f, spring(dampingRatio = 1f, stiffness = 146f, visibilityThreshold = 0.0025f),
                        initialVelocity = releaseVelocity.coerceAtLeast(0f))
                } finally {
                    if (settleJob === kotlinx.coroutines.currentCoroutineContext()[Job]) {
                        settleJob = null
                        if (releaseMotion === rebound) {
                            releaseMotion = null
                            visualProgress = 0f
                            gestureVisualActive = false
                        }
                    }
                }
            }
        }
    }
}

private class PageBackCallbackSession {
    var gesture: Pair<PageBackGestureState, Any>? = null
    var started = false
    var rejected = false

    fun clear() {
        gesture?.let { (state, owner) -> state.reset(owner) }
        gesture = null
        started = false
        rejected = false
    }

    fun invalidate() {
        val rejectCompletion = started || rejected
        clear()
        rejected = rejectCompletion
    }
}

// Effective forward motion, not per-frame progress. Optional page work can wait for it to end.
internal val LocalPageEntering = compositionLocalOf { false }
internal val LocalPageBackPreviewFrame = compositionLocalOf<PageBackPreviewLayers.Frame?> { null }

/** Records only the page body when a surrounding overlay is not part of its back target. */
@Composable
internal fun Modifier.pageBackPreviewSource(): Modifier {
    val frame = LocalPageBackPreviewFrame.current ?: return this
    return drawWithContent {
        if (frame.frozen) drawContent()
        else {
            ReplayFrameProbe.timed(ReplayFrameProbe.Area.PREVIEW_RECORD) { frame.layer.record { this@drawWithContent.drawContent() } }
            drawLayer(frame.layer)
            frame.recorded(IntSize(size.width.toInt(), size.height.toInt()))
        }
    }.background(MiuixTheme.colorScheme.background)
}

internal val LocalPageBackGesture = compositionLocalOf<PageBackGestureState?> { null }
internal val LocalPageBackToolbarReturn = compositionLocalOf<((() -> Unit) -> Unit)?> { null }

/** Keeps nested page handlers in the dispatcher's existing last-enabled-first order. */
@Composable
internal fun PageBackHandler(enabled: Boolean = true, previewEnabled: Boolean = true, onBack: () -> Unit) {
    if (!LocalPageContentActive.current) return
    val state = LocalPageBackGesture.current
    if (state == null) {
        BackHandler(enabled, onBack)
        return
    }
    // Ordinary handlers never change the preview gate when a route mounts or leaves.
    if (enabled && !previewEnabled) DisposableEffect(state) {
        state.blockPreview()
        onDispose { state.unblockPreview() }
    }
    val dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentState by rememberUpdatedState(state)
    val currentBack by rememberUpdatedState(onBack)
    val currentEnabled by rememberUpdatedState(enabled && state.resumed)
    val currentPreview by rememberUpdatedState(previewEnabled)
    val session = remember(dispatcher) { PageBackCallbackSession() }
    val callback = remember(dispatcher) {
        object : OnBackPressedCallback(false) {

            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                handleOnBackCancelled()
                session.started = true
                val activeState = currentState
                if (!activeState.predictiveEnabled) return
                activeState.predictiveGeneration++
                if (!activeState.alive || !currentEnabled || activeState.toolbarPending || activeState.transitionBlocked || activeState.committing) {
                    session.rejected = true
                    return
                }
                activeState.interruptEnterMotion()
                val owner = Any()
                session.gesture = activeState to owner
                activeState.startDiagnostic(BackPerformanceRecorder.Kind.PREDICTIVE)
                activeState.update(owner, 0f, predictive = true,
                    direction = activeState.returnDirection)
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                val (activeState, owner) = session.gesture ?: return
                if (activeState !== currentState || !activeState.alive || !currentEnabled ||
                    activeState.toolbarPending || activeState.transitionBlocked || activeState.committing) {
                    activeState.reset(owner)
                    session.gesture = null
                    session.rejected = true
                    return
                }
                activeState.update(owner, if (currentPreview) backEvent.progress else 0f, predictive = true,
                    direction = activeState.returnDirection)
            }

            override fun handleOnBackCancelled() {
                session.clear()
            }

            override fun handleOnBackPressed() {
                val activeState = currentState
                try {
                    if (!session.rejected && activeState.alive && currentEnabled) {
                        if (activeState.predictive) activeState.releaseDiagnostic(predictive = true)
                        activeState.commitBack { currentBack() }
                    }
                } finally {
                    handleOnBackCancelled()
                }
            }
        }
    }
    SideEffect {
        if (callback.isEnabled != currentEnabled) callback.isEnabled = currentEnabled
        if (!callback.isEnabled) session.invalidate()
    }
    DisposableEffect(state, callback) {
        onDispose { session.invalidate() }
    }
    DisposableEffect(dispatcher, lifecycleOwner, callback) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) session.invalidate()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        dispatcher.addCallback(lifecycleOwner, callback)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            callback.handleOnBackCancelled()
            callback.remove()
        }
    }
}

// Preserve all five color keys without boxing each Color into a list on host recomposition.
private data class PreviewThemeKey(
    val background: Color, val primary: Color, val onBackground: Color, val surface: Color, val onSurface: Color,
)

@Composable
internal fun PageBackGestureHost(
    routeKey: Any,
    canNavigateBack: Boolean,
    swipeDismissEnabled: Boolean,
    predictiveBackEnabled: Boolean,
    dispatchBack: () -> Unit,
    modifier: Modifier = Modifier,
    backTargetKey: Any? = null,
    previewScopeKey: Any? = null,
    contentKey: Any = routeKey,
    captureFromContent: Boolean = false,
    animateBackEnabled: Boolean = true,
    retainedRootKey: Any? = null,
    retainedRootVisible: Boolean = contentKey == retainedRootKey,
    retainedRootActive: Boolean = retainedRootVisible,
    retainedRootScopeKey: Any? = null,
    retainedRootIdentityKey: Any? = previewScopeKey,
    retainedRootContent: (@Composable (Boolean) -> Unit)? = null,
    retainedParentKey: Any? = null,
    retainedParentContent: (@Composable () -> Unit)? = null,
    idleRequestKey: Any? = null,
    onTransitionIdle: () -> Unit = {},
    previewCapture: suspend (PageBackPreviewLayers.Frame) -> ImageBitmap = { it.layer.toImageBitmap() },
    // Only the isolated fixture can opt back into the unaligned comparison.
    // Neither offset is observed in composition.
    liveReturnProbe: ((Float, Float) -> Float)? = null,
    enterPreviewProbe: ((Float) -> Float)? = null,
    content: @Composable () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val background = MiuixTheme.colorScheme.background
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val view = LocalView.current
    val context = LocalContext.current
    val windowInsets = view.rootWindowInsets
    val cornerRadius = remember(context, windowInsets, density) {
        val radius = if (Build.VERSION.SDK_INT >= 31) windowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.takeIf { it > 0 } else null
        val resource = context.resources.getIdentifier("rounded_corner_radius_bottom", "dimen", "android")
        with(density) { (radius ?: if (resource > 0) context.resources.getDimensionPixelSize(resource) else 0).toDp() }
    }
    val graphics = LocalGraphicsContext.current
    val configuration = LocalConfiguration.current
    val colors = MiuixTheme.colorScheme
    val themeKey = PreviewThemeKey(background, colors.primary, colors.onBackground, colors.surface, colors.onSurface)
    val scope = rememberCoroutineScope()
    val previousPreviewContext = remember { arrayOfNulls<List<Any?>>(1) }
    // System-bar visibility is not frame identity; measured viewport checks guard the historical pixels.
    val layers = remember(graphics, themeKey, configuration, density, layoutDirection, previewScopeKey) {
        // Keep bit 8 reserved for the removed raw-insets key so existing diagnostic bits stay stable.
        val inputs = listOf(graphics, themeKey, android.content.res.Configuration(configuration),
            Unit, density, layoutDirection, previewScopeKey)
        val changed = previousPreviewContext[0]?.let { previous ->
            inputs.indices.fold(0) { mask, index ->
                if (previous[index] != inputs[index]) mask or (1 shl index) else mask
            }
        } ?: 0
        previousPreviewContext[0] = inputs
        PageBackPreviewLayers(graphics, scope, contextChangeReason = changed, snapshot = previewCapture)
    }
    DisposableEffect(layers) { onDispose { layers.close() } }
    var pauseEpoch by remember(layers) { mutableStateOf(0L) }
    DisposableEffect(layers, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                layers.setActive(false)
                pauseEpoch++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val stack = remember(routeKey) { PageBackStackRegistry() }
    val stackPath = remember(stack) { PageBackStackPath(stack) }
    stack.freezeCurrent = { path -> layers.freezeCurrent(if (path.isEmpty()) routeKey else PageBackRouteKey(routeKey, path)) }
    // Resolve both keys from the same registration pass. Deferred callbacks still
    // query the live stack after nested entries have published their changes.
    val entry = stack.current
    val visualRouteKey = stack.routeKey(routeKey, entry)
    val visualBackTargetKey = stack.targetKey(routeKey, backTargetKey, entry)
    // Stable across route-keyed state replacements; no route value enters the incident.
    val diagnosticFrameHost = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(context)
    val diagnosticOwner = remember(diagnosticFrameHost) { diagnosticFrameHost?.backOwner() ?: Any() }
    val diagnosticRoute = remember { arrayOf<Any>(visualRouteKey) }
    SideEffect {
        if (diagnosticRoute[0] != visualRouteKey) {
            BackPerformance.safely { BackPerformance.recorder.route(diagnosticOwner) }
            diagnosticFrameHost?.navigationWork?.begin(NavigationStage.APPLIED)?.finish()
            diagnosticRoute[0] = visualRouteKey
        }
    }
    DisposableEffect(diagnosticOwner) {
        onDispose { BackPerformance.safely {
            BackPerformance.recorder.end(diagnosticOwner, BackPerformanceRecorder.End.OWNER_REMOVED)
        } }
    }
    app.daiyu.android.diagnostics.ObservePageFrames(visualRouteKey)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val departure = remember(layers, visualRouteKey) {
        val transitionWork = diagnosticFrameHost?.navigationWork?.begin(NavigationStage.TRANSITION)
        NavigationFrameWork.timed(NavigationPhase.TRANSITION_SETUP) {
            layers.transition(visualRouteKey, visualBackTargetKey, animateEnter = animateBackEnabled && resumed, size = viewport, contentKey = contentKey)
        }.also { transitionWork?.finish() }
    }
    val frame = remember(layers, visualRouteKey) {
        layers.frame(visualRouteKey, sourceKey = if (visualRouteKey == routeKey) contentKey else visualRouteKey, contentKey = contentKey)
    }
    val overlayRoot = if (retainedRootContent != null && retainedRootVisible && retainedRootActive &&
        retainedRootKey != null && contentKey == retainedRootKey && visualRouteKey == routeKey &&
        routeKey != retainedRootKey && !captureFromContent && animateBackEnabled) {
        layers.rootBehindOverlay(retainedRootKey)
    } else null
    val target = layers.find(visualBackTargetKey, viewport)
    val departurePauseEpoch = remember(departure) { pauseEpoch }
    val departureInterrupted = departurePauseEpoch != pauseEpoch
    var departing by remember(departure) { mutableStateOf(departure != null) }
    val exit = remember(departure) {
        departure?.motion?.animation ?: Animatable(if (departure?.forward == false) departure.progress else 0f)
    }
    DisposableEffect(departure) { onDispose { departure?.motion?.cancel() } }
    LaunchedEffect(departure, departure?.forwardSkipped, resumed, pauseEpoch) {
        if (!resumed || departureInterrupted) {
            departure?.motion?.cancel()
            departing = false
            return@LaunchedEffect
        }
        if (departure != null) {
            if (departure.motion != null) {
                // Adopt the already-started gesture clock; never initialize another route clock.
                BackPerformance.mark(BackPerformanceRecorder.Event.MOTION_ADOPTED, departure.motion.diagnosticToken)
                departure.motion.awaitCompletion()
                BackPerformance.mark(BackPerformanceRecorder.Event.MOTION_WAIT_END, departure.motion.diagnosticToken)
            } else if (!departure.forwardSkipped) {
                if (departure.progress == 0f) exit.animateTo(1f, tween(durationMillis = 500, easing = NavProgrammaticEasing))
                else exit.animateTo(1f, spring(dampingRatio = 1f, stiffness = 146f, visibilityThreshold = 0.0025f),
                    initialVelocity = pageBackInitialVelocity(departure.progress, departure.velocity))
            }
            departing = false
        }
    }
    SideEffect {
        // Resolve ancestors after nested entries publish, and only for actual cleanup.
        val pop = departure?.takeIf { !departing && it.needsPopCleanup }
        if (pop == null && !layers.needsTrim) return@SideEffect
        val ancestors = stack.ancestorKeys(routeKey, backTargetKey)
        if (pop != null) layers.finishPop(pop, frame, target, ancestors)
        if (layers.needsTrim) layers.trim(frame, target, departure.takeIf { departing }, ancestors)
    }
    val currentTarget by rememberUpdatedState(target)
    val state = remember(visualRouteKey, swipeDismissEnabled, predictiveBackEnabled, resumed, layers, visualBackTargetKey) {
        PageBackGestureState(predictiveBackEnabled && Build.VERSION.SDK_INT >= 34, resumed, if (layoutDirection == LayoutDirection.Ltr) 1f else -1f, scope, diagnosticOwner,
            beginPreview = {
                val currentViewport = viewport
                val destination = layers.find(visualBackTargetKey, currentViewport)
                layers.beginGesture(frame, destination,
                    if (destination == null) layers.missingTargetReason(visualBackTargetKey, currentViewport) else 0)
            }) { value, predictive, direction, velocity, previewAllowed, back ->
            if (!previewAllowed) frame.animateReturn = false
            if (!previewAllowed) {
                BackPerformance.mark(BackPerformanceRecorder.Event.COMMIT_PREVIEW_BLOCKED, diagnosticToken,
                    if (gesturePreviewReady) 1 else 2) // blocker vs. failed preview
            } else if (value > 0f && currentTarget == null) {
                BackPerformance.mark(BackPerformanceRecorder.Event.COMMIT_TARGET_LOST, diagnosticToken,
                    layers.missingTargetReason(visualBackTargetKey, viewport))
            }
            val request = if (value > 0f && currentTarget != null && visualBackTargetKey != null) {
                layers.prepare(frame, visualBackTargetKey, value, predictive, direction, velocity)
            } else null
            request?.motion?.let { followRelease(it) }
            try { synchronousTrace("daiyu.back.business-handler") { back() } } finally {
                if (request != null) {
                    val token = request.motion?.diagnosticToken
                    BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_SCHEDULED, token)
                    scope.launch {
                        var checked = false
                        try {
                            withFrameNanos { }
                            checked = true
                            BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_CHECK, token)
                            // A veto or an asynchronous save must not be treated as a completed pop.
                            if (stack.routeKey(routeKey) == visualRouteKey) {
                                layers.abandon(request)
                                request.motion?.let { rollBackRelease(it) }
                            }
                            else BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_ROUTE_CHANGED, token)
                        } finally {
                            if (!checked) BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_CHECK_CANCELLED, token)
                        }
                    }
                }
            }
        }
    }
    DisposableEffect(state, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                state.toolbarReturnJob?.cancel()
                state.predictiveGeneration++
                state.reset(immediate = true)
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            state.alive = false
            state.toolbarReturnJob?.cancel()
            state.reset()
        }
    }
    SideEffect {
        layers.setActive(resumed)
        frame.contentKey = contentKey
        frame.sourceKey = if (visualRouteKey == routeKey) contentKey else visualRouteKey
        frame.backTargetKey = visualBackTargetKey
        frame.returnDirection = state.returnDirection
        frame.animateReturn = animateBackEnabled && resumed && state.previewAllowed
        overlayRoot?.animateReturn = frame.animateReturn
        if (departure?.forward == true && !state.previewAllowed) departure.forwardSkipped = true
    }
    val toolbarBack: (() -> Unit) -> Unit = { back ->
        if (state.alive && state.resumed && !state.transitionBlocked && !state.active &&
            !state.committing && !state.dispatching && state.toolbarReturnJob?.isActive != true) {
            if (!animateBackEnabled || !state.previewAllowed || visualBackTargetKey == null) back()
            else {
                state.toolbarPending = true
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val request = layers.prepareToolbarReturn(frame, visualBackTargetKey)
                    try {
                        // Capture the visible child before its business callback disposes it.
                        layers.awaitToolbarReturn(request)
                        if (state.alive && state.resumed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            layers.ownsToolbarReturn(request)) {
                            state.toolbarDispatching = true
                            try { back() } finally { state.toolbarDispatching = false }
                            // Give both root and nested route publication a frame to consume the ticket.
                            repeat(2) { withFrameNanos { }; yield() }
                        }
                    } finally {
                        state.toolbarPending = false
                        if (!currentCoroutineContext().isActive || !state.alive ||
                            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || stack.routeKey(routeKey) == visualRouteKey) {
                            layers.abandon(request)
                            layers.resume(frame)
                        }
                    }
                }
                state.toolbarReturnJob = job
                job.start()
            }
        }
    }
    state.ordinaryReturn = toolbarBack
    val imeVisible = rememberPageImeVisible()
    val currentBack by rememberUpdatedState(dispatchBack)
    val activeDeparture = departing && !departureInterrupted && departure?.returnSkipped != true && !(departure?.forward == true &&
        (!state.previewAllowed || departure.forwardSkipped))
    // Missing pixels suppress only the overlay, not the still-running return clock.
    val returnMotionActive = resumed && !departureInterrupted && departing && departure?.forward == false
    val transitionRunning = activeDeparture || returnMotionActive
    // Do not read visualProgress here. It is intentionally consumed only by layer/draw lambdas so
    // pointer updates invalidate the motion layer rather than the whole page composition.
    // The entering surface is live and hit-tested at its animated position; only return overlays own input.
    state.transitionBlocked = (activeDeparture && departure?.forward != true) ||
        (state.previewAllowed && !state.active && state.gestureVisualActive)
    SideEffect {
        if (retainedRootKey == "chat") {
            app.daiyu.android.diagnostics.ChatGeometryTrace.replayNavReady?.let { report ->
                val ready = canNavigateBack && swipeDismissEnabled && resumed && !imeVisible &&
                    !transitionRunning && !state.active && !state.gestureVisualActive && !state.committing &&
                    !state.dispatching && !state.toolbarPending
                report(when {
                    !ready -> 0
                    visualRouteKey == "settings" -> 1
                    visualRouteKey == "appearance" -> 2
                    routeKey == "appearance" && (visualRouteKey as? PageBackRouteKey)?.path?.lastOrNull() == "icon-studio" -> 3
                    visualRouteKey == "providers" -> 4
                    visualRouteKey == "compression-settings" -> 5
                    else -> 0
                })
            }
            app.daiyu.android.diagnostics.ChatGeometryTrace.replaySettingsReady?.invoke(
                routeKey == "settings" && canNavigateBack && swipeDismissEnabled && resumed && !imeVisible &&
                    !transitionRunning && !state.active && !state.gestureVisualActive && !state.committing &&
                    !state.dispatching && !state.toolbarPending)
        }
        if (!state.active && !transitionRunning && !state.gestureVisualActive) {
            layers.resume(frame)
            state.restorePreview()
        }
    }
    state.interruptEnterMotion = {
        if (departure?.forward == true) {
            departure.forwardSkipped = true
            departing = false
        }
    }
    val diagnosticSettling = state.transitionBlocked
    app.daiyu.android.diagnostics.ObserveDiagnosticInteraction("navigation") {
        when {
            state.active && state.predictive -> "predictive"
            state.active -> "drag"
            activeDeparture && departure?.forward == true -> "forward"
            activeDeparture -> "return"
            diagnosticSettling -> "settle"
            else -> "idle"
        }
    }

    val currentTransitionIdle by rememberUpdatedState(onTransitionIdle)
    LaunchedEffect(layers, visualRouteKey, resumed, transitionRunning, state.active, state.gestureVisualActive, idleRequestKey) {
        if (resumed && !transitionRunning && !state.active && !state.gestureVisualActive) currentTransitionIdle()
    }

    val showDeparture = resumed && !departureInterrupted && departure != null && departing && departure.frame.canDrawPreview && !departure.returnSkipped && !departure.forwardSkipped && state.previewAllowed
    // Over an opaque, uniform host, tinting the live page towards that same background
    // gives group opacity without rendering the whole live subtree into an offscreen buffer.
    val tintLiveReturn = showDeparture && departure?.forward == false && background.alpha == 1f &&
        retainedRootContent != null && retainedRootVisible && !(target != null && state.gestureVisualActive)
    val entering by rememberUpdatedState(activeDeparture && departure?.forward == true)
    val returning by rememberUpdatedState(showDeparture && departure?.forward == false)
    val claimSwipe by rememberUpdatedState {
        departure?.motion?.cancel()
        departing = false
        state.transitionBlocked = false
    }
    CompositionLocalProvider(LocalPageBackGesture provides state, LocalPageBackToolbarReturn provides toolbarBack, LocalPageBackStackPath provides stackPath,
        LocalPageBackPreviewFrame provides frame.takeIf { captureFromContent },
        LocalPageEntering provides (activeDeparture && departure?.forward == true)) {
        Box(modifier.fillMaxSize().testTag("page-back-host").clipToBounds().background(background).onSizeChanged { viewport = it }.then(
            if (canNavigateBack && swipeDismissEnabled && resumed && !imeVisible) Modifier.pointerInput(state, layoutDirection) {
                val direction = if (layoutDirection == LayoutDirection.Ltr) 1f else -1f
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val gestureWidth = size.width
                    val threshold = gestureWidth * 0.5f + viewConfiguration.touchSlop
                    if (state.active || entering || state.committing || state.dispatching || state.toolbarPending) return@awaitEachGesture
                    val interruptingReturn = returning
                    val owner = Any()
                    val predictiveGeneration = state.predictiveGeneration
                    val velocity = VelocityTracker().also { it.addPointerInputChange(down) }
                    var claimed = false
                    var consumedMovement = false
                    var cancelVelocity = 0f
                    try {
                        while (true) {
                            // The return overlay blocks children; observe ahead of it until the next swipe claims.
                            val event = awaitPointerEvent(if (claimed || interruptingReturn) PointerEventPass.Initial else PointerEventPass.Final)
                            if (event.changes.size != 1 || !state.alive || state.toolbarPending || state.predictiveGeneration != predictiveGeneration || (state.active && state.predictive)) break
                            val change = event.changes.single()
                            if (change.id != down.id) break
                            velocity.addPointerInputChange(change)
                            val dx = (change.position.x - down.position.x) * direction
                            val dy = abs(change.position.y - down.position.y)
                            if (!change.pressed) {
                                if (claimed && change.changedToUp()) {
                                    state.releaseDiagnostic()
                                    change.consume()
                                    val screensPerSecond = velocity.calculateVelocity().x * direction / gestureWidth
                                    val commit = when {
                                        screensPerSecond >= 1f -> true
                                        screensPerSecond <= -1f -> false
                                        else -> dx >= threshold
                                    }
                                    app.daiyu.android.diagnostics.ChatGeometryTrace.replayRelease?.invoke(
                                        dx / gestureWidth, screensPerSecond, commit)
                                    if (!commit) cancelVelocity = screensPerSecond
                                    if (commit && state.alive) state.dispatchBack(screensPerSecond) { currentBack() }
                                }
                                break
                            }
                            if (!claimed) {
                                if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                                if (change.position == change.previousPosition) continue
                                // A clickable may consume one move while cancelling its press, not a drag.
                                if (change.isConsumed) {
                                    if (consumedMovement) break
                                    consumedMovement = true
                                    continue
                                }
                                consumedMovement = false
                                if (dx < -viewConfiguration.touchSlop ||
                                    (dy > viewConfiguration.touchSlop && dx <= dy * 1.5f)) break
                                if (dx <= viewConfiguration.touchSlop || dx <= dy * 1.5f) continue
                                claimed = true
                                state.startDiagnostic(BackPerformanceRecorder.Kind.CUSTOM_SWIPE)
                                claimSwipe()
                            }
                            val distance = (dx - viewConfiguration.touchSlop).coerceAtLeast(0f)
                            state.update(owner, distance / gestureWidth, predictive = false, direction = direction)
                            change.consume()
                        }
                    } finally {
                        if (claimed) state.reset(owner, releaseVelocity = cancelVelocity)
                    }
                }
            } else Modifier,
        )) {
            if (target != null && state.previewAllowed && state.gestureVisualActive) {
                Box(Modifier.fillMaxSize().graphicsLayer {
                    val value = state.visualProgress
                    translationX = -state.direction * size.width * 0.25f * (1f - value)
                    alpha = 1f - 0.1f * (1f - value)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }.drawBehind {
                    drawPreview(target)
                }.testTag("page-back-target"))
                Box(Modifier.fillMaxSize().graphicsLayer {
                    alpha = 0.5f * (1f - state.visualProgress)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }.background(Color.Black).testTag("page-back-scrim"))
            }
            if (departure != null && showDeparture && departure.forward) {
                Box(Modifier.fillMaxSize().graphicsLayer {
                    val offset = -departure.direction * size.width * 0.25f * exit.value
                    translationX = enterPreviewProbe?.invoke(offset) ?: offset
                    alpha = 1f - 0.1f * exit.value
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }.drawBehind {
                    drawPreview(departure.frame, NavigationPhase.ENTRY_PREVIEW_DRAW)
                }.testTag("page-enter-previous"))
                Box(Modifier.fillMaxSize().graphicsLayer {
                    alpha = 0.5f * exit.value
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }.background(Color.Black).testTag("page-enter-scrim"))
            }
            key(if (retainedRootContent == null) contentKey else RetainedRootSurface) {
                Box(Modifier.fillMaxSize().graphicsLayer {
                    if (departure != null && showDeparture && departure.forward) {
                        translationX = kotlin.math.round(departure.direction * size.width * (1f - exit.value))
                    } else if (departure != null && showDeparture) {
                        val value = exit.value
                        val offset = -departure.direction * size.width * 0.25f * (1f - value)
                        // Subpixel translation of the *live* retained tree can compile new
                        // shader variants on the release frame. Align the raster only,
                        // never a gesture, an outgoing image or a frozen destination.
                        translationX = if (tintLiveReturn) {
                            val pixels = liveReturnPixels(offset)
                            liveReturnProbe?.invoke(offset, pixels) ?: pixels
                        } else offset
                        if (!tintLiveReturn) alpha = 1f - 0.1f * (1f - value)
                        // A single frozen bitmap needs no fullscreen offscreen alpha pass.
                        if (departure.targetImage != null && !(retainedRootContent != null && retainedRootVisible))
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                    } else {
                        val visibleProgress = if (target != null && state.previewAllowed) state.visualProgress else 0f
                        translationX = kotlin.math.round(state.direction * size.width * visibleProgress)
                    }
                }.then(if ((target != null && state.previewAllowed && state.gestureVisualActive) ||
                    (showDeparture && departure?.forward == true)) {
                    if ((if (departure?.forward == true) departure.direction else state.direction) > 0f) Modifier.absoluteSquircleClip(topLeft = cornerRadius, topRight = 0.dp, bottomRight = 0.dp, bottomLeft = cornerRadius)
                    else Modifier.absoluteSquircleClip(topLeft = 0.dp, topRight = cornerRadius, bottomRight = cornerRadius, bottomLeft = 0.dp)
                } else Modifier).testTag("page-back-surface").drawWithContent {
                    if (departure?.forward == true && departing && !showDeparture) {
                        departure.forwardSkipped = true
                    }
                    if (departure?.forward == false && departing && !showDeparture) {
                        // Once the destination is drawn live, never reintroduce a late outgoing bitmap.
                        if (!departure.returnSkipped && departure.motion != null) {
                            // First live draw suppresses a late overlay. Record the gate, not the pixels.
                            val reason = when {
                                !resumed || departureInterrupted -> 1
                                !state.previewAllowed -> 2
                                !departure.frame.canDrawPreview -> 3
                                else -> 4
                            }
                            BackPerformance.mark(BackPerformanceRecorder.Event.RETURN_SKIPPED,
                                departure.motion.diagnosticToken, reason)
                        }
                        departure.returnSkipped = true
                    }
                    val surfaceWork = diagnosticFrameHost?.navigationWork?.begin(NavigationStage.SURFACE)
                    val pendingReturn = layers.pendingReturnImage(frame)
                    val held = when {
                        departure != null && showDeparture && !departure.forward ->
                            if (retainedRootContent != null && retainedRootVisible) null else departure.targetImage
                        pendingReturn != null -> pendingReturn
                        state.previewAllowed && (state.active || state.gestureVisualActive) -> frame.imageForGesture
                        frame.holdingForChild && frame.childChangeCaptured == true && state.previewAllowed -> frame.image
                        else -> null
                    }
                    // On an asynchronous renderer the unchanged parent may draw again
                    // before its final image arrives. Do not reveal live content or veto
                    // entry just for that draw. Once the registry has actually changed,
                    // never replay a layer whose descendants may have been replaced.
                    val pendingLayer = if (held == null && frame.holdingForChild && resumed && !showDeparture &&
                        !state.active && !state.gestureVisualActive && state.previewAllowed &&
                        stack.routeKey(routeKey) == visualRouteKey) {
                        layers.pendingChildLayer(frame, IntSize(size.width.toInt(), size.height.toInt()))
                    } else null
                    when {
                        held != null -> drawImage(held)
                        pendingLayer != null -> drawLayer(pendingLayer)
                        else -> {
                            if (frame.holdingForChild) frame.childChangeCaptured = false
                            drawContent()
                        }
                    }
                    surfaceWork?.finish(if (held == null && pendingLayer == null) 0 else 1)
                }.drawWithContent {
                    if (captureFromContent || frame.frozen) drawContent()
                    else {
                        ReplayFrameProbe.timed(ReplayFrameProbe.Area.PREVIEW_RECORD) { frame.layer.record { this@drawWithContent.drawContent() } }
                        drawLayer(frame.layer)
                        frame.recorded(IntSize(size.width.toInt(), size.height.toInt()))
                    }
                }.background(background)) {
                    if (retainedRootContent != null) key(retainedRootIdentityKey, retainedRootScopeKey) {
                        val rootActive = retainedRootActive && resumed
                        RetainedRootPage(retainedRootVisible, rootActive, retainedRootActive,
                            state.takeIf { rootActive }, stackPath.takeIf { rootActive },
                            preview = overlayRoot ?: frame.takeIf { retainedRootVisible && captureFromContent },
                            retainedRootContent = retainedRootContent)
                    }
                    // Only a visited direct parent survives. Keep it outside the replaceable
                    // child key, and release it as soon as we leave this branch.
                    if (retainedParentContent != null && retainedParentKey != null &&
                        (contentKey == retainedParentKey || backTargetKey == retainedParentKey)) key(retainedParentKey) {
                        val visible = contentKey == retainedParentKey
                        PageRetainedContent(visible, active = visible) { retainedParentContent() }
                    }
                    // Sibling disposal markers only: not the whole apply or detach cost.
                    DisposableEffect(contentKey, diagnosticFrameHost) {
                        onDispose { diagnosticFrameHost?.navigationWork?.begin(NavigationStage.FORGET_BEFORE)?.finish() }
                    }
                    val targetWork = diagnosticFrameHost?.navigationWork?.begin(NavigationStage.TARGET)
                    key(contentKey) { content() }
                    targetWork?.finish()
                    DisposableEffect(contentKey, diagnosticFrameHost) {
                        onDispose { diagnosticFrameHost?.navigationWork?.begin(NavigationStage.FORGET_AFTER)?.finish() }
                    }
                }
            }
            if (tintLiveReturn) Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = 0.1f * (1f - exit.value)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }.background(background))
            if (departure != null && showDeparture && !departure.forward) Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = 0.5f * (1f - exit.value)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }.background(Color.Black).testTag("page-back-departure-scrim"))
            if (departure != null && showDeparture && !departure.forward) Box(Modifier.fillMaxSize().graphicsLayer {
                val value = exit.value
                translationX = kotlin.math.round(departure.direction * size.width * value)
                departure.recordIntermediateLayer(value)
            }.then(if (departure.direction > 0f) Modifier.absoluteSquircleClip(topLeft = cornerRadius, topRight = 0.dp, bottomRight = 0.dp, bottomLeft = cornerRadius)
                else Modifier.absoluteSquircleClip(topLeft = 0.dp, topRight = cornerRadius, bottomRight = cornerRadius, bottomLeft = 0.dp)).drawBehind {
                if (drawPreview(departure.frame, NavigationPhase.RETURN_PREVIEW_DRAW)) departure.recordReturnDraw()
            }.testTag("page-back-departure").pointerInput(departure) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            })
        }
    }
}

private fun DrawScope.drawPreview(frame: PageBackPreviewLayers.Frame, phase: NavigationPhase? = null): Boolean {
    val image = frame.image ?: return false
    if (phase == null) drawImage(image)
    else NavigationFrameWork.timed(phase) { drawImage(image) }
    return true
}

private object RetainedRootSurface

// Keep destination, transition and layer state out of the retained page's restart scope.
@Composable
private fun RetainedRootPage(
    retainedRootVisible: Boolean,
    rootActive: Boolean,
    retainedRootActive: Boolean,
    gesture: PageBackGestureState?,
    path: PageBackStackPath?,
    preview: PageBackPreviewLayers.Frame?,
    retainedRootContent: @Composable (Boolean) -> Unit,
) {
    CompositionLocalProvider(
        LocalPageBackGesture provides gesture,
        LocalPageBackStackPath provides path,
        LocalPageBackPreviewFrame provides preview,
    ) {
        PageRetainedContent(retainedRootVisible, rootActive, inputOwned = retainedRootActive) { active ->
            // Entry marker only; Compose tracing owns the composition duration.
            synchronousTrace("daiyu.chat.retained-compose-entry") {}
            retainedRootContent(active)
        }
    }
}
