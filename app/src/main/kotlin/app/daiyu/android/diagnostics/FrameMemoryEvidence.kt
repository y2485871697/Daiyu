package app.daiyu.android.diagnostics

import android.os.Debug
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import org.json.JSONArray
import org.json.JSONObject

// Stable numeric categories shared by frame and heap reports. No row keys or revisions.
internal fun safeSqlField(value: Long): Long = if (value in 1L..11L) value else 0L

// Fixed numeric metadata only. Never retain a Span, thread, source, identifier or payload.
internal class FrameWorkHistory(private val capacity: Int = 256) {
    internal class Interval(val epoch: Long, val start: Long, val stage: RuntimeDiagnostics.Stage, val size: Long, val field: Int) {
        @Volatile var end = Long.MAX_VALUE
    }
    init { require(capacity > 0) }
    private val slots = AtomicReferenceArray<Interval>(capacity)
    private val cursor = AtomicLong()
    fun start(epoch: Long, time: Long, stage: RuntimeDiagnostics.Stage, size: Long, revision: Long = -1): Interval? {
        when (stage) {
            RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE, RuntimeDiagnostics.Stage.CHECKPOINT_TRANSACTION,
            RuntimeDiagnostics.Stage.MESSAGE_WRITE, RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
            RuntimeDiagnostics.Stage.MESSAGE_DECODE, RuntimeDiagnostics.Stage.ARCHIVE_READ,
            RuntimeDiagnostics.Stage.ARCHIVE_ENCODE, RuntimeDiagnostics.Stage.CONTEXT_PREPARE,
            RuntimeDiagnostics.Stage.CONTEXT_READ, RuntimeDiagnostics.Stage.SUMMARY_SNAPSHOT,
            RuntimeDiagnostics.Stage.SUMMARY_COMMIT, RuntimeDiagnostics.Stage.UI_PUBLISH,
            RuntimeDiagnostics.Stage.GUI_ENCODE, RuntimeDiagnostics.Stage.IMAGE_SEND_PREPARE -> Unit
            else -> return null
        }
        // Only SQL_TEXT_LARGE_READ uses SQLiteText.diagnosticField (a fixed enum, not a revision).
        val field = if (stage == RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ) safeSqlField(revision).toInt() else 0
        val interval = Interval(epoch, time, stage, size, field)
        slots.set((cursor.getAndIncrement() % capacity).toInt(), interval)
        return interval
    }

    // Observed overlaps, not additive costs: stages may nest or run in parallel.
    fun overlapping(epoch: Long, from: Long, until: Long): JSONObject {
        val groups = mutableMapOf<String, LongArray>()
        for (i in 0 until capacity) {
            val item = slots.get(i) ?: continue
            if (item.epoch != epoch || item.start >= until) continue
            val end = item.end
            if (end <= from) continue
            val key = if (item.field == 0) item.stage.name else "SQL_TEXT_LARGE_READ_${item.field}"
            val counts = groups.getOrPut(key) { LongArray(4) }
            counts[0]++
            if (item.size >= 0) { counts[1]++; counts[2] += item.size }
            if (end == Long.MAX_VALUE) counts[3]++
        }
        return JSONObject().apply {
            for ((stage, counts) in groups) put(stage, JSONArray().also { row -> counts.forEach { row.put(it) } })
        }
    }
}

internal val ART_COUNTERS = arrayOf("art.gc.bytes-allocated", "art.gc.bytes-freed", "art.gc.gc-count",
        "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")

