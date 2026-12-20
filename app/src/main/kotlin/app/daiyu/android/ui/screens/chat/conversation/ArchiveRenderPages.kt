package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.timeline.ChatTimelineEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil

// Sample consumed movement, not pointer travel. Coalesce multiple callbacks in one frame.
internal class ArchiveMotionSample {
    private var start = 0L
    private var pending = 0f
    var forward = false
        private set
    var pixelsPerSecond = 0f
        private set
    fun move(delta: Float, now: Long) {
        val dt = now - start
        if (start == 0L || dt > 150_000_000L || forward != (delta < 0f)) {
            start = now
            pending = 0f
            pixelsPerSecond = 0f
            forward = delta < 0f
            return
        }
        pending += abs(delta)
        if (dt < 4_000_000L) return
        pixelsPerSecond = pending * 1_000_000_000f / dt
        pending = 0f
        start = now
    }
}

// Only the auxiliary projection is paged. Distance is measured in pixels, converted
// using visible physical extents; the count and weight limits apply to speculation only.
internal data class ArchiveBand(val first: Int, val last: Int, val before: Int, val after: Int, val forward: Boolean) {
    fun candidates(prefix: Int): List<Int> = buildList { visit(prefix) { add(it) } }
    inline fun visit(prefix: Int, emit: (Int) -> Unit) {
        for (distance in 1..maxOf(before, after)) {
            val left = first - distance
            val right = last + distance
            if (forward && distance <= after && right in 0 until prefix) emit(right)
            if (distance <= before && left in 0 until prefix) emit(left)
            if (!forward && distance <= after && right in 0 until prefix) emit(right)
        }
    }
    companion object {
        fun estimate(first: Int, last: Int, extent: Int, viewport: Int, speed: Float, forward: Boolean,
            latencyNs: Long): ArchiveBand {
            val typical = extent.coerceAtLeast(1).toDouble() / (last - first + 1)
            val screen = viewport.coerceAtLeast(1).toDouble()
            val lead = (2.0 * speed * latencyNs / 1e9).coerceIn(screen, screen * 6)
            fun count(px: Double) = ceil(px / typical).toInt().coerceIn(1, 32)
            val ahead = count(lead)
            val behind = count(maxOf(screen, lead / 2))
            return ArchiveBand(first, last, if (forward) behind else ahead, if (forward) ahead else behind, forward)
        }
    }
}

internal val LocalArchivePlan = staticCompositionLocalOf<ArchiveRenderPlan?> { null }

// Every reference is scoped to this publication. Never reuse a tool partition by message ID.
internal class ArchiveRenderPlan(content: IndexedChatHistory.Content, private val markdown: PreparedHistoryMarkdown?) {
    val parts = content.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>().let { events ->
        if (events.isEmpty()) emptyMap() else reconnectPartsForTurns(content.turns, events)
    }
    val fallback = if (content.timeline.isEmpty()) emptyMap() else reconnectFallbackEntriesForTurns(
        content.turns, content.timeline, parts.values.flatMapTo(hashSetOf()) { it.placedIds })
    // A physical row may bundle multiple replies, including equal copies. Do not use
    // data-class equality (or an ID) as a substitute for the publication identity.
    private class Reply(val turn: ChatTurnUi.Assistant, markdown: PreparedHistoryMarkdown?) {
        val ordered = turn.workflowContent()
        val body = if (markdown == null || ordered.sections.isNotEmpty()) null else {
            val texts = (ordered.leading + ordered.body).filterIsInstance<MessageContentUi.Text>()
            val windows = if (texts.any { it.markdownWindow != null }) texts.map { it.markdownWindow } else emptyList()
            if (texts.isEmpty()) null else markdown.projection(texts.map { it.text }, windows)
        }
    }
    private val replies = content.turns.mapNotNull { turn ->
        if (turn is ChatTurnUi.Assistant && !turn.isStreaming && parts[turn.listKey]?.parts.isNullOrEmpty())
            Reply(turn, markdown) else null
    }
    fun workflow(turn: ChatTurnUi.Assistant) = replies.firstOrNull { it.turn === turn }?.ordered
    fun projection(owner: PreparedHistoryMarkdown, sources: List<String>, windows: List<app.daiyu.android.MarkdownSourceWindow?>): MarkdownProjection? {
        if (owner !== markdown) return null
        for (reply in replies) {
            val body = reply.body ?: continue
            if (body.sources == sources && body.windows == windows) return body
        }
        return null
    }
}

/** Main-confined. A retained ticket survives overlapping bands. Leaving the budget or
 * disabling speculation retires it permanently, even if the same index comes back. */
