package app.daiyu.android.diagnostics

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import org.json.JSONArray
import org.json.JSONObject

// A named allocation is evidence about that array only. REUSE is not allocation,
// RANGE is a logical subrange, and WORK only brackets a path (not its cost).
internal enum class HeapSite {
    NEW_PAYLOAD, REUSE_PAYLOAD, NEW_COLUMN, REUSE_COLUMN, NEW_RESTORE, REUSE_RESTORE,
    NEW_PREFIX_FALLBACK, NEW_UNVERIFIED_COPY, REUSE_VERIFIED_PREFIX, NEW_TAIL,
    NEW_HISTORY_SLAB, NEW_HISTORY_WITNESS, NEW_SQL_WITNESS, NEW_SQL_CHARS,
    NEW_SQL_FIRST_BLOB, NEW_SQL_NEXT_BLOB, NEW_ROW_BLOB, NEW_DISPLAY_SCRATCH,
    RANGE_COLUMN, WORK_SQL_STRING, WORK_PRIOR_COMPARE, WORK_COLUMN_COMPARE,
    WORK_REBUILD_ROW, WORK_VALIDATE_ROW, WORK_CHECKPOINT_WRITE, WORK_CHAT_ROWS, WORK_SQL_BUILDER, NEW_JSON_OUTPUT,
    NEW_SQL_SLAB, NEW_RECEIPT_SCRATCH, REUSE_RECEIPT_SCRATCH, NEW_COLD_BYTES, NEW_COLD_CHARS,
    WORK_COLD_STRING, WORK_COLD_WIRE, WORK_RECEIPT_STRING, WORK_HISTORY_STRING, WORK_HISTORY_CAPACITY,
    WORK_DISPLAY_COMPARE, WORK_DISPLAY_STREAM,
}

// Inline: don't capture or keep a caller, array or result. No time/heap reads when off.
// A failed allocation is an attempt, never a successful byte charge. Keep the original throw.
internal inline fun <T> heapSite(site: HeapSite, bytes: Int, field: Long = 0, work: () -> T): T {
    val trace = if (bytes >= 64 * 1024 || bytes == -1) HeapPeaks.current else null
    val start = trace?.beginSite(site, bytes, field) ?: 0L
    var done = false
    var observed = bytes
    try {
        val result = work()
        if (trace != null && result is ByteArray) observed = result.size
        if (bytes >= 64 * 1024 || bytes == -1) {
            val receiver = RuntimeDiagnostics.checkpointPressure?.visitProbe
            if (receiver != null) {
                val actual = when (result) {
                    is ByteArray -> result.size
                    is CharArray -> result.size * 2
                    is java.nio.CharBuffer -> result.capacity() * 2
                    else -> 0
                }
                if (actual >= 64 * 1024) receiver.buffer(site, actual)
            }
        }
        done = true
        return result
    } finally { trace?.endSite(start, site, observed, field, done) }
}

// Used at batch boundaries only. Do not feed the runtime log or retain the failure.
internal inline fun <T> heapHistoryPhase(stage: Stage, work: () -> T): T {
    val trace = HeapPeaks.current
    val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
    if (trace == null && probe == null) return work()
    val task = if (probe == null) null else when (stage) {
        Stage.HISTORY_BATCH_CONTENT -> CheckpointPressure.VisitProbe.Work.ARCHIVE_ROWS
        Stage.HISTORY_BATCH_MARKDOWN -> CheckpointPressure.VisitProbe.Work.ARCHIVE_MARKDOWN
        Stage.HISTORY_BATCH_LAYOUT -> CheckpointPressure.VisitProbe.Work.ARCHIVE_LAYOUT
        Stage.HISTORY_BATCH_MEDIA -> CheckpointPressure.VisitProbe.Work.ARCHIVE_MEDIA
        else -> null
    }
    val token = trace?.beginHistoryBatch(stage) ?: 0L
    if (task != null) probe?.work(task, 1)
    var done = false
    try {
        val result = work()
        done = true
        return result
    } finally {
        if (task != null) probe?.work(task, -1)
        if (trace != null && HeapPeaks.current === trace) trace.endHistoryBatch(token, stage, done)
    }
}

/** Numeric, epoch-local flight recorder. The busy runtime writer and rotating frame log
 * are not on the capture path. Only the sampler or an explicit export copies a report.
 * Separate event and ART rings keep a burst of short operations from hiding the GC tail. */
