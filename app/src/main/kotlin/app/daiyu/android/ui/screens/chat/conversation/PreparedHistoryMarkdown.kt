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
    private val blocks: Map<String, List<MarkdownBlock>>
    private val documents: Map<String, MarkdownSourceDocument>
    init {
        val parsedBlocks = mutableMapOf<String, List<MarkdownBlock>>()
        val parsedDocuments = mutableMapOf<String, MarkdownSourceDocument>()
        fun add(text: String, window: MarkdownSourceWindow? = null) {
            checkActive()
            if (window != null) parsedDocuments.getOrPut(window.source) {
                fun parse() = MarkdownParser.parseDocument(window.source, false, checkActive)
                sharing?.document(window.source, ::parse) ?: parse()
            } else parsedBlocks.getOrPut(text) {
                fun parse() = markdownProjectionCache.getBlocks(text, defaultMarkdownParser) ?: MarkdownParser.parse(text, checkActive)
                sharing?.blocks(text, ::parse) ?: parse()
            }
        }
        fun visit(items: List<MessageContentUi>) {
            for (item in items) when (item) {
                is MessageContentUi.Text -> add(item.text, item.markdownWindow)
                is MessageContentUi.Reasoning -> add(item.reported.text, item.markdownWindow)
                else -> Unit
            }
        }
        for (turn in turns) {
            if (turn !is ChatTurnUi.Assistant) continue
            val workflow = turn.workflowContent()
            visit(workflow.leading)
            visit(workflow.steps)
            visit(workflow.body)
            visit(workflow.pending)
            visit(turn.reconnectSource?.content.orEmpty())
            turn.reportedReasoning.forEach { add(it.text) }
        }
        // Most rows have zero or one source. No mutable builder escapes elsewhere.
        blocks = if (parsedBlocks.size <= 1) parsedBlocks.toMap() else parsedBlocks
        documents = if (parsedDocuments.size <= 1) parsedDocuments.toMap() else parsedDocuments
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
