package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text

private val MediaParameterState.symbol get() = if (target.video) DaiyuIcons.Video else DaiyuIcons.Image

@Composable
internal fun MediaParameterBar(layer: MediaParameterLayer, pointers: WorkspacePullUpPointers) {
    key(layer.panel) {
        MediaSummary(layer.panel, layer.enabled, layer.motion.transform(false), pointers)
    }
}

/** Coordinates are in the same Compose root even when closing the IME moves the editor. */
internal class MediaLift(start: Offset) {
    var finger by mutableStateOf(start)
    var origin by mutableStateOf(Offset.Zero)
    var area by mutableStateOf(IntSize.Zero)
    var window by mutableStateOf(IntSize.Zero)
    var grab by mutableFloatStateOf(0f)
    fun offset(): Offset? {
        if (area == IntSize.Zero || window == IntSize.Zero) return null
        return mediaPanelPosition(finger - origin - Offset(window.width / 2f, area.height - grab), area, window)
    }
}

// The summary disappears on the first accepted move. Its stable ancestor must own the gesture.
internal fun Modifier.observeMediaDetach(layer: MediaParameterLayer?, pointers: WorkspacePullUpPointers): Modifier =
    if (layer?.enabled != true) this else onPlaced { pointers.editor = it }.detachGesture(layer.panel, pointers)

private fun Modifier.detachGesture(s: MediaParameterState, pointers: WorkspacePullUpPointers) = pointerInput(s, pointers) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (s.expanded) return@awaitEachGesture
        val editor = pointers.editor?.takeIf { it.isAttached } ?: return@awaitEachGesture
        val summary = pointers.summary?.takeIf { it.isAttached } ?: return@awaitEachGesture
        val hit = summary.localPositionOf(editor, down.position)
        if (hit.x < 0 || hit.y < 0 || hit.x >= summary.size.width || hit.y >= summary.size.height) return@awaitEachGesture
        pointers.reserveMediaDrag()
        val start = editor.localToRoot(down.position)
        val lift = MediaLift(start)
        val threshold = maxOf(9.dp.toPx(), viewConfiguration.touchSlop)
        var accepted = false
        try {
            while (editor.isAttached) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed || !editor.isAttached) break
                val point = editor.localToRoot(change.position)
                val delta = point - start
                if (accepted && s.lift !== lift) break
                if (!accepted) {
                    if (s.expanded || !change.pressed) break
                    if (delta.getDistance() < threshold) continue
                    if (delta.y > -7.dp.toPx() || abs(delta.x) > -delta.y * 1.6f) {
                        change.consume() // rejected drags must not become clicks
                        break
                    }
                    accepted = true
                    s.lift = lift
                    s.expanded = true
                }
                change.consume()
                lift.finger = point
                if (!change.pressed) {
                    if (event.type == PointerEventType.Release && change.previousPressed) {
                        s.displacement = lift.offset() ?: Offset(0f, delta.y.coerceAtMost(0f))
                        s.lift = null
                    }
                    break
                }
            }
        } finally {
            if (s.lift === lift) s.finishFold()
        }
    }
}

