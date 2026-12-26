package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextLayoutResult

private const val MEASURED_PREFIX_REFRESH_CHARS = 384

/** Only layout boundaries are added; reveal offsets, links, selection and copied text stay native. */
internal class StreamingWordWrap(private val reuseMeasuredPrefix: Boolean = true) {
    private var previous = ""
    private var breaks = emptyList<Int>()
    val lineBreaks: List<Int> get() = breaks
    private var measured: MeasuredPrefix? = null

    private data class MeasuredPrefix(
        val text: String,
        val cuts: List<Int>,
        val starts: List<Int>,
        val layout: TextLayoutResult,
    )

    fun plan(body: AnnotatedString, painted: Int, measure: (AnnotatedString) -> TextLayoutResult): AnnotatedString {
        val paintedPrefix = if (body.text.startsWith(previous)) painted.coerceIn(0, previous.length) else 0
        // Without a possible locked cut the first native input is exactly body. A single
        // full line has no natural starts; a single measured suffix would not suffice.
        val uncut = if (breaks.isEmpty() || paintedPrefix == 0) measure(body) else null
        if (uncut?.lineCount == 1) {
            previous = body.text
            breaks = emptyList()
            measured = null
            return body
        }
        val graphemes = MarkdownTextBoundaries(body.text)
        val anchor = graphemes.end(paintedPrefix)
        val locked = breaks.takeWhile { it < anchor }.toMutableList()
        fun annotated(cuts: List<Int>, from: Int = 0): AnnotatedString {
            val input = if (from == 0) body else body.subSequence(from, body.length)
            if (cuts.isEmpty() || cuts.last() <= from) return input
            return AnnotatedString.Builder(input).apply {
                var start = from
                for (end in cuts) if (end > from) {
                    addStyle(ParagraphStyle(), start - from, end - from)
                    start = end
                }
            }.toAnnotatedString()
        }
        val plain = reuseMeasuredPrefix && body.spanStyles.isEmpty() && body.paragraphStyles.isEmpty() &&
            body.getLinkAnnotations(0, body.length).isEmpty()
        fun boundaries(cuts: List<Int>): List<Int> {
            // Each explicit cut closes a native paragraph. Reuse only the prefix whose
            // text and explicit cuts match the preceding native layout. A newly locked
            // line is not evidence that it was measured as a separate paragraph before.
            val prior = measured?.takeIf { plain && !it.layout.multiParagraph.intrinsics.hasStaleResolvedFonts }
            var from = 0
            if (prior != null) for (i in 0 until minOf(cuts.size, prior.cuts.size)) {
                if (cuts[i] != prior.cuts[i]) break
                from = cuts[i]
            }
            if (from != 0 && (prior == null || !body.text.regionMatches(0, prior.text, 0, from) ||
                    graphemes.floor(from) != from || cuts.last() - from >= MEASURED_PREFIX_REFRESH_CHARS)) from = 0
            val layout = if (cuts.isEmpty() && uncut != null) uncut else measure(annotated(cuts, from))
            val starts = buildList {
                if (from != 0) {
                    prior?.starts?.forEach { if (it < from) add(it) }
                    // A previous boundary exactly at the cut is already represented by cuts.
                }
                for (line in 1 until layout.lineCount) {
                    val i = from + layout.getLineStart(line)
                    if (i in 1 until body.length && body[i - 1] != '\n' && graphemes.floor(i) == i) add(i)
                }
            }
            // Keep one full font witness, not a growing chain of partial layouts. Refresh
            // it when a meaningful new prefix has locked or its resolved fonts go stale.
            if (from == 0) measured = if (plain && cuts.isNotEmpty())
                MeasuredPrefix(body.text, cuts.toList(), starts, layout) else null
            return starts
        }
        var natural = boundaries(locked)
        // An incomplete word can span two network chunks. Do not move its already drawn beginning.
        if (anchor in 1 until body.length && natural.any { it < anchor && it !in locked }) {
            locked.add(anchor)
            natural = boundaries(locked)
        }
        previous = body.text
        breaks = (locked + natural).distinct().sorted()
        return annotated(breaks)
    }
}
