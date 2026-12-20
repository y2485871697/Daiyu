package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ImageChatHost
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.DisplayReceipts
import app.daiyu.android.timeline.ChatTimelineEntry

/** The published prefix is complete. Only visible rows need a presentation tree. */
class IndexedChatHistory internal constructor(
    internal val index: ChatHistoryIndex,
    private val prepared: List<Content?>,
    private val markdown: List<PreparedHistoryMarkdown?>,
    internal val media: ImageChatHost.QueuedThumbnails?,
    internal val preview: Boolean,
    internal val displayReceipts: DisplayReceipts? = null,
    private val window: ArchiveWindow? = null,
    private val offset: Int = 0,
    private val gallery: List<GalleryRow> = emptyList(),
    internal val loadToolDetail: suspend (Int, String) -> WorkStepUi?,
) {
    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    // A gallery needs media order and quote identity, not the enclosing text,
    // workflow, tool headers, AST or timeline of each archived reply.
    internal class GalleryRow(val position: Int, val turns: List<ChatTurnUi>, val videos: List<MessageMediaVideoBinding>)

    // O(1) list view for a large prepend in motion. Keep absolute detail positions and reuse
    // already prepared rows, layouts and media. The host always retains the complete archive.
    internal fun visibleSuffix(skip: Int): IndexedChatHistory {
        if (skip == 0) return this
        return IndexedChatHistory(ChatHistoryIndex(index.conversation, index.rows.subList(skip, index.rows.size)),
            prepared.subList(skip, prepared.size), markdown.subList(skip, markdown.size), media, preview,
            window = window, offset = offset + skip, gallery = gallery) { position, key ->
            loadToolDetail(skip + position, key)
        }
    }

    internal fun prefixSize(before: Long?): Int = minOf(index.prefixSize(before), prepared.size)
    internal fun markdown(position: Int): PreparedHistoryMarkdown? = markdown.getOrNull(position)
        ?: window?.get(offset + position)
    internal val windowed get() = window != null
    // Trace only on the building worker; this is retained header cost, not total heap.
    internal fun sourceBytes() = prepared.sumOf { it?.bytes ?: 0L }
    internal fun preparedDocumentCount() = markdown.count { it != null }
    internal fun needsRow(position: Int) = window != null && position in prepared.indices &&
        prepared[position] == null
    internal fun ready(position: Int) = !needsRow(position) || window?.ready(position + offset) == true
    internal fun pin(position: Int) { if (needsRow(position)) window?.pin(position + offset) }
    internal fun unpin(position: Int) { if (needsRow(position)) window?.unpin(position + offset) }
    internal suspend fun demand(position: Int, lookahead: Boolean = false) {
        if (needsRow(position)) window?.request(position + offset, lookahead)
    }
    // A physical archive item may split into several lazy items. Only the slice
    // leaving the prefix is eligible, never the still-indexed rows or live suffix.
    internal fun expandedMarkdown(prefix: Int, turn: ChatTurnUi.Assistant): PreparedHistoryMarkdown? {
        if (prefix !in 0 until prepared.size || turn.isStreaming ||
            turn.status == app.daiyu.android.domain.RunStatus.RUNNING) return null
        for (position in prefix until prepared.size) {
            if (index.rows[position].id != turn.ownerMessageId) continue
            val matches = content(position)?.turns?.any {
                it is ChatTurnUi.Assistant && it.listKey == turn.listKey && it.ownerMessageId == turn.ownerMessageId
            }
            // PreparedHistoryMarkdown still requires the requested sources/windows.
            return if (matches == true) markdown(position) else null
        }
        return null
    }

    internal fun content(position: Int): Content? = if (position !in prepared.indices) null
        else prepared[position] ?: window?.content(offset + position)

    internal fun mediaTurns(prefix: Int): List<ChatTurnUi> = if (window == null)
        prepared.take(prefix).filterNotNull().flatMap { it.turns }.filter { it.inlineOnly().isNotEmpty() }
    else gallery.filter { it.position in offset until offset + prefix }.flatMap { it.turns }
    internal fun mediaBindings(prefix: Int): List<MessageMediaVideoBinding> = if (window == null)
        prepared.take(prefix).filterNotNull().flatMap { it.videos }
    else gallery.filter { it.position in offset until offset + prefix }.flatMap { it.videos }
    internal fun findTurn(key: String): ChatTurnUi? = prepared.firstNotNullOfOrNull { item ->
        item?.turns?.firstOrNull { it.matchesKey(key) }
    } ?: window?.find(key, offset, prepared.size)
    internal fun quoteImage(source: String): MessageImageUi? = mediaTurns(prepared.size).asSequence()
        .mapNotNull { turn -> turn.firstQuotedImage()?.takeIf { turn.messageQuoteLocator() == source } }.firstOrNull()
    internal fun copyText(key: String): String? = prepared.firstNotNullOfOrNull { it?.copyText?.get(key) }
        ?: findTurn(key)?.let { turn -> when (turn) {
            is ChatTurnUi.User -> turn.text
            is ChatTurnUi.Assistant -> turn.finalText
        } }
    internal suspend fun resolveTurn(key: String): ChatTurnUi? {
        findTurn(key)?.let { return it }
        val source = window ?: return null
        val position = index.rows.subList(0, prepared.size).indexOfFirst {
            it.key == key || it.id == key || key in it.segments ||
                (it.segments.isNotEmpty() && it.matches(null, null, key, index.conversation))
        }
        if (position < 0) return null
        return source.resolve(offset + position).turns.firstOrNull { it.matchesKey(key) }
    }
    internal fun target(request: ChatScrollRequest?, prefix: Int): Int {
        if (request == null || request.messageId == null && request.listKey == null) return -1
        return index.rows.subList(0, minOf(prefix, prepared.size)).indexOfFirst {
            (request.ownerMessageId == null || request.ownerMessageId == it.id) &&
                (request.viewportOffsetPx != null && it.key == request.listKey ||
                    it.matches(request.messageId, request.segmentIndex, request.listKey, index.conversation))
        }
    }

    internal companion object {
        // The recent window already includes cheap neighbours. When it stops at a
        // heavy run, bound the first pass independently of total conversation size.
        private const val NEAR_ROWS = 4
        private fun ChatTurnUi.inlineOnly() = when (this) {
            is ChatTurnUi.User -> content
            is ChatTurnUi.Assistant -> content
        }.filter { it.isInlineMedia() }

        private fun Content.galleryRow(position: Int): GalleryRow? {
            val media = turns.mapNotNull { turn ->
                val inline = turn.inlineOnly()
                if (inline.isEmpty()) return@mapNotNull null
                when (turn) {
                    is ChatTurnUi.User -> ChatTurnUi.User(turn.id, "", listKey = turn.listKey, content = inline,
                        ownerMessageId = turn.ownerMessageId, segmentIndex = turn.segmentIndex)
                    is ChatTurnUi.Assistant -> ChatTurnUi.Assistant(turn.id, listKey = turn.listKey, content = inline,
                        sourceListKeys = turn.sourceListKeys, ownerMessageId = turn.ownerMessageId, segmentIndex = turn.segmentIndex)
                }
            }
            return if (media.isEmpty() && videos.isEmpty()) null else GalleryRow(position, media, videos)
        }

        fun prepare(index: ChatHistoryIndex, count: Int, checkActive: () -> Unit,
            load: (ChatHistoryIndex.Row) -> Content,
            prepareMarkdown: (Content) -> PreparedHistoryMarkdown? = { null },
            prepareMedia: (List<Content>, ImageChatHost.QueuedThumbnails?) -> ImageChatHost.QueuedThumbnails? = { _, seed -> seed },
            onPreview: ((IndexedChatHistory) -> Unit)? = null,
            previous: IndexedChatHistory? = null,
            displayReceipts: DisplayReceipts? = null,
            loadCold: ((ChatHistoryIndex.Row) -> Content)? = null,
            detail: suspend (Int, String) -> WorkStepUi?): IndexedChatHistory {
            require(count in 0..index.rows.size)
            // Only contiguous indexed identities are addressable. Keep the live
            // suffix in both indices so prefixSize() has the same sequence boundary.
            val start = if ((onPreview != null || loadCold != null) && count > NEAR_ROWS) count - NEAR_ROWS else 0
            // Only refresh a complete open archive, never retain a chain of older snapshots.
            // Every load still consults the current derived display (children, timeline and
            // checkpoints may change independently of the physical message revision).
            val prior = previous?.takeIf { !it.preview && it.index.conversation == index.conversation && onPreview == null }
            fun batch(from: Int, until: Int, near: IndexedChatHistory?): IndexedChatHistory {
                val rows = List(until - from) { offset ->
                    checkActive()
                    val position = from + offset
                    val row = index.rows[position]
                    val current = load(row)
                    val candidate = if (prior != null && prior.index.rows.getOrNull(position) == row)
                        prior.content(position) else null
                    if (candidate != null && current == candidate) candidate else current
                }
                checkActive()
                val markdown = rows.mapIndexed { offset, item ->
                    checkActive()
                    val position = from + offset
                    val cached = if (prior != null && item === prior.content(position) &&
                        index.rows[position] == prior.index.rows[position]) prior.markdown.getOrNull(position) else null
                    cached ?: prepareMarkdown(item)
                }
                val media = prepareMedia(rows, near?.media)
                checkActive()
                if (from > 0) {
                    val slice = ChatHistoryIndex(index.conversation, index.rows.subList(from, index.rows.size))
                    return IndexedChatHistory(slice, rows, markdown, media, preview = true) { position, key ->
                        detail(from + position, key)
                    }
                }
                val sources = if (near == null) rows else rows + near.prepared
                return IndexedChatHistory(index, sources,
                    if (near == null) markdown else markdown + near.markdown, media, preview = false,
                    displayReceipts = displayReceipts,
                    loadToolDetail = detail)
            }
            if (start == 0) return batch(0, count, null)
            val near = batch(start, count, null)
            onPreview?.invoke(near)
            checkActive()
            if (loadCold == null) return batch(0, start, near)
            val gallery = buildList {
                for (i in 0 until start) {
                    checkActive()
                    val row = index.rows[i]
                    if (row.mediaCandidate) load(row).galleryRow(i)?.let { add(it) }
                }
                near.prepared.forEachIndexed { i, row -> row?.galleryRow(start + i)?.let { add(it) } }
            }
            checkActive()
            return IndexedChatHistory(index, List<Content?>(start) { null } + near.prepared,
                List<PreparedHistoryMarkdown?>(start) { null } + near.markdown, near.media, preview = false,
                displayReceipts = displayReceipts, gallery = gallery,
                window = ArchiveWindow(start) { loadCold(index.rows[it]) }, loadToolDetail = detail)
        }
    }
}
