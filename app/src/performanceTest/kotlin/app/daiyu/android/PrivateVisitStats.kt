package app.daiyu.android

import android.os.Debug
import app.daiyu.android.diagnostics.ChatGeometryTrace
import java.util.concurrent.atomic.AtomicLong

/** Opt-in private replay only. Uses the existing sampler and category counters.
 * No thread dumps, heap dumps, text, identifiers or manual GC. */
internal class PrivateVisitStats : AutoCloseable {
    @Volatile var stage = 1
    private val peaks = LongArray(11)
    private val names = arrayOf("idle", "between", "drawer", "switch", "live", "older", "newer",
        "settings", "release", "assistant", "model")
    private val fields = arrayOf("bytes-allocated", "bytes-freed", "gc-count", "gc-time", "blocking-gc-count")
    private fun counters() = LongArray(fields.size) { Debug.getRuntimeStat("art.gc.${fields[it]}")?.toLongOrNull() ?: -1L }
    private var start = LongArray(fields.size)
    private val scans = AtomicLong()
    private val rows = AtomicLong()
    private val render = AtomicLong()
    private val built = AtomicLong()
    private val indexHeap = AtomicLong()
    private fun observeHeap() {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        while (true) {
            val last = indexHeap.get()
            if (last >= used || indexHeap.compareAndSet(last, used)) return
        }
    }
    private val observer = ChatGeometryTrace.observe { item ->
        when (item.optString("event")) {
            "history_index_scan" -> { scans.addAndGet(item.optLong("scan_bytes")); observeHeap() }
            "history_display_prepared" -> {
                rows.incrementAndGet(); render.addAndGet(item.optLong("display_bytes")); observeHeap()
            }
            "history_index_prepared" -> { built.addAndGet(item.optLong("markdown_built")); observeHeap() }
        }
    }
    fun begin() {
        stage = 1; peaks.fill(0L)
        scans.set(0); rows.set(0); render.set(0); built.set(0); indexHeap.set(0)
        start = counters()
    }
    fun sample(used: Long) {
        val slot = stage
        if (used > peaks[slot]) peaks[slot] = used
    }
    fun finish(log: (String) -> Unit) {
        val end = counters()
        for (i in fields.indices) if (start[i] >= 0 && end[i] >= start[i])
            log("art_${fields[i].replace('-', '_')}=${end[i] - start[i]}")
        for (i in 1 until names.size) log("heap_${names[i]}=${peaks[i]}")
        log("index_scan_bytes=${scans.get()}"); log("index_rows=${rows.get()}")
        log("index_render_estimate=${render.get()}"); log("index_markdown=${built.get()}")
        log("index_heap=${indexHeap.get()}")
    }
    override fun close() = observer.close()
}
