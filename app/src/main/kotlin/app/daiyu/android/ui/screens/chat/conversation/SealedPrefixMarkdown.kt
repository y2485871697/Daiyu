package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

// Keep only the two selected rows and their actual display partitions, not the
// whole timeline. A later cut can change the windows without replacing the turn.
internal data class SealedBodyRow(val snapshot: ReplySnapshotKey, val split: NavigationInput<ReconnectParts?>)

internal class SealedBodies(
    private val constrained: () -> Boolean = { Dmr.pressure() != 0 },
    private val cache: MarkdownProjectionCache = markdownProjectionCache,
) : ChatTrimTarget {
    // Main thread only. A mounted row already has its normal projection worker;
    // publishing a hint must not recompose it or reset an active fling.
    @Volatile var ready: List<MarkdownProjection> = emptyList()
        private set

    private val owner = Dmr.owner()
    private var lease: DmrLease? = null

    private var generation = 0L
    override fun trimOptional() = clear()

    fun clear() {
        generation++
        ready = emptyList()
        lease?.close()
        lease = null
    }

    suspend fun prepare(rows: List<SealedBodyRow>) {
        val stamp = generation
        val requests = withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            var remaining = if (constrained()) SmallBodyBudget else 32_768L
            buildList<Pair<MarkdownProjectionRequest, Long>> {
                for (row in rows) {
                    // A reconnect can split a text item and reclassify workflow prose.
                    // Use the same sections and source coordinates as BoundAssistantTurn.
                    val parts = row.split.value?.parts.orEmpty()
                    val workflows = if (parts.isEmpty()) sequenceOf(row.snapshot.reply.workflowContent())
                        else parts.asReversed().asSequence().map { it.workflow }
                    for (workflow in workflows) for (section in workflow.presentationSections().asReversed()) {
                        context.ensureActive()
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
        // A separate page-local owner can outlive a trim of the global AST cache.
        // Admit the whole warm-up before parsing; never gate the row's real worker.
        if (stamp != generation) return
        if (requests.isEmpty()) return clear()
        val bytes = requests.sumOf { (_, cost) -> 512L + cost * 6 }
        val reservation = Dmr.cache(DmrArea.MARKDOWN, bytes, owner) ?: return clear()
        var installed = false
        try {
            val next = ArrayList<MarkdownProjection>(requests.size)
            for ((request, _) in requests) {
                if (stamp != generation) return
                val hit = ready.firstOrNull { it.sources == request.sources && it.windows == request.windows }
                try {
                    next.add(hit ?: projectMarkdown(request.sources, cache = cache, windows = request.windows))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Optional warm-up: normal row parsing still owns a miss. */ }
            }
            currentCoroutineContext().ensureActive()
            if (stamp != generation) return
            if (next.isEmpty()) return clear()
            ready = next
            lease?.close()
            lease = reservation
            installed = true
        } finally {
            if (!installed) reservation.close()
        }
    }
}

@Composable
internal fun rememberSealedBodies(publication: TurnSnapshotKey, splits: TimelinePlacement.Lookup<ReconnectParts>): SealedBodies? {
    if (LocalMarkdownParser.current !== defaultMarkdownParser) return null
    val rows = remember(publication, splits) {
        val turns = publication.turns
        buildList<SealedBodyRow> {
            for (index in turns.lastIndex - 1 downTo (turns.size - 9).coerceAtLeast(0)) {
                val row = turns[index] as? ChatTurnUi.Assistant ?: continue
                if (!row.workflowPrefixSealed || row.isStreaming || row.stopRequested) continue
                add(SealedBodyRow(ReplySnapshotKey(row), NavigationInput(splits[row.listKey])))
                if (size == 2) break
            }
        }
    }
    if (rows.isEmpty()) return null
    val factory = LocalSealedBodyFactory.current
    val holder = remember(rows.first().snapshot.listKey, factory) { factory() }
    val current = rememberUpdatedState(rows)
    DisposableEffect(holder) {
        ChatCacheTrims.watch(holder)
        onDispose {
            ChatCacheTrims.forget(holder)
            holder.clear()
        }
    }
    LaunchedEffect(holder) {
        snapshotFlow { current.value }.conflate().collect { holder.prepare(it) }
    }
    return holder
}
