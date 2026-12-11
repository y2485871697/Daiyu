package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.mutableStateMapOf
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.ChatHistoryPayload
import app.daiyu.android.timeline.ChatTimelineEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible

/** The archive owns list identity; the bounded cache owns only dispensable render data. */
class IndexedChatHistory internal constructor(
    internal val index: ChatHistoryIndex,
    private val load: (ChatHistoryIndex.Row) -> Content?,
) {
    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    private data class Demand(val visible: List<Int>, val near: List<Int>)
    private val requests = Channel<Demand>(Channel.CONFLATED)
    private val content = mutableStateMapOf<Int, Content>()
    private val failed = mutableStateMapOf<Int, Boolean>()
    private val lru = LinkedHashMap<Int, Long>(16, .75f, true)
    private val heights = HashMap<Int, Int>()
    private var measurementKey: Triple<Int, Float, Float>? = null
    internal fun height(position: Int, key: Triple<Int, Float, Float>): Int? = heights[position].takeIf { measurementKey == key }
    internal fun recordHeight(position: Int, key: Triple<Int, Float, Float>, px: Int) {
        if (measurementKey != key) { measurementKey = key; heights.clear() }
        heights[position] = px
    }
    internal fun mediaTurns(prefix: Int): List<ChatTurnUi> = content.entries.asSequence().filter { it.key < prefix }
        .sortedBy { it.key }.flatMap { it.value.turns.asSequence() }.filter { turn ->
            val blocks = when (turn) { is ChatTurnUi.User -> turn.content; is ChatTurnUi.Assistant -> turn.content }
            blocks.any { it.isInlineMedia() }
        }.toList()
    internal fun mediaBindings(prefix: Int): List<MessageMediaVideoBinding> =
        content.entries.filter { it.key < prefix }.flatMap { it.value.videos }

    internal fun inherit(previous: IndexedChatHistory) {
        if (index.conversation != previous.index.conversation) return
        measurementKey = previous.measurementKey
        for ((position, old) in previous.index.rows.withIndex()) {
            val next = index.rows.binarySearchBy(old.seq) { it.seq }
            if (next < 0 || index.rows[next] != old) continue
            previous.heights[position]?.let { heights[next] = it }
            previous.content[position]?.let { item ->
                content[next] = item
                lru[next] = item.bytes
                bytes += item.bytes
            }
        }
    }
    private var bytes = 0L
    private val budget = ChatHistoryPayload.pageBudget

    internal fun content(position: Int): Content? = content[position]
    internal fun failed(position: Int): Boolean = failed[position] == true
    internal fun findTurn(key: String): ChatTurnUi? = content.values.firstNotNullOfOrNull { item ->
        item.turns.firstOrNull { it.matchesKey(key) }
    }
    internal fun copyText(key: String): String? = content.values.firstNotNullOfOrNull { it.copyText[key] }
    internal fun target(request: ChatScrollRequest?, prefix: Int): Int {
        if (request == null || request.messageId == null && request.listKey == null) return -1
        return index.rows.subList(0, prefix).indexOfFirst {
            (request.ownerMessageId == null || request.ownerMessageId == it.id) &&
                it.matches(request.messageId, request.segmentIndex, request.listKey, index.conversation)
        }
    }

    internal fun demand(visible: List<Int>, near: List<Int> = emptyList()) {
        requests.trySend(Demand(visible, near))
    }
    internal fun retry(position: Int) { failed.remove(position); demand(listOf(position)) }

    // One reader. A reversal updates priority after the in-flight row, never cancels and reopens it.
    internal suspend fun hydrate() {
        var demand = requests.receive()
        var attempted = hashSetOf<Int>()
        while (true) {
            requests.tryReceive().getOrNull()?.let { incoming -> demand = incoming; attempted = hashSetOf() }
            val next = (demand.visible.asSequence() + demand.near.asSequence()).firstOrNull {
                it in index.rows.indices && it !in content && it !in failed && it !in attempted
            }
            if (next == null) { demand = requests.receive(); attempted = hashSetOf(); continue }
            attempted += next
            val started = System.nanoTime()
            val loaded = try { runInterruptible(Dispatchers.IO) { load(index.rows[next]) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            var admitted = loaded != null
            if (loaded == null) failed[next] = true else {
                val protected = (requests.tryReceive().getOrNull()?.also { incoming ->
                    demand = incoming
                    attempted = hashSetOf(next)
                } ?: demand).visible.toSet()
                while (lru.isNotEmpty() && (bytes + loaded.bytes > budget || lru.size >= 160)) {
                    val evicted = lru.keys.firstOrNull { it !in protected }
                    if (evicted == null && next !in protected) { admitted = false; break }
                    val position = evicted ?: lru.keys.first()
                    bytes -= lru.remove(position) ?: 0
                    content.remove(position)
                }
                if (admitted) {
                    content[next] = loaded
                    lru[next] = loaded.bytes
                    bytes += loaded.bytes
                }
            }
            app.daiyu.android.diagnostics.ChatGeometryTrace.sample("history_index_hydrate",
                "outcome" to when { loaded == null -> "failed"; admitted -> "ready"; else -> "not_cached" },
                "read_and_dispatch_us" to ((System.nanoTime() - started) / 1000),
                "cached_rows" to lru.size, "cached_bytes" to bytes)
        }
    }
}
