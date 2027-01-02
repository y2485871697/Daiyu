package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.MarkdownSourceDocument
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.memory.DmrArea
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only source-mapped documents live here; ordinary AST cache entries cannot stand in for a map. */
internal val MarkdownDocuments = MarkdownDocumentCache()

internal class MarkdownDocumentCache(
    private val memory: ChatCacheWindow = ChatCacheWindow(DmrArea.MARKDOWN),
    // An additional, immediate owner veto. DMR pressure is sampled by the pool.
    private val constrained: () -> Boolean = { false },
) {
    private data class Key(val source: String, val parser: MarkdownParserIdentity, val streaming: Boolean)
    private val entries = LinkedHashMap<Key, MarkdownSourceDocument>(16, .75f, true)
    private companion object { const val MAX_UNITS = 2_097_152L }
    private var units = 0L

    @Synchronized fun clear() {
        entries.clear()
        units = 0L
        memory.clear()
    }

    @Synchronized
    fun get(source: String, parser: (String) -> List<MarkdownBlock>, streaming: Boolean): MarkdownSourceDocument? =
        entries[Key(source, MarkdownParserIdentity(parser), streaming)]

    @Synchronized
    fun put(source: String, parser: (String) -> List<MarkdownBlock>, streaming: Boolean, document: MarkdownSourceDocument) {
        if (constrained() || memory.blocked()) {
            clear()
            return
        }
        val weight = source.length.toLong() * 8 + 1
        if (weight > MAX_UNITS) return
        val key = Key(source, MarkdownParserIdentity(parser), streaming)
        entries.remove(key)?.let { units -= it.source.length.toLong() * 8 + 1 }
        entries[key] = document
        units += weight
        val iterator = entries.entries.iterator()
        while (entries.size > 16 || units > MAX_UNITS) {
            units -= iterator.next().value.source.length.toLong() * 8 + 1
            iterator.remove()
        }
        // Source + AST text + origin offsets. A returned document remains usable
        // even when the optional index cannot be retained.
        if (!memory.cover(units + entries.size * 512L)) clear()
    }
}

internal suspend fun windowMarkdownBlocks(window: MarkdownSourceWindow,
    parser: (String) -> List<MarkdownBlock>): List<MarkdownBlock> {
    val context = currentCoroutineContext()
    context.ensureActive()
    val streaming = window.streaming || parser === streamingMarkdownParser
    val document = MarkdownDocuments.get(window.source, parser, streaming) ?: run {
        val parsed = MarkdownParser.parseDocument(window.source, streaming) { context.ensureActive() }
        if (parser !== defaultMarkdownParser && parser !== streamingMarkdownParser) {
            check(parser(window.source) == parsed.blocks) { "A window parser must preserve mapped Markdown syntax" }
        }
        context.ensureActive()
        MarkdownDocuments.put(window.source, parser, streaming, parsed)
        parsed
    }
    context.ensureActive()
    return document.window(window.displayStart, window.displayEnd)
}

/** Drop only opportunistic references, never an open archive, a pending
 * scroll request or a document already borrowed by a reader. */
internal fun trimMarkdownCaches() {
    // Existing main-thread Application trim entry point. Clear the other page
    // caches outside both parser monitors. No mounted state is invalidated.
    trimMarkdownCaches(markdownProjectionCache, MarkdownDocuments)
    app.daiyu.android.ui.ChatCacheTrims.trim()
}

internal fun trimMarkdownCaches(
    projections: MarkdownProjectionCache,
    documents: MarkdownDocumentCache,
) {
    projections.clear()
    documents.clear()
}
