package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Constraints
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.ui.components.captureForTopBar
import app.daiyu.android.ui.components.rememberTopBarBackdrop
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import kotlin.math.max

@Composable
internal fun ChatComposerSurface(backdrop: LayerBackdrop? = null, modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit) {
    ChatGlassSurface(backdrop, modifier) {
        Column(Modifier.fillMaxWidth().testTag("chat-composer-surface"), content = content)
    }
}

/** Shared title/editor glass. Only the background layer samples the scrolling messages. */
@Composable
internal fun ChatGlassSurface(backdrop: LayerBackdrop?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val background = MiuixTheme.colorScheme.background
    val dark = background.luminance() < 0.3f
    val shape = RoundedCornerShape(22.dp)
    val tint = (if (dark) Color(0xFF1F1C29) else Color(0xFFF1EFF5)).copy(alpha = if (dark) .36f else .32f)
    // Keep the appearance of tinted glass over an empty chat without exposing unblurred text.
    val fill = if (backdrop == null) tint.compositeOver(background) else tint
    val blur = if (backdrop == null) Modifier else Modifier.textureBlur(
        backdrop = backdrop, shape = shape, blurRadius = 24f,
        colors = BlurColors(blendColors = emptyList(), saturation = 1.35f),
    )
    Box(modifier.fillMaxWidth().clip(shape)) {
        Box(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        }.then(blur).background(fill))
        content()
    }
}

/** Accessibility action and spacing; the surface owns the touch gesture. */
@Composable
internal fun ComposerWorkspaceAccessibilityStrip(onOpenWorkspace: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(12.dp).testTag("chat-workspace-gesture-area")
        .semantics {
            contentDescription = "会话工作区"
            onClick(label = "打开会话工作区") { onOpenWorkspace(); true }
        })
}

/** A passive ancestor sees pointers split across the strip, editor and controls. */
internal class WorkspacePullUpPointers {
    var editor: androidx.compose.ui.layout.LayoutCoordinates? = null
    var summary: androidx.compose.ui.layout.LayoutCoordinates? = null
    var rejected: Boolean = false
        private set
    // A down on the parameter summary belongs to detach, even with an empty draft.
    fun reserveMediaDrag() { rejected = true }
    fun update(previouslyPressed: Int, pointerCount: Int) {
        if (previouslyPressed == 0) rejected = false
        if (pointerCount > 1) rejected = true
    }
}

internal fun Modifier.observeWorkspacePointers(pointers: WorkspacePullUpPointers): Modifier = pointerInput(pointers) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            pointers.update(event.changes.count { it.previousPressed }, event.changes.size)
        }
    }
}

