package app.daiyu.android

import android.os.Debug
import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import java.lang.ref.WeakReference
import app.daiyu.android.diagnostics.ChatGeometryTrace
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicIntegerArray
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.ui.screens.chat.conversation.markdownProjectionCache

/** Opt-in private replay only. Uses the existing sampler and category counters.
 * No thread dumps, heap dumps, text, identifiers or manual GC. */
internal class PrivateVisitStats(private val boundary: () -> Unit) : AutoCloseable {
    // A report can start and finish between two 20 ms ticks. Sample both
    // sides, through the same visit/run high-water marks, without any waits.
    @Volatile var stage = 1
        set(value) {
            if (field == value) return
            boundary()
            field = value
            boundary()
        }
    private val peaks = LongArray(13)
    private var maximum = 0L
    private var peakSlot = 0
    private val atPeak = IntArray(VisitProbe.Work.values().size)
    private val frameStages = arrayOf(VisitProbe.Work.FRAME_GENERAL, VisitProbe.Work.FRAME_QUESTION,
        VisitProbe.Work.FRAME_SNAPSHOT, VisitProbe.Work.FRAME_PARSE, VisitProbe.Work.FRAME_DECODE)
    private val framePeaks = LongArray(frameStages.size)
    private var outsideFrames = 0L
    private val evidence = VisitEvidence()
    private val toPeak = LongArray(HeapSite.values().size)
    private val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
    init { check(pressure.visitProbe == null); pressure.visitProbe = evidence }

