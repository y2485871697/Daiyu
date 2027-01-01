package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ImageChatHost
import app.daiyu.android.memory.Dmr
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import app.daiyu.android.diagnostics.heapHistoryPhase
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.MessageDisplayWindow
import app.daiyu.android.domain.Message
import app.daiyu.android.storage.DisplayReceipts
import app.daiyu.android.timeline.ChatTimelineEntry

/** The published prefix is complete. Scrolling never starts a history read or evicts a row. */
class IndexedChatHistory private constructor(
    internal val index: ChatHistoryIndex,
    private val prepared: List<Content>,
    private val markdown: List<PreparedHistoryMarkdown?>,
    internal val thumbnails: ArchiveThumbnails?,
    internal val preview: Boolean,
    private val gallery: Gallery,
    private val galleryStart: Int = 0,
    internal val displayReceipts: DisplayReceipts? = null,
    private val layout: ArchiveTurnSlots? = null,
    private val slotStart: Int = 0,
    internal val loadToolDetail: suspend (Int, String) -> WorkStepUi?,
) {
    internal val media get() = thumbnails?.current

    // Main-thread scheduling hint only. No snapshot, payload, or link to another visit.
    internal var replacedOnMain = false

    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    // Only ChatMessageList receives this view. The host, storage and gallery
    // always see physical positions; installation and prepending stay O(1).
    internal fun listView(touchExploration: Boolean): IndexedChatHistory {
        if (touchExploration) return this
        val plan = gallery.slots ?: return this
        if (layout != null || galleryStart != 0) return this
        val detail = loadToolDetail
        return IndexedChatHistory(index, prepared, markdown, thumbnails, preview, gallery, layout = plan) { slot, key ->
            detail(plan.row(slot), key)
        }
    }
    internal fun listCount(physical: Int) = layout?.count(physical)?.minus(slotStart) ?: physical
    private fun position(slot: Int) = if (slot < 0) -1 else layout?.row(slotStart + slot) ?: slot
    internal fun sameSlot(slot: Int, other: IndexedChatHistory, otherSlot: Int): Boolean {
        val source = prepared.getOrNull(position(slot)) ?: return false
        if (source !== other.prepared.getOrNull(other.position(otherSlot))) return false
        // A preview and a full pass may have distinct wrappers for the same immutable turn.
        return turnSlice(slot) == other.turnSlice(otherSlot) && slotKey(slot) == other.slotKey(otherSlot)
    }
    internal fun slotOwner(slot: Int) = index.rows.getOrNull(position(slot))?.id
    internal fun slotKey(slot: Int): String? {
        if (slot < 0) return null
        return layout?.slice(slotStart + slot)?.turns?.single()?.listKey ?: index.rows.getOrNull(position(slot))?.key
    }
    internal val separateTurns get() = layout != null
    internal fun continuedAfter(slot: Int) = layout?.continues(slotStart + slot) == true
    internal fun turnSlice(slot: Int) = layout?.slice(slotStart + slot) != null

    // O(1) list view for a large prepend in motion. Keep absolute detail positions and reuse
    // already prepared rows, layouts and media. The host always retains the complete archive.
    internal fun visibleSuffix(skip: Int): IndexedChatHistory {
        if (skip == 0) return this
        val detail = loadToolDetail
        if (layout != null) return IndexedChatHistory(index, prepared, markdown, thumbnails, preview, gallery,
            layout = layout, slotStart = slotStart + skip) { position, key -> detail(skip + position, key) }
        return IndexedChatHistory(ChatHistoryIndex(index.conversation, index.rows.subList(skip, index.rows.size)),
            prepared.subList(skip, prepared.size), markdown.subList(skip, markdown.size), thumbnails, preview,
            gallery, galleryStart + skip) { position, key ->
            detail(skip + position, key)
        }
    }

    internal fun prefixSize(before: Long?): Int = minOf(index.prefixSize(before), prepared.size)
    // A fully prepared archive already owns all rows before this exact physical
    // suffix. An active run still needs a durable read of its tail. Never infer
    // the cut from row counts, a preview, or just the latest message id.
    internal fun coversStreamingTail(window: MessageDisplayWindow, live: Message?): Boolean {
        if (preview || layout != null || galleryStart != 0 || live?.conversationId != index.conversation ||
            !window.matchesRunningTail(live)) return false
        val cut = index.rows.size - window.rows.size
        if (cut < window.deferredRows || prepared.size < cut ||
            index.prefixSize(window.rows.first().first) != cut) return false
        if (index.rows[cut - 1].run == window.rows.first().second.runId.value) return false
        return window.rows.indices.all { i ->
            val (seq, row) = window.rows[i]
            val physical = index.rows[cut + i]
            physical.seq == seq && physical.id == row.id.value && row.conversationId == index.conversation &&
                physical.run == row.runId.value && physical.role == row.role
        }
    }

    internal fun sourceBytes() = prepared.sumOf { it.bytes }
    internal fun preparedDocumentCount() = markdown.count { it != null }
    internal fun markdown(position: Int): PreparedHistoryMarkdown? = markdown.getOrNull(this.position(position))
    // A physical archive item may split into several lazy items. Only the slice
    // leaving the prefix is eligible, never the still-indexed rows or live suffix.
    internal fun expandedMarkdown(prefix: Int, turn: ChatTurnUi.Assistant): PreparedHistoryMarkdown? {
        val firstLive = layout?.endRow(slotStart + prefix) ?: prefix
        if (firstLive !in 0 until prepared.size || turn.isStreaming ||
            turn.status == app.daiyu.android.domain.RunStatus.RUNNING) return null
        for (position in firstLive until prepared.size) {
            if (index.rows[position].id != turn.ownerMessageId) continue
            val matches = prepared[position].turns.any {
                it is ChatTurnUi.Assistant && it.listKey == turn.listKey && it.ownerMessageId == turn.ownerMessageId
            }
            // PreparedHistoryMarkdown still requires the requested sources/windows.
            // This loop has already converted the prefix into physical coordinates.
            return if (matches) markdown[position] else null
        }
        return null
    }

    internal fun content(position: Int): Content? = if (position < 0) null else
        layout?.slice(slotStart + position) ?: prepared.getOrNull(this.position(position))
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
        fun position(index: Int): Int = positions[index]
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

    // All O(1) views, including visibleSuffix and listView, share one publication.
    internal val footprint get() = gallery.footprint

    private class Gallery(rows: List<Content>, markdown: List<PreparedHistoryMarkdown?>,
        checkActive: () -> Unit, val slots: ArchiveTurnSlots?, sameRows: Gallery? = null) {
        // Only sealed indices can cross a refresh. Never share the mounted reader
        // count, accounting leases, media loads, detail callbacks or the old gallery.
        val footprint: ArchiveFootprint
        val turns: Sparse<ChatTurnUi> = sameRows?.turns ?: Sparse()
        val bindings: Sparse<MessageMediaVideoBinding> = sameRows?.bindings ?: Sparse()
        // Prepared turns, not the full DB index, prove which supplements are mounted.
        // listKey frames conversation, run, source id and occurrence.
        val supplements: HashMap<String, Int> = sameRows?.supplements ?: HashMap()

        // Only the speculative 96px pass gets this view. The archive, slot plan,
        // media gallery and normal resolver always see every original row. Use
        // the sparse index to avoid walking a long text-only prefix a second time.
        fun thumbnailInputs(rows: List<Content>, checkActive: () -> Unit): List<Content> {
            val media = turns.slice(0, rows.size)
            if (media.isEmpty()) return rows
            if (Dmr.pressure() != 0) return emptyList()
            var remaining = ArchiveThumbnails.MAX_ENTRIES
            for (i in media.indices.reversed()) {
                checkActive()
                val blocks = when (val turn = media[i]) {
                    is ChatTurnUi.User -> turn.content
                    is ChatTurnUi.Assistant -> turn.content
                }
                for (block in blocks) if (block.isInlineMedia() && --remaining < 0) {
                    // Never partially rewrite a physical row or a segment.
                    return rows.subList(turns.position(i) + 1, rows.size)
                }
            }
            return rows
        }

        init {
            var pageBytes = 0L
            var markdownBytes = 0L
            rows.forEachIndexed { row, item ->
                checkActive()
                pageBytes += item.bytes.coerceAtLeast(0L)
                markdownBytes += markdown[row]?.retainedBytes ?: 0L
                if (sameRows != null) return@forEachIndexed
                for (turn in item.turns) {
                    if (turn is ChatTurnUi.User && turn.ownerMessageId != turn.id) supplements[turn.listKey] = row
                    val blocks = when (turn) { is ChatTurnUi.User -> turn.content; is ChatTurnUi.Assistant -> turn.content }
                    if (blocks.any { it.isInlineMedia() }) turns.add(row, turn)
                }
                for (video in item.videos) bindings.add(row, video)
            }
            footprint = ArchiveFootprint(pageBytes, markdownBytes)
        }
    }
    /** The byte/row cut may separate a physical supplement from its earlier owner.
     * Keep standalone rows until the corresponding embedded turn is published. */
    internal fun recentTurns(prefix: Int, recent: List<ChatTurnUi>): List<ChatTurnUi> {
        if (prefix <= 0 || gallery.supplements.isEmpty()) return recent
        val end = galleryEnd(prefix)
        fun mirrored(turn: ChatTurnUi): Boolean {
            if (turn !is ChatTurnUi.User || turn.pending || turn.ownerMessageId != turn.id) return false
            val row = gallery.supplements[turn.listKey] ?: return false
            return row in firstGalleryRow until end
        }
        // Preserve the streaming partition and reference identity on the common path.
        // Do not inspect the same prefix twice when a supplement crosses the cut.
        val first = recent.indexOfFirst(::mirrored)
        if (first < 0) return recent
        return buildList(recent.size - 1) {
            for (i in 0 until first) add(recent[i])
            for (i in first + 1 until recent.size) {
                val turn = recent[i]
                if (!mirrored(turn)) add(turn)
            }
        }
    }

    private val firstGalleryRow: Int get() = layout?.endRow(slotStart) ?: galleryStart
    private fun galleryEnd(prefix: Int): Int {
        require(prefix >= 0)
        if (layout != null) return layout.endRow(slotStart + minOf(prefix, listCount(prepared.size)))
        return galleryStart + minOf(prefix, prepared.size)
    }
    internal fun mediaTurns(prefix: Int) = gallery.turns.slice(firstGalleryRow, galleryEnd(prefix))
    internal fun mediaBindings(prefix: Int) = gallery.bindings.slice(firstGalleryRow, galleryEnd(prefix))
    internal fun findTurn(key: String): ChatTurnUi? {
        for (i in prepared.indices) {
            val turns = prepared[i].turns
            for (j in turns.indices) {
                val turn = turns[j]
                if (turn.matchesKey(key)) return turn
            }
        }
        return null
    }
    internal fun quoteImage(source: String): MessageImageUi? {
        // Gallery order is physical order, including repeated owners and segments.
        for (turn in mediaTurns(prepared.size)) {
            val blocks = when (turn) { is ChatTurnUi.User -> turn.content; is ChatTurnUi.Assistant -> turn.content }
            val first = blocks.firstOrNull { it is MessageContentUi.Image } as? MessageContentUi.Image ?: continue
            if (turn.messageQuoteLocator() == source) return first.image
        }
        return null
    }
    internal fun copyText(key: String): String? = prepared.firstNotNullOfOrNull { it.copyText[key] }
    internal fun target(request: ChatScrollRequest?, prefix: Int): Int {
        if (request == null || request.messageId == null && request.listKey == null) return -1
        require(prefix >= 0)
        for (i in 0 until minOf(prefix, listCount(prepared.size))) {
            val row = index.rows[position(i)]
            if (request.ownerMessageId != null && request.ownerMessageId != row.id) continue
            val slice = layout?.slice(slotStart + i)
            if (slice != null) {
                // Keep the old first key (including offsets spanning later turns)
                // and resolve joined source aliases to the exact displayed turn.
                if (request.targetIndex(slice.turns) == 0) return i
                continue
            }
            if (request.viewportOffsetPx != null && row.key == request.listKey ||
                row.matches(request.messageId, request.segmentIndex, request.listKey, index.conversation)) return i
        }
        return -1
    }

    internal companion object {
        // The recent window already includes cheap neighbours. When it stops at a
        // heavy run, bound the first pass independently of total conversation size.
        private const val NEAR_ROWS = 4

        enum class BatchPhase { CONTENT, MARKDOWN, MEDIA }

        // Keep the first screen and its immediate neighbours eager. Farther
        // back, publish cumulative previews in strides, not once per SQL group.
        // The limit is in rows, not time. Never postpone the last known page.
        fun offerNear(published: Int, available: Int, exhausted: Boolean): Boolean =
            exhausted || published < 16 || available - published >= (published / 2).coerceIn(8, 24)

        // Pages are newest first. The worker already joined the physical
        // boundaries with prependNear. Check every row *by identity* before
        // transferring the immutable content, and rebuild slot ownership across
        // the entire joined prefix. Never retain page callbacks or their indices.
        fun joinNear(index: ChatHistoryIndex, pages: List<IndexedChatHistory>, checkActive: () -> Unit,
            detail: suspend (Int, String) -> WorkStepUi?): IndexedChatHistory {
            val rows = ArrayList<Content>(index.rows.size)
            val documents = ArrayList<PreparedHistoryMarkdown?>(index.rows.size)
            for (i in pages.indices.reversed()) {
                checkActive()
                val page = pages[i]
                require(page.preview && page.index.conversation == index.conversation && page.layout == null &&
                    page.galleryStart == 0 && page.prepared.size == page.index.rows.size)
                for (j in page.prepared.indices) {
                    require(index.rows.getOrNull(rows.size) === page.index.rows[j])
                    rows.add(page.prepared[j])
                    documents.add(page.markdown[j])
                }
            }
            require(rows.size == index.rows.size)
            val gallery = heapHistoryPhase(Stage.HISTORY_BATCH_LAYOUT) {
                Gallery(rows, documents, checkActive, ArchiveTurnSlots.prepare(index, 0, rows, checkActive))
            }
            checkActive()
            return IndexedChatHistory(index, rows, documents, null, preview = true, gallery = gallery,
                loadToolDetail = detail)
        }

        fun prepare(index: ChatHistoryIndex, count: Int, checkActive: () -> Unit,
            load: (ChatHistoryIndex.Row) -> Content,
            prepareMarkdown: (Content) -> PreparedHistoryMarkdown? = { null },
            prepareMedia: (List<Content>) -> ImageChatHost.QueuedThumbnails? = { null },
            onPreview: ((IndexedChatHistory) -> Unit)? = null,
            readySuffix: IndexedChatHistory? = null,
            previewOnly: Boolean = false,
            previous: IndexedChatHistory? = null,
            displayReceipts: DisplayReceipts? = null,
            beforeMedia: ((IndexedChatHistory) -> Unit)? = null,
            onBatchPhase: ((preview: Boolean, older: Boolean, phase: BatchPhase, rows: Int) -> Unit)? = null,
            detail: suspend (Int, String) -> WorkStepUi?): IndexedChatHistory {
            require(count in 0..index.rows.size)
            // Only contiguous, fully prepared rows are ever addressable. Keep the live
            // suffix in both indices so prefixSize() has the same sequence boundary.
            val start = if (onPreview != null && count > NEAR_ROWS) count - NEAR_ROWS else 0
            // Only refresh a complete open archive, never retain a chain of older snapshots.
            // Every load still consults the current derived display (children, timeline and
            // checkpoints may change independently of the physical message revision).
            val prior = previous?.takeIf { !it.preview && it.index.conversation == index.conversation && onPreview == null }
            fun batch(from: Int, end: Int, near: IndexedChatHistory?): IndexedChatHistory {
                // Allocate the final vectors once. A published preview has its own small
                // vectors; only its references are appended, never the entire older batch.
                val size = end - from
                val capacity = size + (near?.prepared?.size ?: 0)
                // Slot collision checks also involve the unprepared suffix. Either
                // its index is identical, or the merge below must verify every row.
                var sameRows = prior?.takeIf {
                    !previewOnly && near == null && from == 0 && size == it.prepared.size &&
                        it.layout == null && it.galleryStart == 0 &&
                        (index.rows === it.index.rows || size == index.rows.size && size == it.index.rows.size)
                }?.gallery
                val rows = ArrayList<Content>(capacity)
                val markdown = ArrayList<PreparedHistoryMarkdown?>(capacity)
                onBatchPhase?.invoke(previewOnly || from > 0, near != null, BatchPhase.CONTENT, size)
                heapHistoryPhase(Stage.HISTORY_BATCH_CONTENT) {
                    var oldPosition = 0
                    for (position in from until end) {
                        checkActive()
                        val row = index.rows[position]
                        val current = load(row)
                        // A removed/embedded user can shift every following position. Merge
                        // ordered sequences, then prove both metadata and derived content.
                        if (prior != null) {
                            val old = prior.index.rows
                            while (oldPosition < prior.prepared.size && old[oldPosition].seq < row.seq) oldPosition++
                            if (oldPosition < prior.prepared.size && old[oldPosition] == row &&
                                current == prior.prepared[oldPosition]) {
                                if (oldPosition != position) sameRows = null
                                rows.add(prior.prepared[oldPosition])
                                markdown.add(prior.markdown[oldPosition])
                                oldPosition++
                                continue
                            }
                        }
                        sameRows = null
                        rows.add(current)
                        markdown.add(null)
                    }
                }
                checkActive()
                onBatchPhase?.invoke(previewOnly || from > 0, near != null, BatchPhase.MARKDOWN, size)
                heapHistoryPhase(Stage.HISTORY_BATCH_MARKDOWN) {
                    for (i in 0 until size) {
                        checkActive()
                        if (markdown[i] == null) markdown[i] = prepareMarkdown(rows[i])
                    }
                    if (near != null) {
                        for (i in near.prepared.indices) {
                            rows.add(near.prepared[i])
                            markdown.add(near.markdown[i])
                        }
                    }
                }
                // The gallery and the row payloads are complete without a thumbnail.
                // Never wait for a file, controller lock or codec to extend a preview.
                // Its visible rows can still use the normal owner-checked image loader.
                val gallery = heapHistoryPhase(Stage.HISTORY_BATCH_LAYOUT) {
                    val shared = sameRows
                    val slots = if (shared == null) ArchiveTurnSlots.prepare(index, from, rows, checkActive) else shared.slots
                    Gallery(rows, markdown, checkActive, slots, shared)
                }
                checkActive()
                if (from > 0) {
                    val slice = ChatHistoryIndex(index.conversation, index.rows.subList(from, index.rows.size))
                    return IndexedChatHistory(slice, rows, markdown, null, preview = true, gallery = gallery) { position, key ->
                        detail(from + position, key)
                    }
                }
                fun readable() = IndexedChatHistory(index, rows, markdown, null, preview = true,
                    gallery = gallery, loadToolDetail = detail)
                if (previewOnly) return readable()
                // If a bounded pass stopped early, offer the remaining validated rows
                // before starting the one newest-first, budgeted thumbnail pass.
                if (size > 0) beforeMedia?.invoke(readable())
                checkActive()
                onBatchPhase?.invoke(false, near != null, BatchPhase.MEDIA, rows.size)
                val media = heapHistoryPhase(Stage.HISTORY_BATCH_MEDIA) {
                    val inputs = gallery.thumbnailInputs(rows, checkActive)
                    if (inputs.isEmpty() && rows.isNotEmpty()) null else prepareMedia(inputs)
                }
                checkActive()
                val thumbnails = media?.let { ArchiveThumbnails.retain(it, checkActive) }
                return IndexedChatHistory(index, rows, markdown, thumbnails, preview = false,
                    gallery = gallery, displayReceipts = displayReceipts, loadToolDetail = detail)
            }
            if (readySuffix != null) {
                val older = count - readySuffix.prepared.size
                if (readySuffix.preview && readySuffix.index.conversation == index.conversation && older >= 0 &&
                    index.rows.subList(older, count) == readySuffix.index.rows) {
                    return batch(0, older, readySuffix)
                }
            }
            if (start == 0) return batch(0, count, null)
            val near = batch(start, count, null)
            checkNotNull(onPreview)(near)
            checkActive()
            return batch(0, start, near)
        }
    }
}
