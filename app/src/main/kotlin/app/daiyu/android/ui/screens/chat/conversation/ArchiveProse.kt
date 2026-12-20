package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.mutableStateOf
import app.daiyu.android.MarkdownBlock

/** Text coordinates only, not layout geometry. Width, fonts, selection and paint remain
 * owned by the mounted native leaves. No mutable state is shared across lazy remounts. */
internal class ArchiveProse private constructor(
    private val part: MarkdownTypingPart,
    val blocks: List<MarkdownBlock>,
    val ends: List<Int>,
    val slots: List<Triple<MarkdownBlock, Int, Int>>,
) {
    fun bind(owner: Long): MarkdownReveal {
        // This is the same full initial baseline as the live machine's first update.
        // It owes presentation AND an actual draw; do not seed either receipt.
        val target = MarkdownTypingTarget(listOf(part), part.length, streaming = false, terminal = true, paceTerminal = true)
        val frame = mutableStateOf(MarkdownTypingFrame(target, target.total))
        val publication = MarkdownPaintPublication(initialSources = listOf(part.source), diagnosticOwner = owner)
        publication.start(target)
        val budgets = MarkdownRevealBudgets(mutableStateOf(target), frame, publication)
        return MarkdownReveal(target, frame, exact = true, budgets = budgets, publication = publication, inkEnabled = true,
            diagnosticOwner = owner, archiveProse = this)
    }

    companion object {
        fun prepare(inputs: List<MarkdownTypingSource>, projection: MarkdownProjection): ArchiveProse? {
            val source = inputs.singleOrNull() ?: return null
            if (source.window != null || projection.windows.isNotEmpty() || projection.parser !== defaultMarkdownParser ||
                projection.sources.singleOrNull() !== source.text) return null
            val blocks = projection.blocksAt(0) ?: return null
            // One leaf per top-level block, with no nested, media or window offsets.
            // The cap bounds speculative metadata, never the number of displayed blocks.
            if (blocks.size !in 1..16 || blocks.any {
                    it !is MarkdownBlock.Heading && (it !is MarkdownBlock.Paragraph || it.video != null)
                }) return null
            val display = projection.displayTextAt(0)
            val ends = markdownLeafEnds(blocks)
            if (display.isEmpty() || ends.lastOrNull() != display.length) return null
            val slots = if (blocks.size == 1 && blocks.first() is MarkdownBlock.Paragraph) emptyList()
                else blocks.mapIndexed { i, block ->
                    val start = if (i == 0) 0 else ends[i - 1]
                    Triple(block, start, ends[i] - start)
                }
            return ArchiveProse(MarkdownTypingPart(source, display.length, display), blocks, ends, slots)
        }
    }
}
