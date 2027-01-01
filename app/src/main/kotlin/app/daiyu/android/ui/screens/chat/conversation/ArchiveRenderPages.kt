package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import app.daiyu.android.memory.DmrLease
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

// A tall table can occupy the entire screen just before a run of short replies.
// Remember a bounded sample of *different* physical rows instead of weighting a
// table once per frame. This is only a hint for lookahead, never layout geometry.
internal class ArchiveRowExtents {
    private val indices = IntArray(16) { -1 }
    private val sizes = IntArray(16)
    private val sorted = IntArray(16)
    private var cursor = 0
    private var count = 0
    private var dirty = false
    fun record(index: Int, size: Int) {
        if (index < 0 || size <= 0) return
        val known = indices.indexOf(index)
        if (known >= 0 && sizes[known] == size) return
        val slot = if (known >= 0) known else cursor.also {
            cursor = (cursor + 1) % sizes.size
            count = minOf(count + 1, sizes.size)
        }
        indices[slot] = index
        sizes[slot] = size
        dirty = true
    }
    fun shortRow(): Int {
        if (count < 4) return Int.MAX_VALUE
        if (dirty) {
            sizes.copyInto(sorted, endIndex = count)
            sorted.sort(0, count)
            dirty = false
        }
        return sorted[(count - 1) / 4]
    }
}

// Only the auxiliary projection is paged. Distance is measured in pixels, converted
// using visible physical extents; the count and weight limits apply to speculation only.
internal data class ArchiveBand(val first: Int, val last: Int, val before: Int, val after: Int, val forward: Boolean,
    val moving: Boolean = false) {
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
            latencyNs: Long, recentShortRow: Int = Int.MAX_VALUE): ArchiveBand {
            val typical = minOf(extent.coerceAtLeast(1).toDouble() / (last - first + 1),
                recentShortRow.coerceAtLeast(1).toDouble())
            val screen = viewport.coerceAtLeast(1).toDouble()
            val lead = (2.0 * speed * latencyNs / 1e9).coerceIn(screen, screen * 6)
            fun count(px: Double) = ceil(px / typical).toInt().coerceIn(1, 32)
            val ahead = count(lead)
            val behind = count(maxOf(screen, lead / 2))
            return ArchiveBand(first, last, if (forward) behind else ahead, if (forward) ahead else behind, forward, moving = speed > 0f)
        }
    }
}

internal val LocalArchivePlan = staticCompositionLocalOf<ArchiveRenderPlan?> { null }

internal fun AssistantWorkflowContent.bodyTypingSources(): List<MarkdownTypingSource> = buildList {
    for (item in leading) if (item is MessageContentUi.Text) add(MarkdownTypingSource(item.itemId, item.text, item.markdownWindow))
    for (item in body) if (item is MessageContentUi.Text) add(MarkdownTypingSource(item.itemId, item.text, item.markdownWindow))
}

