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
import kotlinx.coroutines.flow.collectLatest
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
    fun candidates(prefix: Int): List<Int> = buildList {
        for (distance in 1..maxOf(before, after)) {
            val left = first - distance
            val right = last + distance
            if (forward && distance <= after && right in 0 until prefix) add(right)
            if (distance <= before && left in 0 until prefix) add(left)
            if (!forward && distance <= after && right in 0 until prefix) add(right)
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
    private val single = (content.turns.singleOrNull() as? ChatTurnUi.Assistant)?.takeIf {
        parts[it.listKey]?.parts.isNullOrEmpty() && !it.isStreaming
    }
    private val ordered = single?.workflowContent()
    private val body = if (ordered == null || markdown == null || ordered.sections.isNotEmpty()) null else {
        val texts = (ordered.leading + ordered.body).filterIsInstance<MessageContentUi.Text>()
        val windows = texts.map { it.markdownWindow }.takeIf { it.any { window -> window != null } }.orEmpty()
        if (texts.isEmpty()) null else markdown.projection(texts.map { it.text }, windows)
    }
    fun workflow(turn: ChatTurnUi.Assistant) = ordered.takeIf { turn === single }
    fun projection(owner: PreparedHistoryMarkdown, sources: List<String>, windows: List<app.daiyu.android.MarkdownSourceWindow?>) =
        body?.takeIf { owner === markdown && it.sources == sources && it.windows == windows }
}

internal class ArchiveRenderPages {
    // Written and read on main, not snapshot state: finishing a speculative page must
    // never recompose a mounted row or wait for a worker in LazyColumn.measure.
    private val plans = mutableMapOf<Int, ArchiveRenderPlan>()
    private val samples = LongArray(32)
    private var count = 0
    private var cursor = 0
    private var latencyNs = 16_000_000L
    fun lookup(index: Int) = plans[index]

    fun reportMount(hit: Boolean) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_mount", "plan_hit" to hit)
    }

    suspend fun follow(history: IndexedChatHistory, prefix: Int, list: LazyListState,
        motion: ArchiveMotionSample, enabled: () -> Boolean) {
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
            }.collectLatest { band ->
                if (band == null) { plans.clear(); return@collectLatest }
                var budget = 2L * 1024 * 1024
                val wanted = band.candidates(prefix).filter { index ->
                    val row = history.content(index) ?: return@filter false
                    if (row.timeline.isEmpty() && row.turns.singleOrNull() !is ChatTurnUi.Assistant) return@filter false
                    val charge = maxOf(4096L, row.bytes)
                    if (charge > budget) return@filter false
                    budget -= charge
                    true
                }
                plans.keys.retainAll(wanted.toSet())
                val start = System.nanoTime()
                val missing = wanted.filterNot { it in plans }
                if (missing.isEmpty()) return@collectLatest
                var done = 0
                try {
                    for (index in missing) {
                        val content = checkNotNull(history.content(index))
                        plans[index] = withContext(Dispatchers.Default) { ArchiveRenderPlan(content, history.markdown(index)) }
                        done++
                    }
                } finally {
                    if (done != missing.size && ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_cancel",
                        "prepared" to done, "pending" to missing.size - done, "elapsed_ns" to System.nanoTime() - start)
                }
                val duration = System.nanoTime() - start
                samples[cursor] = duration
                cursor = (cursor + 1) % samples.size
                count = minOf(samples.size, count + 1)
                latencyNs = samples.copyOf(count).apply { sort() }[ceil(count * .95).toInt() - 1]
                if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_render_page",
                    "prepared" to missing.size, "elapsed_ns" to duration, "p95_ns" to latencyNs,
                    "before" to band.before, "after" to band.after)
            }
        } finally { plans.clear() }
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