internal class HeapPeakTrace(val epoch: Long, val processStart: Long, val limit: Long) {
    private val events = Trail(EVENT_WIDTH, 96, 40)
    private val samples = Trail(SAMPLE_WIDTH, 40, 20)
    private val focus = LongArray(2)
    private val at = LongArray(2)
    private val used = LongArray(2)
    private var sequence = 0L
    private var priorBlocking = -1L
    private var missed = 0L
    // Epoch totals at sample publication survive rapid ring wrap. Only completed, named
    // buffers count, never nested work, failed attempts, String estimates or SQL ranges.
    // These are logical volumes, not retained heap or an ART delta for the same instant.
    private val volumes = LongArray(6)
    private fun completed(site: HeapSite, bytes: Long) {
        if (bytes < 0) return
        val column = when (site) {
            HeapSite.NEW_PAYLOAD, HeapSite.NEW_COLUMN, HeapSite.NEW_RESTORE, HeapSite.NEW_PREFIX_FALLBACK,
            HeapSite.NEW_UNVERIFIED_COPY, HeapSite.NEW_TAIL -> 0
            HeapSite.NEW_HISTORY_SLAB, HeapSite.NEW_HISTORY_WITNESS, HeapSite.NEW_SQL_WITNESS, HeapSite.NEW_SQL_CHARS,
            HeapSite.NEW_SQL_FIRST_BLOB, HeapSite.NEW_SQL_NEXT_BLOB, HeapSite.NEW_ROW_BLOB, HeapSite.NEW_SQL_SLAB -> 1
            HeapSite.NEW_RECEIPT_SCRATCH, HeapSite.NEW_COLD_BYTES, HeapSite.NEW_COLD_CHARS -> 2
            HeapSite.NEW_DISPLAY_SCRATCH, HeapSite.NEW_JSON_OUTPUT -> 3
            HeapSite.REUSE_PAYLOAD, HeapSite.REUSE_COLUMN, HeapSite.REUSE_RESTORE,
            HeapSite.REUSE_VERIFIED_PREFIX, HeapSite.REUSE_RECEIPT_SCRATCH -> 4
            else -> return
        }
        volumes[column] += bytes
    }
    private val spans = LongArray(128)
    private val threads = LongArray(128)
    private val stages = IntArray(128)
    private var open = 0
    @Volatile var lastActivityNs = 0L
        private set
    @Volatile var version = 0L
        private set

    // Fixed open-span metadata only. An origin thread may have switched work since BEGIN.
    // A bit means overlap, not CPU ownership; the nearest origin is not an allocation stack.
    private fun activeMask(): Long {
        var mask = 0L
        for (i in 0 until open) mask = mask or (1L shl stages[i])
        return mask
    }
    private fun origin(thread: Long): Long {
        var latest = 0L
        for (i in 0 until open) if (threads[i] == thread && spans[i] > latest) latest = spans[i]
        return latest
    }

    internal fun beginSite(site: HeapSite, bytes: Int, field: Long): Long = try {
        event(Kind.SITE_BEGIN, site.ordinal, 0, bytes.toLong(), field)
    } catch (_: Throwable) { 0L }

    internal fun endSite(token: Long, site: HeapSite, bytes: Int, field: Long, done: Boolean) {
        if (token == 0L) return
        try { event(if (done) Kind.SITE_DONE else Kind.SITE_FAILED, site.ordinal, token, bytes.toLong(), field) }
        catch (_: Throwable) { }
    }

    fun runtime(stage: Stage, code: Code, span: Long, size: Long, revision: Long, end: Boolean = false) {
        try {
            val key = stageKeys[stage.ordinal]
            if (key < 0) return
            val kind = when {
                code == Code.DROPPED -> Kind.MISSED_BEGIN
                code == Code.BEGIN && span > 0 -> Kind.SPAN_BEGIN
                end && code == Code.END -> Kind.SPAN_END
                end -> Kind.SPAN_FAILED
                code == Code.OVERSIZED_ROW_VERIFIED -> Kind.ROW_VERIFIED
                else -> Kind.MARK
            }
            // No general revision/count, UI flags, or user-derived keys.
            val bytes = when (stage) {
                Stage.SQL_TEXT_LARGE_READ, Stage.SQL_TEXT_PROOF, Stage.CHECKPOINT_TRANSACTION -> size
                else -> -1L
            }
            val pair = if (kind == Kind.SPAN_BEGIN || end) span else 0L
            event(kind, key, pair, bytes, if (stage == Stage.SQL_TEXT_LARGE_READ) revision else 0L)
        } catch (_: Throwable) { }
    }

