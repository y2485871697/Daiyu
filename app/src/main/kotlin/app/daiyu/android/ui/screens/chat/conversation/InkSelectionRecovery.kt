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

/** One native container, one outstanding hold. Retain the actual selectable
 * input and local word only, never a press, text layout, ink or draw receipt. */
internal class RichSelectionRequests {
    var epoch by mutableIntStateOf(0)
        private set
    private var pending: Request? = null

    class Request(private val target: AnnotatedString, private val word: TextRange, val started: Long) {
        fun rangeIn(texts: List<CharSequence>): TextRange? {
            // Native global offsets include list markers, not Markdown syntax or invented newlines.
            val index = texts.indices.singleOrNull { texts[it] === target }
                ?: texts.indices.singleOrNull { texts[it] == target } ?: return null
            var start = 0
            for (i in 0 until index) start += texts[i].length
            return TextRange(start + word.start, start + word.end)
        }
    }

    fun request(target: AnnotatedString, word: TextRange, started: Long) {
        pending = Request(target, word, started)
        epoch++
    }

    fun cancel() { pending = null }

    fun take(version: Int): Request? {
        if (version != epoch) return null
        val request = pending
        pending = null
        return request
    }
}

/** A placed ink leaf can still receive a native long press with no selectable texts.
 * Rebind just this body's BasicTexts, after the native gesture has finished. */
internal class InkSelectionRecovery(private val state: SelectionState) {
    private val requests = RichSelectionRequests()
    val epoch: Int get() = requests.epoch
    fun cancelPending() = requests.cancel()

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
        requests.request(target, word, press.started)
    }

    @Composable
    fun RestoreAfterPlacement() {
        val version = epoch
        if (version == 0) return
        LaunchedEffect(version) {
            withFrameNanos { }
            val request = requests.take(version) ?: return@LaunchedEffect
            if (state.selectedTexts.any { it.isNotEmpty() }) return@LaunchedEffect
            val texts = state.getSelectableTexts()
            val range = request.rangeIn(texts)
            if (range != null) state.select(range)
            ChatGeometryTrace.record("chat_text_selection_press", "surface" to "INK_RECOVERY",
                "down_uptime_ms" to request.started, "registered" to texts.size, "matched" to (range != null),
                "selected_after" to state.selectedTexts.any { it.isNotEmpty() })
        }
    }
}
