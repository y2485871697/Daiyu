package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import app.daiyu.android.ui.components.LocalPopupMotion
import app.daiyu.android.ui.components.PopupMotion
import app.daiyu.android.ui.components.PopupExitRetentionMillis
import app.daiyu.android.ui.components.rememberPopupMotion
import app.daiyu.android.ui.components.daiyuMenuClipReveal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.shadow.Shadow
import app.daiyu.android.diagnostics.JankDiagnostics
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.components.captureForTopBar
import app.daiyu.android.ui.components.rememberTopBarBackdrop
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class MenuOverlay(
    val expanded: () -> Boolean,
    val anchor: () -> Rect,
    val onDismiss: () -> Unit,
    val maxHeight: Dp?,
    val offset: DpOffset,
    val screenMargin: Dp,
    val preferAbove: Boolean,
    val minWidth: Dp,
    val alignStart: Boolean,
    val outsideClickFeedback: () -> Boolean,
    val content: @Composable () -> Unit,
)

private typealias MenuLayerState = ChatMenuLayerState<MenuOverlay>

private val LocalMenuLayer = staticCompositionLocalOf<MenuLayerState?> { null }
internal val LocalChatMenuPlacementDiagnostic = staticCompositionLocalOf<((() -> String) -> Unit)?> { null }

private class MenuPlacementDiagnostic {
    var host: LayoutCoordinates? = null
    var layout: LayoutCoordinates? = null
    var surface: LayoutCoordinates? = null
    var sequence = 0
    var placement = "not placed"

    private fun describe(coordinates: LayoutCoordinates?): String {
        if (coordinates == null || !coordinates.isAttached) return "unattached"
        return "origin=${coordinates.positionInRoot()} size=${coordinates.size} clipped=${coordinates.boundsInRoot()}"
    }

    fun snapshot() = "$placement; hostNow={${describe(host)}}; " +
        "layoutNow={${describe(layout)}}; surfaceNow={${describe(surface)}}"
}

/** Menus share the captured page's coordinates, rather than sampling across Popup windows. */
@Composable
internal fun ChatMenuLayer(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val backdrop = rememberTopBarBackdrop()
    val state = remember { MenuLayerState() }
    val diagnostic = LocalChatMenuPlacementDiagnostic.current
    val probe = remember { MenuPlacementDiagnostic() }
    SideEffect { diagnostic?.invoke(probe::snapshot) }
    Box(modifier) {
        CompositionLocalProvider(LocalMenuLayer provides state) {
            ChatMenuCaptureContent(state) { capture ->
                Box(Modifier.fillMaxSize().captureForTopBar(if (capture) backdrop else null)) { content() }
            }
        }
        ChatMenuOverlay(state, backdrop, diagnostic, probe)
    }
}

