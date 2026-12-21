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

internal class SealedBodies {
    // Main thread only. A mounted row already has its normal projection worker;
    // publishing a hint must not recompose it or reset an active fling.
    @Volatile var ready: List<MarkdownProjection> = emptyList()
        private set

    suspend fun prepare(rows: List<ReplySnapshotKey>) {
        val requests = withContext(Dispatchers.Default) {
            var remaining = 32_768L
            buildList<MarkdownProjectionRequest> {
                for (row in rows) {
                    for (section in row.reply.workflowContent().presentationSections().asReversed()) {
                        val inputs = section.admitAnswerTail(true).bodyTypingSources()
                        if (inputs.isEmpty() || inputs.any { it.window?.streaming == true }) continue
                        val cost = inputs.sumOf { it.text.length.toLong() + (it.window?.source?.length ?: 0) * 4L }
                        if (cost > remaining) continue
                        remaining -= cost
                        add(MarkdownProjectionRequest(inputs.map { it.text },
                            inputs.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()))
                        if (size == 8) return@buildList
                    }
                }
            }
        }
        val next = ArrayList<MarkdownProjection>(requests.size)
        for (request in requests) {
            if (ChatCacheBudget.constrained()) { ready = emptyList(); return }
            val hit = ready.firstOrNull { it.sources == request.sources && it.windows == request.windows }
            try {
                next.add(hit ?: projectMarkdown(request.sources, windows = request.windows))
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
    val holder = remember(rows.first().listKey) { SealedBodies() }
    val current = rememberUpdatedState(rows)
    LaunchedEffect(holder) {
        snapshotFlow { current.value }.conflate().collect { holder.prepare(it) }
    }
    return holder
}
