package app.daiyu.android.diagnostics

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrEvent
import app.daiyu.android.memory.DmrReason
import app.daiyu.android.memory.DmrReport
import app.daiyu.android.memory.DmrTrace
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

/** The recorder never owns business data. All writes use existing diagnostic workers.
 * No disk on resource producers. A stale worker cannot republish after a clear. */
internal object DmrRecorder {
    private const val FILE = "working-set-v1.bin"
    private const val MAGIC = 0x444d5201
    private class Session(val root: File, val process: Long, val epoch: Long) {
        var saved = 0L
        var savedPeak = 0L
        var started = false
        var next = 0L
    }
    private class Entry(val process: Long, val epoch: Long, val wall: Long, val report: DmrReport)
    @Volatile private var active: Session? = null
    private var frozen: Entry? = null

    @Synchronized fun reset(root: File?, process: Long, epoch: Long, enabled: Boolean, clear: Boolean = false) {
        val old = active
        active = null
        if (clear) frozen = null
        else if (old != null) Dmr.snapshot()?.let { frozen = Entry(old.process, old.epoch, System.currentTimeMillis(), it) }
        Dmr.record(enabled && root != null)
        if (root == null) return
        if (clear) for (suffix in listOf("", ".prev", ".tmp")) {
            val file = File(root, FILE + suffix)
            check(!file.exists() || file.delete())
        }
        if (enabled) active = Session(root, process, epoch)
    }

    // Use the heap-sampling worker during bursts and the existing watchdog otherwise.
    // Save at most once per second, only after new evidence. Numeric file < 16 KiB.
    fun checkpoint(force: Boolean = false) {
        val session = active ?: return
        val now = System.nanoTime()
        synchronized(this) {
            if (session !== active || (!force && now < session.next)) return
            session.next = now + 1_000_000_000L
            val report = Dmr.snapshot() ?: return
            val sequence = report.events[report.events.size - DmrTrace.WIDTH]
            if (!force && sequence == session.saved && report.header[5] <= session.savedPeak) return
            val dir = session.root
            val pending = File(dir, "$FILE.tmp")
            try {
                check(dir.isDirectory || dir.mkdirs())
                FileOutputStream(pending).use { stream ->
                    val out = DataOutputStream(stream.buffered())
                    out.writeInt(MAGIC)
                    out.writeLong(session.process); out.writeLong(session.epoch); out.writeLong(System.currentTimeMillis())
                    for (row in arrayOf(report.header, report.current, report.peak, report.events, report.holds)) {
                        out.writeInt(row.size)
                        for (number in row) out.writeLong(number)
                    }
                    out.flush()
                }
                val file = File(dir, FILE)
                if (!session.started && file.exists()) {
                    Files.move(file.toPath(), File(dir, "$FILE.prev").toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                session.started = true
                session.saved = sequence; session.savedPeak = report.header[5]
            } catch (_: Exception) { pending.delete() }
        }
    }

    private fun read(path: File): Entry? = try {
        if (path.length() !in 1L..16_384L) null else DataInputStream(path.inputStream().buffered()).use { input ->
            check(input.readInt() == MAGIC)
            val process = input.readLong(); val epoch = input.readLong(); val wall = input.readLong()
            fun row(expected: Int): LongArray {
                val size = input.readInt()
                if (expected == -1) check(size in DmrTrace.WIDTH..DmrTrace.ROWS * DmrTrace.WIDTH && size % DmrTrace.WIDTH == 0)
                else check(size == expected)
                return LongArray(size) { input.readLong() }
            }
            val header = row(8); val current = row(DmrTrace.SUMMARY); val peak = row(DmrTrace.SUMMARY); val events = row(-1)
            // Optional extension: the original v1 file ended directly after the event array.
            val holds = if (input.available() == 0) LongArray(0) else {
                val count = input.readInt()
                check(count in 0..(DmrTrace.HOLD_WIDTH * DmrTrace.HOLDS_PER_AREA * DmrArea.entries.size) && count % DmrTrace.HOLD_WIDTH == 0)
                LongArray(count) { input.readLong() }
            }
            val report = DmrReport(header, current, peak, events, holds)
            check(input.read() == -1)
            Entry(process, epoch, wall, report)
        }
    } catch (_: Exception) { null }

    fun export(root: File?): JSONArray {
        if (root == null) return JSONArray()
        val reports = synchronized(this) {
            val live = active?.let { slot -> Dmr.snapshot()?.let { Entry(slot.process, slot.epoch, System.currentTimeMillis(), it) } }
            listOfNotNull(live, frozen, read(File(root, FILE)), read(File(root, "$FILE.prev")))
                .distinctBy { it.process to it.epoch }.take(2)
        }
        fun rows(values: LongArray, width: Int) = JSONArray().apply {
            for (i in values.indices step width) put(JSONArray().apply { for (j in 0 until width) put(values[i + j]) })
        }
        return JSONArray().apply {
            for (entry in reports) {
                val report = entry.report
                put(JSONObject().put("version", 1).put("process_started_ns", entry.process).put("epoch", entry.epoch)
                    .put("time_ms", entry.wall).put("snapshot_ns", report.header[0]).put("heap_max_bytes", report.header[1])
                    .put("heap_sample_bytes", report.header[2]).put("pressure", report.header[3])
                    .put("untracked_handles", report.header[4]).put("heap_peak_sample_bytes", report.header[5])
                    .put("peak_ns", report.header[6]).put("sample_ns", report.header[7])
                    .put("areas", JSONArray(DmrArea.entries.map { it.name })).put("kinds", JSONArray(DmrEvent.entries.map { it.name }))
                    .put("area_columns", "held_estimate,optional_estimate,blocks,peak_estimate,rejections,largest_request,collected,oldest_owner,oldest_since_ns")
                    .put("current", rows(report.current, DmrTrace.AREA_WIDTH)).put("at_heap_peak", rows(report.peak, DmrTrace.AREA_WIDTH))
                    .put("hold_columns", "area,owner,held_estimate,readers,since_ns,touched_ns,optional,reason")
                    .put("oldest_holds", rows(report.holds, DmrTrace.HOLD_WIDTH))
                    .put("hold_reasons", JSONArray(DmrReason.entries.map { it.name }))
                    .put("event_columns", "seq,ns,kind,area,bytes_or_gc_count_or_state,owner,heap_sample,pressure,optional_estimate")
                    .put("events", rows(report.events, DmrTrace.WIDTH))
                    .put("note", "Logical managed capacities only. Includes external image estimates. Not a heap census. OBSERVE is not a live charge. Owner numbers are local, not message IDs."))
            }
        }
    }
}
