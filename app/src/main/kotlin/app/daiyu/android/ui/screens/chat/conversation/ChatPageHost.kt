package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxSize
import app.daiyu.android.diagnostics.ChatPresentationPhase
import app.daiyu.android.diagnostics.ChatPresentationSnapshot
import app.daiyu.android.diagnostics.ChatPresentationTrace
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
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.R
import app.daiyu.android.ui.navigation.LocalPageContentActive
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val LocalChatPresentationActive = compositionLocalOf { true }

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

private typealias PageContent = @Composable (Boolean, (Boolean) -> Unit) -> Unit
internal val LocalPendingChatThumbnails = compositionLocalOf<MutableMap<Any, Unit>?> { null }
private class ChatPageVisit(val owner: Any?, var content: PageContent) {
    var ready by mutableStateOf(false)
    val pendingThumbnails = androidx.compose.runtime.mutableStateMapOf<Any, Unit>()
    var placed by mutableStateOf(false)
}
private class PageFrame {
    var recorded = false
    var returning = false
    var imeBottom = Int.MIN_VALUE
}

/** Keep the old live composition until the latest whole page is positioned and formatted. */
@Composable
internal fun ChatPageHost(
    owner: Any?,
    modifier: Modifier = Modifier,
    motionInsets: WindowInsets = WindowInsets.ime,
    routeVisible: Boolean = true,
    activityVisit: Long = 0,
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
    val allowed = wanted.ready && wanted.pendingThumbnails.isEmpty() && (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)
    LaunchedEffect(wanted, allowed, wanted.placed, active) {
        if (!active || !allowed || !wanted.placed || wanted === committed) return@LaunchedEffect
        withFrameNanos { }
        if (currentWanted === wanted && wanted.ready && wanted.pendingThumbnails.isEmpty() && wanted.placed &&
            (ChatPageHostProbe.observer?.allowReady?.invoke(owner) ?: true)) committed = wanted
    }
    val visits = if (front != null && front !== wanted) listOf(front, wanted) else listOf(wanted)
    val showInitialLoading = front == null && routeVisible
    Layout(modifier = modifier.fillMaxSize().clipToBounds(), content = {
        visits.forEach { visit -> key(visit) {
            val drawn = visit === front
            val requested = visit === wanted
            val authorized = drawn && requested && active && parentAuthorized
            val inputOwned = drawn && requested && parentInputOwned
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
            // PAGE bits: drawn/requested/active/parent/input/ready/placed/thumbnails/route/resumed.
            val presentationFlags = (if (drawn) 1L else 0L) or (if (requested) 2L else 0L) or
                (if (active) 4L else 0L) or (if (parentAuthorized) 8L else 0L) or
                (if (inputOwned) 16L else 0L) or (if (visit.ready) 32L else 0L) or
                (if (visit.placed) 64L else 0L) or (if (visit.pendingThumbnails.isNotEmpty()) 128L else 0L) or
                (if (routeVisible) 256L else 0L) or (if (resumed) 512L else 0L)
            SideEffect { presentationTrace.record(ChatPresentationPhase.PAGE,
                ChatPresentationSnapshot(presentationFlags, missing = visit.pendingThumbnails.size, parent = activityVisit, epoch = presentationTrace.epoch)) }
            SideEffect { if (!routeVisible) frame.returning = true }
            DisposableEffect(visit) { onDispose { ChatPageHostProbe.observer?.onDisposed?.invoke(visit) } }
            CompositionLocalProvider(LocalPendingChatThumbnails provides visit.pendingThumbnails, LocalChatPresentationActive provides authorized, LocalPageInputOwned provides inputOwned) {
                Box(Modifier.fillMaxSize().onPlaced {
                    visit.placed = true
                    ChatPageHostProbe.observer?.onPlaced?.invoke(visit.owner, it.size)
                }.focusProperties { canFocus = inputOwned }.onPreviewKeyEvent { !authorized }
                    .then(if (authorized) Modifier else Modifier.clearAndSetSemantics {})
                    .pointerInput(authorized) {
                        if (!authorized) awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }.drawWithContent {
                        @Suppress("UNUSED_VARIABLE") val epoch = ChatPageHostProbe.drawEpoch
                        if (drawn) {
                            val imeBottom = motionInsets.getBottom(density)
                            // Retain the old page, not a frozen keyboard position during its handoff.
                            if (!routeVisible) frame.returning = true
                            val restoring = frame.returning && (!routeVisible || visit.pendingThumbnails.isNotEmpty())
                            if (!frame.recorded || !restoring && (requested || active && parentAuthorized && frame.imeBottom != imeBottom)) {
                                if (routeVisible) frame.returning = false
                                layer.record { this@drawWithContent.drawContent() }
                                frame.recorded = true
                                frame.imeBottom = imeBottom
                                presentationTrace.record(ChatPresentationPhase.RECORD,
                                    ChatPresentationSnapshot(presentationFlags or 1024L,
                                        width = size.width.toInt(), height = size.height.toInt(),
                                        missing = visit.pendingThumbnails.size, parent = activityVisit, epoch = presentationTrace.epoch))
                            }
                            if (frame.recorded) {
                                drawLayer(layer)
                                ChatPageHostProbe.observer?.onDraw?.invoke(visit.owner, rootToken, visit)
                            }
                        }
                        presentationTrace.record(ChatPresentationPhase.DRAW,
                            ChatPresentationSnapshot(presentationFlags or (if (frame.recorded) 1024L else 0L),
                                width = size.width.toInt(), height = size.height.toInt(), missing = visit.pendingThumbnails.size, parent = activityVisit, epoch = presentationTrace.epoch))
                    }) { body(authorized, report) }
            }
        } }
        if (showInitialLoading) {
            Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).testTag("chat-initial-loading"),
                contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.chat_initial_loading), style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }) { measurables, constraints ->
        require(constraints.hasBoundedWidth && constraints.hasBoundedHeight)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val pages = measurables.map { it.measure(Constraints.fixed(width, height)) }
        layout(width, height) {
            visits.indices.filter { visits[it] !== front }.forEach { pages[it].placeRelative(0, 0) }
            visits.indices.filter { visits[it] === front }.forEach { pages[it].placeRelative(0, 0) }
            if (showInitialLoading) pages.last().placeRelative(0, 0)
        }
    }
}