@Composable
private fun MediaSummary(s: MediaParameterState, enabled: Boolean, modifier: Modifier = Modifier,
    pointers: WorkspacePullUpPointers? = null) {
    val colors = usagePalette()
    val option = s.confirmed?.option ?: s.choice
    val caption = when {
        s.initialLoading -> "读取中…"
        s.querying -> "同步中…"
        s.blocked != null -> "参数不可用"
        s.error != null && s.caps == null -> "未获取参数"
        s.caps?.viewOnly == true -> "查看参数范围"
        option != null -> option.summary
        s.caps == null -> "${s.title}参数"
        else -> listOfNotNull(s.ratio, s.resolution, s.duration?.let { "$it 秒" }).joinToString(" · ")
            .ifEmpty { "选择${s.title}参数" }
    }
    BoxWithConstraints(modifier.fillMaxWidth().testTag("media-parameter-bar")) {
        val width = mediaTextWidth(caption)
        val pair = queryActionWidth()
        val small = width + pair + 73.dp > maxWidth // margins, gap, glyph, chevron and spacing
        val hideGlyph = small && width + pair + 60.dp > maxWidth
        val iconOnly = hideGlyph && width + pair + 39.dp > maxWidth
        Row(Modifier.fillMaxWidth().padding(start = if (small) 12.dp else 14.dp, end = if (small) 8.dp else 10.dp),
            horizontalArrangement = Arrangement.spacedBy(if (small) 1.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(11.dp))
                .then(if (pointers == null) Modifier else Modifier.onGloballyPositioned { pointers.summary = it })
                .testTag("media-parameter-summary")
                .clickable(enabled, onClickLabel = "展开${s.title}参数", role = Role.Button) { s.expanded = true },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 4.dp else 7.dp)) {
                if (s.error != null || s.blocked != null) Icon(DaiyuIcons.Error, "查看错误", Modifier.size(18.dp), tint = colors.accent)
                else if (!hideGlyph) Icon(s.symbol, s.title, Modifier.size(17.dp), tint = colors.accent)
                Text(caption, Modifier.weight(1f, fill = false), color = colors.onSecondaryContainer, style = TextStyle(letterSpacing = 0.sp),
                    fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Icon(ChatPreviewIcons.ChevronUp, null, Modifier.size(14.dp), tint = colors.toolbar)
            }
            SyncAction(s, enabled, iconOnly = iconOnly, inline = true)
        }
    }
}