@Composable
internal fun Modifier.workspacePullUpGesture(
    pointers: WorkspacePullUpPointers,
    enabled: Boolean = true,
    onOpenWorkspace: () -> Unit,
): Modifier {
    val latestOpenWorkspace by rememberUpdatedState(onOpenWorkspace)
    return pointerInput(pointers, enabled) {
        if (!enabled) return@pointerInput
        val threshold = max(48.dp.toPx(), viewConfiguration.touchSlop * 3f)
        awaitEachGesture {
            // Observe Initial across the surface; leave taps and long presses to child controls.
            val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Initial)
            val origin = down.position
            var upward = false
            var rejected = false
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                if (pointers.rejected || change == null || event.changes.size != 1 || event.changes.any { it.isConsumed }) rejected = true
                if (change != null) {
                    val delta = change.position - origin
                    if (!upward && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) rejected = true
                    if (!upward && !rejected && delta.getDistance() > viewConfiguration.touchSlop) {
                        if (-delta.y > abs(delta.x) * 1.5f) upward = true else rejected = true
                    }
                    if (abs(delta.x) > threshold || delta.y > viewConfiguration.touchSlop) rejected = true
                    if (!rejected && upward) {
                        change.consume()
                        if (event.type == PointerEventType.Release && !change.pressed && change.previousPressed &&
                            -delta.y >= threshold && -delta.y > abs(delta.x) * 1.5f) latestOpenWorkspace()
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }
}

private class MessageLayerContent(private val messages: @Composable (Dp, Dp) -> Unit) {
    private var top = Dp.Unspecified
    private var bottom = Dp.Unspecified
    private var content: (@Composable () -> Unit)? = null

    fun forInsets(topInset: Dp, bottomInset: Dp): @Composable () -> Unit {
        content?.let { if (top == topInset && bottom == bottomInset) return it }
        val next: @Composable () -> Unit = { messages(topInset, bottomInset) }
        top = topInset
        bottom = bottomInset
        content = next
        return next
    }
}

@Composable
internal fun ChatConversationLayers(
    modifier: Modifier = Modifier,
    messages: @Composable (Dp) -> Unit,
    composer: @Composable (LayerBackdrop?) -> Unit,
) = ChatConversationLayers(modifier, header = null, messages = { _, bottom -> messages(bottom) }, composer = composer)

/** A single capture, attached to the scrolling content only. */
internal class ChatMessageBackdrop(layer: LayerBackdrop?, background: Color) {
    val capture = Modifier.captureForTopBar(layer).background(background)
}

@Composable
internal fun ChatConversationLayers(
    modifier: Modifier = Modifier,
    header: (@Composable (LayerBackdrop?) -> Unit)?,
    messages: @Composable (topInset: Dp, bottomInset: Dp) -> Unit,
    composer: @Composable (LayerBackdrop?) -> Unit,
) = ChatConversationLayers(modifier, header, messages = { top, bottom, source ->
    Box(Modifier.fillMaxSize().then(source.capture)) { messages(top, bottom) }
}, composer = composer)

// Capture the body *inside* remember. A tracked lambda supplied by the caller can
// otherwise update its block in place and restart a bar on each message publication,
// even when the SubcomposeLayout host and the lambda identity have not changed.
@Composable
internal fun rememberChatBar(vararg inputs: Any?,
    create: () -> (@Composable (LayerBackdrop?) -> Unit),
): @Composable (LayerBackdrop?) -> Unit = remember(*inputs) { create() }

/** Measure both bars first, then share the message capture with them. */
@Composable
internal fun ChatConversationLayers(
    modifier: Modifier = Modifier,
    header: (@Composable (LayerBackdrop?) -> Unit)?,
    messages: @Composable (topInset: Dp, bottomInset: Dp, source: ChatMessageBackdrop) -> Unit,
    floatingContent: (@Composable () -> Unit)? = null,
    composer: @Composable (LayerBackdrop?) -> Unit,
) {
    val backdrop = rememberTopBarBackdrop()
    val background = MiuixTheme.colorScheme.background
    // An actual bar change belongs to that slot, not to the other bar or the list.
    // Children still request measurement normally, including an editor height change.
    val currentHeader = rememberUpdatedState(header)
    val currentEditor = rememberUpdatedState(composer)
    val headerContent: @Composable () -> Unit = remember(backdrop) {
        { Box(Modifier.fillMaxWidth()) { currentHeader.value?.invoke(backdrop) } }
    }
    val editorContent: @Composable () -> Unit = remember(backdrop) {
        { Box(Modifier.fillMaxWidth()) { currentEditor.value(backdrop) } }
    }
    // Keep the capture and the subcomposition keyed by their actual inputs.
    // Read new messages inside the messages slot, never in the bar measure pass.
    val currentMessages = androidx.compose.runtime.rememberUpdatedState(messages)
    val messageContent = remember(backdrop, background) {
        val source = ChatMessageBackdrop(backdrop, background)
        MessageLayerContent { topInset, bottomInset -> currentMessages.value(topInset, bottomInset, source) }
    }
    // Keep a restart boundary between the message relay and SubcomposeLayout.
    // Re-entering the latter forces *all* slots to recompose, even at identical
    // insets. Header presence, a floating panel or a new backdrop still reaches it.
    MeasuredChatLayers(modifier, header != null, headerContent, editorContent, messageContent, floatingContent)
}

@Composable
private fun MeasuredChatLayers(
    modifier: Modifier,
    hasHeader: Boolean,
    headerContent: @Composable () -> Unit,
    editorContent: @Composable () -> Unit,
    messageContent: MessageLayerContent,
    floatingContent: (@Composable () -> Unit)?,
) {
    ReplayFrameProbe.point(ReplayFrameProbe.Work.LAYER_HOST)
    SubcomposeLayout(modifier.fillMaxSize()) { constraints ->
        val layerStart = ReplayFrameProbe.beginSample()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val overlayConstraints = constraints.copy(minWidth = width, minHeight = 0)
        val bar = if (!hasHeader) null else subcompose("header", headerContent).single().measure(overlayConstraints)
        val editor = subcompose("composer", editorContent).single().measure(overlayConstraints)
        val topInset = (bar?.height ?: 0).toDp()
        val bottomInset = editor.height.toDp()
        val content = subcompose("messages", messageContent.forInsets(topInset, bottomInset))
            .single().measure(Constraints.fixed(width, height))
        // The optional floating layer never participates in either the chat or editor insets.
        val floatTop = bar?.height ?: 0
        val floatHeight = (height - editor.height - floatTop).coerceAtLeast(0)
        val floating = floatingContent?.let { panel ->
            subcompose("media-parameters", panel).single().measure(Constraints.fixed(width, floatHeight))
        }
        ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.LAYER_MEASURE, layerStart)
        layout(width, height) {
            content.placeRelative(0, 0)
            floating?.placeRelative(0, floatTop)
            bar?.placeRelative(0, 0)
            editor.placeRelative(0, height - editor.height)
        }
    }
}