/** Menu mount/exit must not invalidate the captured page's composition. */
@Composable
private fun BoxScope.ChatMenuOverlay(
    state: MenuLayerState,
    backdrop: LayerBackdrop?,
    diagnostic: ((() -> String) -> Unit)?,
    probe: MenuPlacementDiagnostic,
) {
    var host by remember { mutableStateOf(Rect.Zero) }
    Box(Modifier.matchParentSize().windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))
        .onGloballyPositioned {
            if (diagnostic != null) probe.host = it
            host = it.boundsInRoot()
        }) {
        ChatMenuOverlayContent(state) { menu ->
            val motion = rememberPopupMotion(menu.expanded())
            app.daiyu.android.diagnostics.ObserveDiagnosticInteraction("menu") {
                when {
                    motion.visibleState.targetState && motion.visibleState.isIdle -> "open"
                    motion.visibleState.targetState -> "entering"
                    motion.visibleState.isIdle -> "retained"
                    else -> "exiting"
                }
            }

            BackHandler(enabled = menu.expanded(), onBack = menu.onDismiss)
            Layout(
                modifier = Modifier.fillMaxSize()
                    .onGloballyPositioned { if (diagnostic != null) probe.layout = it }
                    .pointerInput(menu) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (!menu.expanded()) event.changes.forEach { it.consume() }
                            }
                        }
                    },
                content = {
                    Box(Modifier.fillMaxSize().conversationClickable(clickFeedback = menu.outsideClickFeedback()) { if (menu.expanded()) menu.onDismiss() })
                    ChatGlassMenuSurface(backdrop, Modifier
                        .graphicsLayer {
                            val scale = 0.15f + 0.85f * motion.fraction.value
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = if (menu.alignStart) TransformOrigin(0f, if (menu.preferAbove) 1f else 0f)
                                else TransformOrigin(1f, if (menu.preferAbove) 1f else 0f)
                        }
                        .onGloballyPositioned { if (diagnostic != null) probe.surface = it }
                        .then(if (menu.expanded()) Modifier.semantics { paneTitle = "会话菜单" }
                        else Modifier.clearAndSetSemantics { testTag = "chat-menu-exiting" }), motion = motion, preferAbove = menu.preferAbove) {
                        CompositionLocalProvider(LocalPopupMotion provides motion) { menu.content() }
                    }
                },
            ) { measurables, constraints ->
                val width = constraints.maxWidth
                val height = constraints.maxHeight
                val margin = 9.dp.roundToPx()
                val widthMargin = menu.screenMargin.roundToPx()
                val maxWidth = (width - widthMargin * 2).coerceAtLeast(1)
                val availableHeight = (height - margin * 2).coerceAtLeast(1)
                val maxHeight = menu.maxHeight?.roundToPx()?.coerceAtMost(availableHeight) ?: availableHeight
                val dismiss = measurables[0].measure(Constraints.fixed(width, height))
                val surface = measurables[1].measure(Constraints(
                    minWidth = menu.minWidth.roundToPx().coerceIn(0, maxWidth),
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                ))
                val offsetX = menu.offset.x.roundToPx()
                val offsetY = menu.offset.y.roundToPx()
                layout(width, height) {
                    dismiss.place(0, 0)
                    val usedHost = host
                    val rootAnchor = menu.anchor()
                    val anchor = rootAnchor.translate(-usedHost.left, -usedHost.top)
                    val fitsBelow = anchor.bottom + offsetY + surface.height + margin <= height
                    val fitsAbove = anchor.top - offsetY - surface.height >= margin
                    val above = if (menu.preferAbove) fitsAbove || !fitsBelow else !fitsBelow
                    val wantedY = if (above) anchor.top.toInt() - offsetY - surface.height
                        else anchor.bottom.toInt() + offsetY
                    val y = wantedY.coerceIn(margin,
                        (height - surface.height - margin).coerceAtLeast(margin))
                    val wantedX = if (menu.alignStart) anchor.left.toInt() + offsetX
                        else anchor.right.toInt() + offsetX - surface.width
                    val x = wantedX.coerceIn(margin,
                        (width - surface.width - margin).coerceAtLeast(margin))
                    if (diagnostic != null) {
                        probe.sequence++
                        probe.placement = "place#${probe.sequence} hostUsed=$usedHost anchorUsed=$rootAnchor " +
                            "localAnchor=$anchor layoutSize=${width}x$height " +
                            "surfaceMeasured=${surface.width}x${surface.height} margin=$margin " +
                            "fitsBelow=$fitsBelow wantedY=$wantedY placed=$x,$y"
                    }
                    surface.place(x, y)
                }
            }
        }
    }
}

@Composable
internal fun ChatAnchoredMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp? = 336.dp,
    offset: DpOffset = DpOffset.Zero,
    screenMargin: Dp = 9.dp,
    anchorBounds: Rect? = null,
    outsideClickFeedback: Boolean = true,
    preferAbove: Boolean = false,
    minWidth: Dp = 156.dp,
    alignStart: Boolean = false,
    onExitFinished: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val layer = LocalMenuLayer.current
    var anchor by remember { mutableStateOf(Rect.Zero) }
    val latestContent by rememberUpdatedState(content)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestExpanded by rememberUpdatedState(expanded)
    val latestAnchorBounds by rememberUpdatedState(anchorBounds)
    val latestOutsideClickFeedback by rememberUpdatedState(outsideClickFeedback)
    var mounted by remember { mutableStateOf(expanded) }
    LaunchedEffect(expanded) {
        if (expanded) mounted = true
        else if (mounted) {
            delay(PopupExitRetentionMillis)
            mounted = false
        }
    }
    if (!expanded && !mounted && onExitFinished != null) {
        val latestOnExitFinished by rememberUpdatedState(onExitFinished)
        LaunchedEffect(Unit) {
            // Disposal unregisters the overlay. Let the activity draw a clean backdrop
            // before a new, independently composited dialog window can sample it.
            repeat(2) { withFrameNanos {} }
            latestOnExitFinished()
        }
    }
    if ((expanded || mounted) && layer != null) {
        if (anchorBounds == null) Box(Modifier.onGloballyPositioned { coordinates ->
            anchor = coordinates.parentLayoutCoordinates?.boundsInRoot() ?: coordinates.boundsInRoot()
        })
        val menu = remember(maxHeight, offset, screenMargin, preferAbove, minWidth, alignStart) {
            MenuOverlay({ latestExpanded }, { latestAnchorBounds ?: anchor },
                { if (latestExpanded) latestDismiss() }, maxHeight, offset, screenMargin, preferAbove, minWidth, alignStart,
                { latestOutsideClickFeedback }) { Box(modifier) { latestContent() } }
        }
        LaunchedEffect(layer, menu, expanded) {
            if (expanded) {
                layer.active?.takeIf { it !== menu }?.onDismiss?.invoke()
                layer.active = menu
            }
        }
        DisposableEffect(layer, menu) {
            onDispose { if (layer.active === menu) layer.active = null }
        }
    } else if (layer == null && expanded) {
        // Isolated component previews have no page host; production uses ChatMenuLayer.
        androidx.compose.material3.DropdownMenu(expanded = true, onDismissRequest = onDismiss,
            modifier = modifier, containerColor = MiuixTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(19.dp)) { content() }
    }
}