@Composable
private fun mediaTextWidth(text: String, size: Int = 13, weight: FontWeight = FontWeight.Medium): Dp {
    val measure = rememberTextMeasurer()
    val style = TextStyle(fontSize = size.sp, fontWeight = weight, letterSpacing = 0.sp)
    return with(LocalDensity.current) { measure.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
}

@Composable
private fun queryActionWidth() = 38.dp + mediaTextWidth("同步")

@Composable
private fun SyncAction(s: MediaParameterState, enabled: Boolean, iconOnly: Boolean, inline: Boolean) {
    val colors = usagePalette()
    val busy = s.querying
    val done = s.refreshed && !busy
    val canChoose = s.canChoose
    val label = when {
        busy -> "取消"
        done -> "完成"
        else -> "同步"
    }
    val shape = RoundedCornerShape(12.dp)
    val ink = colors.onSecondaryContainer
    Row(if (inline) Modifier else Modifier.clip(shape).background(colors.bubble),
        verticalAlignment = Alignment.CenterVertically) {
        val action = if (busy) "取消同步" else "同步生成参数"
        Row(Modifier.heightIn(min = 40.dp).widthIn(min = 40.dp).clip(shape).testTag("media-query-action")
            .clickable(enabled && (busy || canChoose), onClickLabel = action, role = Role.Button) {
                if (busy) s.cancel() else s.lookup()
            }.padding(horizontal = if (iconOnly) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
            if (busy) CircularProgressIndicator(Modifier.size(15.dp).semantics { contentDescription = action }, color = ink, strokeWidth = 2.dp)
            else if (done) Icon(DaiyuIcons.Check, null, Modifier.size(16.dp), tint = ink)
            else Icon(DaiyuIcons.Refresh,
                if (iconOnly) action else null, Modifier.size(16.dp), tint = ink)
            if (!iconOnly) Text(label, style = TextStyle(letterSpacing = 0.sp), fontSize = 13.sp, lineHeight = 18.sp, color = ink, maxLines = 1, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
internal fun MediaParameterOverlay(s: MediaParameterState, enabled: Boolean, motion: MediaParameterMotion) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    val focus = LocalFocusManager.current
    // Retain the outgoing shape and its anchor until the shadow has vanished. Never draw
    // both surfaces (or enable the old controls) during the window/icon hand-off.
    var mini by remember(s) { mutableStateOf(s.minimized) }
    val leaving = s.closing || mini != s.minimized
    val interactive = enabled && !leaving
    val lift = s.lift
    val fromDrag = remember(s, mini) { lift != null }
    val reveal = remember(s, mini) { Animatable(if (!enabled) 1f else if (fromDrag) .2f else 0f) }
    var dragging by remember(s, mini) { mutableStateOf(false) }
    val lifted = animateFloatAsState(if (dragging || lift != null) 1f else 0f, tween(160), label = "mediaLift")
    DisposableEffect(s) { onDispose { if (s.closing) s.finishFold() } }
    LaunchedEffect(reveal, leaving) {
        if (leaving) {
            reveal.animateTo(0f, tween(if (s.closing) 178 else 110, easing = FastOutLinearInEasing))
            if (s.closing) s.finishFold() else mini = s.minimized
        } else reveal.animateTo(1f, tween(if (fromDrag) 165 else if (mini) 175 else 310))
    }
    BackHandler(enabled && !mini) { s.fold() }
    if (interactive && !mini) LaunchedEffect(s) { focus.clearFocus() }
    BoxWithConstraints(Modifier.padding(horizontal = 9.dp, vertical = 4.dp).fillMaxSize()
        .then(if (lift == null) Modifier else Modifier.onPlaced {
            lift.origin = it.positionInRoot()
            lift.area = it.size
        }),
        contentAlignment = androidx.compose.ui.AbsoluteAlignment.BottomLeft) {
        val area = IntSize(constraints.maxWidth, constraints.maxHeight)
        var measured by remember(s, mini) { mutableStateOf(IntSize.Zero) }
        fun position(): Offset {
            lift?.offset()?.let { return it }
            val dx = (area.width - measured.width).coerceAtLeast(0).toFloat()
            val dy = (area.height - measured.height).coerceAtLeast(0).toFloat()
            val shift = if (mini) s.iconDisplacement ?: Offset(.96f * dx, -.15f * dy)
                else s.displacement ?: Offset(dx / 2f, 0f)
            return mediaPanelPosition(shift, area, measured)
        }
        val grab = with(LocalDensity.current) { 8.dp.toPx() }
        val placement = Modifier.onSizeChanged {
            measured = it
            lift?.window = it
            lift?.grab = grab
        }.absoluteOffset {
            val p = position()
            IntOffset(p.x.roundToInt(), p.y.roundToInt())
        }.then(motion.transform(mini, floating = true)).graphicsLayer {
            transformOrigin = if (mini) TransformOrigin.Center else TransformOrigin(.5f, 1f)
            val hidden = 1f - reveal.value
            scaleX = 1f - hidden * (if (mini) .05f else if (fromDrag) .09f else .16f)
            scaleY = 1f - hidden * (if (mini) .11f else if (fromDrag) .28f else .54f)
            if (!mini && !fromDrag) translationY = 24.dp.toPx() * hidden
        }
        val drag = if (!interactive || lift != null) Modifier else Modifier.pointerInput(s, area, mini) {
            try {
                detectDragGestures(onDragStart = { dragging = true }, onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false }) { change, delta ->
                    change.consume()
                    val next = mediaPanelPosition(position() + delta, area, measured)
                    if (mini) s.iconDisplacement = next else s.displacement = next
                }
            } finally { dragging = false }
        }
        if (mini) {
            val shape = RoundedCornerShape(17.dp)
            Box(placement.then(drag).size(48.dp).mediaSurface(shape, colors.dark, mini, motion, reveal.asState(), lifted)
                .background(action.primary).testTag("media-parameter-mini").clickable(interactive, role = Role.Button) { s.minimized = false },
                contentAlignment = Alignment.Center) {
                if (s.querying) CircularProgressIndicator(Modifier.size(20.dp), color = action.onPrimary, strokeWidth = 2.dp)
                else Icon(s.symbol, "恢复${s.title}参数", Modifier.size(25.dp), tint = action.onPrimary)
            }
        } else {
            val shape = RoundedCornerShape(22.dp)
            val window = placement.widthIn(max = 370.dp).heightIn(max = 390.dp)
                .mediaSurface(shape, colors.dark, mini, motion, reveal.asState(), lifted)
                .background(colors.background).background(Brush.linearGradient(colors.sheet)).border(1.dp, colors.line, shape)
            if (motion.phase == MediaPanelPhase.FOLD || motion.phase == MediaPanelPhase.DROP) {
                MediaFold(motion, window) { compact ->
                    if (compact) MediaSummary(s, false) else MediaPanel(s, false, Modifier, Modifier)
                }
            } else MediaPanel(s, interactive && lift == null, window, drag)
        }
    }
}

@Composable
private fun MediaPanel(s: MediaParameterState, enabled: Boolean, modifier: Modifier, drag: Modifier) {
    val colors = usagePalette()
    BoxWithConstraints(modifier.fillMaxWidth().testTag("media-parameter-float")) {
        val font = LocalDensity.current.fontScale
        val tiny = maxHeight < 118.dp * font
        val title = "${s.title}参数"
        val titleSize = if (maxWidth < 340.dp) 15 else 16
        val room = maxWidth - 102.dp - mediaTextWidth(title, titleSize, FontWeight.SemiBold)
        val actionWidth = queryActionWidth()
        val iconOnly = room < actionWidth
        val scroll = rememberScrollState()
        Column(if (tiny) Modifier.verticalScroll(scroll) else Modifier) {
            Column(Modifier.fillMaxWidth().then(drag)) {
                Box(Modifier.fillMaxWidth().height(17.dp).testTag("media-parameter-handle")
                    .clickable(enabled, onClickLabel = "浮窗归位", role = Role.Button) { s.displacement = null },
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(34.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.muted.copy(alpha = .42f)))
                }
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).testTag("media-parameter-collapse")
                        .clickable(enabled, role = Role.Button) { s.minimized = true }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(32.dp).clip(RoundedCornerShape(11.dp)).background(colors.selectionContainer),
                            contentAlignment = Alignment.Center) {
                            Icon(s.symbol, "缩为悬浮图标", Modifier.size(21.dp), tint = colors.accent)
                        }
                    }
                    Text(title, Modifier.weight(1f).clickable(enabled, role = Role.Button) { s.fold() }
                        .padding(start = 4.dp, top = 9.dp, bottom = 9.dp), fontSize = titleSize.sp, style = TextStyle(letterSpacing = 0.sp),
                        lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    SyncAction(s, enabled, iconOnly = iconOnly, inline = false)
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).testTag("media-parameter-fold")
                        .clickable(enabled, role = Role.Button) { s.fold() }, contentAlignment = Alignment.Center) {
                        Icon(ChatPreviewIcons.Chevron, "收起参数", Modifier.size(20.dp), tint = colors.toolbar)
                    }
                }
            }
            val caps = s.caps
            val body = if (tiny) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll)
            Column(body.fillMaxWidth().padding(horizontal = 14.dp).padding(top = 6.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ModelBrandIcon(s.target.model, Modifier.size(16.dp), tint = colors.toolbar)
                    Text(s.target.model, Modifier.weight(1f).modelNameOpticalAlignment().testTag("media-target-name"),
                        color = colors.toolbar, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                }
                val note = s.blocked ?: listOfNotNull(s.error, s.confirmed?.wire?.label).joinToString("\n").takeIf { it.isNotEmpty() }
                if (note != null) Text(note, color = colors.onSecondaryContainer, fontSize = 13.sp, lineHeight = 19.sp)
                if (caps != null) MediaParameterControls(s, caps, enabled)
                else if (note == null) {
                    val prompt = if (s.initialLoading || s.querying) "正在同步生成参数…" else "同步${s.title}参数"
                    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(14.dp)).background(colors.bubble)
                        .clickable(enabled && s.canChoose, role = Role.Button) { s.lookup() }, contentAlignment = Alignment.Center) {
                        Text(prompt, color = colors.onSecondaryContainer, fontSize = 14.sp, lineHeight = 20.sp)
                    }
                }
            }
        }
    }
}
