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
    // One numeric category per existing sample. Never retain a frame or owner.
    private val work = ByteArray(stamps.size)
    private val detail = ByteArray(stamps.size)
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
            work[size] = workAt(frames).toByte()
            detail[size] = operationAt(frames).toByte()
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
                    "MovingTable.kt" -> 31; "PageRetainedContent.kt" -> 32; "MarkdownTyping.kt" -> 33
                    "ReplyPresentationControl.kt" -> 34; "AssistantWorkflowContent.kt" -> 35
                    else -> continue
                }
                sites[size] = file * 100000 + f.lineNumber.coerceIn(0, 99999)
                break
            }
            stamps[size++] = start + elapsed / 2
        }
    }

    // Same 64 ms sample, first recognized operation (not its parent).
    // Do not retain the stack, names, or a reference to the observed UI.
    private fun operationAt(frames: Array<StackTraceElement>): Int {
        for (f in frames) {
            val c = f.className
            val m = f.methodName
            when {
                c.startsWith("android.text.") || c.startsWith("androidx.compose.ui.text.") -> return 1
                c.startsWith("androidx.compose.runtime.snapshots.") -> return 2
                c.startsWith("androidx.compose.runtime.changelist.") ||
                    c == "androidx.compose.ui.node.UiApplier" ||
                    c == "androidx.compose.runtime.CompositionImpl" && m.startsWith("apply") -> return 3
                c.startsWith("androidx.compose.runtime.") -> return 4
                c.startsWith("androidx.compose.ui.layout.LayoutNodeSubcompositionsState") -> return 5
                c.startsWith("androidx.compose.ui.node.") -> when {
                    m.startsWith("measure") || m.startsWith("remeasure") -> return 6
                    m.startsWith("place") || m.startsWith("layout") -> return 7
                    m.startsWith("draw") -> return 8
                    m.contains("Positioned") || m.contains("Coordinates") -> return 9
                    m.startsWith("attach") || m.startsWith("detach") || m.startsWith("onAttach") ||
                        m.startsWith("onDetach") || m.startsWith("onReset") -> return 10
                }
                c.startsWith("android.graphics.") || c.startsWith("androidx.compose.ui.graphics.") -> return 11
                c.startsWith("androidx.compose.ui.input.") -> return 12
                c.startsWith("androidx.compose.foundation.lazy.") -> return 13
                c.startsWith("androidx.compose.foundation.text.") -> return 14
            }
        }
        return 0
    }

    // Join by sample index, not by duplicated counts in overlapping delays.
    // The instant is a midpoint: a boundary-straddling read is not proof of cost.
    fun appendTo(line: StringBuilder, from: Long, until: Long, winner: (Long) -> Int) {
        check(done && !worker.isAlive)
        var i = stamps.binarySearch(from, 0, size).let { if (it < 0) it.inv() else it }
        val first = i
        while (i < size && stamps[i] < until) {
            val n = i - first
            line.append(" zi$n=$i zw$n=${work[i]} zd$n=${detail[i]} zs$n=${sites[i]}")
            line.append(" zk$n=${winner(stamps[i])} zo$n=${(stamps[i] - from) / 1000}")
            i++
        }
        line.append(" zc=${i - first}")
    }

    // First recognizable call from the stack top. A nested composition inside
    // a layout counts as composition. Waiting is a site, not a CPU estimate.
    private fun workAt(frames: Array<StackTraceElement>): Int {
        val top = frames.firstOrNull() ?: return 0
        if (top.className == "android.os.MessageQueue" && top.methodName == "nativePollOnce") return 1
        when (top.methodName) { "park", "wait", "sleep", "wait0" -> return 2 }
        for (f in frames) {
            val name = f.className
            when {
                name.startsWith("androidx.compose.runtime.") && (name.contains("Composer") ||
                    name.contains("Recomposer") || name.contains("CompositionImpl")) -> return 3
                name.startsWith("androidx.compose.ui.node.") && (f.methodName.startsWith("measure") ||
                    f.methodName.startsWith("place") || f.methodName.startsWith("layout") ||
                    f.methodName.startsWith("remeasure")) -> return 4
                name == "android.view.ViewRootImpl" && f.methodName.startsWith("performTraversals") -> return 5
                name == "android.view.ThreadedRenderer" || name == "android.graphics.HardwareRenderer" ||
                    name.startsWith("androidx.compose.ui.") && f.methodName.startsWith("draw") -> return 6
                name.startsWith("androidx.compose.ui.input.") || name == "android.view.InputEventReceiver" -> return 7
                name == "android.view.Choreographer" && f.methodName == "doFrame" -> return 8
            }
        }
        return 0
    }

    // Only after the listener drains and the sampler stops. Each sample counts
    // at most once per window, even when delayed frame intervals overlap.
    inner class Delays(private val group: Int, private val index: Int) {
        private val included = java.util.BitSet(size)
        private var valid = 0
        private var missing = 0
        private var delayOver = 0
        private var restOver = 0
        private var drawOver = 0
        private var longest = 0L
        private var streak = 0
        private var maxStreak = 0
        init { check(!worker.isAlive) }

        fun add(start: Long, total: Long, delay: Long, draw: Long) {
            if (total <= 32_000_000L) { streak = 0; return }
            streak++
            maxStreak = maxOf(maxStreak, streak)
            if (draw > 32_000_000L) drawOver++
            if (start <= 0L || delay !in 0L..total) { missing++; return }
            valid++
            if (delay > 32_000_000L) delayOver++
            if (total - delay > 32_000_000L) restOver++
            longest = maxOf(longest, delay)
            if (delay == 0L) return
            var i = stamps.binarySearch(start, 0, size).let { if (it < 0) it.inv() else it }
            while (i < size && stamps[i] - start < delay) { included.set(i); i++ }
        }

        fun report(log: (String) -> Unit) {
            val counts = IntArray(9)
            val sitesInDelay = HashMap<Int, Int>()
            var i = included.nextSetBit(0)
            while (i >= 0) {
                counts[work[i].toInt()]++
                val site = sites[i]
                if (site > 0) sitesInDelay[site] = (sitesInDelay[site] ?: 0) + 1
                i = included.nextSetBit(i + 1)
            }
            log(buildString {
                append("lag_group=$group lag_index=$index lag_valid=$valid lag_missing=$missing lag_streak=$maxStreak")
                append(" lag_over=$delayOver lag_rest_over=$restOver lag_draw_over=$drawOver lag_max_us=${longest / 1000L}")
                append(" lag_samples=${included.cardinality()}")
                val labels = listOf("other", "poll", "wait", "compose", "layout", "traversal", "draw", "input", "frame")
                for (j in counts.indices) append(" lag_${labels[j]}=${counts[j]}")
                for ((j, item) in sitesInDelay.entries.sortedByDescending { it.value }.take(4).withIndex())
                    append(" lag_site$j=${item.key} lag_n$j=${item.value}")
            })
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