@Composable
internal fun ChatGlassMenuSurface(
    backdrop: LayerBackdrop?,
    modifier: Modifier,
    motion: PopupMotion? = null,
    preferAbove: Boolean = false,
    content: @Composable () -> Unit,
) {
    val dark = MiuixTheme.colorScheme.background.luminance() < .3f
    val shape = RoundedCornerShape(19.dp)
    val blur = if (backdrop == null) Modifier else Modifier.textureBlur(
        backdrop = backdrop, shape = shape, blurRadius = 24f,
        colors = BlurColors(blendColors = emptyList(), saturation = 1.35f),
    )
    val shades = if (dark) listOf(Color(0xE62C2739), Color(0xDB1B1924))
        else listOf(Color(0xE6FFFFFF), Color(0xD4FAF7FF))
    Box(modifier.width(IntrinsicSize.Max), propagateMinConstraints = true) {
        // Keep the shadow raster independent of the animated reveal geometry.
        ChatMenuShadows(motion, dark, Modifier.matchParentSize(), preferAbove)
        Column(Modifier
            .graphicsLayer { alpha = (motion?.alpha?.value ?: 1f).coerceIn(0f, 1f) }
            .daiyuMenuClipReveal(
                fractionProgress = { menuRevealFraction(motion) },
                preferAbove = preferAbove, cornerRadius = 19.dp, squircleEnabled = false,
                clipWhenFullyRevealed = false,
            )
            .clip(shape).then(blur)
            .pointerInput(Unit) { detectTapGestures(onTap = {}) }
            .background(Brush.linearGradient(shades))
            .border(1.dp, if (dark) Color(0x26DCCDFF) else Color(0xF0FFFFFF), shape)
            .drawWithCache {
                val edge = 1.dp.toPx()
                val innerBounds = Rect(edge, edge, size.width - edge, size.height - edge)
                val innerRadius = CornerRadius(18.dp.toPx())
                val inner = Path().apply { addRoundRect(RoundRect(innerBounds, innerRadius)) }
                val shifted = Path().apply {
                    addRoundRect(RoundRect(innerBounds.translate(0f, edge), innerRadius))
                }
                // CSS inset 0 1px 0: only the top-facing part of the inner rounded edge.
                val highlight = Path.combine(PathOperation.Difference, inner, shifted)
                onDrawWithContent {
                    drawContent()
                    drawRoundRect(
                        color = if (dark) Color(0x06D7C5FF) else Color(0x0E9581B3),
                        topLeft = Offset(edge * 1.5f, edge * 1.5f),
                        size = Size(size.width - edge * 3, size.height - edge * 3),
                        cornerRadius = CornerRadius(17.5.dp.toPx()), style = Stroke(edge),
                    )
                    drawPath(highlight, if (dark) Color(0x14F5EBFF) else Color.White)
                }
            }
            .verticalScroll(rememberScrollState()).padding(6.dp)) { content() }
    }
}

private fun menuRevealFraction(motion: PopupMotion?): Float =
    if (motion?.visibleState?.targetState == false) 1f
    else (motion?.fraction?.value ?: 1f).coerceIn(0f, 1f)

@Composable
private fun ChatMenuShadows(motion: PopupMotion?, dark: Boolean, modifier: Modifier, preferAbove: Boolean) {
    val shape = remember { RoundedCornerShape(19.dp) }
    val shadowContext = LocalGraphicsContext.current.shadowContext
    Box(modifier
        .graphicsLayer {
            scaleY = menuRevealFraction(motion)
            transformOrigin = TransformOrigin(.5f, if (preferAbove) 1f else 0f)
        }
        .drawWithCache {
            // Keep animated opacity out of Compose 1.9's shadow-renderer cache key.
            val wide = shadowContext.createDropShadowPainter(shape, Shadow(
                radius = if (dark) 35.dp else 34.dp,
                offset = DpOffset(0.dp, if (dark) 14.dp else 12.dp),
                color = if (dark) Color(0x55000000) else Color(0x164C3A6B),
            ))
            val tight = shadowContext.createDropShadowPainter(shape, Shadow(
                radius = 6.dp,
                offset = DpOffset(0.dp, 2.dp),
                color = if (dark) Color(0x22000000) else Color(0x05342048),
            ))
            onDrawBehind {
                val opacity = (motion?.alpha?.value ?: 1f).coerceIn(0f, 1f)
                JankDiagnostics.section("daiyu.menu-shadow=wide") {
                    with(wide) { draw(size, alpha = opacity) }
                }
                JankDiagnostics.section("daiyu.menu-shadow=tight") {
                    with(tight) { draw(size, alpha = opacity) }
                }
            }
        })
}
