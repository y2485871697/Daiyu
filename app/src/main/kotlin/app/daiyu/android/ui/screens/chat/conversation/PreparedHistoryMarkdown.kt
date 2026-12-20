package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.MarkdownSourceDocument
import app.daiyu.android.MarkdownSourceWindow

internal val LocalPreparedHistoryMarkdown = staticCompositionLocalOf<PreparedHistoryMarkdown?> { null }

/** Owned by the open archive, not the evictable streaming parser cache. */
internal class PreparedHistoryMarkdown(turns: List<ChatTurnUi>, sharing: ArchiveSources?, checkActive: () -> Unit) {
    constructor(turns: List<ChatTurnUi>, checkActive: () -> Unit) : this(turns, null, checkActive)
    private val blocks = mutableMapOf<String, List<MarkdownBlock>>()
    private val documents = mutableMapOf<String, MarkdownSourceDocument>()
    init {
        fun add(text: String, window: MarkdownSourceWindow? = null) {
            checkActive()
            if (window != null) documents.getOrPut(window.source) {
                fun parse() = MarkdownParser.parseDocument(window.source, false, checkActive)
                sharing?.document(window.source, ::parse) ?: parse()
            } else blocks.getOrPut(text) {
                fun parse() = markdownProjectionCache.getBlocks(text, defaultMarkdownParser) ?: MarkdownParser.parse(text, checkActive)
                sharing?.blocks(text, ::parse) ?: parse()
            }
        }
        for (turn in turns.filterIsInstance<ChatTurnUi.Assistant>()) {
            val workflow = turn.workflowContent()
            for (item in workflow.leading + workflow.steps + workflow.body + workflow.pending + turn.reconnectSource?.content.orEmpty()) when (item) {
                is MessageContentUi.Text -> add(item.text, item.markdownWindow)
                is MessageContentUi.Reasoning -> add(item.reported.text, item.markdownWindow)
                else -> Unit
            }
            turn.reportedReasoning.forEach { add(it.text) }
        }
    }

    fun projection(sources: List<String>, windows: List<MarkdownSourceWindow?>): MarkdownProjection? {
        val ordinary = linkedMapOf<String, List<MarkdownBlock>>()
        val mapped = linkedMapOf<MarkdownSourceWindow, List<MarkdownBlock>>()
        sources.forEachIndexed { index, text ->
            val window = windows.getOrNull(index)
            if (window == null) ordinary[text] = blocks[text] ?: return null
            else {
                if (window.streaming) return null
                val document = documents[window.source] ?: return null
                mapped[window] = document.window(window.displayStart, window.displayEnd)
            }
        }
        return MarkdownProjection(sources, ordinary, defaultMarkdownParser, windows = windows, windowBlocks = mapped)
    }
}
