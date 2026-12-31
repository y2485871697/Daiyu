package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy

/** A completed block's budget stays unchanged while later blocks reveal. */
internal fun markdownVisibility(parent: State<Int>, start: Int, length: Int): State<Int> =
    derivedStateOf(structuralEqualityPolicy()) { (parent.value - start).coerceIn(0, length) }

@Composable
internal fun rememberMarkdownVisibility(parent: State<Int>, start: Int, length: Int): State<Int> =
    remember(parent, start, length) { markdownVisibility(parent, start, length) }

// Required height belongs to the text, wrap constraints, fonts and ink, not the list origin.
// Derive only the pixel threshold, lazily: a moving fence still gets a fresh comparison,
// but doesn't call TextMeasurer again. No coordinates, paragraph or paint grant are retained.
internal class MarkdownCandidateFit(measureHeight: () -> Int?) {
    private val required = derivedStateOf(structuralEqualityPolicy(), measureHeight)

    fun fits(available: Float, attached: Boolean): Boolean = available == Float.POSITIVE_INFINITY ||
        attached && required.value?.let { it <= available + .01f } == true
}
