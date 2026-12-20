package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ImageChatHost
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.DisplayReceipts
import app.daiyu.android.timeline.ChatTimelineEntry

/** The published prefix is complete. Scrolling never starts a history read or evicts a row. */
class IndexedChatHistory private constructor(
    internal val index: ChatHistoryIndex,
    private val prepared: List<Content>,
    private val markdown: List<PreparedHistoryMarkdown?>,
    internal val media: ImageChatHost.QueuedThumbnails?,
    internal val preview: Boolean,
    private val gallery: Gallery,
    private val galleryStart: Int = 0,
    internal val displayReceipts: DisplayReceipts? = null,
    internal val loadToolDetail: suspend (Int, String) -> WorkStepUi?,
) {
    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    // O(1) list view for a large prepend in motion. Keep absolute detail positions and reuse
    // already prepared rows, layouts and media. The host always retains the complete archive.
    internal fun visibleSuffix(skip: Int): IndexedChatHistory {
        if (skip == 0) return this
        val detail = loadToolDetail
        return IndexedChatHistory(ChatHistoryIndex(index.conversation, index.rows.subList(skip, index.rows.size)),
            prepared.subList(skip, prepared.size), markdown.subList(skip, markdown.size), media, preview,
            gallery, galleryStart + skip) { position, key ->
            detail(skip + position, key)
        }
    }

    internal fun prefixSize(before: Long?): Int = minOf(index.prefixSize(before), prepared.size)
    internal fun sourceBytes() = prepared.sumOf { it.bytes }
    internal fun preparedDocumentCount() = markdown.count { it != null }
    internal fun markdown(position: Int): PreparedHistoryMarkdown? = markdown.getOrNull(position)
    // A physical archive item may split into several lazy items. Only the slice
    // leaving the prefix is eligible, never the still-indexed rows or live suffix.
    internal fun expandedMarkdown(prefix: Int, turn: ChatTurnUi.Assistant): PreparedHistoryMarkdown? {
        if (prefix !in 0 until prepared.size || turn.isStreaming ||
            turn.status == app.daiyu.android.domain.RunStatus.RUNNING) return null
        for (position in prefix until prepared.size) {
            if (index.rows[position].id != turn.ownerMessageId) continue
            val matches = prepared[position].turns.any {
                it is ChatTurnUi.Assistant && it.listKey == turn.listKey && it.ownerMessageId == turn.ownerMessageId
            }
            // PreparedHistoryMarkdown still requires the requested sources/windows.
            return if (matches) markdown(position) else null
        }
        return null
    }

    internal fun content(position: Int): Content? = prepared.getOrNull(position)
    // Built once on the preparation worker. A streaming update needs neither a scan
    // of text-only rows nor a new list of every video. Positions are physical rows:
    // never deduplicate segments, keys or mirrored bindings at this layer.
    private class Sparse<T> {
        private val values = ArrayList<T>()
        private var positions = IntArray(0)
        private val view = java.util.Collections.unmodifiableList(values)
        fun add(row: Int, item: T) {
            if (values.size == positions.size) positions = positions.copyOf(maxOf(4, positions.size * 2))
            positions[values.size] = row
            values.add(item)
        }
        private fun lowerBound(row: Int): Int {
            var lo = 0
            var hi = values.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (positions[mid] < row) lo = mid + 1 else hi = mid
            }
            return lo
        }
        fun slice(start: Int, end: Int): List<T> {
            val from = lowerBound(start)
            val until = lowerBound(end)
            if (from == until) return emptyList()
            return if (from == 0 && until == values.size) view else view.subList(from, until)
        }
    }

    private class Gallery(rows: List<Content>, checkActive: () -> Unit) {
        val turns = Sparse<ChatTurnUi>()
        val bindings = Sparse<MessageMediaVideoBinding>()
        init {
            rows.forEachIndexed { row, item ->
                checkActive()
                for (turn in item.turns) {
                    val blocks = when (turn) { is ChatTurnUi.User -> turn.content; is ChatTurnUi.Assistant -> turn.content }
                    if (blocks.any { it.isInlineMedia() }) turns.add(row, turn)
                }
                for (video in item.videos) bindings.add(row, video)
            }
        }
    }
    private fun galleryEnd(prefix: Int): Int {
        require(prefix >= 0)
        return galleryStart + minOf(prefix, prepared.size)
    }
    internal fun mediaTurns(prefix: Int) = gallery.turns.slice(galleryStart, galleryEnd(prefix))
    internal fun mediaBindings(prefix: Int) = gallery.bindings.slice(galleryStart, galleryEnd(prefix))
    internal fun findTurn(key: String): ChatTurnUi? = prepared.firstNotNullOfOrNull { item ->
        item.turns.firstOrNull { it.matchesKey(key) }
    }
    internal fun quoteImage(source: String): MessageImageUi? = prepared.asSequence().flatMap { it.turns.asSequence() }
        .mapNotNull { turn -> turn.firstQuotedImage()?.takeIf { turn.messageQuoteLocator() == source } }.firstOrNull()
    internal fun copyText(key: String): String? = prepared.firstNotNullOfOrNull { it.copyText[key] }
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

        fun prepare(index: ChatHistoryIndex, count: Int, checkActive: () -> Unit,
            load: (ChatHistoryIndex.Row) -> Content,
            prepareMarkdown: (Content) -> PreparedHistoryMarkdown? = { null },
            prepareMedia: (List<Content>, ImageChatHost.QueuedThumbnails?) -> ImageChatHost.QueuedThumbnails? = { _, seed -> seed },
            onPreview: ((IndexedChatHistory) -> Unit)? = null,
            previous: IndexedChatHistory? = null,
            displayReceipts: DisplayReceipts? = null,
            detail: suspend (Int, String) -> WorkStepUi?): IndexedChatHistory {
            require(count in 0..index.rows.size)
            // Only contiguous, fully prepared rows are ever addressable. Keep the live
            // suffix in both indices so prefixSize() has the same sequence boundary.
            val start = if (onPreview != null && count > NEAR_ROWS) count - NEAR_ROWS else 0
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
                        index.rows[position] == prior.index.rows[position]) prior.markdown(position) else null
                    cached ?: prepareMarkdown(item)
                }
                val media = prepareMedia(rows, near?.media)
                checkActive()
                if (from > 0) {
                    val slice = ChatHistoryIndex(index.conversation, index.rows.subList(from, index.rows.size))
                    return IndexedChatHistory(slice, rows, markdown, media, preview = true, gallery = Gallery(rows, checkActive)) { position, key ->
                        detail(from + position, key)
                    }
                }
                val complete = if (near == null) rows else rows + near.prepared
                return IndexedChatHistory(index, complete,
                    if (near == null) markdown else markdown + near.markdown, media, preview = false,
                    gallery = Gallery(complete, checkActive), displayReceipts = displayReceipts, loadToolDetail = detail)
            }
            if (start == 0) return batch(0, count, null)
            val near = batch(start, count, null)
            checkNotNull(onPreview)(near)
            checkActive()
            return batch(0, start, near)
        }
    }
}
