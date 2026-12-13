package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp

internal val ComposerExitLift = 8.dp

/** Keep the last glyph layout, not a second editor or a bitmap on every keystroke. */
internal class ComposerTextExit {
    var layout: TextLayoutResult? = null
    var viewportHeight = 0
    private var submitted by mutableStateOf<Frame?>(null)

    fun submit(state: ComposerUi, references: ComposerReferences) {
        val text = references.text
        val current = layout ?: return
        if (text.isEmpty() || current.layoutInput.text.text != text || viewportHeight == 0) return
        val overflow = (current.size.height - viewportHeight).coerceAtLeast(0)
        val scroll = if (overflow == 0) 0f else
            (current.getCursorRect(references.toVisible(state.selectionEnd)).bottom - viewportHeight).coerceIn(0f, overflow.toFloat())
        submitted = Frame(state.draftOwnerKey, current, viewportHeight, scroll)
    }

    @Composable
    fun outgoing(state: ComposerUi, active: Boolean): Frame? {
        val frame = submitted ?: return null
        // Only animate a handoff. A rejected send keeps the original draft; a queued
        // supplement may leave it in place until its receipt arrives.
        val current = active && state.draftOwnerKey == frame.owner
        if (!current || state.text.isNotEmpty()) {
            if (!current || !state.supplementPending || layout !== frame.layout) {
                SideEffect { if (submitted === frame) submitted = null }
            }
            return null
        }
        LaunchedEffect(frame) {
            frame.progress.animateTo(1f, tween(180, easing = FastOutSlowInEasing))
            if (submitted === frame) submitted = null
        }
        return frame
    }

    class Frame(
        val owner: String?,
        val layout: TextLayoutResult,
        private val height: Int,
        private val scroll: Float,
    ) {
        val progress = Animatable(0f)

        // The editor is bottom-aligned inside animateContentSize. Retain its old
        // baseline as the live field shrinks, then lift the ink with the chips.
        val draw = Modifier.drawWithContent {
            val fraction = progress.value
            val top = size.height - height - ComposerExitLift.toPx() * fraction
            clipRect(top = top, bottom = top + height) {
                drawText(layout, topLeft = Offset(0f, top - scroll), alpha = 1f - fraction)
            }
            drawContent()
        }.graphicsLayer { alpha = (progress.value * 2f - 1f).coerceIn(0f, 1f) }
    }
}