internal class ArchiveDemand {
    class Ticket(val index: Int, val requestedNs: Long) {
        var plan: ArchiveRenderPlan? = null
        var generation = 0L
    }
    private val slots = HashMap<Int, Ticket>()
    private val order = arrayOfNulls<Ticket>(64)
    private var size = 0
    private var generation = 0L
    fun lookup(index: Int) = slots[index]?.plan
    fun clear() {
        slots.clear()
        order.fill(null)
        size = 0
    }
    fun update(band: ArchiveBand, prefix: Int, now: Long, weight: (Int) -> Long) {
        var budget = 2L * 1024 * 1024
        val oldSize = size
        size = 0
        generation++
        band.visit(prefix) { index ->
            if (budget < 4096L || size == order.size) return@visit
            val bytes = weight(index)
            if (bytes < 0 || bytes > budget) return@visit
            budget -= maxOf(4096L, bytes)
            val ticket = slots.getOrPut(index) { Ticket(index, now) }
            ticket.generation = generation
            order[size++] = ticket
        }
        for (i in size until oldSize) order[i] = null
        val iterator = slots.values.iterator()
        while (iterator.hasNext()) if (iterator.next().generation != generation) iterator.remove()
    }
    fun next(): Ticket? {
        for (i in 0 until size) {
            val ticket = checkNotNull(order[i])
            if (ticket.plan == null) return ticket
        }
        return null
    }
    fun publish(ticket: Ticket, plan: ArchiveRenderPlan): Boolean {
        if (slots[ticket.index] !== ticket) return false
        ticket.plan = plan
        return true
    }
}

internal class ArchiveRenderPages {
    private val demand = ArchiveDemand()
    private val samples = LongArray(32)
    private val sorted = LongArray(samples.size)
    private var count = 0
    private var cursor = 0
    private var latencyNs = 16_000_000L
    fun lookup(index: Int) = demand.lookup(index)

    fun reportMount(hit: Boolean) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_mount", "plan_hit" to hit)
    }

    private fun recordLatency(duration: Long) {
        samples[cursor] = duration
        cursor = (cursor + 1) % samples.size
        count = minOf(samples.size, count + 1)
        samples.copyInto(sorted, endIndex = count)
        sorted.sort(0, count)
        latencyNs = sorted[ceil(count * .95).toInt() - 1]
    }

    suspend fun follow(history: IndexedChatHistory, prefix: Int, list: LazyListState,
        motion: ArchiveMotionSample, enabled: () -> Boolean) = coroutineScope {
        // Wakeups carry no rows. At every completion consult the newest priority order.
        // One non-interruptible projection at most can outlive its window, never a backlog.
        val wake = Channel<Unit>(Channel.CONFLATED)
        var current: ArchiveBand? = null
        val builder = launch {
            for (signal in wake) {
                while (true) {
                    val ticket = demand.next() ?: break
                    val index = ticket.index
                    val plan = withContext(Dispatchers.Default) {
                        ArchiveRenderPlan(checkNotNull(history.content(index)), history.markdown(index))
                    }
                    val elapsed = System.nanoTime() - ticket.requestedNs
                    if (!demand.publish(ticket, plan)) {
                        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_cancel",
                            "prepared" to 0, "pending" to 1, "elapsed_ns" to elapsed)
                        continue
                    }
                    // Includes queue time, not just worker runtime. Not a display timestamp.
                    recordLatency(elapsed)
                    if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_page",
                        "prepared" to 1, "elapsed_ns" to elapsed, "p95_ns" to latencyNs,
                        "before" to current?.before, "after" to current?.after, "row" to index)
                }
            }
        }
        try {
            snapshotFlow {
                if (!enabled()) return@snapshotFlow null
                val layout = list.layoutInfo
                val items = layout.visibleItemsInfo
                val first = items.firstOrNull() ?: return@snapshotFlow null
                val last = items.last()
                if (first.index > prefix + 32) return@snapshotFlow null
                val speed = if (list.isScrollInProgress) motion.pixelsPerSecond else 0f
                ArchiveBand.estimate(first.index, last.index, last.offset + last.size - first.offset,
                    layout.viewportEndOffset - layout.viewportStartOffset, speed, motion.forward, latencyNs)
            }.collect { band ->
                current = band
                if (band == null) {
                    demand.clear()
                } else {
                    demand.update(band, prefix, System.nanoTime()) { index ->
                        val row = history.content(index) ?: return@update -1L
                        if (row.timeline.isEmpty() && row.turns.none { it is ChatTurnUi.Assistant }) -1L
                        else row.bytes.coerceAtLeast(0L)
                    }
                    if (demand.next() != null) wake.trySend(Unit)
                }
            }
        } finally {
            builder.cancel()
            wake.close()
            demand.clear()
        }
    }
}

@Composable
internal fun rememberArchivePages(history: IndexedChatHistory?, prefix: Int, list: LazyListState,
    motion: ArchiveMotionSample, enabled: () -> Boolean): ArchiveRenderPages? {
    if (history == null || prefix == 0) return null
    val pages = remember(history, prefix) { ArchiveRenderPages() }
    val gate = rememberUpdatedState(enabled)
    LaunchedEffect(pages, list) { pages.follow(history, prefix, list, motion) { gate.value() } }
    return pages
}