    private val names = arrayOf("idle", "between", "drawer", "switch", "live", "older", "newer",
        "settings", "release", "assistant", "model", "nav_setup", "nav_report")
    private val fields = arrayOf("bytes-allocated", "bytes-freed", "gc-count", "gc-time", "blocking-gc-count")
    private fun counters() = LongArray(fields.size) { Debug.getRuntimeStat("art.gc.${fields[it]}")?.toLongOrNull() ?: -1L }
    private var start = LongArray(fields.size)
    private val scans = AtomicLong()
    private val validationCount = AtomicLong()
    private val cachedBytes = AtomicLong()
    private val nearBuilt = AtomicLong()
    private val displayHits = AtomicLong()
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
            "history_index_scan" -> {
                validationCount.incrementAndGet()
                cachedBytes.addAndGet(item.optLong("cached_bytes"))
                scans.addAndGet(item.optLong("scan_bytes")); observeHeap()
            }
            "history_display_prepared" -> {
                if (item.optBoolean("disk_hit")) displayHits.incrementAndGet()
                rows.incrementAndGet(); render.addAndGet(item.optLong("display_bytes")); observeHeap()
            }
            "history_near_prepared", "history_index_prepared" -> {
                val count = item.optLong("markdown_built")
                if (item.optString("event") == "history_near_prepared") nearBuilt.addAndGet(count)
                built.addAndGet(count); observeHeap()
            }
        }
    }
    fun begin() {
        stage = 1; peaks.fill(0L); maximum = 0L; peakSlot = 0; atPeak.fill(0)
        framePeaks.fill(0L); outsideFrames = 0L
        validationCount.set(0); cachedBytes.set(0); nearBuilt.set(0); displayHits.set(0)
        scans.set(0); rows.set(0); render.set(0); built.set(0); indexHeap.set(0)
        toPeak.fill(0L)
        evidence.begin()
        start = counters()
    }
    // Isolation only; reuse the 20ms sampler, never restart the visit or overall window.
    private var actionPeak = 0L
    private var actionSamples = 0
    private var action = false
    @Synchronized fun openAction(): LongArray {
        check(!action)
        actionPeak = 0L
        actionSamples = 0
        val start = evidence.actionCounts()
        action = true
        return start
    }
    @Synchronized fun closeAction(step: Int, start: LongArray): String {
        check(action)
        action = false
        val counts = evidence.actionCounts()
        for (i in counts.indices) counts[i] -= start[i]
        return buildString {
            append("iso_cost=$step iso_samples_action=$actionSamples")
            if (actionSamples > 0) append(" iso_action_peak=$actionPeak")
            append(" iso_spent_rows=${counts[0]} iso_spent_cells=${counts[1]}")
            append(" iso_index_fields=${counts[2]} iso_display_fields=${counts[3]}")
            append(" iso_index_buffers=${counts[4]} iso_display_buffers=${counts[5]} iso_checkpoint_buffers=${counts[6]}")
            append(" iso_all_buffers=${counts[7]} iso_card_ui=${counts[8]} iso_card_bg=${counts[9]}")
        }
    }
    @Synchronized fun sample(used: Long) {
        if (action) {
            actionSamples++
            actionPeak = maxOf(actionPeak, used)
        }
        val slot = stage
        if (used > peaks[slot]) peaks[slot] = used
        var overlapping = false
        for (i in frameStages.indices) {
            if (evidence.active(frameStages[i])) {
                overlapping = true
                framePeaks[i] = maxOf(framePeaks[i], used)
            }
        }
        if (!overlapping) outsideFrames = maxOf(outsideFrames, used)
        if (used > maximum) {
            maximum = used
            peakSlot = slot
            evidence.capture(atPeak)
            evidence.snapshotBuffers(toPeak)
        }
    }
    fun finish(log: (String) -> Unit) {
        val end = counters()
        evidence.finish(log)
        for (site in HeapSite.values()) {
            val size = toPeak[site.ordinal]
            if (size > 0) log("to_peak_${site.name.lowercase(java.util.Locale.ROOT)}=$size")
        }
        // Intersections with heap samples, not allocation ownership. Missing
        // intersections are absent; never replace a missing peak with zero.
        for (i in frameStages.indices) if (framePeaks[i] > 0)
            log("overlap_${frameStages[i].name.lowercase(java.util.Locale.ROOT)}=${framePeaks[i]}")
        if (outsideFrames > 0) log("outside_frames=$outsideFrames")
        log("sample_peak_stage=$peakSlot")
        log("sample_peak_bytes=$maximum")
        for (item in VisitProbe.Work.values()) log("peak_active_${item.name.lowercase(java.util.Locale.ROOT)}=${atPeak[item.ordinal]}")
        for (i in fields.indices) if (start[i] >= 0 && end[i] >= start[i])
            log("art_${fields[i].replace('-', '_')}=${end[i] - start[i]}")
        for (i in 1 until names.size) log("heap_${names[i]}=${peaks[i]}")
        log("index_validations=${validationCount.get()} index_cached_bytes=${cachedBytes.get()}")
        log("index_near_built=${nearBuilt.get()} index_display_hits=${displayHits.get()}")
        log("index_scan_bytes=${scans.get()}"); log("index_rows=${rows.get()}")
        log("index_render_estimate=${render.get()}"); log("index_markdown=${built.get()}")
        log("index_heap=${indexHeap.get()}")
    }
    override fun close() {
        if (pressure.visitProbe === evidence) pressure.visitProbe = null
        observer.close()
    }
}