// ART counters are process-wide and sampled on the FrameMetrics worker. The sample
// window is reported explicitly: it is NOT a per-frame main-thread wait duration.
internal class FrameMemoryEvidence(
    private val history: FrameWorkHistory,
    private val read: (String) -> Long? = { Debug.getRuntimeStat(it)?.toLongOrNull() },
    private val clock: () -> Long = System::nanoTime,
    private val nativeAllocated: () -> Long = Debug::getNativeHeapAllocatedSize,
    private val pressure: () -> CheckpointPressure? = { RuntimeDiagnostics.checkpointPressure },
) {
    private val counters = ART_COUNTERS
    // Actual array lengths at selected allocation/reuse sites, not total allocation,
    // retained heap or attribution to one frame. Same bracketing as the ART counters.
    private val buffers = arrayOf("new_payload", "reused_payload", "new_column", "reused_column",
        "new_restore", "reused_restore", "history_slab", "history_witness")
    private var bufferEpoch: Any? = null
    private var capture = -1L
    private var runtime = -1L
    private var previous: LongArray? = null
    private var sampledAt = 0L
    private var sampleEndedAt = 0L
    private var lastReport = 0L

    fun observe(epoch: Long, runtimeEpoch: Long, route: String, frame: PerformanceFrame) {
        if (route != "chat" && !route.startsWith("chat/") && route != "chat-sidebar" && !route.startsWith("chat-sidebar/") &&
            !route.isNavigationMotionRoute()) return
        val now = clock()
        if (capture != epoch || runtime != runtimeEpoch) {
            capture = epoch; runtime = runtimeEpoch; previous = null; lastReport = 0L
        }
        val slow = frame.totalNs >= CHAT_SCROLL_STALL_US * 1000L
        val prior = previous
        if (prior != null && now - sampledAt < (if (slow) 50_000_000L else 250_000_000L)) return
        val current = pressure()
        val sameBuffers = current != null && current.frameBufferEpoch === bufferEpoch
        val base = counters.size
        val values = LongArray(if (current == null) base else base + buffers.size)
        for (i in counters.indices) {
            values[i] = try { read(counters[i])?.takeIf { it >= 0 } ?: -1L } catch (_: RuntimeException) { -1L }
        }
        if (current != null) {
            values[base] = current.freshPayloadBytes.get()
            values[base + 1] = current.reusedPayloadBytes.get()
            values[base + 2] = current.freshColumnBytes.get()
            values[base + 3] = current.reusedColumnBytes.get()
            values[base + 4] = current.freshScratchBytes.get()
            values[base + 5] = current.reusedScratchBytes.get()
            values[base + 6] = current.measuredHistorySlabBytes.get()
            values[base + 7] = current.measuredHistoryWitnessBytes.get()
        }
        bufferEpoch = current?.frameBufferEpoch
        val before = sampledAt
        val beforeEnd = sampleEndedAt
        val sampleEnd = clock()
        sampledAt = now
        sampleEndedAt = sampleEnd
        previous = values
        if (!slow || lastReport != 0L && now - lastReport < 100_000_000L) return
        lastReport = now
        val from = frame.vsyncNs
        val until = from + frame.totalNs
        if (from <= 0 || until <= from) return
        val info = JSONObject().put("sample_start_ns", now).put("sample_ns", sampleEnd)
            .put("observed_overlaps_count_sized_sum_open", history.overlapping(runtimeEpoch, from, until))
        // A stall can follow the last runtime span or occur during a pure scroll.
        // This is a metrics-worker observation, not the vsync or the stalled thread.
        HeapPeaks.current?.takeIf { it.epoch == runtimeEpoch }?.frameSample()
        val heap = Runtime.getRuntime()
        info.put("heap_used_bytes", heap.totalMemory() - heap.freeMemory()).put("heap_max_bytes", heap.maxMemory())
        // Allocator gauge, not PSS, graphics or a per-frame cost. Only sample on
        // the metrics worker for reported stalls, separately from the ART window.
        val native = try { nativeAllocated() } catch (_: RuntimeException) { -1L }
        if (native >= 0) info.put("native_heap_allocated_bytes", native).put("native_sample_ns", clock())
        if (prior != null && beforeEnd <= from && now >= until && sampleEnd - before in 1L..1_000_000_000L) {
            info.put("since_ns", before).put("since_sample_end_ns", beforeEnd)
            val delta = JSONObject()
            for (i in counters.indices) if (prior[i] >= 0 && values[i] >= prior[i])
                delta.put(counters[i], values[i] - prior[i])
            if (delta.length() > 0) info.put("process_delta", delta)
            if (sameBuffers && prior.size == values.size) {
                val bytes = JSONObject()
                for (i in buffers.indices) {
                    val start = prior[base + i]
                    val end = values[base + i]
                    if (start >= 0 && end >= start) bytes.put(buffers[i], end - start)
                }
                if (bytes.length() > 0) info.put("selected_buffer_bytes_delta", bytes)
            }
        }
        frame.memoryEvidence = info
    }
}
