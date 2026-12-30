package app.daiyu.android.diagnostics

import android.os.Debug

internal const val CHAT_SCROLL_STALL_US = 30_000L

/** Short, non-nested text measurements. The main thread writes; the frame worker reads by vsync. */
internal class ScrollTextTiming {
    // Replay boundaries sample deltas, never content, row keys or ownership IDs.
    // Count actual worker entries after locking; stack samples are not invocations.
    enum class Motion(val field: String) {
        OFFER("offered"), HELD("coalesced"), FLUSH("flushed"),
        STATIC("static_rows"), LIVE("live_rows"), PANE("pane_builds"),
        FRESH("fresh_builds"), PRIOR("reuse_builds")
    }
    private val motion = java.util.concurrent.atomic.AtomicLongArray(Motion.values().size)
    fun noteMotion(event: Motion, count: Int = 1) {
        motion.addAndGet(event.ordinal, count.toLong())
        if (event == Motion.HELD) ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.HELD)
        if (event == Motion.FLUSH) ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.FLUSH)
    }
    fun motionSnapshot() = LongArray(motion.length()) { motion.get(it) }

    enum class Part { PREPARE, CANDIDATE, NEXT_LINE, MEASURE, WORD_WRAP }
    enum class MeasurePath(val label: String) { INK_ONLY("ink_only"), CLEARANCE("clearance") }
    enum class InputChange(val label: String) { FIRST_LAYOUT("first_layout"), CHANGED_TEXT("changed_text"), SAME_TEXT("same_text") }
    data class Measure(val path: MeasurePath, val startOffsetNs: Long, val wallNs: Long, val cpuNs: Long,
        val inputChange: InputChange? = null, val textLength: Int = -1, val maxWidthPx: Int = -1)
    // Identity groups measurements from one composition. Never retain UI references or message keys.
    enum class RowKind(val label: String) { TAIL("tail"), EARLIER("earlier"), INDEXED("indexed"), OTHER("other") }
    // Shared only by the text origins of one physical lazy mount. Not a stable
    // identifier: a remount is new work. null hit = no lookup, not a miss.
    class IndexedMount(val turns: Int, val planHit: Boolean?, val lookupNs: Long? = null) {
        // First application only, not a geometry/paint receipt. Never store a turn,
        // a content key or a child reference. Later placement can build more children.
        var bypassed = 0
        var direct = 0
        var slotted = 0
        var forced = 0
    }
    class Origin(val kind: RowKind, val rowNs: Long?, val bodyNs: Long? = null,
        val landing: SidebarLandingWork.Detail? = null, val indexed: IndexedMount? = null)
    data class FirstGroup(val kind: RowKind, val rowOffsetNs: Long?, val bodyOffsetNs: Long?,
        val inkFirst: Int, val clearanceFirst: Int, val changed: Int, val same: Int)
    data class FrameSample(val totals: LongArray, val longestMeasure: Measure?, val measureCounts: IntArray?,
        val changedMeasureOffsets: Map<Int, Int>?, val firstGroup: FirstGroup? = null,
        val drawStats: LongArray? = null, val measureNsByInput: LongArray? = null,
        val uiMeasures: IntArray? = null, val cardDrawStats: LongArray? = null,
        val rowPhaseStats: LongArray? = null, val uiRowPhaseStats: LongArray? = null,
        val indexedUiFirst: IntArray? = null, val uiComposition: LongArray? = null)

    // Optional on a single isolated replay only. The bounded frame ring may wrap
    // before one large UI traversal ends. No text, row keys, or UI references.
    interface MeasureTap {
        fun record(start: Long, end: Long, path: MeasurePath, change: InputChange, kind: RowKind,
            rowNs: Long, bodyNs: Long, offset: Int, length: Int, width: Int)
        fun drawn(kind: RowKind, offset: Int, whole: Int)
        fun tableGridDrawn(offset: Int) = Unit
    }
    var measureTap: MeasureTap? = null

    // Opt-in, generated-history replay only. Unlike the live rings, this sink
    // follows the replay owner even while a window owns the active clock.
    interface FrameWorkTap {
        fun text(part: Part, start: Long, end: Long, path: MeasurePath?, change: InputChange?, row: RowKind)
        fun draw(kind: ScrollDrawTiming.Kind, start: Long, end: Long)
    }
    @Volatile var frameWorkTap: FrameWorkTap? = null

    // Only the isolated replay owns these buckets. An observation is scoped to
    // this mounted table and input. A different table (even with identical text)
    // does not inherit a visit. No content, identifiers or UI objects are stored.
    enum class Admission { INITIAL, CONTINUED, RETURNED }
    // Physical location during placement, never a paint receipt.
    enum class RowBand { VISIBLE, BUFFER, ABOVE, BELOW, UNKNOWN }
    class RowVisits(count: Int) {
        private val last = IntArray(count)
        private var pass = 0
        fun reset() { last.fill(0); pass = 0 }
        fun next() { if (pass == Int.MAX_VALUE) reset(); pass++ }
        fun admit(row: Int): Admission {
            val prior = last[row]
            last[row] = pass
            return when {
                prior == 0 -> Admission.INITIAL
                prior >= pass - 1 -> Admission.CONTINUED
                else -> Admission.RETURNED
            }
        }
    }
    // Count FIRST_LAYOUT calls only while measuring a native row. A placement
    // returning after a gap may have zero such calls. Do not apportion a shared
    // batch composition, edge premeasurement, drawing or fallback to any row.
    class RowClock {
        private val cells = LongArray(Admission.entries.size * 4)
        private val initial = LongArray(RowBand.entries.size * 2)
        // Per placement, never unique rows or draw receipts: continued
        // native rows below the buffer vs suffixes left to the detached lane.
        private val below = LongArray(3)
        private var band = RowBand.UNKNOWN
        private var threadId = -1L
        private var slot = 0
        private var calls = 0L
        private var ns = 0L
        @Synchronized fun begin(kind: Admission, area: RowBand = RowBand.UNKNOWN) {
            band = area
            slot = kind.ordinal * 4
            threadId = Thread.currentThread().id
            calls = 0; ns = 0
        }
        @Synchronized fun first(elapsed: Long) {
            if (threadId == Thread.currentThread().id) { calls++; ns += elapsed }
        }
        fun finishRow(start: Long) {
            val until = System.nanoTime()
            ReplayFrameProbe.sink?.region(when (slot / 4) {
                0 -> ReplayFrameProbe.Area.ROW_INITIAL
                1 -> ReplayFrameProbe.Area.ROW_CONTINUED
                else -> ReplayFrameProbe.Area.ROW_RETURNED
            }, start, until)
            end(until - start)
        }
        @Synchronized fun end(elapsed: Long) {
            threadId = -1L
            if (band == RowBand.BELOW && slot == Admission.CONTINUED.ordinal * 4) below[0]++
            cells[slot]++
            cells[slot + 1] += elapsed
            cells[slot + 2] += calls
            cells[slot + 3] += ns
            if (slot == Admission.INITIAL.ordinal * 4) {
                initial[band.ordinal * 2] += calls
                initial[band.ordinal * 2 + 1] += ns
            }
        }
        @Synchronized fun snapshot() = cells.copyOf()
        @Synchronized fun initialBands() = initial.copyOf()
        @Synchronized fun detachedSuffix(rows: Int) { below[1]++; below[2] += rows.toLong() }
        @Synchronized fun belowWindow() = below.copyOf()
        private val warm = LongArray(4)
        @Synchronized fun kept(rows: Int, elapsed: Long) { warm[0] += rows.toLong(); warm[1] += elapsed }
        @Synchronized fun warmReturn(gap: Int) { warm[2]++; if (gap == 1) warm[3]++ }
        @Synchronized fun warmWindow() = warm.copyOf()
    }
    @Volatile var rowClock: RowClock? = null

    val draws = ScrollDrawTiming()
    // Per-placement workload, not a count of distinct rows or actual glyph receipts.
    // First five counters keep their original meaning. Then selection triggers
    // (unknown pointer, other pointer, hold), and eager rows by first reason:
    // lookahead, constraints, mismatch, selection, paused and stopped.
    // Large-table reason counters start at 9. Count admitted body rows at
    // composition, not placements, unique rows, visible cells or completed draws.
    // 23..27: exact-end native pin, playback, clearance, nonhistory, active ink.
    // 28..29: pinned batch placements and actual native rows measured in them.
    // Independent, cumulative replay-only costs. A boundary pass includes its
    // cell PREPARE calls; placement includes native MEASURE. Never sum them.
    enum class TablePhase { SHORT_EDGES, LONG_EDGES, BATCH_COMPOSE, BATCH_MEASURE_PLACE }
    private val tableClock = LongArray(6 * TablePhase.entries.size)
    fun tableClockSnapshot() = synchronized(tableClock) { tableClock.copyOf() }
    fun tableEnd(phase: TablePhase, units: Int, wall: Long, cpu: Long) {
        val elapsed = System.nanoTime() - wall
        val finish = Debug.threadCpuTimeNanos()
        val main = android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
        synchronized(tableClock) {
            val i = phase.ordinal * 6
            tableClock[i]++
            tableClock[i + 1] += units.toLong()
            tableClock[i + 2] += elapsed
            if (main) tableClock[i + 3]++
            if (main && cpu > 0L && finish >= cpu) {
                tableClock[i + 4]++
                tableClock[i + 5] += finish - cpu
            }
        }
    }
    // 30..32: exact pinned geometry lookup hit, miss, over budget. Not draw counts.
    private val tableWork = LongArray(38)
    fun tableDecision(reason: Int, count: Int = 1) = synchronized(tableWork) {
        tableWork[5 + reason] += count.toLong()
    }
    fun tablePlacement(rows: Int, mounted: Int, mismatch: Boolean, guarded: Boolean) = synchronized(tableWork) {
        tableWork[0]++
        tableWork[1] += rows.toLong()
        tableWork[2] += mounted.toLong()
        if (mismatch) tableWork[3]++
        if (guarded) tableWork[4] += (rows - mounted).toLong()
    }
    fun tableWorkSnapshot(): LongArray = synchronized(tableWork) { tableWork.copyOf() }
    // Separate replay group: first actual window lookup per short-table mount/input.
    private val shortGeometry = LongArray(2)
    fun shortGeometryLookup(hit: Boolean) = synchronized(shortGeometry) {
        shortGeometry[if (hit) 0 else 1] += 1L
    }
    fun shortGeometrySnapshot() = synchronized(shortGeometry) { shortGeometry.copyOf() }
    // Two groups: general inline / table cell. Each includes the number of
    // completed plans, native measurements, single lines, plain inputs, wall ns.
    private val wraps = LongArray(10)
    fun wrapSnapshot() = synchronized(wraps) { wraps.copyOf() }
    fun wrapCompleted(cell: Boolean, measures: Int, lines: Int, plain: Boolean, elapsed: Long) {
        val at = if (cell) 5 else 0
        synchronized(wraps) {
            wraps[at]++
            wraps[at + 1] += measures.toLong()
            if (measures == 1 && lines == 1) wraps[at + 2]++
            if (plain) wraps[at + 3]++
            wraps[at + 4] += elapsed
        }
    }
    private val starts = LongArray(512)
    private val ends = LongArray(starts.size)
    private val kinds = IntArray(starts.size)
    private val measurePaths = arrayOfNulls<MeasurePath>(starts.size)
    private val measureCpuNs = LongArray(starts.size)
    private val inputChanges = arrayOfNulls<InputChange>(starts.size)
    private val textLengths = IntArray(starts.size)
    private val maxWidths = IntArray(starts.size)
    private val origins = arrayOfNulls<Origin>(starts.size)
    private val leafOffsets = IntArray(starts.size)
    private var next = 0
    private var size = 0
    private var inlineWidthCompositions = 0

    // Cumulative, completed calls. Ring wrap must not lose the first half of a
    // long switch. These are inclusive costs, not per-vsync frame measurements.
    private val work = LongArray(2 * (Part.entries.size + MeasurePath.entries.size + InputChange.entries.size))
    fun completedWork(): LongArray = synchronized(work) { work.copyOf() }
    private fun record(index: Int, elapsed: Long) {
        work[index * 2]++
        work[index * 2 + 1] += elapsed
    }

    // A window takes over the frame ring while scrolling. Only the isolated replay
    // receives cumulative work; never copy a slice between the two rings.
    private fun completed(part: Part, path: MeasurePath?, change: InputChange?, ns: Long): Unit = synchronized(work) {
        record(part.ordinal, ns)
        if (path != null) record(Part.entries.size + path.ordinal, ns)
        if (change != null) record(Part.entries.size + MeasurePath.entries.size + change.ordinal, ns)
    }

    @Synchronized fun inlineWidthComposition() { inlineWidthCompositions++ }
    @Synchronized fun inlineWidthCompositionCount(): Int = inlineWidthCompositions

    @Synchronized fun add(part: Part, start: Long, end: Long, path: MeasurePath? = null, cpuNs: Long = -1,
        inputChange: InputChange? = null, textLength: Int = -1, maxWidthPx: Int = -1, leafOffset: Int = -1,
        origin: Origin? = null) {
        val owner = replay
        owner?.completed(part, path, inputChange, end - start)
        owner?.frameWorkTap?.text(part, start, end, path, inputChange, origin?.kind ?: RowKind.OTHER)
        if (part == Part.MEASURE && inputChange == InputChange.FIRST_LAYOUT) owner?.rowClock?.first(end - start)
        if (part == Part.MEASURE && path != null && inputChange != null) {
            owner?.measureTap?.record(start, end, path, inputChange, origin?.kind ?: RowKind.OTHER,
                origin?.rowNs ?: -1L, origin?.bodyNs ?: -1L, leafOffset, textLength, maxWidthPx)
        }
        origins[next] = origin
        starts[next] = start; ends[next] = end; kinds[next] = part.ordinal
        measurePaths[next] = path; measureCpuNs[next] = cpuNs
        inputChanges[next] = inputChange; textLengths[next] = textLength; maxWidths[next] = maxWidthPx; leafOffsets[next] = leafOffset
        next = (next + 1) % starts.size
        if (size < starts.size) size++
    }
    // Only time intersecting this frame. A wrapped buffer may not cover its beginning.
    @Synchronized fun sample(from: Long, until: Long, countMeasureInputs: Boolean = false,
        uiStagesNs: LongArray? = null): FrameSample {
        // Intended vsync .. total can overlap adjacent frames. Keep the original overlap totals,
        // but also bin measure starts against the input-through-draw interval from FrameMetrics.
        // Unknown or inconsistent stages give no split rather than attributing everything to UI.
        val stages = uiStagesNs?.takeIf { a -> a.size >= 5 && (0..4).all { a[it] in 0..(until - from) } }
        val input = if (stages != null) from + stages[0] else from
        val drawEnd = if (stages != null) input + stages[1] + stages[2] + stages[3] + stages[4] else input
        val uiMeasures = if (countMeasureInputs && drawEnd > input && drawEnd <= until) IntArray(5) else null
        val counts = if (countMeasureInputs) IntArray(InputChange.entries.size) else null
        val measureNs = if (countMeasureInputs) LongArray(InputChange.entries.size) else null
        val changedOffsets = if (countMeasureInputs) mutableMapOf<Int, Int>() else null
        // Worker only. Separate bodies within a row even if their composition timestamps coincide.
        val groups = if (countMeasureInputs) mutableMapOf<Origin, IntArray>() else null
        val totals = LongArray(Part.entries.size + 1)
        if (size == starts.size && starts[next] > from) totals[totals.lastIndex] = 1
        // Count starts only inside input..draw. In particular a late callback
        // must not charge the previous frame's work to this frame again.
        var indexed: MutableMap<IndexedMount, Int>? = null
        var longest = -1
        var minOverlap = 4_000_000L
        for (i in 0 until size) {
            val index = (next - 1 - i + starts.size) % starts.size
            if (ends[index] <= from) break
            val amount = minOf(ends[index], until) - maxOf(starts[index], from)
            if (amount > 0) {
                totals[kinds[index]] += amount
                if (counts != null && measureNs != null && kinds[index] == Part.MEASURE.ordinal) {
                    inputChanges[index]?.let { change ->
                        if (uiMeasures != null && starts[index] >= from) {
                            val bin = when {
                                starts[index] < input -> 0
                                starts[index] >= drawEnd -> 4
                                else -> 1 + change.ordinal
                            }
                            uiMeasures[bin]++
                            if (bin == 1) origins[index]?.indexed?.let { mount ->
                                val rows = indexed ?: mutableMapOf<IndexedMount, Int>().also { indexed = it }
                                rows[mount] = (rows[mount] ?: 0) + 1
                            }
                        }
                        counts[change.ordinal]++
                        measureNs[change.ordinal] += amount
                    }
                }
                if (groups != null) origins[index]?.let { source ->
                    val values = groups.getOrPut(source) { IntArray(4) }
                    when (inputChanges[index]) {
                        InputChange.FIRST_LAYOUT -> when (measurePaths[index]) {
                            MeasurePath.INK_ONLY -> values[0]++
                            MeasurePath.CLEARANCE -> values[1]++
                            null -> Unit
                        }
                        InputChange.CHANGED_TEXT -> values[2]++
                        InputChange.SAME_TEXT -> values[3]++
                        null -> Unit
                    }
                }
                if (changedOffsets != null && inputChanges[index] == InputChange.CHANGED_TEXT) {
                    val offset = leafOffsets[index]
                    changedOffsets[offset] = changedOffsets.getOrDefault(offset, 0) + 1
                }
            }
            if (amount >= minOverlap && measurePaths[index] != null) {
                longest = index
                minOverlap = amount
            }
        }
        // Report one call per frame. Wall and CPU describe the entire call, not the overlap.
        val measure = if (longest < 0) null else Measure(measurePaths[longest]!!, starts[longest] - from,
            ends[longest] - starts[longest], measureCpuNs[longest], inputChanges[longest],
            textLengths[longest], maxWidths[longest])
        val largest = groups?.maxByOrNull { (_, v) -> v[0] + v[1] }?.let { (source, v) ->
            if (v[0] + v[1] == 0) null else FirstGroup(source.kind, source.rowNs?.minus(from),
                source.bodyNs?.minus(from), v[0], v[1], v[2], v[3])
        }
        val indexedUiFirst = indexed?.let { rows ->
            // Counts of native first measurements, not visible leaves. Bundled
            // and plan categories overlap. Reuse the measurement ring lost bit.
            val stats = intArrayOf(rows.size, 0, 0, 0, 0, 0, 0, totals.last().toInt())
            for ((mount, count) in rows) {
                stats[1] += count
                stats[2] = maxOf(stats[2], count)
                if (mount.turns > 1) stats[3] += count
                stats[when (mount.planHit) { true -> 4; false -> 5; null -> 6 }] += count
            }
            stats
        }
        val slices = draws.sample(from, until, input, if (uiMeasures == null) input else drawEnd)
        return FrameSample(totals, measure, counts, changedOffsets, largest, slices.draws, measureNs, uiMeasures,
            slices.cards, slices.rows, slices.uiRows, indexedUiFirst, slices.uiComposition)
    }

    companion object {
        fun rowBand(y: Float, h: Int, height: Int, margin: Int): RowBand = when {
            !y.isFinite() || height <= 0 || h <= 0 -> RowBand.UNKNOWN
            y + h <= -margin.toFloat() -> RowBand.ABOVE
            y >= height.toFloat() + margin -> RowBand.BELOW
            y + h <= 0f || y >= height.toFloat() -> RowBand.BUFFER
            else -> RowBand.VISIBLE
        }

        @Volatile var replay: ScrollTextTiming? = null
            private set
        @Volatile var active: ScrollTextTiming? = null
            get() = field ?: replay

        @Synchronized fun beginReplay(owner: ScrollTextTiming) {
            check(active == null && replay == null)
            replay = owner
        }
        @Synchronized fun endReplay(owner: ScrollTextTiming) {
            if (replay === owner) replay = null
        }
        inline fun <T> timedMeasure(path: MeasurePath, textLength: Int, maxWidthPx: Int, leafOffset: Int,
            origin: Origin?, describeInput: () -> InputChange, work: () -> T): T {
            val capture = active
            val detail = origin?.landing
            if (capture == null && detail?.collecting() != true) return work()
            val change = describeInput()
            detail?.measure(change)
            val cpuStart = if (capture != null) Debug.threadCpuTimeNanos() else 0L
            val start = System.nanoTime()
            return try { work() } finally {
                val end = System.nanoTime()
                val cpuEnd = if (capture != null) Debug.threadCpuTimeNanos() else 0L
                detail?.nativeText(end - start, origin?.kind == RowKind.TAIL, path == MeasurePath.CLEARANCE)
                capture?.add(Part.MEASURE, start, end, path, if (cpuStart > 0 && cpuEnd >= cpuStart) cpuEnd - cpuStart else -1,
                    change, textLength, maxWidthPx.takeUnless { it == Int.MAX_VALUE } ?: -1, leafOffset, origin)
            }
        }
        inline fun <T> timed(part: Part, work: () -> T): T {
            val capture = active ?: return work()
            val start = System.nanoTime()
            return try { work() } finally { capture.add(part, start, System.nanoTime()) }
        }
    }
}