    @Synchronized fun beginHistoryBatch(stage: Stage): Long = try {
        val key = stageKeys[stage.ordinal]
        if (key < stageKeys[Stage.HISTORY_BATCH_CONTENT.ordinal]) 0L else {
            // Negative ids are reserved for this recorder; normal runtime spans are positive.
            val id = -(sequence + 1)
            event(Kind.SPAN_BEGIN, key, id, -1, 0, anonymous = true)
            id
        }
    } catch (_: Throwable) { 0L }

    fun endHistoryBatch(token: Long, stage: Stage, done: Boolean) {
        if (token >= 0) return
        try {
            event(if (done) Kind.SPAN_END else Kind.SPAN_FAILED,
                stageKeys[stage.ordinal], token, -1, 0, anonymous = true)
        } catch (_: Throwable) { }
    }

    fun frameSample() {
        try { event(Kind.SLOW_FRAME_SAMPLE, -1, 0, -1, 0) } catch (_: Throwable) { }
    }

    @Synchronized private fun event(kind: Kind, key: Int, id: Long, bytes: Long, field: Long, anonymous: Boolean = false): Long {
        val thread = if (anonymous) 0L else Thread.currentThread().id
        if (kind == Kind.SITE_DONE) completed(HeapSite.entries[key], bytes)
        if (kind == Kind.SITE_FAILED) volumes[5]++
        if (kind == Kind.MISSED_BEGIN) missed++
        if (kind == Kind.SPAN_BEGIN) {
            if (open == spans.size) missed++ else {
                spans[open] = id; stages[open] = key; threads[open++] = thread
            }
        }
        val now = System.nanoTime()
        val heap = heapUsed()
        val row = events.row
        val seq = ++sequence
        row[0] = seq; row[1] = now; row[2] = heap; row[3] = thread
        row[4] = kind.ordinal.toLong(); row[5] = key.toLong()
        row[6] = if (kind == Kind.SITE_BEGIN) seq else id
        row[7] = bytes; row[8] = safeSqlField(field)
        row[9] = activeMask(); row[10] = if (anonymous) 0L else origin(thread); row[11] = missed
        if (events.append()) version++
        consider(now, heap, false)
        if (kind == Kind.SPAN_END || kind == Kind.SPAN_FAILED) {
            for (i in 0 until open) if (spans[i] == id) {
                --open
                spans[i] = spans[open]; stages[i] = stages[open]; threads[i] = threads[open]
                break
            }
        }
        lastActivityNs = now
        HeapPeaks.wake(this)
        return seq
    }

    // Called off the main thread. All ART reads happen OUTSIDE the monitor. -1 = unavailable,
    // not zero. Each row gives the actual observation window, not a per-thread GC pause.
    @Synchronized fun sample(start: Long, end: Long, heap: Long, native: Long, counters: LongArray) {
        val row = samples.row
        row[0] = ++sequence; row[1] = start; row[2] = end; row[3] = heap; row[4] = native
        row[5] = activeMask(); row[6] = missed
        counters.copyInto(row, 7)
        volumes.copyInto(row, 13)
        val blocked = priorBlocking >= 0 && counters[4] > priorBlocking
        priorBlocking = counters[4]
        if (samples.append()) version++
        consider(end, heap, blocked)
    }

    private fun consider(now: Long, heap: Long, blocked: Boolean) {
        if (heap >= limit - limit / 3 && heap > used[0]) freeze(0, now, heap)
        if (blocked) freeze(1, now, heap)
    }
    private fun freeze(which: Int, now: Long, heap: Long) {
        focus[which] = sequence; at[which] = now; used[which] = heap
        events.freeze(which); samples.freeze(which); version++
    }
    @Synchronized fun report(): Report? {
        if (version == 0L) return null
        return Report(processStart, epoch, limit, System.currentTimeMillis(), System.nanoTime(),
            Array(2) { Window(focus[it], at[it], used[it], events.copy(it), samples.copy(it)) })
    }

    // A frozen prefix is immutable until a higher observation (or a new blocking interval).
    private class Trail(private val width: Int, before: Int, after: Int) {
        val row = LongArray(width)
        private val ring = LongArray(width * before)
        private val saved = Array(2) { LongArray(width * (before + after)) }
        private val lengths = IntArray(2) { -1 }
        private val until = IntArray(2)
        private val post = width * after
        private var next = 0
        private var length = 0
        fun append(): Boolean {
            row.copyInto(ring, next)
            next = (next + width) % ring.size
            length = minOf(ring.size, length + width)
            var changed = false
            for (i in 0..1) {
                val offset = lengths[i]
                if (offset >= 0 && offset < until[i]) {
                    row.copyInto(saved[i], offset)
                    lengths[i] += width; changed = true
                }
            }
            return changed
        }
        fun freeze(index: Int) {
            val tail = length - next
            if (tail > 0) ring.copyInto(saved[index], 0, next, length)
            ring.copyInto(saved[index], tail, 0, next)
            lengths[index] = length
            until[index] = length + post
        }
        fun copy(index: Int) = saved[index].copyOf(maxOf(lengths[index], 0))
    }

