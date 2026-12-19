package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.combinedClickable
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

/** Reserve just this pointer sequence. The main editor's pull-up gesture still opens the workspace. */
private fun Modifier.detachGesture(s: MediaParameterState, pointers: WorkspacePullUpPointers) = pointerInput(s, pointers) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        pointers.reserveMediaDrag()
        var dragging = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.singleOrNull() ?: break
            if (change.id != down.id || change.isConsumed) break
            val delta = change.position - down.position
            if (!dragging && delta.getDistance() > viewConfiguration.touchSlop) {
                if (-delta.y <= abs(delta.x)) break
                dragging = true
            }
            if (dragging) change.consume()
            if (!change.pressed) {
                if (dragging && event.type == PointerEventType.Release && delta.y < -viewConfiguration.touchSlop) {
                    s.displacement = Offset(0f, delta.y)
                    s.expanded = true
                }
                break
            }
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
        s.querying -> if (s.table) "读取中…" else "搜索中…"
        s.blocked != null -> "参数不可用"
        s.error != null && s.caps == null -> "查询失败"
        s.caps?.viewOnly == true -> "查看参数范围"
        option != null -> option.summary
        s.caps == null -> "${s.title}参数"
        else -> listOfNotNull(s.ratio, s.resolution, s.duration?.let { "$it 秒" }).joinToString(" · ")
            .ifEmpty { "选择${s.title}参数" }
    }
    BoxWithConstraints(modifier.fillMaxWidth().padding(start = 13.dp, end = 8.dp).testTag("media-parameter-bar")) {
        val small = maxWidth < 290.dp || LocalDensity.current.fontScale > 1.2f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(11.dp))
                .then(if (enabled && pointers != null) Modifier.detachGesture(s, pointers) else Modifier)
                .testTag("media-parameter-summary")
                .clickable(enabled, onClickLabel = "展开${s.title}参数", role = Role.Button) { s.expanded = true },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 4.dp else 6.dp)) {
                if (s.error != null || s.blocked != null) Icon(DaiyuIcons.Error, "查看错误", Modifier.size(18.dp), tint = colors.accent)
                else Icon(s.symbol, s.title, Modifier.size(19.dp), tint = colors.accent)
                Text(caption, Modifier.weight(1f, fill = false), color = colors.onSecondaryContainer,
                    fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Icon(ChatPreviewIcons.ChevronUp, null, Modifier.size(14.dp), tint = colors.toolbar)
            }
            LookupPair(s, enabled, showName = false, iconOnly = small && caption.length > 13, inline = true)
        }
    }
}

