package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.RunStatus

/** Newest first, for optional prewarming only. Always expand the complete
 * history first: ownership and supplement validation must not be lazy. */
internal fun restoredMarkdownSources(messages: List<Message>): Sequence<String> {
    val expanded = MessageHistory.expand(messages)
    return sequence {
        for (message in expanded.asReversed()) {
            if (message.role != Message.ASSISTANT_ROLE || message.status == RunStatus.RUNNING) continue
            yieldSources(message.blocks, message.reportedReasoning)
        }
    }
}

// The cache reverses its bounded selection back to display order: summaries
// before separate text items, never a joined copy or the running reply.
private suspend fun SequenceScope<String>.yieldSources(
    blocks: List<MessageBlock>, summaries: List<app.daiyu.android.domain.ReportedReasoning>,
) {
    for (block in blocks.asReversed()) if (block is MessageBlock.Text) yield(block.text)
    for (summary in summaries.asReversed()) if (hasReportedReasoningText(summary.text)) yield(summary.text)
}

/** Called by the history-loading worker, before historical turns become visible. Only inert ASTs are kept. */
internal fun prepareRestoredMarkdown(
    messages: List<Message>,
    cache: MarkdownProjectionCache = markdownProjectionCache,
    parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser,
    checkActive: () -> Unit = {},
) {
    prepareRestoredMarkdownSources(restoredMarkdownSources(messages), cache, parser, checkActive)
}

internal fun prepareRestoredMarkdown(
    window: app.daiyu.android.storage.MessageDisplayWindow,
    cache: MarkdownProjectionCache = markdownProjectionCache,
    parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser,
    checkActive: () -> Unit = {},
) {
    val sources = sequence<String> {
        for ((_, row) in window.rows.asReversed()) {
            checkActive()
            if (row.role != Message.ASSISTANT_ROLE || row.status == RunStatus.RUNNING) continue
            if (row.segments.isEmpty()) yieldSources(row.blocks, emptyList())
            else for (segment in row.segments.asReversed()) {
                checkActive()
                if (segment.role == Message.ASSISTANT_ROLE) yieldSources(segment.blocks, segment.reportedReasoning)
            }
        }
    }
    prepareRestoredMarkdownSources(sources, cache, parser, checkActive)
}

private fun prepareRestoredMarkdownSources(
    sources: Sequence<String>,
    cache: MarkdownProjectionCache,
    parser: (String) -> List<MarkdownBlock>,
    checkActive: () -> Unit,
) {
    val prepared = cache.preparationSources(sources).map { source ->
        checkActive()
        val blocks = cache.getBlocks(source, parser) ?: if (parser === defaultMarkdownParser)
            MarkdownParser.parse(source, checkActive) else parser(source)
        checkActive()
        MarkdownProjection(listOf(source), mapOf(source to blocks), parser)
    }
    checkActive()
    synchronized(cache) { prepared.forEach(cache::put) }
}
