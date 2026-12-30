package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.MarkdownSourceWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// The owning projection already holds the exact text and immutable blocks.
// Never retain its predecessor just to make an append cheaper.
internal class StreamingRoot(val mark: MarkdownParser.RootMark, val displayed: Int)

internal class MarkdownProjection(
    val sources: List<String>,
    val blocks: Map<String, List<MarkdownBlock>>,
    val parser: (String) -> List<MarkdownBlock>,
    val displayText: Map<String, String> = blocks.mapValues { markdownBlocksDisplayText(it.value) },
    val windows: List<MarkdownSourceWindow?> = emptyList(),
    val windowBlocks: Map<MarkdownSourceWindow, List<MarkdownBlock>> = emptyMap(),
    val windowDisplayText: Map<MarkdownSourceWindow, String> = windowBlocks.mapValues { markdownBlocksDisplayText(it.value) },
    val streamingRoot: StreamingRoot? = null,
) {
    private var streamingTail: MarkdownProjection? = null

    fun followedBy(tail: MarkdownProjection): MarkdownProjection {
        require(tail.sources.size == 1)
        val combinedWindows = sources.indices.map { windows.getOrNull(it) } + listOf(tail.windows.singleOrNull())
        return MarkdownProjection(sources + tail.sources, blocks, parser, displayText,
            combinedWindows.takeIf { it.any { window -> window != null } }.orEmpty(),
            windowBlocks, windowDisplayText).also { it.streamingTail = tail }
    }

    fun blocksAt(index: Int): List<MarkdownBlock>? {
        if (index == sources.lastIndex) streamingTail?.let { return it.blocksAt(0) }
        val window = windows.getOrNull(index)
        return if (window == null) sources.getOrNull(index)?.let(blocks::get) else windowBlocks[window]
    }
    fun displayTextAt(index: Int): String {
        if (index == sources.lastIndex) streamingTail?.let { return it.displayTextAt(0) }
        return windows.getOrNull(index)?.let(windowDisplayText::get) ?: displayText.getValue(sources[index])
    }
}

internal data class MarkdownBodySnapshot(val text: String, val blocks: List<MarkdownBlock>,
    val window: MarkdownSourceWindow? = null)

/** Last committed fallback; publication is not new renderer input. */
internal class MarkdownBodyPublication { var body: MarkdownBodySnapshot? = null }

internal fun markdownBodySnapshot(
    text: String,
    blocks: List<MarkdownBlock>?,
    previous: MarkdownBodySnapshot?,
    window: MarkdownSourceWindow? = null,
): MarkdownBodySnapshot? = if (blocks != null) MarkdownBodySnapshot(text, blocks, window)
    else previous?.takeIf { text.startsWith(it.text) && markdownWindowsAppend(listOf(it.window), listOf(window)) }

internal fun markdownWindowsAppend(previous: List<MarkdownSourceWindow?>, next: List<MarkdownSourceWindow?>): Boolean {
    if (previous.isEmpty() || next.isEmpty()) return previous.isEmpty() && next.isEmpty()
    return previous.size <= next.size && previous.indices.all { index ->
        val before = previous[index]
        val after = next[index]
        if (before == null || after == null) before == after else before.coordinates == after.coordinates && before.streaming == after.streaming && before.start == after.start &&
            before.end <= after.end && after.source.startsWith(before.source)
    }
}

internal val defaultMarkdownParser: (String) -> List<MarkdownBlock> = MarkdownParser::parse
internal val streamingMarkdownParser: (String) -> List<MarkdownBlock> = MarkdownParser::parseStreaming

// Each lane has one running parse; short replies cannot queue behind bulk Markdown.
internal const val INTERACTIVE_MARKDOWN_CHARS = 4_096L
private val markdownDispatcher = Dispatchers.Default.limitedParallelism(1)
private val interactiveMarkdownDispatcher = Dispatchers.Default.limitedParallelism(1)

