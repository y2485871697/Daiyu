package app.daiyu.android

import android.os.Looper
import java.util.concurrent.locks.LockSupport

/** Handset replay only. Sample just the UI thread independently of the heap
 * sampler. Persist numeric buckets only, never strings, stack traces or owners.
 * A sample is overlap, not exclusive CPU time or attribution of allocations. */
internal class PrivateFrameSites(private val stats: PrivateVisitStats) : AutoCloseable {
    private val stamps = LongArray(16384)
    private val sites = IntArray(stamps.size)
    private val roots = IntArray(stamps.size)
    private var size = 0
    private var late = 0
    @Volatile private var done = false
    private val worker = Thread({ observe() }, "handset-frame-sites").apply { isDaemon = true; start() }

    private fun observe() {
        val ui = Looper.getMainLooper().thread
        while (!done && size < stamps.size) {
            LockSupport.parkNanos(64_000_000L)
            if (done || stats.stage !in 2..10) continue
            val start = System.nanoTime()
            val frames = ui.stackTrace
            val elapsed = System.nanoTime() - start
            if (elapsed > 8_000_000L) { late++; continue }
            val root = frames.firstOrNull()?.className.orEmpty()
            roots[size] = when {
                root == "android.os.MessageQueue" -> 1
                root.startsWith("android.database.") -> 2
                root.startsWith("androidx.compose.") -> 3
                root.startsWith("android.text.") -> 4
                root.startsWith("java.util.concurrent.") || root.contains("Unsafe") -> 5
                root.startsWith("java.util.regex.") -> 6
                root.startsWith("android.graphics.") -> 7
                else -> 0
            }
            for (f in frames) {
                if (!f.className.startsWith("app.daiyu.android.")) continue
                val file = when (f.fileName) {
                    "MainActivity.kt" -> 1; "ChatMessageList.kt" -> 2; "ChatScreen.kt" -> 3
                    "ChatTurnMapper.kt" -> 4; "ToolRichDetails.kt" -> 5; "ToolCardPresentation.kt" -> 6
                    "WorkflowTimelineLayout.kt" -> 7; "WorkProcessCard.kt" -> 8; "WorkflowNarration.kt" -> 9
                    "MessageMarkdown.kt" -> 10; "MarkdownTableViewport.kt" -> 11; "MarkdownInk.kt" -> 12
                    "MarkdownProjection.kt" -> 13; "MarkdownText.kt" -> 14; "MarkdownCodeBlock.kt" -> 15
                    "ConversationDatabase.kt" -> 16; "ChatController.kt" -> 17; "RetainedToolOutcomes.kt" -> 18
                    "ArchiveRenderPages.kt" -> 19; "IndexedHistoryRow.kt" -> 20; "ChatPageHost.kt" -> 21
                    "PageBackGestures.kt" -> 22; "BackgroundReplyBody.kt" -> 23; "ChatComposerSurface.kt" -> 24
                    "ChatComposer.kt" -> 25; "ChatTopBar.kt" -> 26; "ChatViewportFrame.kt" -> 27
                    "MarkdownProjectionCache.kt" -> 28; "ToolPresentationCache.kt" -> 29; "ChatTimelineRows.kt" -> 30
                    else -> continue
                }
                sites[size] = file * 100000 + f.lineNumber.coerceIn(0, 99999)
                break
            }
            stamps[size++] = start + elapsed / 2
        }
    }

    override fun close() {
        done = true
        LockSupport.unpark(worker)
        worker.join()
    }

    fun summary(log: (String) -> Unit) {
        check(!worker.isAlive)
        log("ui_samples=$size ui_late=$late ui_full=${if (size == stamps.size) 1 else 0}")
    }

    // Called after drain. A separate record leaves the original windows,
    // their lengths and their pass/fail conditions entirely unchanged.
    fun report(group: Int, index: Int, start: Long, duration: Long, log: (String) -> Unit) {
        check(!worker.isAlive)
        if (duration <= 32_000_000L) return
        var n = stamps.binarySearch(start, 0, size).let { if (it < 0) it.inv() else it }
        val first = n
        val counts = HashMap<Int, Int>()
        while (n < size && stamps[n] < start + duration) {
            val key = roots[n] * 10_000_000 + sites[n]
            counts[key] = (counts[key] ?: 0) + 1
            n++
        }
        val top = counts.entries.sortedByDescending { it.value }.take(5)
        log(buildString {
            append("ui_group=$group ui_index=$index ui_in=${n - first} ui_span_us=${duration / 1000L}")
            for ((i, pair) in top.withIndex()) append(" ui_site$i=${pair.key} ui_n$i=${pair.value}")
        })
    }
}
