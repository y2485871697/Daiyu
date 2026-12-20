package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.mutableStateOf
import app.daiyu.android.storage.ChatCacheBudget
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory.Content
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Main owns the slots. A worker returns immutable data only to its calling
 * archive. A cancelled demand cannot install into a replacement archive. */
internal class ArchiveWindow(size: Int, private val read: (Int) -> Content) {
    private class Slot {
        val lock = Mutex()
        val row = mutableStateOf<Content?>(null)
        val document = mutableStateOf<PreparedHistoryMarkdown?>(null)
        var pins = 0
    }
    private val slots = Array(size) { Slot() }
    private val order = LinkedHashSet<Int>()
    private val foreground = Mutex()
    private val speculative = Mutex()
    operator fun get(i: Int) = slots.getOrNull(i)?.document?.value
    fun content(i: Int) = slots.getOrNull(i)?.row?.value
    fun ready(i: Int) = content(i)?.let { row ->
        row.turns.none { it is ChatTurnUi.Assistant } || get(i) != null
    } == true
    fun find(key: String, start: Int, count: Int): ChatTurnUi? = order.asSequence()
        .filter { it in start until start + count }.sorted()
        .firstNotNullOfOrNull { i -> content(i)?.turns?.firstOrNull { it.matchesKey(key) } }

    fun pin(i: Int) {
        slots[i].pins++
        if (order.remove(i)) order.add(i)
    }
    fun unpin(i: Int) {
        check(slots[i].pins > 0)
        slots[i].pins--
        trim()
    }
    suspend fun resolve(i: Int): Content {
        pin(i)
        try {
            content(i)?.let { return it }
            request(i, false, sourceOnly = true)
            return checkNotNull(content(i))
        } finally { unpin(i) }
    }
    suspend fun request(i: Int, lookahead: Boolean, sourceOnly: Boolean = false) {
        if (ready(i) || (lookahead && ChatCacheBudget.constrained())) return
        val slot = slots[i]
        val lane = if (lookahead) speculative else foreground
        // Take the lane first so a queued prefetch never locks out visible work.
        lane.withLock {
            slot.lock.withLock {
                if (ready(i) || (lookahead && slot.pins > 0)) return
                val row = content(i) ?: runInterruptible(Dispatchers.IO) { read(i) }
                currentCoroutineContext().ensureActive()
                if (lookahead && slot.pins == 0 && row.bytes > ChatCacheBudget.SPARE_BYTES) return
                order.remove(i); order.add(i)
                slot.row.value = row
                try {
                    if (sourceOnly || row.turns.none { it is ChatTurnUi.Assistant }) return
                    val document = runInterruptible(Dispatchers.Default) {
                        PreparedHistoryMarkdown(row.turns) {
                            if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (slot.row.value === row) slot.document.value = document
                } finally { trim() }
            }
        }
    }
    private fun trim() {
        var spare = 0
        var bytes = if (ChatCacheBudget.constrained()) 0L else ChatCacheBudget.SPARE_BYTES
        for (i in order.toList().asReversed()) {
            val slot = slots[i]
            if (slot.pins > 0) continue
            val cost = slot.row.value?.bytes ?: 0L
            if (spare >= 24 || cost > bytes) {
                order.remove(i)
                slot.document.value = null
                slot.row.value = null
            } else { spare++; bytes -= cost }
        }
    }
}

/** Direction and number of rows crossed between observations bias both edges.
 * Keep reverse neighbours even on a long fling; never scan the entire prefix. */
internal fun archiveLookahead(first: Int, last: Int, previous: Int, prefix: Int): List<Int> {
    if (first < 0 || last < first || prefix <= 0 || first >= prefix + 18) return emptyList()
    val span = (last - first + 1).coerceIn(2, 9)
    val delta = if (previous < 0) 0 else (first - previous).coerceIn(-9, 9)
    val ahead = span + kotlin.math.abs(delta)
    val behind = if (delta == 0) span else (span / 2).coerceIn(2, 6)
    return buildList {
        for (step in 1..ahead) {
            val left = first - step
            val right = last + step
            if (delta > 0 && right in 0 until prefix) add(right)
            if ((delta <= 0 || step <= behind) && left in 0 until prefix) add(left)
            if (delta <= 0 && step <= behind && right in 0 until prefix) add(right)
        }
    }
}