internal suspend fun projectMarkdown(
    sources: List<String>,
    parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser,
    cache: MarkdownProjectionCache = markdownProjectionCache,
    previous: MarkdownProjection? = null,
    windows: List<MarkdownSourceWindow?> = emptyList(),
): MarkdownProjection {
    currentCoroutineContext().ensureActive()
    val windowed = windows.any { it != null }
    require(!windowed || windows.size == sources.size)
    val cached = cache.get(sources, parser, windows) ?: if (windowed) null else cache.getPrepared(sources, parser)
    val mappedWindows = if (windowed) windows else emptyList()
    val predecessor = previous?.takeIf {
        it.parser === parser && markdownWindowsAppend(it.windows, mappedWindows) && isMarkdownAppend(it.sources, sources)
    }
    if (predecessor == null) cached?.let { return it }
    // A tiny reconnect suffix can still require parsing a very large document.
    // Don't put that parse in front of unrelated interactive replies.
    val interactive = sources.sumOf { it.length.toLong() } <= INTERACTIVE_MARKDOWN_CHARS &&
        (!windowed || windows.sumOf { it?.source?.length?.toLong() ?: 0L } <= INTERACTIVE_MARKDOWN_CHARS)
    val dispatcher = if (interactive) interactiveMarkdownDispatcher else markdownDispatcher
    val queuedAt = if (RuntimeDiagnostics.enabled) System.nanoTime() else 0L
    val projection = withContext(dispatcher) {
        val startedAt = if (queuedAt != 0L) System.nanoTime() else 0L
        if (queuedAt != 0L) RuntimeDiagnostics.slow(Stage.REPLY_PARSE_QUEUE, queuedAt, 100)
        val context = currentCoroutineContext()
        val blocks = linkedMapOf<String, List<MarkdownBlock>>()
        val windowBlocks = linkedMapOf<MarkdownSourceWindow, List<MarkdownBlock>>()
        var restart: StreamingRoot? = null
        var tailDisplay: String? = null
        sources.forEachIndexed { index, source ->
            currentCoroutineContext().ensureActive()
            val window = windows.getOrNull(index)
            if (window != null) {
                // Append compatibility alone is NOT enough for a slice. Only the exact
                // document, coordinates, stream mode and both bounds may reuse an AST.
                if (window !in windowBlocks) windowBlocks[window] = predecessor?.windowBlocks?.get(window)
                    ?: cached?.windowBlocks?.get(window) ?: windowMarkdownBlocks(window, parser)
            } else if (source !in blocks) {
                val before = predecessor?.sources?.getOrNull(index)
                val old = before?.let { predecessor?.blocks?.get(it) }
                val parsed = predecessor?.blocks?.get(source) ?: cached?.blocks?.get(source) ?: cache.getBlocks(source, parser) ?: if (parser === defaultMarkdownParser) {
                    MarkdownParser.parse(source) { context.ensureActive() }
                } else if (parser === streamingMarkdownParser) {
                    if (windowed || index != sources.lastIndex) MarkdownParser.parseStreaming(source) { context.ensureActive() }
                    else {
                        // Only the matching streaming parser, append predecessor and
                        // last whole source can supply a mark. Never use it for slices.
                        val priorText = before?.let { predecessor?.displayText?.get(it) }
                        val prior = predecessor?.streamingRoot?.takeIf {
                            before != null && old != null && index == predecessor.sources.lastIndex &&
                                priorText != null && it.displayed in 0..priorText.length &&
                                it.mark.blocks in 1..old.size && it.mark.start in 1 until before.length &&
                                source.startsWith(before)
                        }
                        val (nodes, mark) = MarkdownParser.streamingSuffix(source, old, prior?.mark) { context.ensureActive() }
                        if (mark != null) {
                            val kept = prior?.mark?.blocks ?: 0
                            tailDisplay = buildString {
                                if (prior != null) append(checkNotNull(priorText), 0, prior.displayed)
                                if (kept < mark.blocks) append(markdownBlocksDisplayText(nodes.subList(kept, mark.blocks)))
                                restart = StreamingRoot(mark, length)
                                append(markdownBlocksDisplayText(nodes.subList(mark.blocks, nodes.size)))
                            }
                        }
                        nodes
                    }
                } else parser(source)
                blocks[source] = reuseMarkdownBlocks(old, parsed)
            }
        }
        val display = blocks.mapValues { (source, ast) ->
            cached?.displayText?.get(source) ?: predecessor?.displayText?.get(source)
                ?: tailDisplay?.takeIf { source == sources.last() } ?: markdownBlocksDisplayText(ast)
        }
        val windowText = windowBlocks.mapValues { (window, ast) ->
            predecessor?.windowDisplayText?.get(window) ?: cached?.windowDisplayText?.get(window)
                ?: markdownBlocksDisplayText(ast)
        }
        MarkdownProjection(sources.toList(), blocks, parser, display,
            windows = mappedWindows.toList(), windowBlocks = windowBlocks, windowDisplayText = windowText,
            streamingRoot = restart).also {
            if (startedAt != 0L) RuntimeDiagnostics.slow(Stage.REPLY_PARSE, startedAt, 100)
        }
    }
    currentCoroutineContext().ensureActive()
    cache.put(projection)
    return projection
}

internal fun isMarkdownAppend(previous: List<String>, next: List<String>): Boolean =
    previous.size <= next.size && previous.indices.all { next[it].startsWith(previous[it]) }

// Finish each accepted snapshot; merge arriving appends instead of starving the parser.
internal data class MarkdownProjectionRequest(val sources: List<String>, val windows: List<MarkdownSourceWindow?> = emptyList())

internal suspend fun collectMarkdownProjections(
    requests: Flow<List<String>>,
    parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser,
    cache: MarkdownProjectionCache = markdownProjectionCache,
    publish: (MarkdownProjection) -> Unit,
) = collectMarkdownRequests(requests.map { MarkdownProjectionRequest(it) }, parser, cache, publish)

internal suspend fun collectMarkdownRequests(
    requests: Flow<MarkdownProjectionRequest>,
    parser: (String) -> List<MarkdownBlock>,
    cache: MarkdownProjectionCache = markdownProjectionCache,
    publish: (MarkdownProjection) -> Unit,
) = coroutineScope {
    var previous: MarkdownProjectionRequest? = null
    var pending = Channel<MarkdownProjectionRequest>(Channel.CONFLATED)
    var worker: Job? = null
    try {
        requests.collect { request ->
            val snapshot = request.copy(sources = request.sources.toList(), windows = request.windows.toList())
            if (previous?.let { isMarkdownAppend(it.sources, snapshot.sources) &&
                    markdownWindowsAppend(it.windows, snapshot.windows) } != true) {
                worker?.cancelAndJoin()
                pending.close()
                pending = Channel(Channel.CONFLATED)
                val queue = pending
                worker = launch {
                    var published: MarkdownProjection? = null
                    for (next in queue) {
                        val projection = projectMarkdown(next.sources, parser, cache, published, next.windows)
                        currentCoroutineContext().ensureActive()
                        publish(projection)
                        published = projection
                    }
                }
            }
            previous = snapshot
            pending.send(snapshot)
        }
    } finally { pending.close() }
    worker?.join()
}
