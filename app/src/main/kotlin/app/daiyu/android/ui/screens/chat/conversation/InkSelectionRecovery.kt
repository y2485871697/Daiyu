package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import app.daiyu.android.diagnostics.ChatGeometryTrace

/** A placed ink leaf can still receive a native long press with no selectable texts.
 * Rebind just this body's BasicTexts, after the native gesture has finished. */
internal class InkSelectionRecovery(private val state: SelectionState) {
    var epoch by mutableIntStateOf(0)
        private set
    private class Request(val target: AnnotatedString, val word: TextRange, val started: Long)
    private var pending: Request? = null

    fun cancelPending() { pending = null }

    fun afterHold(press: SelectionPress) {
        val layout = press.inkLayout?.value ?: return
        if (!press.inside || press.hadSelection || press.feedback || press.upConsumed != true ||
            press.rebound || press.detached || press.cancelled || state.selectedTexts.any { it.isNotEmpty() }) return
        val target = press.input ?: return
        if (target.isEmpty() || layout.layoutInput.text != target || layout.lineCount == 0) return
        if (state.getSelectableTexts().isNotEmpty()) return
        val point = press.position
        val line = layout.getLineForVerticalPosition(point.y)
        if (point.x < layout.getLineLeft(line) || point.x >= layout.getLineRight(line)) return
        val offset = layout.getOffsetForPosition(point).coerceAtMost(target.lastIndex)
        val word = layout.getWordBoundary(offset)
        if (word.collapsed) return
        pending = Request(target, word, press.started)
        epoch++
    }

    @Composable
    fun RestoreAfterPlacement() {
        val version = epoch
        if (version == 0) return
        LaunchedEffect(version) {
            withFrameNanos { }
            if (version != epoch) return@LaunchedEffect
            val request = pending ?: return@LaunchedEffect
            pending = null
            if (state.selectedTexts.any { it.isNotEmpty() }) return@LaunchedEffect
            // Native global offsets include list markers, not Markdown syntax or invented newlines.
            val texts = state.getSelectableTexts()
            val target = request.target
            val index = texts.indices.singleOrNull { texts[it] === target }
                ?: texts.indices.singleOrNull { texts[it] == target }
            if (index != null) {
                var start = 0
                for (i in 0 until index) start += texts[i].length
                state.select(TextRange(start + request.word.start, start + request.word.end))
            }
            ChatGeometryTrace.record("chat_text_selection_press", "surface" to "INK_RECOVERY",
                "down_uptime_ms" to request.started, "registered" to texts.size, "matched" to (index != null),
                "selected_after" to state.selectedTexts.any { it.isNotEmpty() })
        }
    }
}
