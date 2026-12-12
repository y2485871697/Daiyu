package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxSize
import app.daiyu.android.diagnostics.ChatPresentationPhase
import app.daiyu.android.diagnostics.ChatPresentationObserver
import app.daiyu.android.diagnostics.ChatPresentationSnapshot
import app.daiyu.android.diagnostics.ChatPresentationTrace
import app.daiyu.android.diagnostics.SidebarSwitchListDrawObserver
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
internal val LocalChatPresentationProgress = compositionLocalOf<ChatPresentationObserver?> { null }

/** Instrumentation can delay a ready page, never grant production readiness. */
internal object ChatPageHostProbe {
    class Observer(
        val allowReady: (Any?) -> Boolean = { true },
        val onDraw: (Any?, Any, Any) -> Unit = { _, _, _ -> },
        val onPlaced: (Any?, IntSize) -> Unit = { _, _ -> },
        val onDisposed: (Any) -> Unit = {},
    )
    var observer: Observer? by mutableStateOf(null)
    var drawEpoch by mutableIntStateOf(0)
}

internal val LocalSidebarSwitchListDraw = compositionLocalOf<SidebarSwitchListDrawObserver?> { null }

private typealias PageContent = @Composable (Boolean, (Boolean) -> Unit) -> Unit
private class ChatPageVisit(val owner: Any?, var content: PageContent) {
    var ready by mutableStateOf(false)
    var placed by mutableStateOf(false)
}
private class PageFrame {
    var recorded = false
    var imeBottom = Int.MIN_VALUE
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
    content: PageContent,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val density = LocalDensity.current
    val active = LocalPageContentActive.current
    val parentInputOwned = LocalPageInputOwned.current
    val parentAuthorized = LocalChatPresentationActive.current
    val rootToken = remember { Any() }
    var committed by remember { mutableStateOf<ChatPageVisit?>(null) }
    val candidate = remember(owner) { ChatPageVisit(owner, content) }
    val front = committed
    val wanted = front?.takeIf { it.owner == owner } ?: candidate
    val currentWanted by rememberUpdatedState(wanted)
    SideEffect { wanted.content = content }
    // History and layout own the handoff; optional pixels never hold a page.
    val allowed = wanted.ready &&
        (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)
    LaunchedEffect(wanted, allowed, wanted.placed, active) {
        if (!active || !allowed || !wanted.placed || wanted === committed) return@LaunchedEffect
        withFrameNanos { }
        if (currentWanted === wanted && wanted.ready && wanted.placed &&
            (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)) committed = wanted
    }
    val visits = if (front != null && front !== wanted) listOf(front, wanted) else listOf(wanted)
    Layout(modifier = modifier.fillMaxSize().clipToBounds(), content = {
        visits.forEach { visit -> key(visit) {
            val drawn = visit === (front ?: wanted)
            val requested = visit === wanted
            val authorized = visit === front && requested && active && parentAuthorized
            val exposeSemantics = authorized || front == null && requested && routeVisible && exposeInitialChrome
            val inputOwned = visit === front && requested && parentInputOwned
            val body = if (requested) content else visit.content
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
                (if (visit === front) 128L else 0L) or (if (routeVisible) 256L else 0L) or (if (resumed) 512L else 0L)
            SideEffect {
                val snapshot = ChatPresentationSnapshot(presentationFlags, parent = activityVisit, epoch = presentationTrace.epoch)
                presentationTrace.record(ChatPresentationPhase.PAGE, snapshot)
                if (requested) onPresentationProgress?.invoke(ChatPresentationPhase.PAGE, snapshot)
            }
            DisposableEffect(visit) { onDispose { ChatPageHostProbe.observer?.onDisposed?.invoke(visit) } }
            CompositionLocalProvider(
                LocalChatPresentationActive provides authorized,
                LocalPageInputOwned provides inputOwned,
                LocalChatPresentationProgress provides onPresentationProgress.takeIf { requested },
                LocalSidebarSwitchListDraw provides onSidebarSwitchListDraw.takeIf { authorized && routeVisible && resumed },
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
                        @Suppress("UNUSED_VARIABLE") val epoch = ChatPageHostProbe.drawEpoch
                        if (drawn) {
                            val imeBottom = motionInsets.getBottom(density)
                            // Retain the old page, not a frozen keyboard position during its handoff.
                            if (!frame.recorded || routeVisible && (requested || active && parentAuthorized && frame.imeBottom != imeBottom)) {
                                layer.record { this@drawWithContent.drawContent() }
                                frame.recorded = true
                                frame.imeBottom = imeBottom
                                presentationTrace.record(ChatPresentationPhase.RECORD,
                                    ChatPresentationSnapshot(presentationFlags or 1024L,
                                        width = size.width.toInt(), height = size.height.toInt(),
                                        parent = activityVisit, epoch = presentationTrace.epoch))
                            }
                            if (frame.recorded) {
                                drawLayer(layer)
                                if (authorized && routeVisible && resumed && size.width > 0f && size.height > 0f) {
                                    onPresentedDraw?.invoke()
                                }
                                ChatPageHostProbe.observer?.onDraw?.invoke(visit.owner, rootToken, visit)
                            }
                        }
                        presentationTrace.record(ChatPresentationPhase.DRAW,
                            ChatPresentationSnapshot(presentationFlags or (if (frame.recorded) 1024L else 0L),
                                width = size.width.toInt(), height = size.height.toInt(), parent = activityVisit, epoch = presentationTrace.epoch))
                    }) { body(authorized, report) }
            }
        } }
    }) { measurables, constraints ->
        require(constraints.hasBoundedWidth && constraints.hasBoundedHeight)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val pages = measurables.map { it.measure(Constraints.fixed(width, height)) }
        layout(width, height) {
            pages.indices.filter { visits[it] !== front }.forEach { pages[it].placeRelative(0, 0) }
            pages.indices.filter { visits[it] === front }.forEach { pages[it].placeRelative(0, 0) }
        }
    }
}