// Buckets count *wrappers*, not the reachability of nested values or retained
// bytes. Old means from an earlier visit, including still-mounted windows. No
// manual GC: a non-null weak reference may simply not have been collected yet.
private class VisitEvidence : VisitProbe {
    // Current counts deliberately span visits: a cancelled read can outlive its pane.
    private val live = AtomicIntegerArray(VisitProbe.Work.values().size)
    private val entered = AtomicIntegerArray(live.length())
    // Only the serialized load has a single owner. No thread or object references.
    private val since = AtomicLong()
    private val longestMs = AtomicLong()
    fun active(kind: VisitProbe.Work) = live.get(kind.ordinal) > 0
    fun capture(counts: IntArray) { for (i in counts.indices) counts[i] = live.get(i) }
    // Attribute the existing segment byte reports on the calling thread, not
    // by overlapping wall-clock intervals. The stack holds only fixed enums.
    private val scope = ThreadLocal<java.util.ArrayDeque<VisitProbe.Work>>()
    private val readers = arrayOf(VisitProbe.Work.INDEX_SCAN, VisitProbe.Work.RECENT_READ,
        VisitProbe.Work.DISPLAY_WAL, VisitProbe.Work.DISPLAY_TX, VisitProbe.Work.GALLERY_COLD,
        VisitProbe.Work.OUTPUT_TIME, VisitProbe.Work.INITIAL_WINDOW, VisitProbe.Work.DISPLAY_WINDOW)
    private val segmentReads = LongArray(readers.size + 1)
    // Only the innermost measured source on the allocating thread gets credit.
    // Unscoped bytes stay explicitly unassigned. These are neither live bytes
    // nor an attribution of overlapping samples to the busiest operation.
    private val sources = readers + arrayOf(VisitProbe.Work.CHECKPOINT, VisitProbe.Work.CHAT_DETAILS)
    private val bytesBySource = LongArray(sources.size + 1)
    private val bytesBySourceAtPeak = LongArray(sources.size + 1)
    private val cards = LongArray(4)
    private val cardsAtPeak = LongArray(4)
    private val ui = android.os.Looper.getMainLooper().thread
    @Synchronized override fun cardInput(chars: Long) {
        if (!recording) return
        val i = if (Thread.currentThread() === ui) 0 else 2
        cards[i]++
        cards[i + 1] += chars
    }
    private var indexSlabStarts = 0L
    private var indexSlabFields = 0L
    private var displaySlabFields = 0L
    private var shortShapes = 0L
    private var shortMeasures = 0L
    private var spentRows = 0L
    private var spentCells = 0L
    @Synchronized override fun spentTableRow(cells: Int) {
        if (recording) { spentRows++; spentCells += cells.toLong() }
    }
    // Mounts, not draws; logical field lengths include decoder restarts; only
    // named NEW_ buffers, by innermost caller, not total allocation or live bytes.
    @Synchronized fun actionCounts(): LongArray = longArrayOf(spentRows, spentCells,
        indexSlabFields, displaySlabFields, bytesBySource[sources.indexOf(VisitProbe.Work.INDEX_SCAN)],
        bytesBySource[sources.indexOf(VisitProbe.Work.DISPLAY_TX)],
        bytesBySource[sources.indexOf(VisitProbe.Work.CHECKPOINT)], buffers.sum(), cards[1], cards[3])
    private var sealedCuts = 0L
    private var sealedRows = 0L
    // All visible tool turns returning during this visit, not attributed to a single lane.
    private var toolTurns = 0L
    private var toolPrep = 0L
    private var toolTotal = 0L
    @Synchronized override fun visibleToolTurn(preparationNs: Long, totalNs: Long) {
        if (recording) { toolTurns++; toolPrep += preparationNs; toolTotal += totalNs }
    }
    @Synchronized override fun sealedTableSuffix(rows: Int) {
        if (recording) { sealedCuts++; sealedRows += rows.toLong() }
    }
    @Synchronized override fun shortEdgePass(shapes: Int) { if (recording) shortShapes += shapes.toLong() }
    @Synchronized override fun shortHeightMeasured() { if (recording) shortMeasures++ }
    override fun work(kind: VisitProbe.Work, delta: Int) {
        if (kind in sources) {
            if (delta > 0) {
                val stack = scope.get() ?: java.util.ArrayDeque<VisitProbe.Work>().also { scope.set(it) }
                stack.push(kind)
            } else {
                val stack = scope.get()
                if (stack != null && stack.peek() == kind) stack.pop()
                if (stack.isNullOrEmpty()) scope.remove()
            }
        }
        if (delta > 0) entered.incrementAndGet(kind.ordinal)
        if (kind == VisitProbe.Work.THUMB_LOAD) {
            if (delta > 0) since.set(System.nanoTime()) else {
                val start = since.getAndSet(0L)
                if (start != 0L) longestMs.set(maxOf(longestMs.get(), (System.nanoTime() - start) / 1_000_000L))
            }
        }
        live.addAndGet(kind.ordinal, delta)
    }
    private class Seen(val visit: Int, value: Any) : WeakReference<Any>(value) {
        val preview = (value as? app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory)?.preview == true
    }
    private class Bucket {
        val seen = ArrayList<Seen>()
        var count = 0L
        var amount = 0L
        var peak = 0L
        var skipped = 0L
        fun reset() { count = 0; amount = 0; peak = 0; skipped = 0 }
    }
    private val kinds = Kind.values()
    private val buckets = Array(kinds.size) { Bucket() }
    // Since the start of this visit, not retained bytes or ownership of a peak.
    // Exclude reuse, range and nested work even when they return a byte array.
    private val buffers = LongArray(HeapSite.values().size)
    @Synchronized override fun buffer(site: HeapSite, bytes: Int) {
        if (!recording || !site.name.startsWith("NEW_")) return
        buffers[site.ordinal] += bytes.toLong()
        val source = scope.get()?.peek()
        bytesBySource[if (source == null) sources.size else sources.indexOf(source)] += bytes.toLong()
    }
    @Synchronized fun snapshotBuffers(dest: LongArray) {
        buffers.copyInto(dest)
        bytesBySource.copyInto(bytesBySourceAtPeak)
        cards.copyInto(cardsAtPeak)
    }
    private val fields = longArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    private val categories = listOf("other", "blocks", "protocol", "segments", "error", "checkpoint",
        "display", "video", "composer", "draft", "frame", "prepared")
    private var visit = 0
    private var recording = false
    @Synchronized fun begin() {
        visit++
        fields.fill(0L)
        buffers.fill(0L)
        segmentReads.fill(0L)
        bytesBySource.fill(0L); bytesBySourceAtPeak.fill(0L)
        cards.fill(0L); cardsAtPeak.fill(0L)
        indexSlabStarts = 0L
        indexSlabFields = 0L
        displaySlabFields = 0L
        shortShapes = 0L; shortMeasures = 0L
        spentRows = 0L; spentCells = 0L
        sealedCuts = 0L; sealedRows = 0L
        toolTurns = 0L; toolPrep = 0L; toolTotal = 0L
        buckets.forEach { it.reset() }
        recording = true
    }
    @Synchronized override fun firstSlab(category: Int, count: Int, total: Int) {
        if (!recording || category != 3 || count !in 1 until total) return
        // Decoder starts, not unique bytes. A budget restart counts twice.
        when (scope.get()?.peek()) {
            VisitProbe.Work.INDEX_SCAN -> { indexSlabStarts++; indexSlabFields += total.toLong() }
            VisitProbe.Work.DISPLAY_TX -> displaySlabFields += total.toLong()
            else -> Unit
        }
    }
    @Synchronized override fun field(category: Int, length: Long) {
        if (!recording || category !in fields.indices) return
        fields[category] += length
        if (category == 3) {
            val reader = scope.get()?.peek()
            val slot = if (reader == null) readers.size else readers.indexOf(reader).let { if (it < 0) readers.size else it }
            segmentReads[slot] += length
        }
    }
    @Synchronized override fun prepared(kind: Kind, value: Any, count: Long) {
        if (!recording) return
        val bucket = buckets[kind.ordinal]
        bucket.count++
        bucket.amount += count
        val runtime = Runtime.getRuntime()
        bucket.peak = maxOf(bucket.peak, runtime.totalMemory() - runtime.freeMemory())
        if (bucket.seen.size < 1024) bucket.seen.add(Seen(visit, value)) else bucket.skipped++
    }
    fun finish(log: (String) -> Unit) {
        val lines = synchronized(this) {
            recording = false
            buildList<String> {
                for (site in HeapSite.values()) {
                    val bytes = buffers[site.ordinal]
                    if (bytes > 0) add("visit_${site.name.lowercase(java.util.Locale.ROOT)}=$bytes")
                }
                for (i in fields.indices) if (fields[i] != 0L) add("wire_${categories[i]}=${fields[i]}")
                add("index_slab_starts=$indexSlabStarts index_slab_field_bytes=$indexSlabFields")
                add("display_slab_field_bytes=$displaySlabFields")
                add("short_shapes=$shortShapes short_height_measures=$shortMeasures")
                add("sealed_cuts=$sealedCuts sealed_rows=$sealedRows")
                add("visible_tool_turns=$toolTurns visible_tool_pre_ns=$toolPrep visible_tool_total_ns=$toolTotal")
                for (i in bytesBySource.indices) {
                    val name = sources.getOrNull(i)?.name?.lowercase(java.util.Locale.ROOT) ?: "unscoped"
                    if (bytesBySource[i] != 0L) add("allocated_${name}=${bytesBySource[i]} until_peak_${name}=${bytesBySourceAtPeak[i]}")
                }
                listOf("ui_cards", "ui_card_chars", "worker_cards", "worker_card_chars").forEachIndexed { i, name ->
                    add("built_${name}=${cards[i]} until_peak_${name}=${cardsAtPeak[i]}")
                }
                for (i in segmentReads.indices) {
                    val label = readers.getOrNull(i)?.name?.lowercase(java.util.Locale.ROOT) ?: "other"
                    add("segment_source_$label=${segmentReads[i]}")
                }
                val start = since.get()
                add("thumbnail_active_ms=${if (start == 0L) 0L else (System.nanoTime() - start) / 1_000_000L}")
                add("thumbnail_longest_ms=${longestMs.get()}")
                for (item in VisitProbe.Work.values()) {
                    val label = item.name.lowercase(java.util.Locale.ROOT)
                    add("active_${label}=${live.get(item.ordinal)}")
                    add("entered_${label}=${entered.get(item.ordinal)}")
                }
                for (kind in kinds) {
                    val bucket = buckets[kind.ordinal]
                    val label = kind.name.lowercase()
                    var current = 0
                    var old = 0
                    var oldPreview = 0
                    val seen = bucket.seen.iterator()
                    while (seen.hasNext()) {
                        val ref = seen.next()
                        if (ref.get() == null) seen.remove()
                        else if (ref.visit == visit) current++ else {
                            old++
                            if (ref.preview) oldPreview++
                        }
                    }
                    if (kind == Kind.INDEX) {
                        add("prior_index_preview=$oldPreview")
                        add("prior_index_complete=${old - oldPreview}")
                    }
                    add("seen_${label}=${bucket.count}")
                    add("units_${label}=${bucket.amount}")
                    add("at_${label}=${bucket.peak}")
                    add("weak_${label}=$current")
                    add("prior_${label}=$old")
                    if (bucket.skipped > 0L) add("skipped_${label}=${bucket.skipped}")
                }
            }
        }
        lines.forEach(log)
    }
}