    class Window(val seq: Long, val ns: Long, val heap: Long, val events: LongArray, val samples: LongArray)
    class Report(val process: Long, val epoch: Long, val limit: Long, val wall: Long, val clock: Long,
        val windows: Array<Window>) {
        fun json() = JSONObject().apply {
            put("version", 2); put("process_started_ns", process); put("epoch", epoch); put("heap_max_bytes", limit)
            put("report_ms", wall); put("report_ns", clock)
            put("event_columns", "seq,ns,heap_used,thread,kind,key,pair,logical_bytes,sql_field,active_mask,nearest_origin_span,missed_begins")
            put("sample_columns", "seq,start_ns,end_ns,heap_used,native_allocated,active_mask,missed_begins," + ART_COUNTERS.joinToString(",") +
                ",site_new_checkpoint_bytes,site_new_sql_bytes,site_new_receipt_bytes,site_new_other_bytes,site_reused_bytes,site_failures")
            put("site_note", "Epoch totals at sample publication. Named successful buffer sizes only, not retained bytes. Reuse, work and ranges are not allocations. Failures count attempts. Activity and ART deltas are process-wide, not thread attribution.")
            put("kinds", JSONArray(Kind.entries.map { it.name }))
            put("site_keys", JSONArray(HeapSite.entries.map { it.name }))
            put("stage_keys_and_bits", JSONArray(tracked.map { it.name }))
            fun rows(data: LongArray, width: Int) = JSONArray().apply {
                for (i in data.indices step width) put(JSONArray().also { line ->
                    for (j in 0 until width) line.put(data[i + j])
                })
            }
            for (i in 0..1) {
                val window = windows[i]
                if (window.seq == 0L) continue
                put(if (i == 0) "high_water" else "last_process_blocking_gc_increase", JSONObject()
                    .put("seq", window.seq).put("ns", window.ns).put("heap_used", window.heap)
                    .put("events", rows(window.events, EVENT_WIDTH)).put("samples", rows(window.samples, SAMPLE_WIDTH)))
            }
        }
    }

    // These indexes are part of the numeric file schema. Bump the file version on reorder.
    internal enum class Kind { SPAN_BEGIN, SPAN_END, SPAN_FAILED, MISSED_BEGIN, MARK, ROW_VERIFIED,
        SITE_BEGIN, SITE_DONE, SITE_FAILED, SLOW_FRAME_SAMPLE }
    companion object {
        const val EVENT_WIDTH = 12
        const val SAMPLE_WIDTH = 19
        private val tracked = arrayOf(Stage.CHECKPOINT_FREEZE, Stage.CHECKPOINT_ENCODE, Stage.CHECKPOINT_TRANSACTION,
            Stage.MESSAGE_WRITE, Stage.SQL_TEXT_LARGE_READ, Stage.SQL_TEXT_PROOF, Stage.MESSAGE_DECODE,
            Stage.ARCHIVE_READ, Stage.ARCHIVE_ENCODE, Stage.CONTEXT_PREPARE, Stage.CONTEXT_READ,
            Stage.CHAT_RESTORE, Stage.CHAT_PRESENTATION, Stage.CHAT_CONTEXT_RECEIPT, Stage.TOOL_RECEIPT_PROJECTION,
            Stage.TOOL_EXECUTION, Stage.UI_PREPARE, Stage.UI_DISPATCH, Stage.UI_PUBLISH, Stage.MODEL_REQUEST,
            Stage.MODEL_EVENT, Stage.SUMMARY_SNAPSHOT, Stage.SUMMARY_COMMIT, Stage.REPLY_PARSE, Stage.IMAGE_SEND_PREPARE,
            Stage.GUI_ENCODE, Stage.RUN_SLICE_FAILURE, Stage.VOICE_SEARCH,
            Stage.HISTORY_BATCH_CONTENT, Stage.HISTORY_BATCH_MARKDOWN,
            Stage.HISTORY_BATCH_LAYOUT, Stage.HISTORY_BATCH_MEDIA)
        private val stageKeys = IntArray(Stage.entries.size) { tracked.indexOf(Stage.entries[it]) }
        fun heapUsed(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }
}
