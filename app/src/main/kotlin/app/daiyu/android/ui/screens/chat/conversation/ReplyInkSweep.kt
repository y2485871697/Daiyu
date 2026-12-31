package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult

/** One foreground body batch, in projected offsets. Only intersecting draw layers
 * observe its clock. No animation coroutine, layout cursor or feedback queue. */
internal class ReplyInkSweep(val start: Int, val end: Int, private val durationMs: Int,
    private val firstEnd: Int, private val secondEnd: Int) {
    private var ageNanos by mutableLongStateOf(0L)
    private val lifetime = (durationMs + if (secondEnd < end) 2 * GAP_MS else 0) * 1_000_000L
    private val layer = Paint()

    fun frame(delta: Long): Boolean {
        ageNanos = (ageNanos + delta.coerceAtLeast(0L)).coerceAtMost(lifetime)
        return ageNanos < lifetime
    }
    fun finish() { ageNanos = lifetime }

    fun progress(at: Int): Float {
        val row = when { at < firstEnd -> 0; at < secondEnd -> 1; else -> 2 }
        return ((ageNanos / 1_000_000f - GAP_MS * row) / durationMs).coerceIn(0f, 1f)
    }

    // Return only the contiguous prefix covered by real ink. While the mask
    // still hides any of a row, withhold that row's receipt, including its LF.
    fun draw(scope: ContentDrawScope, layout: TextLayoutResult, offset: Int, whole: Int): Int {
        val from = (start - offset).coerceAtLeast(0)
        if (from > 0) scope.clipPath(layout.getPathForRange(0, from)) { scope.drawContent() }
        var painted = from
        var pos = from
        while (pos < whole) {
            val line = layout.getLineForOffset(pos)
            val until = layout.getLineEnd(line).coerceIn(pos + 1, whole)
            val p = progress(offset + pos)
            if (p <= 0f) break
            val path = layout.getPathForRange(pos, until)
            val bounds = path.getBounds()
            // A selected newline can extend to the paragraph edge. Sweep the
            // text width, not the remaining whitespace in the viewport.
            val left = maxOf(bounds.left, layout.getLineLeft(line))
            val right = minOf(bounds.right, layout.getLineRight(line))
            val width = right - left
            val front = p * 1.4f
            scope.clipPath(path) {
                if (p >= 1f || width <= 0f) scope.drawContent() else {
                    val canvas = drawContext.canvas
                    canvas.saveLayer(bounds, layer)
                    try {
                        scope.drawContent()
                        // Same 0 / 21 / 40 percent stops as the offline B preview.
                        val mask = Brush.horizontalGradient(0f to Color.Black, .525f to Color(0x73000000),
                            1f to Color.Transparent, startX = left + (front - .4f) * width, endX = left + front * width)
                        drawRect(mask, blendMode = BlendMode.DstIn)
                    } finally { canvas.restore() }
                }
            }
            // Require positive coverage even at the far edge (allow for 8-bit alpha rounding).
            if (painted == pos && front >= 1.01f) painted = until
            pos = until
        }
        return painted
    }

    companion object {
        private const val GAP_MS = 10
        fun begin(start: Int, pace: ReplyLinePacing): ReplyInkSweep? {
            val end = pace.pulseAt
            return when (pace.mode) {
                ReplyLinePacing.Mode.CHARACTER -> null
                ReplyLinePacing.Mode.FAST -> if (pace.hasLineBacklog) ReplyInkSweep(start, end, 40, end, end) else null
                ReplyLinePacing.Mode.LINE -> ReplyInkSweep(start, end, 58, end, end)
                ReplyLinePacing.Mode.BATCH -> ReplyInkSweep(start, end, 58, pace.firstLineEnd, pace.secondLineEnd)
            }
        }
    }
}