// Every reference is scoped to this publication. Never reuse a tool partition by message ID.
internal class ArchiveRenderPlan(content: IndexedChatHistory.Content, private val markdown: PreparedHistoryMarkdown?,
    // Physical position for geometry only. It is not an identity or a lookup key.
    val diagnosticRow: Int = -1,
) {
    val parts = content.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>().let { events ->
        if (events.isEmpty()) emptyMap() else reconnectPartsForTurns(content.turns, events)
    }
    val fallback = if (content.timeline.isEmpty()) emptyMap() else reconnectFallbackEntriesForTurns(
        content.turns, content.timeline, parts.values.flatMapTo(hashSetOf()) { it.placedIds })
    // A physical row may bundle multiple replies, including equal copies. Do not use
    // data-class equality (or an ID) as a substitute for the publication identity.
    private class Reply(val turn: ChatTurnUi.Assistant, markdown: PreparedHistoryMarkdown?, singleTurn: Boolean) {
        val ordered = turn.workflowContent()
        val sections = ordered.presentationSections()
        // Mirror the section boundary used by AssistantSection. Do not concatenate
        // prose across tool cards: that changes both the parser and selection inputs.
        // Keep the section ordinal, even for a tool-only section or a projection miss.
        val bodies = if (markdown == null) emptyList() else sections.map { section ->
            val inputs = section.bodyTypingSources()
            if (inputs.isEmpty()) return@map null
            val windows = if (inputs.any { it.window != null }) inputs.map { it.window } else emptyList()
            markdown.projection(inputs.map { it.text }, windows)?.let { projection ->
                // One bounded, immutable set of offsets per physical row. Never cache a
                // Compose State, measured paragraph, cursor or receipt on a demand ticket.
                val prose = if (singleTurn && sections.size == 1 && section.isSingleArchiveProse(turn))
                    ArchiveProse.prepare(inputs, projection) else null
                Body(inputs, projection, prose)
            }
        }
        // The footer belongs to the original reply, not a section or a merged alias.
        val footer = buildList<MarkdownTypingSource> {
            fun append(items: List<MessageContentUi>) {
                for (item in items) if (item is MessageContentUi.Text) add(MarkdownTypingSource(item.itemId, item.text))
            }
            append(ordered.leading)
            append(ordered.body)
            append(ordered.pending)
        }
    }
    class Body(val inputs: List<MarkdownTypingSource>, val projection: MarkdownProjection, val prose: ArchiveProse?)
    private val replies = content.turns.mapNotNull { turn ->
        if (turn is ChatTurnUi.Assistant && !turn.isStreaming &&
            turn.status != app.daiyu.android.domain.RunStatus.RUNNING && parts[turn.listKey]?.parts.isNullOrEmpty())
            Reply(turn, markdown, content.turns.size == 1) else null
    }
    // A physical archive row can bundle many assistant turns. Its section/body
    // lookups happen while that row is composed; scanning a large group for every
    // lookup repeats linear work. Keep tiny/common rows allocation-free. Identity
    // is deliberate: distinct equal replies must keep their own projections.
    private val replyByTurn = if (replies.size <= 8) null else
        java.util.IdentityHashMap<ChatTurnUi.Assistant, Reply>().also { index ->
            for (reply in replies) if (!index.containsKey(reply.turn)) index[reply.turn] = reply
        }
    private fun reply(turn: ChatTurnUi.Assistant): Reply? = replyByTurn?.get(turn)
        ?: if (replyByTurn == null) replies.firstOrNull { it.turn === turn } else null
    fun workflow(turn: ChatTurnUi.Assistant) = reply(turn)?.ordered
    fun sections(turn: ChatTurnUi.Assistant, source: AssistantWorkflowContent) =
        reply(turn)?.takeIf { it.ordered === source }?.sections
    fun body(owner: PreparedHistoryMarkdown?, turn: ChatTurnUi.Assistant, index: Int,
        section: AssistantWorkflowContent): Body? {
        if (owner == null || owner !== markdown) return null
        val reply = reply(turn) ?: return null
        if (reply.sections.getOrNull(index) !== section) return null
        return reply.bodies.getOrNull(index)
    }
    fun footer(turn: ChatTurnUi.Assistant) = reply(turn)?.footer
    fun projection(owner: PreparedHistoryMarkdown, sources: List<String>, windows: List<app.daiyu.android.MarkdownSourceWindow?>): MarkdownProjection? {
        if (owner !== markdown) return null
        for (reply in replies) for (body in reply.bodies) {
            val projection = body?.projection ?: continue
            if (projection.sources == sources && projection.windows == windows) return projection
        }
        return null
    }
}

/** Main-confined. A retained ticket survives overlapping bands. Leaving the budget or
 * disabling speculation retires it permanently, even if the same index comes back. */
