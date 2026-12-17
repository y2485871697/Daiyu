package app.daiyu.android.ui.screens.chat.conversation

/** First measurement is navigation/restoration, never a streaming-output animation. */
internal fun initialChatListIndex(request: ChatScrollRequest?, targetIndex: Int, tailIndex: Int): Int = when {
    targetIndex >= 0 -> targetIndex
    request?.viewportOffsetPx != null -> tailIndex.coerceAtLeast(0)
    request == null || request.followBottom && request.messageId == null && request.listKey == null -> tailIndex.coerceAtLeast(0)
    else -> 0
}

internal fun initialChatPositionPending(request: ChatScrollRequest?, consumedSerial: Long?, followBottom: Boolean): Boolean =
    request?.let {
        it.serial != consumedSerial && (it.viewportOffsetPx != null ||
            it.followBottom && it.messageId == null && it.listKey == null)
    } ?: followBottom

/** An empty snapshot is not a completed layout; only a measured alignment can finish it. */
internal fun retainInitialChatPosition(pending: Boolean, followBottom: Boolean, aligned: Boolean = false): Boolean =
    pending && followBottom && !aligned

/** Main thread, one selection only. Either the first measurement or the nearby rows can arrive first. */
internal class SidebarHistoryLanding(val owner: String) {
    private var waiting = false
    private var closed = false
    private var publish: (() -> Unit)? = null

    fun measure(gap: Boolean) {
        waiting = gap
        if (!gap) return
        val pending = publish ?: return
        finish()
        pending()
    }

    fun offer(attach: () -> Unit) {
        if (closed) return
        publish = attach
        measure(waiting)
    }

    fun finish() {
        closed = true
        publish = null
    }
}

/** The preview is the suffix of the full archive. Never scan an unbounded index on the UI thread. */
internal fun relocatedArchiveIndex(previousPrefix: Int, newPrefix: Int, first: Int, key: Any?,
    archive: IndexedChatHistory?): Int {
    if (first !in 0 until previousPrefix || newPrefix <= previousPrefix) return -1
    val shifted = first + (newPrefix - previousPrefix)
    return if (key != null && archive?.index?.rows?.getOrNull(shifted)?.key == key) shifted else -1
}
