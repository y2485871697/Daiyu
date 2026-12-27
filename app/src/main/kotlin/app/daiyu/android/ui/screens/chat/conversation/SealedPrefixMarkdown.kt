package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.storage.ChatCacheBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// A compression cut leaves the parent RUNNING, so restored-history preparation
// deliberately skips it. Prepare only the immutable sections next to the live tail.
// Keep a bounded reference across cache eviction, never a reveal or paint receipt.
internal val LocalSealedBodies = staticCompositionLocalOf<List<MarkdownProjection>> { emptyList() }

// The shared Markdown cache can be empty for the entire visit. Keep a small,
// page-local working set for those first measurements, not a second global cache.
private const val SmallBodyBudget = 4_096L
internal val LocalSealedBodyFactory = staticCompositionLocalOf<() -> SealedBodies> { { SealedBodies() } }

internal class SealedBodies(
    private val constrained: () -> Boolean = ChatCacheBudget::constrained,
    private val cache: MarkdownProjectionCache = markdownProjectionCache,
) {
    // Main thread only. A mounted row already has its normal projection worker;
    // publishing a hint must not recompose it or reset an active fling.
    @Volatile var ready: List<MarkdownProjection> = emptyList()
        private set

    suspend fun prepare(rows: List<ReplySnapshotKey>) {
        val requests = withContext(Dispatchers.Default) {
            var remaining = if (constrained()) SmallBodyBudget else 32_768L
            buildList<Pair<MarkdownProjectionRequest, Long>> {
                for (row in rows) {
                    for (section in row.reply.workflowContent().presentationSections().asReversed()) {
                        val inputs = section.admitAnswerTail(true).bodyTypingSources()
                        if (inputs.isEmpty() || inputs.any { it.window?.streaming == true }) continue
                        val cost = inputs.sumOf { input ->
                            input.text.length.toLong() + (input.window?.source?.length ?: 0) * 4L +
                                (input.window?.coordinates?.rawLength ?: 0) * 4L
                        }
                        if (cost > remaining) continue
                        remaining -= cost
                        add(MarkdownProjectionRequest(inputs.map { it.text },
                            inputs.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()) to cost)
                        if (size == 8) return@buildList
                    }
                }
            }
        }
        val next = ArrayList<MarkdownProjection>(requests.size)
        var charged = 0L
        for ((request, cost) in requests) {
            if (constrained() && charged + cost > SmallBodyBudget) continue
            val hit = ready.firstOrNull { it.sources == request.sources && it.windows == request.windows }
            try {
                // Near exhaustion only reuse existing work. Never block the scroll or
                // change admission for the normal renderer, typing or sending.
                if (hit == null && constrained()) {
                    val rt = Runtime.getRuntime()
                    if (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) < ChatCacheBudget.SPARE_BYTES * 2) continue
                }
                next.add(hit ?: projectMarkdown(request.sources, cache = cache, windows = request.windows))
                charged += cost
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional warm-up: normal row parsing still owns a miss. */ }
        }
        ready = next
    }
}

@Composable
internal fun rememberSealedBodies(publication: TurnSnapshotKey): SealedBodies? {
    if (LocalMarkdownParser.current !== defaultMarkdownParser) return null
    val rows = remember(publication) {
        val turns = publication.turns
        buildList<ReplySnapshotKey> {
            for (index in turns.lastIndex - 1 downTo (turns.size - 9).coerceAtLeast(0)) {
                val row = turns[index] as? ChatTurnUi.Assistant ?: continue
                if (!row.workflowPrefixSealed || row.isStreaming || row.stopRequested) continue
                add(ReplySnapshotKey(row))
                if (size == 2) break
            }
        }
    }
    if (rows.isEmpty()) return null
    val factory = LocalSealedBodyFactory.current
    val holder = remember(rows.first().listKey, factory) { factory() }
    val current = rememberUpdatedState(rows)
    LaunchedEffect(holder) {
        snapshotFlow { current.value }.conflate().collect { holder.prepare(it) }
    }
    return holder
}