internal class ArchiveDemand(private val memory: ChatCacheWindow = ChatCacheWindow(DmrArea.PAGE)) : ChatTrimTarget {
    override fun trimOptional() = clear()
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
        memory.clear()
    }
    fun update(band: ArchiveBand, prefix: Int, now: Long, weight: (Int) -> Long) {
        if (memory.blocked()) {
            clear()
            return
        }
        val limit = 2L * 1024 * 1024
        var budget = limit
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
        // A completed plan used to be discarded on entering the viewport and
        // rebuilt immediately at the trailing edge. Carry only completed plans
        // through the viewport, out of the *remaining* slots and bytes. Never
        // queue a visible row, renew an expired ticket or displace lookahead.
        var spare = order.size - size
        fun retain(ticket: Ticket) {
            if (ticket.generation == generation || ticket.plan == null || ticket.index !in 0 until prefix ||
                spare == 0 || budget < 4096L) return
            val bytes = weight(ticket.index)
            if (bytes !in 0L..budget) return
            budget -= maxOf(4096L, bytes)
            spare--
            ticket.generation = generation
        }
        for (ticket in slots.values) if (ticket.index in band.first..band.last) retain(ticket)
        // A velocity/extent change can oscillate the frontier by a few rows on
        // successive frames. Give completed plans a narrow exit band only while
        // moving. No new tickets, no extra queued work, never beyond 32 per side.
        if (band.moving) for (extra in 1..4) {
            if (spare == 0 || budget < 4096L) break
            if (band.before + extra <= 32) slots[band.first - band.before - extra]?.let { retain(it) }
            if (band.after + extra <= 32) slots[band.last + band.after + extra]?.let { retain(it) }
        }
        val iterator = slots.values.iterator()
        while (iterator.hasNext()) if (iterator.next().generation != generation) iterator.remove()
        // Reserve only the speculative band (including pending builds). Never the
        // published archive, a mounted plan or a lazy-list pin. Clearing also makes
        // all outstanding build tickets stale before the worker can publish.
        if (!memory.cover(limit - budget)) clear()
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

    // Diagnostic-only clock pair. Keep lookup_ns as the original monotonic timestamp;
    // composition, deferred effects and later trace delivery are not lookup work.
    class LookupTiming {
        var startNs = 0L
            private set
        var elapsedNs = 0L
            private set
        fun measure(pages: ArchiveRenderPages, index: Int): ArchiveRenderPlan? {
            startNs = System.nanoTime()
            val result = pages.lookup(index)
            elapsedNs = System.nanoTime() - startNs
            return result
        }
    }

    fun reportMount(index: Int, hit: Boolean, timing: LookupTiming,
        mount: app.daiyu.android.diagnostics.ScrollTextTiming.IndexedMount,
        prepared: Boolean, segmented: Boolean, reconnectOwners: Int) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_mount", "row" to index,
            "plan_hit" to hit, "lookup_ns" to timing.startNs, "lookup_elapsed_ns" to timing.elapsedNs,
            "turns" to mount.turns, "prepared" to prepared, "segmented" to segmented,
            "reconnect_owners" to reconnectOwners, "section_bypass" to mount.bypassed,
            "section_direct" to mount.direct, "section_slot" to mount.slotted, "section_forced" to mount.forced)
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
        val extents = ArchiveRowExtents()
        var current: ArchiveBand? = null
        val builder = launch {
            for (signal in wake) {
                while (true) {
                    val ticket = demand.next() ?: break
                    val index = ticket.index
                    val plan = withContext(Dispatchers.Default) {
                        ArchiveRenderPlan(checkNotNull(history.content(index)), history.markdown(index), diagnosticRow = index)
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
        ChatCacheTrims.watch(demand)
        try {
            snapshotFlow {
                if (!enabled()) return@snapshotFlow null
                val layout = list.layoutInfo
                val items = layout.visibleItemsInfo
                val first = items.firstOrNull() ?: return@snapshotFlow null
                if (first.index > prefix + 32) return@snapshotFlow null
                // Observe geometry here; mutate the rolling sample only in collect.
                layout to list.isScrollInProgress
            }.collect { sample ->
                val band = sample?.let { (layout, moving) ->
                    val items = layout.visibleItemsInfo
                    val first = items.first()
                    val last = items.last()
                    for (item in items) if (item.index < prefix) extents.record(item.index, item.size)
                    val speed = if (moving) motion.pixelsPerSecond else 0f
                    ArchiveBand.estimate(first.index, last.index, last.offset + last.size - first.offset,
                        layout.viewportEndOffset - layout.viewportStartOffset, speed, motion.forward, latencyNs,
                        if (speed > 0f) extents.shortRow() else Int.MAX_VALUE)
                }
                if (band == current) return@collect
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
            ChatCacheTrims.forget(demand)
            builder.cancel()
            wake.close()
            demand.clear()
        }
    }
}

/** Main-confined mounted readers, independent of the speculative ticket window.
 * Never release on a scrolling/disabled edge or charge again for a slot view. */
internal class ArchiveFootprint(private val pageBytes: Long, private val markdownBytes: Long) {
    private var readers = 0
    private var page: DmrLease? = null
    private var markdown: DmrLease? = null

    fun mount() {
        if (readers++ != 0) return
        val owner = Dmr.owner()
        if (pageBytes > 0L) page = Dmr.track(DmrArea.PAGE, pageBytes, owner)
        if (markdownBytes > 0L) markdown = Dmr.track(DmrArea.MARKDOWN, markdownBytes, owner)
    }

    fun unmount() {
        if (--readers != 0) return
        markdown?.close()
        page?.close()
        markdown = null
        page = null
    }
}

@Composable
internal fun rememberArchivePages(history: IndexedChatHistory?, prefix: Int, list: LazyListState,
    motion: ArchiveMotionSample, enabled: () -> Boolean): ArchiveRenderPages? {
    if (history == null) return null
    val footprint = history.footprint
    DisposableEffect(footprint) {
        footprint.mount()
        onDispose { footprint.unmount() }
    }
    val thumbnails = history.thumbnails
    if (thumbnails != null) DisposableEffect(thumbnails) {
        thumbnails.mount()
        onDispose { thumbnails.unmount() }
    }
    if (prefix == 0) return null
    val pages = remember(history, prefix) { ArchiveRenderPages() }
    val gate = rememberUpdatedState(enabled)
    LaunchedEffect(pages, list) { pages.follow(history, prefix, list, motion) { gate.value() } }
    return pages
}
