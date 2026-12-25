package app.daiyu.android

import android.os.Debug
import android.os.Looper
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.locks.LockSupport
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic drain only. Correlate a rising heap with *overlapping* work, not allocation
 * ownership. The heap sampler never waits for classification. No messages, symbols,
 * thread identities or stack traces are stored or exported. Never installed for private data. */
internal class ReplayDrainWork : AutoCloseable {
    private val active = AtomicIntegerArray(Work.entries.size)
    private val peaks = LongArray(active.length() + 1)
    private val samples = Array(16) { LongArray(12) }
    private var written = 0
    private var next = 160L shl 20
    @Volatile private var requested = 0L
    @Volatile private var done = false
    private val worker = Thread({ observe() }, "synthetic-drain-overlap").apply { isDaemon = true }

    fun start() = worker.start()
    fun work(kind: Work, delta: Int) { active.addAndGet(kind.ordinal, delta) }

    // Called under HeapInterval's existing visit lock. No calls back into the reader.
    fun sample(used: Long) {
        var any = false
        for (i in 0 until active.length()) if (active.get(i) > 0) {
            any = true
            peaks[i] = maxOf(peaks[i], used)
        }
        if (!any) peaks[peaks.lastIndex] = maxOf(peaks.last(), used)
        if (used < next) return
        next = used + (24L shl 20)
        requested = used
        LockSupport.unpark(worker)
    }

    // Bits are inclusive. Only fixed implementation groups and numeric source positions
    // for known code are kept; in particular never use thread names or message keys.
    private fun classify(thread: Thread, out: LongArray, slot: Int): Boolean {
        val frames = thread.stackTrace
        var flags = 0L
        for (element in frames) {
            val name = element.className
            flags = flags or when {
                name.startsWith("androidx.compose.ui.text.") || name.startsWith("android.text.") -> 1L
                name.startsWith("androidx.compose.runtime.") -> 2L
                name.startsWith("androidx.compose.ui.node.") -> 4L
                name.startsWith("androidx.compose.") -> 8L
                name.startsWith("org.json.") || name.startsWith("com.google.gson.") -> 16L
                name.startsWith("android.database.") -> 32L
                name.startsWith("android.graphics.") -> 64L
                name.startsWith("java.util.regex.") -> 128L
                name.startsWith("app.daiyu.android.ui.") -> 256L
                name.startsWith("app.daiyu.android.storage.") -> 512L
                name.startsWith("app.daiyu.android.context.") -> 1024L
                name.startsWith("app.daiyu.android.domain.") -> 2048L
                name.startsWith("app.daiyu.android.") -> 4096L
                else -> 0L
            }
            if (name.startsWith("app.daiyu.android.") && out[slot + 1] == 0L) {
                val code = when (element.fileName) {
                    "MessageMarkdown.kt" -> 1; "ChatMessageList.kt" -> 2; "MarkdownTableViewport.kt" -> 3
                    "MarkdownInk.kt" -> 4; "MarkdownProjection.kt" -> 5; "ChatController.kt" -> 6
                    "MainActivity.kt" -> 7; "SQLiteRuntimeStore.kt" -> 8; "ConversationDatabase.kt" -> 9
                    "SQLiteText.kt" -> 10; "CheckpointJsonWriter.kt" -> 11; "RuntimeRowRead.kt" -> 12
                    "CommitMessageDecodeReuse.kt" -> 13; "RunCheckpointCodec.kt" -> 14
                    "MessageHistoryCodec.kt" -> 15; "ChatRunner.kt" -> 16; "ColdHistory.kt" -> 17
                    "ChatPageHost.kt" -> 18; "PreparedHistoryMarkdown.kt" -> 19; "ArchiveCodec.kt" -> 20
                    "TerminalHistorySeal.kt" -> 21; "ChatScreen.kt" -> 22; "MarkdownText.kt" -> 23
                    "PreparedDisplayPass.kt" -> 24; "AssistantDisplayProjection.kt" -> 25
                    "PreparedChatDisplayStore.kt" -> 26; "CheckpointPreparation.kt" -> 27
                    "ChatHistoryIndex.kt" -> 28; "ChatHistoryPayload.kt" -> 29
                    "IndexedHistoryRow.kt" -> 30; "MarkdownParser.kt" -> 31; "ArchiveRenderPages.kt" -> 32
                    "MessageDisplayStore.kt" -> 33; "RunningHistoryFrame.kt" -> 34
                    "HistoryPresentationPreparation.kt" -> 35; "ScreenHistoryProjection.kt" -> 36
                    "MarkdownTableTextWarmup.kt" -> 37; "MarkdownCodeBlock.kt" -> 38
                    "MarkdownVisibility.kt" -> 39; "CheckpointPayload.kt" -> 40
                    "ChatViewportFrame.kt" -> 41; "TerminalToolResultProjection.kt" -> 42
                    "HistoryStringReader.kt" -> 43; "MarkdownProjectionCache.kt" -> 44
                    "RuntimeCheckpointReuse.kt" -> 45; "CheckpointTurns.kt" -> 46
                    "HistoryReceiptEvidence.kt" -> 47; "ContextService.kt" -> 48
                    else -> 0
                }
                if (code > 0) out[slot + 1] = code * 100000L + element.lineNumber.coerceIn(0, 99999)
            }
        }
        out[slot] = out[slot] or flags
        return flags != 0L
    }

    private fun observe() {
        val main = Looper.getMainLooper().thread
        val group = Thread.currentThread().threadGroup ?: return
        val threads = arrayOfNulls<Thread>(192)
        val runtime = Runtime.getRuntime()
        var previous = 0L
        while (!done && written < samples.size) {
            val high = requested
            if (high == previous) { LockSupport.park(); continue }
            previous = high
            val row = samples[written++]
            row[0] = System.nanoTime()
            row[1] = high
            row[2] = runtime.totalMemory() - runtime.freeMemory()
            row[3] = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: -1L
            row[4] = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1L
            for (i in 0 until active.length()) if (active.get(i) > 0) row[5] = row[5] or (1L shl i)
            classify(main, row, 6)
            // Bounded work, separate from the 20 ms sampler. Skip all parked workers.
            val count = group.enumerate(threads, false)
            var inspected = 0
            for (i in 0 until count) {
                val t = threads[i] ?: continue
                if (t === main || t === Thread.currentThread() || t.state != Thread.State.RUNNABLE) continue
                if (classify(t, row, 8)) row[10]++
                if (row[10] >= 8L || ++inspected >= 16) break
            }
            threads.fill(null)
            row[11] = System.nanoTime() - row[0]
        }
    }
    override fun close() {
        done = true
        LockSupport.unpark(worker)
        worker.join()
        val row = JSONObject().put("stage", "drain_overlap").put("peaks", JSONArray(peaks.toList()))
        val rows = JSONArray()
        var high = 0L
        repeat(written) {
            high = maxOf(high, samples[it][1], samples[it][2])
            rows.put(JSONArray(samples[it].toList()))
        }
        // Count the observer's independent sample against the very same ceiling.
        if (high > 0L) row.put("used", high)
        android.util.Log.i("DaiyuDbReplay", row.put("samples", rows).toString())
    }
}
