package app.daiyu.android

import android.os.Debug
import app.daiyu.android.diagnostics.CheckpointPressure
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic-only, after frame collection. Field lengths are SQL input bytes, not allocations.
 * The test thread reads the persisted rows; concurrent work remains a separate bucket.
 * No row, identity, history, exception or stack is retained by the observer. */
internal class ReplayDrainTrace(private val pressure: CheckpointPressure) :
    CheckpointPressure.VisitProbe, AutoCloseable {
    private val owner = Thread.currentThread()
    private val overlap = ReplayDrainWork()
    private val heap = SendHistoryPressure.HeapInterval(trackCollections = true, drainWork = overlap)
    private val readerBytes = LongArray(12)
    private val otherBytes = LongArray(12)
    private val recent = LongArray(2)
    private var start = System.nanoTime()
    private var cpu = Debug.threadCpuTimeNanos()
    private var rows = 0
    private var phase = 0
    private val reports = ArrayList<JSONObject>(3)

    init {
        check(pressure.visitProbe == null)
        overlap.start()
        heap.start()
        heap.beginVisit()
        pressure.visitProbe = this
    }

    override fun work(kind: CheckpointPressure.VisitProbe.Work, delta: Int) = overlap.work(kind, delta)
    @Synchronized override fun field(category: Int, length: Long) {
        val bytes = if (Thread.currentThread() === owner) readerBytes else otherBytes
        bytes[if (category in bytes.indices) category else 0] += length
    }
    @Synchronized override fun prepared(kind: CheckpointPressure.VisitProbe.Kind, value: Any, count: Long) {
        if (kind == CheckpointPressure.VisitProbe.Kind.RECENT)
            recent[if (Thread.currentThread() === owner) 0 else 1] += count
    }
    fun row() {
        rows++
        heap.sampleBoundary()
    }
    @Synchronized fun boundary(name: String) {
        val now = System.nanoTime()
        val thread = Debug.threadCpuTimeNanos()
        val stats = heap.endVisit(phase++, -1)
        stats.remove("visit")
        stats.remove("lane")
        stats.put("stage", name).put("ns", now).put("elapsed_ns", now - start)
            .put("test_cpu_ns", thread - cpu).put("verified_rows", rows)
            .put("test_sql_bytes", JSONArray(readerBytes.toList()))
            .put("other_sql_bytes", JSONArray(otherBytes.toList()))
            .put("recent_rows", JSONArray(recent.toList()))
            .put("used", stats.getLong("max_bytes"))
        reports.add(stats)
        start = now; cpu = thread; rows = 0
        readerBytes.fill(0); otherBytes.fill(0); recent.fill(0)
        if (phase < 3) heap.beginVisit()
    }
    override fun close() {
        if (pressure.visitProbe === this) pressure.visitProbe = null
        val whole = JSONObject().put("stage", "stop_through_read_heap")
        try { heap.end(whole, "drain") } finally { overlap.close() }
        // Interval and phase samples need not be taken at the same instant.
        var peak = whole.getLong("drain_peak")
        for (row in reports) peak = maxOf(peak, row.getLong("used"))
        whole.put("used", peak)
        for (row in reports) android.util.Log.i("DaiyuDbReplay", row.toString())
        android.util.Log.i("DaiyuDbReplay", whole.toString())
    }
}
