package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.domain.RunStatus

/** A first layout (or a direction change) can reach an already published body
 * without a page ticket. This mount-local proof is not a cached or queued plan.
 * The normal projection lookup still runs; never parse or fetch another row here. */
internal class UnplannedArchiveRow private constructor(
    private val markdown: PreparedHistoryMarkdown,
    private val turn: ChatTurnUi.Assistant,
    val row: Int,
) {
    fun prose(owner: PreparedHistoryMarkdown?, reply: ChatTurnUi.Assistant,
        section: AssistantWorkflowContent, inputs: List<MarkdownTypingSource>, projection: MarkdownProjection): ArchiveProse? {
        if (owner !== markdown || reply !== turn || !section.isSingleArchiveProse(turn)) return null
        val item = section.body.single() as MessageContentUi.Text
        val input = inputs.singleOrNull() ?: return null
        if (item.itemId != input.id || item.text !== input.text || item.markdownWindow != null ||
            !markdown.ownsOrdinaryBlocks(item.text, projection.blocksAt(0))) return null
        return ArchiveProse.prepare(inputs, projection)
    }

    companion object {
        fun at(content: IndexedChatHistory.Content, owner: PreparedHistoryMarkdown?, row: Int): UnplannedArchiveRow? {
            if (owner == null || content.timeline.isNotEmpty()) return null
            val turn = content.turns.singleOrNull() as? ChatTurnUi.Assistant ?: return null
            if (!turn.completedArchiveProse()) return null
            return UnplannedArchiveRow(owner, turn, row)
        }
    }
}

internal val LocalUnplannedArchiveRow = staticCompositionLocalOf<UnplannedArchiveRow?> { null }

private fun ChatTurnUi.Assistant.completedArchiveProse() = !isStreaming && status == RunStatus.COMPLETED &&
    !workflowPrefixSealed && !stopRequested && reconnectSource == null

internal fun AssistantWorkflowContent.isSingleArchiveProse(turn: ChatTurnUi.Assistant) =
    turn.completedArchiveProse() && sections.isEmpty() && pending.isEmpty() && work == null &&
        steps.isEmpty() && leading.isEmpty() && body.singleOrNull() is MessageContentUi.Text

/** Text coordinates only, not layout geometry. Width, fonts, selection and paint remain
 * owned by the mounted native leaves. No mutable state is shared across lazy remounts. */
internal class ArchiveProse private constructor(
    private val source: MarkdownTypingSource,
    val blocks: List<MarkdownBlock>,
    val ends: List<Int>,
    val slots: List<Triple<MarkdownBlock, Int, Int>>,
) {
    fun bind(owner: Long) = Mount(this, owner)

    /** One immutable display limit and a fresh receipt for this visit. No frame,
     * grapheme cursor, per-part budget, admission channel or playback owner. */
    class Mount internal constructor(val prose: ArchiveProse, override val diagnosticOwner: Long) : MarkdownPresentation {
        private val source = prose.source
        private val full = object : State<Int> { override val value = prose.ends.last() }
        private var ink: MarkdownInk? = null
        private var published by mutableStateOf(false)
        private var installed = false
        private var painted by mutableStateOf(false)
        private var leaves = 0
        private val allLeaves = (1 shl prose.ends.size) - 1

        override fun limit(id: String) = if (id == source.id) full.value else 0
        override fun visibility(id: String) = if (id == source.id) full else hiddenMarkdownVisibility
        override fun hasSource(id: String, text: String, window: MarkdownSourceWindow?) =
            id == source.id && window == null && text === source.text
        override fun ready(id: String, text: String, window: MarkdownSourceWindow?) = hasSource(id, text, window)
        override fun existingInk(id: String) = if (id == source.id) ink else null
        fun inkFor(id: String): MarkdownInk {
            check(id == source.id)
            return ink ?: MarkdownInk(full.value, source, this).also { ink = it }
        }
        override fun bodyInkComplete() = ink?.covers(source, full.value) == true
        // Presentation is independent of whether lazy subcomposition needed to install
        // any leaves. Never block scrolling or await off-screen paints to settle.
        override val settled get() = published
        override fun settledAtVisibleFrontier() = published
        override fun presented(id: String) { if (id == source.id) published = true }
        override fun applied(id: String, visible: Int) {
            if (id == source.id && visible == full.value) installed = true
        }
        override fun wasDrawn(id: String, text: String, window: MarkdownSourceWindow?) =
            hasSource(id, text, window) && published && painted

        // Only native text draws reach this callback. A lazy outer segment may have
        // been measured from known geometry, or painted only some of its leaves.
        fun paintedLeaf(owner: MarkdownInk, offset: Int, length: Int) {
            if (leaves == allLeaves || owner !== ink || !installed || !published || length <= 0) return
            val i = prose.ends.binarySearch(offset + length)
            if (i < 0 || offset != (if (i == 0) 0 else prose.ends[i - 1])) return
            leaves = leaves or (1 shl i)
            if (leaves == allLeaves) {
                painted = true
                // Outer drawWithContent can run before nested render nodes. Do not
                // force a second paint, nor guess completion from a layout cursor.
                if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                    app.daiyu.android.diagnostics.ChatGeometryTrace.sample("archive_prose_painted",
                        "owner" to diagnosticOwner, "leaves" to prose.ends.size,
                        "feedback_bound" to (owner.onGlyphDrawn != null))
                }
            }
        }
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
            if (display.isEmpty() || ends.size != blocks.size || ends.last() != display.length) return null
            val slots = if (blocks.size == 1 && blocks.first() is MarkdownBlock.Paragraph) emptyList()
                else blocks.mapIndexed { i, block ->
                    val start = if (i == 0) 0 else ends[i - 1]
                    Triple(block, start, ends[i] - start)
                }
            return ArchiveProse(source, blocks, ends, slots)
        }
    }
}
