package app.daiyu.android.ui.screens.chat.conversation

/** A displayed list with two owned, flat parts. Only a validated run cut creates it.
 * Neither part is a view into a previous publication. The stamp has no back reference:
 * keeping one for a layout decision never keeps an old reply, tool or window alive. */
internal class StreamingTurns private constructor(
    private val history: History,
    private val tail: List<ChatTurnUi>,
) : AbstractList<ChatTurnUi>(), RandomAccess {
    class Stamp(val size: Int)

    private class History(val rows: List<ChatTurnUi>, val owner: WorkStepOwnerUi) {
        val stamp = Stamp(rows.size)
        val replies by lazy { replyIndex(rows) }
        // Submission settlement checks id on both roles, including segmented rows.
        // Build only for a preview with a receipt, once per immutable history.
        val rowIds by lazy { rows.mapTo(hashSetOf()) { it.id } }
        // The display gate selects *all* segments by physical message id. Run
        // separation alone does not prove an id cannot also occur in history.
        val isolatedReplyId by lazy {
            owner.messageId.takeUnless { id -> replies.values.any { it.ownerMessageId == id } }
        }
        val media by lazy { mediaIn(rows) }
        val independentSteps by lazy { RunningTerminalTargets.independentOf(rows, owner) }
        // This proof belongs to these exact projected objects, not to their keys.
        // A control-only pass can change a historical flag without changing a key.
        val cleanControls by lazy {
            rows.none { row -> row is ChatTurnUi.Assistant &&
                (row.isStreaming || row.stopRequested || row.cleanupUnconfirmed || row.workProcess?.controlActivity != null) }
        }
    }

    // The stamp covers both the earlier rows and the run boundary. These are
    // the two owned lists, not subLists pointing back to this publication.
    val stamp get() = history.stamp
    val earlierRows get() = history.rows
    val runRows get() = tail
    val runOwner get() = history.owner
    fun containsRowId(id: String): Boolean = tail.any { it.id == id } || id in history.rowIds
    override val size = history.rows.size + tail.size
    override fun get(index: Int): ChatTurnUi =
        if (index < stamp.size) history.rows[index] else tail[index - stamp.size]

    // Gallery inputs are exactly the immutable prefix and the ordered, unfiltered
    // image/video values of the current run. Include owners, duplicates and every
    // metadata field, not just preview keys. A text delta must not rebuild all
    // callbacks for a run with an attachment. No lease or binding survives here.
    private val runMedia by lazy { mediaIn(tail) }
    internal data class GalleryBasis(val prefix: Stamp, val media: List<MessageContentUi>)
    val galleryBasis by lazy { GalleryBasis(stamp, runMedia) }

    // Step admission and control flags have different dependencies. A clock in
    // an old step needs clearing even if the row has no control flags, and vice versa.
    fun stepRows(scope: WorkStepOwnerUi?): List<ChatTurnUi> =
        if (scope == history.owner && history.independentSteps) tail else this

    fun project(stepScope: WorkStepOwnerUi?, change: TurnChange): StreamingTurns =
        projectParts(stepScope != null && stepRows(stepScope) === tail, change)

    // Only for a live, non-stopping pass with no cleanup warning. The mapper
    // resolved the actual last unsealed owner before asking to skip any rows.
    fun projectLiveControls(last: Int, change: TurnChange): StreamingTurns =
        projectParts(last in stamp.size until size && history.cleanControls, change)

    private fun projectParts(skipHistory: Boolean, change: TurnChange): StreamingTurns {
        val before = if (skipHistory) history.rows else history.rows.projectRows(0, change)
        val after = tail.projectRows(stamp.size, change)
        if (before === history.rows && after === tail) return this
        return StreamingTurns(if (before === history.rows) history else History(before, history.owner), after)
    }

    // Retain only Assistant values in action callbacks. Point reads do not assemble
    // the whole map. Bulk reads preserve the order and last-wins semantics of associateBy.
    private class Replies(
        private val earlier: Map<String, ChatTurnUi.Assistant>,
        private val live: Map<String, ChatTurnUi.Assistant>,
        private val isolatedReplyId: String?,
    ) : AbstractMap<String, ChatTurnUi.Assistant>() {
        override fun get(key: String) = live[key] ?: earlier[key]
        override val entries get() = (earlier + live).entries

        // A duplicate list key would take its *position* from earlier and its
        // value from live. Preserve even that ordering for workflow closure.
        fun candidates(id: String): Collection<ChatTurnUi.Assistant> =
            if (id == isolatedReplyId && live.keys.none { earlier.containsKey(it) }) live.values else values
    }

    companion object {
        fun join(previous: List<ChatTurnUi>, count: Int, tail: List<ChatTurnUi>, owner: WorkStepOwnerUi): StreamingTurns {
            require(count in 1..previous.size)
            val history = if (previous is StreamingTurns && previous.stamp.size == count &&
                previous.history.owner == owner) previous.history else History(List(count) { previous[it] }, owner)
            return StreamingTurns(history, tail.toList())
        }

        // Raw display candidates only: no route lease, resolver, thumbnails or authority.
        private fun mediaIn(rows: List<ChatTurnUi>): List<MessageContentUi> = buildList {
            for (turn in rows) {
                val blocks = when (turn) {
                    is ChatTurnUi.User -> turn.content
                    is ChatTurnUi.Assistant -> turn.content
                }
                for (block in blocks) if (block is MessageContentUi.Image || block is MessageContentUi.Video) add(block)
            }
        }

        fun media(rows: List<ChatTurnUi>): List<MessageContentUi> {
            if (rows !is StreamingTurns) return mediaIn(rows)
            val earlier = rows.history.media
            val live = rows.runMedia
            return when {
                earlier.isEmpty() -> live
                live.isEmpty() -> earlier
                else -> earlier + live
            }
        }

        private fun replyIndex(rows: List<ChatTurnUi>): Map<String, ChatTurnUi.Assistant> = buildMap {
            for (row in rows) if (row is ChatTurnUi.Assistant) put(row.listKey, row)
        }

        fun replies(rows: List<ChatTurnUi>): Map<String, ChatTurnUi.Assistant> = if (rows is StreamingTurns)
            Replies(rows.history.replies, replyIndex(rows.tail), rows.history.isolatedReplyId) else replyIndex(rows)

        fun repliesFor(index: Map<String, ChatTurnUi.Assistant>, ownerMessageId: String): List<ChatTurnUi.Assistant> {
            val candidates = if (index is Replies) index.candidates(ownerMessageId) else index.values
            return candidates.filter { it.ownerMessageId == ownerMessageId }
        }
    }
}

// Keep the absolute index primitive even for long windows.
internal fun interface TurnChange {
    fun apply(index: Int, row: ChatTurnUi): ChatTurnUi
}

private fun List<ChatTurnUi>.projectRows(offset: Int, change: TurnChange): List<ChatTurnUi> {
    var changed: MutableList<ChatTurnUi>? = null
    for ((index, row) in withIndex()) {
        val next = change.apply(offset + index, row)
        if (next !== row) {
            val copy = changed ?: toMutableList().also { changed = it }
            copy[index] = next
        }
    }
    return changed ?: this
}

internal fun List<ChatTurnUi>.projectTurns(stepScope: WorkStepOwnerUi? = null, change: TurnChange): List<ChatTurnUi> =
    if (this is StreamingTurns) project(stepScope, change) else projectRows(0, change)
