package app.daiyu.android

import android.os.Looper
import android.os.Process
import android.view.ViewTreeObserver
import app.daiyu.android.diagnostics.FrameUiRange
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.ReplayBandRows
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ReplayFrameProbe.Work
import app.daiyu.android.diagnostics.ReplayRebindTrail
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import java.io.RandomAccessFile
import java.util.concurrent.locks.LockSupport

/** Local one-lane replay only. No raw frame pages, labels, owners, compiler symbols, absolute
 * times or text leave the process. A single main-thread writer, then reduction after detaching.
 * Numeric times are wall intervals, not additive CPU costs or proof of a causal dependency. */
internal class PrivateFrameLedger : ReplayFrameProbe.Sink, ScrollTextTiming.FrameWorkTap,
    NavigationFrameWork.Capture {
    private val ui = Looper.getMainLooper().thread
    private val base = System.nanoTime()
    private var closedAt = 0L
    private var timing: ScrollTextTiming? = null
    private val dispatch = DispatchSamples()
    private val starts = LongArray(CAP)
    private val durations = IntArray(CAP)
    private val kinds = ShortArray(CAP)
    private val details = ByteArray(CAP)
    override val rebinds = ReplayRebindTrail(ui)
    private val scopes = PrivateScopeLedger(this)
    private val epoch = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        .getString("privateClockSeconds")?.toLongOrNull()?.takeIf { it in 0..9_000_000_000L }?.times(1_000_000_000L)
    private class Offset(val ns: Long, val error: Long)
    private fun clocks(): Offset {
        var best = Offset(0, Long.MAX_VALUE)
        repeat(12) {
            val a = System.nanoTime()
            val b = android.os.SystemClock.elapsedRealtimeNanos()
            val c = System.nanoTime()
            if (c - a < best.error) best = Offset(b - (a + (c - a) / 2), c - a)
        }
        return best
    }
    private lateinit var firstClock: Offset
    private lateinit var lastClock: Offset
    private var synced = false
    private var malformed = 0
    private var foreignSpans = java.util.concurrent.atomic.AtomicInteger()
    private var outside = 0
    private var fullCalls = 0
    private var count = 0
    private var lost = 0
    private var firstLost = Long.MAX_VALUE
    private var depth = 0
    private var composeAt = 0L
    private var compositionErrors = 0
    private var groupDepth = 0
    private var groupAt = 0L
    private var groupKind = 0
    private var observer: ViewTreeObserver? = null
    private val preDraw = ViewTreeObserver.OnPreDrawListener { mark(PRE_DRAW); true }
    private val drawStart = ViewTreeObserver.OnDrawListener { mark(DRAW_START) }
    private val global = ViewTreeObserver.OnGlobalLayoutListener { mark(GLOBAL_LAYOUT) }
    private fun mark(kind: Int) {
        val t = System.nanoTime()
        add(kind, t, t)
    }
    private val gcTimes = LongArray(4096)
    private var gcCount = 0
    private var gcLost = 0

    // The heap sampler already reads the collection count. This is the observation date,
    // never a GC start/end or evidence of a pause. Writer is serialized by HeapInterval.
    fun collectionObserved() {
        if (gcCount == gcTimes.size) gcLost++ else gcTimes[gcCount++] = System.nanoTime()
    }
    fun attach(decor: android.view.View) {
        val tree = decor.viewTreeObserver
        check(Thread.currentThread() === ui)
        val clock = checkNotNull(ScrollTextTiming.replay)
        check(clock.frameWorkTap == null && ReplayFrameProbe.sink == null)
        NavigationFrameWork.attach(this)
        ReplayFrameProbe.attach(this)
        timing = clock
        clock.frameWorkTap = this
        observer = tree
        tree.addOnGlobalLayoutListener(global)
        tree.addOnPreDrawListener(preDraw)
        tree.addOnDrawListener(drawStart)
        firstClock = clocks()
        scopes.attach(decor)
        dispatch.start()
    }
    fun detach() {
        check(Thread.currentThread() === ui)
        closedAt = System.nanoTime()
        lastClock = clocks()
        val origin = epoch
        synced = origin != null && base + firstClock.ns - origin in 0..1_800_000_000_000L &&
            firstClock.error + lastClock.error <= 100_000 && kotlin.math.abs(firstClock.ns - lastClock.ns) <= 100_000
        scopes.detach()
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(global)
            it.removeOnPreDrawListener(preDraw)
            it.removeOnDrawListener(drawStart)
        }
        observer = null
        if (timing?.frameWorkTap === this) timing?.frameWorkTap = null
        timing = null
        ReplayFrameProbe.detach(this)
        NavigationFrameWork.detach(this)
        if (depth != 0) compositionErrors++
        dispatch.stop()
    }
    override fun source(kind: ReplayFrameProbe.Source, state: Any) = scopes.source(kind, state)
    override val needsGroup get() = groupDepth == 0 || scopes.needsGroup
    override fun composeStart(group: ReplayFrameProbe.Area?) {
        scopes.executing(group)
        if (depth++ == 0) composeAt = System.nanoTime()
        if (group != null && groupDepth == 0) {
            groupDepth = depth
            groupKind = code(group)
            groupAt = if (depth == 1) composeAt else System.nanoTime()
        }
    }
    override fun composeEnd() {
        if (depth == 0) { compositionErrors++; return }
        if (depth == groupDepth) {
            add(groupKind, groupAt, System.nanoTime())
            groupDepth = 0
        }
        if (--depth == 0) add(COMPOSE, composeAt, System.nanoTime())
    }
    override fun event(kind: ReplayFrameProbe.Event) {
        if (Thread.currentThread() !== ui) return
        val t = System.nanoTime()
        add(EVENT + kind.ordinal, t, t)
    }
    // Preserve v1 times 0..48 and event keys n50..n58. New regions start at 60.
    private fun code(area: ReplayFrameProbe.Area) = if (area.ordinal < COMPOSE) area.ordinal
        else EXTRA + area.ordinal - COMPOSE
    override fun region(area: ReplayFrameProbe.Area, start: Long, end: Long, work: ReplayFrameProbe.Work?) =
        add(code(area), start, end, if (work == null) 0 else BREAKDOWN + work.ordinal)
    override fun sample(work: ReplayFrameProbe.Work, start: Long, end: Long) =
        add(OBSERVATION, start, end, BREAKDOWN + work.ordinal)
    override fun record(phase: NavigationFrameWork.Phase, start: Long, end: Long) {
        // Detail labels duplicate the layer duration. Keep one interval only.
        if (phase.ordinal <= NavigationFrameWork.Phase.RETURN_PREVIEW_DRAW.ordinal)
            add(NAV + phase.ordinal, start, end)
        else add(EVENT + ReplayFrameProbe.Event.LAYER_FIRST.ordinal + phase.ordinal -
            NavigationFrameWork.Phase.CHAT_FIRST_VISIBLE.ordinal, start, start)
    }
    override fun text(part: ScrollTextTiming.Part, start: Long, end: Long, path: ScrollTextTiming.MeasurePath?,
        change: ScrollTextTiming.InputChange?, row: ScrollTextTiming.RowKind) {
        // Zero on the wire means unavailable, not SAME_TEXT or FIRST_LAYOUT.
        val detail = if (part != ScrollTextTiming.Part.MEASURE) 0 else
            1 + row.ordinal * 12 + ((path?.ordinal ?: -1) + 1) * 4 + ((change?.ordinal ?: -1) + 1)
        add(TEXT + part.ordinal, start, end, detail)
    }
    override fun draw(kind: ScrollDrawTiming.Kind, start: Long, end: Long) = add(DRAW + kind.ordinal, start, end)

    private fun add(kind: Int, start: Long, end: Long, detail: Int = 0) {
        if (Thread.currentThread() !== ui) { foreignSpans.incrementAndGet(); return }
        if (end < start) { malformed++; return }
        if (start < base) { outside++; return }
        if (count == CAP || end - start > Int.MAX_VALUE || end - base >= LIMIT) {
            lost++; firstLost = minOf(firstLost, start); return
        }
        starts[count] = start
        durations[count] = (end - start).toInt()
        details[count] = detail.toByte()
        kinds[count++] = kind.toShort()
    }

    // Sweep starts and ends once, AFTER the last gesture. Every covered nanosecond is assigned
    // to one active span: first completed (innermost for normal nesting). Keep start counts
    // separately, so a zero-cost wrapper does not erase evidence of subcomposition.
    private lateinit var edges: LongArray
    private lateinit var winners: ByteArray
    private var segments = 0
    private var previous: FrameUiRange? = null
    private var previousIndex = -2
    private var previousTotal = 0L
    private val sums = LongArray(EVENT)
    private val previousUi = LongArray(EVENT)
    private val hits = IntArray(144)
    private val measured = IntArray(BREAKDOWN + ReplayFrameProbe.Work.entries.size)
    private val work = LongArray(measured.size)
    private val firstWork = LongArray(measured.size)
    private val bandRows = ReplayBandRows()
    private val inclusive = LongArray(EVENT)
    private val longest = LongArray(EVENT)
    private var rows = 0
    private var gaps = 0
    private var invalid = 0
    private var slow = 0

    fun prepare(emit: (String) -> Unit) {
        dispatch.join()
        check(code(ReplayFrameProbe.Area.entries.last()) < EVENT && EVENT + ReplayFrameProbe.Event.entries.size <= GLOBAL_LAYOUT)
        check(measured.lastIndex <= Byte.MAX_VALUE && OBSERVATION in hits.indices)
        check(closedAt > 0)
        check(rebinds.lost == 0 && BREAKDOWN + Work.CONTENT_REBOUND.ordinal == 108)
        edges = LongArray(count * 2)
        var n = 0
        for (i in 0 until count) {
            val at = starts[i] - base
            if (durations[i] == 0 && kinds[i].toInt() < EVENT) continue
            edges[n++] = (at shl SHIFT) or OPEN or i.toLong()
            // Observations have one opening marker only. Their duration is
            // attributed by start below, never swept into exclusive time.
            if (durations[i] != 0 && kinds[i].toInt() != OBSERVATION) edges[n++] = ((at + durations[i]) shl SHIFT) or i.toLong()
        }
        java.util.Arrays.sort(edges, 0, n)
        winners = ByteArray(n)
        val active = java.util.TreeSet<Int>()
        for (i in 0 until n) {
            val edge = edges[i]
            val id = (edge and MASK).toInt()
            if (durations[id] != 0 && kinds[id].toInt() != OBSERVATION) {
                if (edge and OPEN != 0L) active.add(id) else active.remove(id)
            }
            winners[i] = if (active.isEmpty()) (-1).toByte() else kinds[active.first()].toByte()
        }
        segments = n
        scopes.prepare(emit)
        emit("pf_synced=${if (synced) 1 else 0} pf_drift_ns=${lastClock.ns - firstClock.ns}" +
            " pf_error_ns=${firstClock.error + lastClock.error} pf_malformed=$malformed pf_before=$outside" +
            " pf_foreign=${foreignSpans.get()}")
        emit("pf_version=3 pf_spans=$count pf_lost=$lost pf_compose_errors=$compositionErrors" +
            " pf_sched=${dispatch.size} pf_sched_skipped=${dispatch.skipped} pf_gc=$gcCount pf_gc_lost=$gcLost" +
            " pf_earlier=1 pf_rebind=1 pf_keys=1 pf_storage=${15L * CAP + dispatch.bytes + 8L * gcTimes.size + rebinds.bytes}")
    }
    private fun at(i: Int): Long = (edges[i] ushr SHIFT) + base
    // Unattributed time is partitioned by FrameMetrics boundaries. These are *gaps*,
    // not invented work. Traversal marks are offsets only; never turn them into spans.
    private val missing = LongArray(4)
    private val ticks = LongArray(3)
    private fun winnerAt(stamp: Long): Int {
        var l = 0
        var r = segments
        while (l < r) {
            val m = (l + r) ushr 1
            if (at(m) <= stamp) l = m + 1 else r = m
        }
        return if (l == 0) -1 else winners[l - 1].toInt()
    }
    private fun slice(line: StringBuilder, prefix: Char, from: Long, until: Long,
        prior: FrameUiRange? = null,
        input: Long = 0L, animation: Long = 0L, layout: Long = 0L) {
        if (until <= from) return
        sums.fill(0L); hits.fill(0); ticks.fill(-1L)
        firstWork.fill(-1L); bandRows.reset()
        if (prior != null) previousUi.fill(0L)
        inclusive.fill(0L); longest.fill(0L); measured.fill(0); work.fill(0L)
        val animationAt = from + input
        val measureAt = animationAt + animation
        val drawAt = measureAt + layout
        missing[0] = input; missing[1] = animation; missing[2] = layout; missing[3] = until - drawAt
        var l = 0
        var r = segments
        while (l < r) {
            val m = (l + r) ushr 1
            if (at(m) < from) l = m + 1 else r = m
        }
        var i = maxOf(0, l - 1)
        var covered = 0L
        while (i < segments && at(i) < until) {
            val start = at(i)
            if (start >= from && edges[i] and OPEN != 0L) {
                val item = (edges[i] and MASK).toInt()
                val id = kinds[item].toInt()
                val detail = details[item].toInt()
                hits[id]++
                if (detail > 0) {
                    measured[detail]++; work[detail] += durations[item].toLong()
                    if (firstWork[detail] < 0) firstWork[detail] = start - from
                    val which = detail - BREAKDOWN - Work.BAND_KEPT.ordinal
                    if (which in bandRows.counts.indices) bandRows.open(which, start, start + durations[item])
                }
                if (id == EVENT + ReplayFrameProbe.Event.SLOT_EXECUTED.ordinal) {
                    bandRows.executed(start)
                }
                if (id < EVENT) {
                    inclusive[id] += durations[item].toLong()
                    longest[id] = maxOf(longest[id], durations[item].toLong())
                }
                if (id in GLOBAL_LAYOUT..DRAW_START && ticks[id - GLOBAL_LAYOUT] < 0L)
                    ticks[id - GLOBAL_LAYOUT] = start - from
            }
            val kind = winners[i].toInt()
            if (kind >= 0) {
                val end = if (i + 1 < segments) minOf(until, at(i + 1)) else until
                val ns = end - maxOf(start, from)
                sums[kind] += ns; covered += ns
                // Subset of the pre-input slice, not additional time. Count only
                // the intersection with the immediately preceding UI interval.
                if (prior != null) previousUi[kind] += (minOf(end, prior.drawEnd) -
                    maxOf(start, from, prior.input)).coerceAtLeast(0L)
                if (prefix == 'u' && ns > 0) {
                    val a = maxOf(start, from)
                    if (a < animationAt) missing[0] -= minOf(end, animationAt) - a
                    if (a < measureAt && end > animationAt) missing[1] -= minOf(end, measureAt) - maxOf(a, animationAt)
                    if (a < drawAt && end > measureAt) missing[2] -= minOf(end, drawAt) - maxOf(a, measureAt)
                    if (end > drawAt) missing[3] -= end - maxOf(a, drawAt)
                }
            }
            i++
        }
        line.append(' ').append(prefix).append("x=").append((until - from - covered) / 1000)
        for (k in sums.indices) if (sums[k] >= 1000)
            line.append(' ').append(prefix).append(k).append('=').append(sums[k] / 1000)
        for (k in hits.indices) if (hits[k] != 0 && (k in EVENT until GLOBAL_LAYOUT || k in 14..19 ||
            k == COMPOSE || k == 23 || k in EXTRA until EVENT)) {
            val id = if (k >= EVENT + 9) k - EVENT + 111 else if (k >= EVENT) k - EVENT + 50 else k
            line.append(' ').append(prefix).append('n').append(id).append('=').append(hits[k])
        }
        if (prefix == 'u') {
            check(missing.all { it >= 0L } && missing.sum() == until - from - covered)
            for (k in missing.indices) line.append(" ux").append(k).append('=').append(missing[k] / 1000)
            for (k in ticks.indices) if (ticks[k] >= 0L)
                line.append(" ut").append(k).append('=').append(ticks[k] / 1000)
        }
        // Only complete scheduler sample pairs inside this slice. Unobserved tails stay unknown.
        dispatch.append(line, prefix, from, until)
    }
    // Total and maximum *whole* calls starting here, across child work and frame boundaries.
    // These numbers do not enter the exclusive sweep and must never be added to it.
    private fun detail(index: Int, prefix: Char, emit: (String) -> Unit, sites: PrivateFrameSites,
        from: Long, until: Long, carry: Long = -1L) {
        val line = StringBuilder("pm_i=$index pm_ui=${if (prefix == 'u') 1 else 0}")
        for (k in measured.indices) if (measured[k] > 0) line.append(" m$k=${measured[k]} t$k=${work[k] / 1000}")
        for (k in inclusive.indices) if (hits[k] > 0 && (k in 6..13 || k in 44..48 || k == 25 || k >= EXTRA || k in 20..24)) {
            line.append(" f$k=${inclusive[k] / 1000} h$k=${longest[k] / 1000}")
        }
        if (prefix == 'u') {
            val executions = hits[EVENT + ReplayFrameProbe.Event.SLOT_EXECUTED.ordinal]
            check(bandRows.counts.sum() + bandRows.outside == executions)
            line.append(" qr=$executions qo=${bandRows.outside}")
            for (k in bandRows.counts.indices) line.append(" q$k=${bandRows.counts[k]}")
            for (k in BREAKDOWN until measured.size) if (firstWork[k] >= 0L) {
                val key = Work.entries[k - BREAKDOWN]
                if (key.ordinal >= Work.LANDING_DRAWN.ordinal || key == Work.NEW_CONTENT ||
                    key == Work.COLUMNS_NO_ROUTE || key == Work.COLUMNS_NO_PREFIX ||
                    key == Work.COLUMNS_GROWN || key == Work.BODY_MOVE || key == Work.BODY_FIRST ||
                    key == Work.SCREEN || key == Work.BIND) line.append(" y$k=${firstWork[k]}")
            }
        }
        if (carry >= 0L) {
            val gap = carry - previousUi.sum()
            check(prefix == 'b' && gap >= 0L)
            line.append(" vc=$carry vx=$gap")
            for (k in previousUi.indices) if (previousUi[k] > 0L) line.append(" v$k=${previousUi[k]}")
        }
        if (prefix == 'u') {
            rebinds.appendTo(line, from, until, measured[BREAKDOWN + Work.CONTENT_REBOUND.ordinal], includeKeys = true)
        }
        sites.appendTo(line, from, until, ::winnerAt)
        emit(if (line.length < 3400) line.toString() else "pm_i=$index pm_overflow=1")
    }
    // Keep callbacks falling between app frames and outside an interval. Emit a chronology of
    // route work independently of per-frame winning spans (the handler can finish before vsync).
    private fun calls(emit: (String) -> Unit) {
        for (i in 0 until count) {
            val id = kinds[i].toInt()
            if (id !in 8..10 && id != 12 && id !in 44..48 && id !in code(ReplayFrameProbe.Area.RETURN_HANDLER)..
                code(ReplayFrameProbe.Area.GATE_COMMIT) && id != code(ReplayFrameProbe.Area.ROUTE_MEDIA) &&
                id != code(ReplayFrameProbe.Area.ROUTE_MODEL)) continue
            emit("pr_id=$id pr_at=${(starts[i] - base) / 1000} pr_us=${durations[i] / 1000}")
            fullCalls++
        }
    }

    /** Always observe intervening frames, even outside a gesture. A missing immediate predecessor
     * is unknown, never an inferred zero. Input-to-draw is estimated, not GPU presentation. */
    fun frame(index: Int, window: Int, band: Int, offset: Long, total: Long, intended: Long,
        delay: Long, input: Long, animation: Long, layout: Long, draw: Long, sync: Long, issue: Long,
        swap: Long, gpu: Long, dropped: Int, sites: PrivateFrameSites, emit: (String) -> Unit) {
        val range = FrameUiRange.fromMetrics(intended, total, delay, input, animation, layout, draw)
        val prior = previous?.takeIf { previousIndex == index - 1 && dropped == 0 && it.intended < intended }
        val priorCost = previousTotal
        previous = range; previousIndex = index; previousTotal = total
        if (window < 0) return
        rows++
        if (total > 32_000_000L) slow++
        val line = StringBuilder(320).append("pf_i=$index pf_w=$window pf_b=$band pf_rel=${offset / 1000}")
        if (band == 1) line.append(" pf_lead=${if (offset >= -100_000_000L) 1 else 0}")
        fun us(v: Long) = if (v < 0) -1L else v / 1000
        line.append(" pf_us=${us(total)} pf_s=${if (total > 32_000_000L) 1 else 0} pf_d=${us(delay)}")
        val status = when {
            range == null -> 1
            range.intended < base || range.drawEnd > closedAt -> 2
            range.drawEnd > firstLost -> 3
            else -> 0
        }
        line.append(" pf_status=$status")
        if (status != 0 || range == null) { invalid++; emit(line.toString()); return }
        val carry = if (prior == null) -1L else (minOf(prior.drawEnd, range.input) -
            maxOf(prior.input, range.intended)).coerceAtLeast(0L)
        line.append(" pf_c=${us(carry)} pf_prev=${if (prior == null) -1 else us(priorCost)}")
        line.append(" pf_input=${us(input)} pf_anim=${us(animation)} pf_layout=${us(layout)} pf_draw=${us(draw)}")
        line.append(" pf_u=${us(range.drawEnd - range.input)} pf_tail=${us(intended + total - range.drawEnd)}")
        line.append(" pf_sync=${us(sync)} pf_issue=${us(issue)} pf_swap=${us(swap)} pf_gpu=${us(gpu)}")
        if (prior != null) line.append(" pf_gap=${us(intended - prior.intended)}")
        var observed = 0
        for (i in 0 until gcCount) if (gcTimes[i] >= intended && gcTimes[i] < intended + total) observed++
        if (observed > 0) line.append(" pf_gc_seen=$observed")
        line.append(" pf_at=${(intended - base) / 1000}")
        if (synced) line.append(" pf_tn=${intended + firstClock.ns - checkNotNull(epoch)}" +
            " pf_in=${range.input - intended} pf_en=${range.drawEnd - intended} pf_ttl=$total")
        scopes.frame(index, intended, range.input, range.drawEnd, ::winnerAt, emit)
        if (range.input > intended) {
            slice(line, 'b', intended, range.input, prior = prior)
            detail(index, 'b', emit, sites, intended, range.input, carry)
        }
        slice(line, 'u', range.input, range.drawEnd, input = input, animation = animation, layout = layout)
        if (range.drawEnd > range.input) detail(index, 'u', emit, sites, range.input, range.drawEnd)
        if (line.length < 3450) emit(line.toString()) else { gaps++; emit("pf_i=$index pf_w=$window pf_status=4") }
    }
    fun summary(emit: (String) -> Unit) {
        calls(emit)
        emit("pr_count=$fullCalls")
        emit("pf_count=$rows pf_slow=$slow pf_invalid=$invalid pf_missing=$gaps")
    }
    companion object {
        private const val BREAKDOWN = 49 // keep text m1..m48 and t1..t48 intact
        private const val OBSERVATION = 143 // outside events and traversal marks
        private const val CAP = 458752
        private const val SHIFT = 20
        private const val OPEN = 1L shl 19
        private const val MASK = OPEN - 1L
        private const val LIMIT = 1L shl 43
        private const val COMPOSE = 25
        private const val TEXT = 26
        private const val DRAW = 31
        private const val NAV = 44
        private const val EXTRA = 60
        private const val EVENT = 96
        private const val GLOBAL_LAYOUT = 140
        private const val PRE_DRAW = 141
        private const val DRAW_START = 142
    }
}

