package app.daiyu.android.diagnostics

import android.os.Debug
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.locks.LockSupport
import org.json.JSONArray

/** Opt-in worker, parked outside a burst. No ART query, JSON, disk or executor submission
 * on a producer. Use an independent numeric file so rotation, drops and the 256-row export
 * cannot evict this evidence. Sampling is opportunistic, not a guarantee of catching OOM. */
internal object HeapPeaks {
    @Volatile var current: HeapPeakTrace? = null
        private set
    @Volatile private var worker: Thread? = null
    @Volatile private var waiting = false
    private val files = HeapPeakFiles()

    // Serialized by the RuntimeDiagnostics lifecycle lock. Never re-use a trace across epochs.
    fun reset(root: File?, epoch: Long, process: Long, enabled: Boolean, clear: Boolean = false) {
        current = null
        if (root == null) return
        if (clear) files.clear(root)
        if (!enabled) return
        try {
            if (worker == null) {
                val thread = Thread({ poll(root) }, "daiyu-heap-samples").apply { isDaemon = true }
                thread.start()
                worker = thread
            }
            current = HeapPeakTrace(epoch, process, Runtime.getRuntime().maxMemory())
        } catch (_: Throwable) { /* Optional evidence must not gate enabling the other diagnostics. */ }
    }

    fun wake(trace: HeapPeakTrace) {
        if (waiting && trace === current) LockSupport.unpark(worker)
    }

    private fun idle(trace: HeapPeakTrace?, now: Long) = trace == null || trace.lastActivityNs == 0L ||
        now - trace.lastActivityNs > 1_500_000_000L

    private fun poll(root: File) {
        val counters = LongArray(ART_COUNTERS.size)
        var owner = -1L
        var saved = 0L
        var lastSave = 0L
        while (true) {
            try {
                val trace = current
                val now = System.nanoTime()
                if (trace != null && trace.epoch != owner) {
                    owner = trace.epoch; saved = 0; lastSave = 0
                }
                val rest = idle(trace, now)
                if (trace != null && trace.version != saved && (rest || now - lastSave >= 1_000_000_000L)) {
                    val version = trace.version
                    lastSave = now
                    if (files.save(root, trace) { current === trace }) saved = version
                    DmrRecorder.checkpoint()
                }
                if (rest || trace == null) {
                    waiting = true
                    // Recheck AFTER publishing waiting, including an epoch change during a flush.
                    if (idle(current, System.nanoTime())) LockSupport.park()
                    waiting = false
                    Thread.interrupted()
                    continue
                }
                val start = System.nanoTime()
                val heap = HeapPeakTrace.heapUsed()
                for (i in counters.indices) counters[i] = try {
                    Debug.getRuntimeStat(ART_COUNTERS[i])?.toLongOrNull()?.takeIf { it >= 0 } ?: -1L
                } catch (_: RuntimeException) { -1L }
                val native = try { Debug.getNativeHeapAllocatedSize() } catch (_: RuntimeException) { -1L }
                trace.sample(start, System.nanoTime(), heap, native, counters)
                LockSupport.parkNanos(if (heap >= trace.limit - trace.limit / 3) 16_000_000L else 40_000_000L)
            } catch (_: Throwable) { LockSupport.parkNanos(250_000_000L) }
        }
    }

    fun export(root: File?): JSONArray = try {
        if (root == null) JSONArray() else files.export(root, current?.report())
    } catch (_: Throwable) { JSONArray() }
}

// Binary only on disk: two bounded slots, latest and previous epoch, no strings to
// leak through a malformed file. Render fixed names only on explicit manual export.
internal class HeapPeakFiles {
    private val name = "heap-pressure-v2.bin"
    private val previous = "$name.prev"
    private val pending = "$name.tmp"
    private var publishedEpoch = -1L

    @Synchronized fun clear(root: File) {
        publishedEpoch = -1L
        for (base in listOf(name, "heap-pressure-v1.bin")) {
            for (path in listOf(base, "$base.prev", "$base.tmp")) File(root, path).let { check(!it.exists() || it.delete()) }
        }
    }

    fun save(root: File, trace: HeapPeakTrace, valid: () -> Boolean): Boolean {
        val report = trace.report() ?: return false
        return synchronized(this) {
            if (!valid()) return@synchronized false
            val temp = File(root, pending)
            try {
                check(root.isDirectory || root.mkdirs())
                DataOutputStream(temp.outputStream().buffered()).use { out ->
                    out.writeInt(2)
                    out.writeLong(report.process); out.writeLong(report.epoch); out.writeLong(report.limit)
                    out.writeLong(report.wall); out.writeLong(report.clock)
                    for (window in report.windows) {
                        out.writeLong(window.seq); out.writeLong(window.ns); out.writeLong(window.heap)
                        for (rows in arrayOf(window.events, window.samples)) {
                            out.writeInt(rows.size)
                            for (v in rows) out.writeLong(v)
                        }
                    }
                }
                if (!valid()) return@synchronized false
                val file = File(root, name)
                if (publishedEpoch != trace.epoch && file.isFile) check(file.renameTo(File(root, previous)))
                check(temp.renameTo(file))
                publishedEpoch = trace.epoch
                true
            } catch (_: Exception) { false } finally { temp.delete() }
        }
    }

    private fun read(file: File): HeapPeakTrace.Report? {
        if (!file.isFile || file.length() !in 1..48L * 1024) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                check(input.readInt() == 2)
                fun rows(width: Int, cap: Int): LongArray {
                    val n = input.readInt()
                    check(n in 0..width * cap && n % width == 0)
                    return LongArray(n) { input.readLong() }
                }
                HeapPeakTrace.Report(input.readLong(), input.readLong(), input.readLong(), input.readLong(),
                    input.readLong(), Array(2) {
                        HeapPeakTrace.Window(input.readLong(), input.readLong(), input.readLong(),
                            rows(HeapPeakTrace.EVENT_WIDTH, 136), rows(HeapPeakTrace.SAMPLE_WIDTH, 60))
                    }).also { check(input.read() == -1) }
            }
        } catch (_: Exception) { null }
    }

    fun export(root: File, live: HeapPeakTrace.Report?): JSONArray {
        val reports = synchronized(this) {
            listOfNotNull(live, read(File(root, name)), read(File(root, previous)))
                .distinctBy { it.process to it.epoch }.take(2)
        }
        return JSONArray().apply { for (report in reports) put(report.json()) }
    }
}
