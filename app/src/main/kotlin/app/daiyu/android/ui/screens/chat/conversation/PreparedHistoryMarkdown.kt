package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.MarkdownParser
import app.daiyu.android.MarkdownSourceDocument
import app.daiyu.android.MarkdownSourceWindow

internal val LocalPreparedHistoryMarkdown = staticCompositionLocalOf<PreparedHistoryMarkdown?> { null }

/** Owned by the open archive, not the evictable streaming parser cache. */
internal class PreparedHistoryMarkdown(turns: List<ChatTurnUi>, sharing: ArchiveSources?, checkActive: () -> Unit) {
    constructor(turns: List<ChatTurnUi>, checkActive: () -> Unit) : this(turns, null, checkActive)
    // Extra AST and origin storage only. Source strings belong to the physical
    // row. Charge shared parses once in the worker, never by walking a live AST.
    internal var retainedBytes = 256L
        private set
    private val blocks: Map<String, List<MarkdownBlock>>
    private val documents: Map<String, MarkdownSourceDocument>
    init {
        // A window needs origins; an ordinary source only needs the same settled
        // parser's complete AST. Collect ordinary keys first so visit order cannot
        // cause a second parse. Keep the two admission sets separate.
        var first: String? = null
        var multiple: MutableSet<String>? = null
        var mapped: MutableMap<String, MarkdownSourceDocument>? = null
        fun add(text: String, window: MarkdownSourceWindow? = null) {
            checkActive()
            if (window == null) {
                val initial = first
                if (initial == null) first = text
                else if (text != initial) (multiple ?: linkedSetOf(initial).also { multiple = it }).add(text)
                return
            }
            val source = window.source
            val target = mapped ?: linkedMapOf<String, MarkdownSourceDocument>().also { mapped = it }
            target.getOrPut(source) {
                fun parse(): MarkdownSourceDocument {
                    retainedBytes += 256L + source.length * 6L
                    return MarkdownDocuments.get(source, defaultMarkdownParser, false)
                        ?: MarkdownParser.parseDocument(source, false, checkActive)
                }
                sharing?.document(source, ::parse) ?: parse()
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
            // With no workflow steps the authoritative mixed content is all body.
            if (turn.content.isNotEmpty() && turn.content.none {
                    it is MessageContentUi.Tool || it is MessageContentUi.Reasoning
                }) visit(turn.content)
            else {
                val workflow = turn.workflowContent()
                visit(workflow.leading)
                visit(workflow.steps)
                visit(workflow.body)
                visit(workflow.pending)
            }
            visit(turn.reconnectSource?.content.orEmpty())
            turn.reportedReasoning.forEach { add(it.text) }
        }
        documents = mapped?.let { if (it.size == 1) it.toMap() else it }.orEmpty()
        fun resolve(text: String): List<MarkdownBlock> {
            checkActive()
            documents[text]?.let { return it.blocks }
            fun parse(): List<MarkdownBlock> {
                retainedBytes += 128L + text.length * 2L
                return markdownProjectionCache.getBlocks(text, defaultMarkdownParser)
                    ?: MarkdownParser.parse(text, checkActive)
            }
            return sharing?.blocks(text, ::parse) ?: parse()
        }
        blocks = multiple?.associateWith(::resolve) ?: first?.let { mapOf(it to resolve(it)) }.orEmpty()
    }

    // Confirm the provenance of an already resolved, ordinary projection. A cache
    // hit with equal text but another AST does not prove a physical row binding.
    fun ownsOrdinaryBlocks(text: String, ast: List<MarkdownBlock>?) = ast != null && blocks[text] === ast

    // markdownBlocksDisplayText emits a replacement slot for empty structures.
    // Only borrow a non-empty literal leaf; preserve the full traversal otherwise.
    private fun display(ast: List<MarkdownBlock>): String {
        val paragraph = ast.singleOrNull() as? MarkdownBlock.Paragraph
        val literal = paragraph?.content?.singleOrNull() as? MarkdownInline.Text
        return literal?.text?.takeIf { it.isNotEmpty() } ?: markdownBlocksDisplayText(ast)
    }

    fun projection(sources: List<String>, windows: List<MarkdownSourceWindow?>): MarkdownProjection? {
        if (sources.size == 1) {
            val window = windows.getOrNull(0)
            if (window == null) {
                val text = sources[0]
                val ast = blocks[text] ?: return null
                return MarkdownProjection(sources, if (blocks.size == 1) blocks else mapOf(text to ast),
                    defaultMarkdownParser, mapOf(text to display(ast)), windows)
            }
            if (window.streaming) return null
            val document = documents[window.source] ?: return null
            val ast = document.window(window.displayStart, window.displayEnd)
            return MarkdownProjection(sources, emptyMap(), defaultMarkdownParser, emptyMap(), windows,
                mapOf(window to ast), mapOf(window to display(ast)))
        }
        val ordinary = linkedMapOf<String, List<MarkdownBlock>>()
        val mapped = linkedMapOf<MarkdownSourceWindow, List<MarkdownBlock>>()
        sources.forEachIndexed { index, text ->
            val window = windows.getOrNull(index)
            if (window == null) ordinary.getOrPut(text) { blocks[text] ?: return null }
            else {
                if (window.streaming) return null
                mapped.getOrPut(window) {
                    val document = documents[window.source] ?: return null
                    document.window(window.displayStart, window.displayEnd)
                }
            }
        }
        return MarkdownProjection(sources, ordinary, defaultMarkdownParser, ordinary.mapValues { display(it.value) },
            windows, mapped, mapped.mapValues { display(it.value) })
    }
}