/** Optional Linux accounting for this process's UI thread only. No global trace and no other
 * processes. A blocked/unsupported schedstat leaves the fields absent rather than reporting 0. */
private class DispatchSamples {
    private val stamps = LongArray(16384)
    private val running = LongArray(stamps.size)
    private val queued = LongArray(stamps.size)
    val bytes = stamps.size * 24L
    var size = 0
        private set
    var skipped = 0
        private set
    @Volatile private var done = false
    private val thread = Thread({ collect() }, "replay-ui-accounting").apply { isDaemon = true }
    fun start() = thread.start()
    fun stop() { done = true; LockSupport.unpark(thread) }
    fun join() { thread.join() }
    private fun collect() {
        try {
            val buf = ByteArray(128)
            RandomAccessFile("/proc/self/task/${Process.myPid()}/schedstat", "r").use { file ->
                while (!done && size < stamps.size) {
                    val before = System.nanoTime()
                    file.seek(0)
                    val n = file.read(buf)
                    val end = System.nanoTime()
                    if (n <= 0) return
                    var pos = 0
                    fun number(): Long {
                        while (pos < n && buf[pos].toInt() == 32) pos++
                        val first = pos
                        var result = 0L
                        while (pos < n && buf[pos].toInt() in 48..57) result = result * 10 + (buf[pos++].toInt() - 48)
                        return if (pos == first) -1L else result
                    }
                    val run = number(); val ready = number()
                    if (run <= 0 || ready < 0) return
                    if (end - before <= 1_000_000L) {
                        stamps[size] = (before + end) / 2
                        running[size] = run; queued[size++] = ready
                    } else skipped++
                    LockSupport.parkNanos(5_000_000L)
                }
            }
        } catch (_: java.io.IOException) { return } catch (_: SecurityException) { return }
    }
    fun append(out: StringBuilder, key: Char, from: Long, until: Long) {
        if (size < 2 || until - from < 4_000_000L) return
        var first = stamps.binarySearch(from, 0, size)
        if (first < 0) first = first.inv()
        var last = stamps.binarySearch(until, 0, size)
        if (last < 0) last = last.inv() - 1
        if (last <= first) return
        val span = stamps[last] - stamps[first]
        val run = running[last] - running[first]
        val ready = queued[last] - queued[first]
        if (run < 0 || ready < 0) return
        out.append(' ').append(key).append("span=").append(span / 1000)
        out.append(' ').append(key).append("cpu=").append(run / 1000)
        if (queued[last] > 0L) out.append(' ').append(key).append("rq=").append(ready / 1000)
    }
}