// Sample published owners only. Count UTF-16 units by String identity across mirrored
// segments and lanes, not heap bytes. No DB reads, string hashing or cross-visit roots.
internal fun logPublishedSizes(rows: List<Message>, charges: LongArray, log: (String) -> Unit) {
    val seen = java.util.IdentityHashMap<String, Boolean>()
    var body = 0L
    var reasoning = 0L
    var tools = 0L
    var protocol = 0L
    fun size(text: String?): Long = if (text != null && seen.put(text, true) == null) text.length.toLong() else 0L
    fun record(blocks: List<MessageBlock>, reported: List<ReportedReasoning>, wire: List<String>) {
        for (block in blocks) when (block) {
            is MessageBlock.Text -> body += size(block.text)
            is MessageBlock.Tool -> tools += size(block.invocation.arguments) + size(block.result)
            else -> Unit
        }
        for (item in reported) reasoning += size(item.text)
        for (item in wire) protocol += size(item)
    }
    for (row in rows) {
        record(row.blocks, row.reportedReasoning, row.protocolItems)
        for (segment in row.historySegments) record(segment.blocks, segment.reportedReasoning, segment.protocolItems)
    }
    log("published_owners=${rows.size}")
    log("published_body_chars=$body"); log("published_reason_chars=$reasoning")
    log("published_tool_chars=$tools"); log("published_protocol_chars=$protocol")
    log("tool_lru_chars=${charges[0]}"); log("tool_mounted=${charges[1]}")
    log("markdown_source_charge=${markdownProjectionCache.sourceCharge()}")
}
