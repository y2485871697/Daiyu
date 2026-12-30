package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownText
import kotlinx.coroutines.flow.collectLatest

// Keep the window outside the lazy row and the disclosure exit. There is intentionally
// no second reveal, no typing feedback and no admission receipt in this reader.
internal val LocalReasoningReader = staticCompositionLocalOf<ReasoningReader?> { null }
internal data class ThoughtPart(val text: String, val markdown: Boolean, val blocks: List<MarkdownBlock>? = null)
internal data class ThoughtPage(val parts: List<ThoughtPart>, val state: String)
internal class ReasoningReader {
    var page by mutableStateOf<State<ThoughtPage>?>(null)
}

@Composable
internal fun ReasoningReader.Window() {
    val source = page ?: return
    key(source) {
        val snapshot = source.value
        val accent = conversationColors().accent
        val handler = LocalUriHandler.current
        // Already painted prefixes are display coordinates, not Markdown. In particular,
        // parsing them again would strip literal stars inside code or expose buffered text.
        val parts = snapshot.parts.map { part ->
            if (!part.markdown) AnnotatedString(part.text) else {
                val blocks = part.blocks ?: rememberMarkdownProjection(listOf(part.text))
                    ?.takeIf { it.sources.singleOrNull() == part.text }?.blocksAt(0)
                remember(blocks, accent, handler) {
                    if (blocks == null) AnnotatedString("") else
                        annotateMarkdownSpans(MarkdownText.renderBlocks(blocks), accent) { url ->
                            if (MarkdownText.isSafeLink(url)) runCatching { handler.openUri(url) }
                        }
                }
            }
        }
        val body = buildAnnotatedString {
            parts.forEach { part ->
                if (part.isNotEmpty()) {
                    if (length > 0) append("\n\n")
                    append(part)
                }
            }
        }
        val copyText = snapshot.parts.joinToString("\n\n") { it.text }
        ToolOutputDialog(ToolDisclosureUi("思考全文", copyText), onDismiss = { page = null },
            titleOverride = "思考全文", plainText = true, thoughtState = snapshot.state, thoughtBody = body)
    }
}

// A change in the scroll range is NOT a user scroll. Only user movement can
// drop the tail lock. Never start overlapping smooth scrolls on token arrival.
@Composable
internal fun FollowThoughtTail(scroll: ScrollState) {
    val dragging by scroll.interactionSource.collectIsDraggedAsState()
    var follow by remember(scroll) { mutableStateOf(true) }
    LaunchedEffect(scroll) {
        var previous = scroll.value
        snapshotFlow { Triple(scroll.value, scroll.maxValue, dragging || scroll.isScrollInProgress) }
            .collectLatest { (offset, end, touching) ->
                if (end == Int.MAX_VALUE) return@collectLatest
                if (offset >= end) follow = true
                else if (offset < previous || touching && dragging) follow = false
                previous = offset
                if (!touching && follow && offset < end) scroll.scrollTo(end)
            }
    }
}

// Measure the normal Markdown body without truncating the document. Only the
// trailing three lines occupy chat space. The popup owns its own scroll state.
internal fun Modifier.thoughtPreview() = clipToBounds().drawWithCache {
    // Mask the viewport, not the translated document, padding or card surface.
    // Half a line of tolerance covers font metrics and integer line rounding.
    if (size.height < 26.sp.toPx() * 2.5f) {
        onDrawWithContent { drawContent() }
    } else {
        // HTML .window.fade: #0004 at 0%, #000b at 31%, opaque from 68%.
        val fade = Brush.verticalGradient(
            0f to Color(0x44000000), .31f to Color(0xBB000000), .68f to Color.Black, 1f to Color.Black,
        )
        val bounds = Rect(0f, 0f, size.width, size.height)
        val paint = Paint()
        onDrawWithContent {
            val canvas = drawContext.canvas
            canvas.saveLayer(bounds, paint)
            try {
                drawContent()
                drawRect(fade, blendMode = BlendMode.DstIn)
            } finally {
                canvas.restore()
            }
        }
    }
}.layout { measurable, constraints ->
    // A finite parent (short screen or embedded workflow) can otherwise truncate
    // the paragraph before we select its tail, clipping two half-lines instead.
    val child = measurable.measure(constraints.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
    val height = minOf(child.height, 26.sp.roundToPx() * 3).coerceIn(constraints.minHeight, constraints.maxHeight)
    layout(child.width, height) { child.placeRelative(0, height - child.height) }
}