/** The same two targets live in the bar OR the panel. Direct tables never use a query model. */
@Composable
private fun LookupPair(s: MediaParameterState, enabled: Boolean, showName: Boolean, iconOnly: Boolean, inline: Boolean) {
    val colors = usagePalette()
    val agent = s.agent
    val busy = s.querying
    val done = s.refreshed && !iconOnly && !busy
    val canChoose = enabled && s.canChoose
    val label = when {
        busy -> "取消"
        done -> "完成"
        s.table -> if (s.caps == null) "读取" else "重读"
        s.caps == null && s.error == null -> "搜索"
        else -> "重搜"
    }
    val shape = RoundedCornerShape(12.dp)
    val ink = colors.onSecondaryContainer
    Row(if (inline) Modifier else Modifier.clip(shape).background(colors.bubble),
        verticalAlignment = Alignment.CenterVertically) {
        if (!s.table) {
            val lookupLabel = agent?.displayName ?: "选择模型"
            Row(Modifier.widthIn(min = 40.dp, max = if (showName) 134.dp else 40.dp)
                .heightIn(min = 40.dp).clip(shape).testTag("media-query-model")
                .semantics { contentDescription = "查询模型，$lookupLabel" }
                .combinedClickable(enabled = canChoose, role = Role.Button, onClickLabel = "选择查询模型",
                    onClick = s::pick, onLongClickLabel = "查询思考深度",
                    onLongClick = if (agent == null) null else s.picker::openThinking)
                .padding(horizontal = if (showName) 7.dp else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                if (agent == null) Icon(DaiyuIcons.Model, null, Modifier.size(19.dp), tint = ink)
                else ModelBrandIcon(agent.apiModelId, Modifier.size(if (showName) 16.dp else 19.dp),
                    displayName = agent.displayName, tint = colors.toolbar)
                if (showName) {
                    Text(lookupLabel, Modifier.weight(1f, fill = false).modelNameOpticalAlignment(), color = ink, fontSize = 13.sp,
                        lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Icon(ChatPreviewIcons.Chevron, null, Modifier.size(12.dp), tint = colors.toolbar)
                }
            }
            Box(Modifier.width(1.dp).height(15.dp).background(colors.line))
        }
        val action = when {
            busy -> "取消查询"
            done -> if (s.table) "重新读取参数" else "重搜参数，可能计费"
            s.table -> "${label}参数"
            agent == null -> "选择查询模型"
            else -> "${label}参数，可能计费"
        }
        Row(Modifier.heightIn(min = 40.dp).widthIn(min = 40.dp).clip(shape).testTag("media-query-action")
            .clickable(enabled && (busy || canChoose), onClickLabel = action, role = Role.Button) {
                if (busy) s.cancel() else s.lookup()
            }.padding(horizontal = if (iconOnly) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
            if (busy) CircularProgressIndicator(Modifier.size(15.dp), color = ink, strokeWidth = 2.dp)
            else if (done) Icon(DaiyuIcons.Check, null, Modifier.size(16.dp), tint = ink)
            else Icon(if (s.caps == null && !s.table) ChatPreviewIcons.Search else DaiyuIcons.Refresh,
                if (iconOnly) action else null, Modifier.size(16.dp), tint = ink)
            if (!iconOnly || busy) Text(label, fontSize = 13.sp, lineHeight = 18.sp, color = ink, maxLines = 1, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
internal fun MediaParameterOverlay(s: MediaParameterState, enabled: Boolean, motion: MediaParameterMotion) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    val focus = LocalFocusManager.current
    val mini = s.minimized
    val reveal = remember(s, mini) { Animatable(if (enabled) 0f else 1f) }
    LaunchedEffect(reveal) { reveal.animateTo(1f, tween(175)) }
    BackHandler(enabled && !mini && s.picker.idle) { s.fold() }
    if (enabled && !mini) LaunchedEffect(s) { focus.clearFocus() }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = androidx.compose.ui.AbsoluteAlignment.BottomLeft) {
        val area = IntSize(constraints.maxWidth, constraints.maxHeight)
        var measured by remember(s, mini) { mutableStateOf(IntSize.Zero) }
        fun position(): Offset {
            val dx = (area.width - measured.width).coerceAtLeast(0).toFloat()
            val dy = (area.height - measured.height).coerceAtLeast(0).toFloat()
            val shift = if (mini) s.iconDisplacement ?: Offset(.96f * dx, -.15f * dy)
                else s.displacement ?: Offset(dx / 2f, 0f)
            return mediaPanelPosition(shift, area, measured)
        }
        val placement = Modifier.onSizeChanged { measured = it }.absoluteOffset {
            val p = position()
            IntOffset(p.x.roundToInt(), p.y.roundToInt())
        }.then(motion.transform(mini)).graphicsLayer {
            transformOrigin = TransformOrigin(.5f, 1f)
            alpha = reveal.value
            scaleX = .95f + .05f * reveal.value
            scaleY = .89f + .11f * reveal.value
        }
        val drag = if (!enabled) Modifier else Modifier.pointerInput(s, area, mini) {
            detectDragGestures { change, delta ->
                change.consume()
                val next = mediaPanelPosition(position() + delta, area, measured)
                if (mini) s.iconDisplacement = next else s.displacement = next
            }
        }
        if (mini) {
            val shape = RoundedCornerShape(17.dp)
            Box(placement.then(drag).size(48.dp).shadow(6.dp, shape).clip(shape).background(action.primary)
                .testTag("media-parameter-mini").clickable(enabled, role = Role.Button) { s.minimized = false },
                contentAlignment = Alignment.Center) {
                if (s.querying) CircularProgressIndicator(Modifier.size(20.dp), color = action.onPrimary, strokeWidth = 2.dp)
                else Icon(s.symbol, "恢复${s.title}参数", Modifier.size(25.dp), tint = action.onPrimary)
            }
        } else {
            val shape = RoundedCornerShape(22.dp)
            val window = placement.widthIn(max = 370.dp).heightIn(max = 390.dp).shadow(5.dp, shape).clip(shape)
                .background(colors.background).background(Brush.linearGradient(colors.sheet)).border(1.dp, colors.line, shape)
            if (motion.phase == MediaPanelPhase.FOLD || motion.phase == MediaPanelPhase.DROP) {
                MediaFold(motion, window) { compact ->
                    if (compact) MediaSummary(s, false) else MediaPanel(s, false, Modifier, Modifier)
                }
            } else MediaPanel(s, enabled, window, drag)
        }
    }
}

@Composable
private fun MediaPanel(s: MediaParameterState, enabled: Boolean, modifier: Modifier, drag: Modifier) {
    val colors = usagePalette()
    BoxWithConstraints(modifier.fillMaxWidth().testTag("media-parameter-float")) {
        val font = LocalDensity.current.fontScale
        val tiny = maxHeight < 118.dp * font
        val narrow = maxWidth < 286.dp + 74.dp * font || font > 1.2f
        val iconOnly = maxWidth < 270.dp || font > 1.5f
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
                    Text("${s.title}参数", Modifier.weight(1f).clickable(enabled, role = Role.Button) { s.fold() }
                        .padding(start = 4.dp, top = 9.dp, bottom = 9.dp), fontSize = if (narrow) 15.sp else 16.sp,
                        lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    LookupPair(s, enabled, showName = !narrow, iconOnly = iconOnly, inline = false)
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
                val note = s.blocked ?: s.error ?: if (caps?.viewOnly == true) "仅查到单项参数，暂无可用组合" else null
                if (note != null) Text(note, color = colors.onSecondaryContainer, fontSize = 13.sp, lineHeight = 19.sp)
                if (caps != null) MediaParameterControls(s, caps, enabled && !s.querying && !caps.viewOnly)
                else if (note == null) {
                    val prompt = when {
                        s.initialLoading -> "读取中…"
                        s.querying -> if (s.table) "正在读取参数…" else "正在搜索参数…"
                        s.table -> "读取${s.title}参数"
                        s.agent == null -> "选择查询模型"
                        else -> "搜索${s.title}参数 · 可能计费"
                    }
                    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(14.dp)).background(colors.bubble)
                        .clickable(enabled && s.canChoose, role = Role.Button) { s.lookup() }, contentAlignment = Alignment.Center) {
                        Text(prompt, color = colors.onSecondaryContainer, fontSize = 14.sp, lineHeight = 20.sp)
                    }
                }
            }
        }
    }
}
