package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ImageChatHost
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.ChatTimelineEntry

/** The published prefix is complete. Scrolling never starts a history read or evicts a row. */
class IndexedChatHistory internal constructor(
    internal val index: ChatHistoryIndex,
    private val prepared: List<Content>,
    private val markdown: List<PreparedHistoryMarkdown?>,
    internal val media: ImageChatHost.QueuedThumbnails?,
    internal val loadToolDetail: suspend (Int, String) -> WorkStepUi?,
) {
    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    internal fun prefixSize(before: Long?): Int = minOf(index.prefixSize(before), prepared.size)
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
    internal fun mediaTurns(prefix: Int): List<ChatTurnUi> = prepared.asSequence().take(prefix)
        .flatMap { it.turns.asSequence() }.filter { turn ->
            val media = when (turn) { is ChatTurnUi.User -> turn.content; is ChatTurnUi.Assistant -> turn.content }
            media.any { it.isInlineMedia() }
        }.toList()
    internal fun mediaBindings(prefix: Int): List<MessageMediaVideoBinding> = prepared.asSequence().take(prefix).flatMap { it.videos }.toList()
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
        fun prepare(index: ChatHistoryIndex, count: Int, checkActive: () -> Unit,
            load: (ChatHistoryIndex.Row) -> Content,
            prepareMarkdown: (Content) -> PreparedHistoryMarkdown? = { null },
            prepareMedia: (List<Content>) -> ImageChatHost.QueuedThumbnails? = { null },
            detail: suspend (Int, String) -> WorkStepUi?): IndexedChatHistory {
            require(count in 0..index.rows.size)
            val rows = List(count) { position ->
                checkActive()
                load(index.rows[position])
            }
            checkActive()
            val markdown = rows.map { checkActive(); prepareMarkdown(it) }
            val media = prepareMedia(rows)
            checkActive()
            return IndexedChatHistory(index, rows, markdown, media, detail)
        }
    }
}
