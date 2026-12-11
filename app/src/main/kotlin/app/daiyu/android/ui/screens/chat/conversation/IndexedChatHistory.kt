package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.HistoryMemoryBudget
import app.daiyu.android.timeline.ChatTimelineEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/** The archive owns list identity; the bounded cache owns only dispensable render data. */
class IndexedChatHistory internal constructor(
    internal val index: ChatHistoryIndex,
    private val load: suspend (ChatHistoryIndex.Row) -> Content?,
) {
    internal data class Content(val turns: List<ChatTurnUi>, val timeline: List<ChatTimelineEntry>,
        val copyText: Map<String, String>, val videos: List<MessageMediaVideoBinding>, val bytes: Long)

    private data class Demand(val visible: List<Int>, val near: List<Int>)
    private val requests = Channel<Demand>(Channel.CONFLATED)
    private val content = mutableStateMapOf<Int, Content>()
    private val failed = mutableStateMapOf<Int, Boolean>()
    private val lru = LinkedHashMap<Int, Long>(16, .75f, true)
    private val knownCosts = HashMap<Int, Long>()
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
            previous.knownCosts[position]?.let { knownCosts[next] = it }
            previous.content[position]?.let { item ->
                content[next] = item
                lru[next] = item.bytes
                bytes += item.bytes
            }
        }
    }
    private var bytes = 0L
    private val memory = HistoryMemoryBudget.current()
    private val budget = memory.pageBytes
    private val visibleBudget = memory.retainedWindowBytes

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

    // Keep one reader, but never let an obsolete read queue in front of missing screen content.
    internal suspend fun hydrate(): Unit = coroutineScope {
        var demand = requests.receive()
        var attempted = hashSetOf<Int>()
        while (true) {
            requests.tryReceive().getOrNull()?.let { incoming -> demand = incoming; attempted = hashSetOf() }
            val keep = demand.visible.toSet()
            val near = demand.near.toSet()
            demand.visible.forEach { lru[it] } // Recency follows actual reading, not prefetch order.
            val eligible: (Int) -> Boolean = { it in index.rows.indices && it !in content && it !in failed && it !in attempted }
            fun admissible(position: Int, visible: Set<Int>, nearby: Set<Int>): Boolean =
                eligible(position) && knownCosts[position]?.let { cost ->
                    historyCacheEvictions(lru, bytes, position, cost, visible, nearby, budget, visibleBudget) != null
                } != false
            val next = demand.visible.firstOrNull { admissible(it, keep, near) }
                ?: demand.near.firstOrNull { admissible(it, keep, near) }
            if (next == null) { demand = requests.receive(); attempted = hashSetOf(); continue }
            attempted += next
            val started = System.nanoTime()
            val read = async {
                try { load(index.rows[next]) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            var obsolete = false
            fun accept(incoming: Demand) {
                demand = incoming
                attempted = hashSetOf(next)
                val visible = incoming.visible.toSet()
                obsolete = next !in visible && (visible.isEmpty() && incoming.near.isEmpty() ||
                    incoming.visible.any { admissible(it, visible, emptySet()) })
            }
            var done = false
            var loaded: Content? = null
            while (!done && !obsolete) {
                select<Unit> {
                    requests.onReceive { accept(it) }
                    read.onAwait { loaded = it; done = true }
                }
            }
            if (obsolete) {
                read.cancelAndJoin()
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("history_index_hydrate",
                    "outcome" to "superseded", "position" to next,
                    "cached_rows" to lru.size, "cached_bytes" to bytes,
                    "read_and_dispatch_us" to ((System.nanoTime() - started) / 1000))
                continue
            }
            requests.tryReceive().getOrNull()?.let { incoming -> demand = incoming; attempted = hashSetOf(next) }
            val completed = loaded
            var admitted = false
            if (completed == null) failed[next] = true else {
                knownCosts[next] = completed.bytes
                val evictions = historyCacheEvictions(lru, bytes, next, completed.bytes, demand.visible.toSet(),
                    demand.near.toSet(), budget, visibleBudget)
                if (evictions != null) {
                    Snapshot.withMutableSnapshot {
                        evictions.forEach { content.remove(it) }
                        content[next] = completed
                    }
                    for (position in evictions) bytes -= checkNotNull(lru.remove(position))
                    lru[next] = completed.bytes
                    bytes += completed.bytes
                    admitted = true
                }
            }
            app.daiyu.android.diagnostics.ChatGeometryTrace.sample("history_index_hydrate",
                "outcome" to when { completed == null -> "failed"; admitted -> "ready"; else -> "not_cached" },
                "read_and_dispatch_us" to ((System.nanoTime() - started) / 1000),
                "cached_rows" to lru.size, "cached_bytes" to bytes,
                "position" to next, "visible" to (next in demand.visible), "row_bytes" to completed?.bytes)
        }
    }
}

/** Plan before mutating: a rejected speculative read must not evict anything. */
internal fun historyCacheEvictions(entries: Map<Int, Long>, bytes: Long, position: Int, cost: Long,
    visible: Set<Int>, near: Set<Int>, prefetchBudget: Long, visibleBudget: Long): List<Int>? {
    val onScreen = position in visible
    if (!onScreen && position !in near) return null
    val limit = if (onScreen) maxOf(visibleBudget, cost) else prefetchBudget
    var remaining = bytes
    val victims = mutableListOf<Int>()
    for ((candidate, size) in entries) {
        if (remaining + cost <= limit && entries.size - victims.size < 160) break
        if (candidate in visible || !onScreen && candidate in near) continue
        victims += candidate
        remaining -= size
    }
    if (remaining + cost <= limit && entries.size - victims.size < 160) return victims
    // Unusually dense visible content can exceed the budget. Do not alternate two rows
    // between content and placeholders: retry once the visible set changes instead.
    return null
}
