package app.daiyu.android.diagnostics

import android.os.Debug
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray

/** Isolated replay only. Cumulative from publication; diff adjacent marks, never add
 * nested costs. The list includes lazy subcomposition. Item bodies exclude independent
 * descendant restarts. Text counters cover the whole replay, including the retained page. */
internal class SidebarLandingWork(private val replay: ScrollTextTiming?, private val closed: AtomicBoolean) {
    class Progress(val work: SidebarLandingWork, private val report: ChatPresentationObserver) : ChatPresentationObserver {
        override fun invoke(phase: ChatPresentationPhase, snapshot: ChatPresentationSnapshot) = report(phase, snapshot)
    }

    inner class Counter {
        private var calls = 0L
        private var ns = 0L
        private var maxNs = 0L
        private var peakHeight = -1
        fun begin(): Long = if (closed.get()) 0L else System.nanoTime()
        fun end(start: Long, height: Int = -1) {
            if (start == 0L) return
            val elapsed = System.nanoTime() - start
            if (elapsed > maxNs) { maxNs = elapsed; peakHeight = height }
            ns += elapsed
            calls++
        }
        fun peak() = "${maxNs / 1000}:$peakHeight"
        fun sample() = "$calls:${ns / 1000}"
        fun fields(name: String) = "${name}N=$calls ${name}Us=${ns / 1000} ${name}MaxUs=${maxNs / 1000}"
    }

    // Independent primitive counters only. Never retain a row, UI object or trace via Origin.
    // Main writes; the watchdog may sample between two updates, not an atomic snapshot.
    class Detail(private val closed: AtomicBoolean) {
        @Volatile private var rowCalls = 0
        @Volatile private var rowMounts = 0
        @Volatile private var rowTurns = 0
        @Volatile private var rowMax = 0
        @Volatile private var bodyCalls = 0
        @Volatile private var first = 0
        @Volatile private var changed = 0
        @Volatile private var same = 0
        fun row(turns: Int) {
            if (closed.get()) return
            rowCalls++
            rowTurns += turns
            if (turns > rowMax) rowMax = turns
        }
        fun mounted() { if (!closed.get()) rowMounts++ }
        fun body() { if (!closed.get()) bodyCalls++ }
        fun collecting() = !closed.get()
        fun measure(input: ScrollTextTiming.InputChange) {
            if (closed.get()) return
            when (input) {
                ScrollTextTiming.InputChange.FIRST_LAYOUT -> first++
                ScrollTextTiming.InputChange.CHANGED_TEXT -> changed++
                ScrollTextTiming.InputChange.SAME_TEXT -> same++
            }
        }

        // Decisions count compositions of short groups (<128 body rows), not unique tables.
        // Mounts count admitted row instances. Window measurements include repeated passes.
        enum class Short(val field: String) {
            TABLE("stN"), ROWS("stRows"), CELLS("stCells"), TAIL("stTail"), GUARDED("stGuard"),
            CAN("stCan"), FULL("stFull"), WINDOW("stWin"),
            NO_VIEW("stNoView"), NO_FORCE("stNoForce"), NO_INK("stNoInk"), GROUP("stGroup"),
            HIDDEN("stHidden"), WIDTH_HEADER("stWidthHeader"), TINY("stTiny"), WIDTH("stWidth"),
            NOT_PLAIN("stNotPlain"), PARTIAL("stPartial"), PAST("stPast"), END_PLAY("stEndPlay"),
            END_GUARD("stEndGuard"), END_LIVE("stEndLive"), END_INK("stEndInk"),
            PREFIX("stPrefix"), LOOKAHEAD("stLook"), BOUNDS("stBounds"), MISMATCH("stMismatch"),
            SELECTION("stSelect"), PAUSED("stPause"), STOPPED("stStop"),
            MOUNT("stMount"), MEASURED("stMeasured"), ABOVE("stAbove"), NEAR("stNear"),
            GUARD_BELOW("stGuardBelow"), GUARD_ABOVE("stGuardAbove"), STATIC_SLOT("stSlot"),
            SPENT_PREFIX("stSpent"), DEFERRED("stDeferred"),
            BELOW("stBelow"), UNKNOWN("stUnknown"), EDGES("stEdgeN"), SHAPES("stEdgeCells")
        }
        private val counts = AtomicIntegerArray(Short.entries.size)
        fun short(event: Short, units: Int = 1) {
            if (!closed.get()) counts.addAndGet(event.ordinal, units)
        }
        @Volatile private var edgeNs = 0L
        @Volatile private var edgeMaxNs = 0L
        fun edges(shapes: Int, elapsed: Long) {
            if (closed.get()) return
            short(Short.EDGES)
            short(Short.SHAPES, shapes)
            edgeNs += elapsed
            edgeMaxNs = maxOf(edgeMaxNs, elapsed)
        }
        @Volatile private var nativeCalls = 0
        @Volatile private var nativeNs = 0L
        @Volatile private var nativeMaxNs = 0L
        @Volatile private var tailCalls = 0
        @Volatile private var tailNs = 0L
        @Volatile private var guardCalls = 0
        @Volatile private var guardNs = 0L
        // Completed native text measurements only. Tail and clearance are overlapping subsets.
        fun nativeText(elapsed: Long, tail: Boolean, guarded: Boolean) {
            if (closed.get()) return
            nativeCalls++
            nativeNs += elapsed
            nativeMaxNs = maxOf(nativeMaxNs, elapsed)
            if (tail) { tailCalls++; tailNs += elapsed }
            if (guarded) { guardCalls++; guardNs += elapsed }
        }
        fun fields() = "indexCalls=$rowCalls indexMounts=$rowMounts indexTurns=$rowTurns indexMax=$rowMax " +
            "mdBody=$bodyCalls mdFirst=$first mdChanged=$changed mdSame=$same " +
            "mdNativeN=$nativeCalls mdNativeUs=${nativeNs / 1000} mdNativeMaxUs=${nativeMaxNs / 1000} " +
            "mdTailN=$tailCalls mdTailUs=${tailNs / 1000} mdGuardN=$guardCalls mdGuardUs=${guardNs / 1000} " +
            "stEdgeUs=${edgeNs / 1000} stEdgeMaxUs=${edgeMaxNs / 1000} " +
            Short.entries.joinToString(" ") { "${it.field}=${counts.get(it.ordinal)}" }
    }
    val detail = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic") Detail(closed) else null
    val listMeasure = Counter()
    val listPlace = Counter()
    val tailCompose = Counter()
    val earlierCompose = Counter()
    val tailMeasure = Counter()
    val earlierMeasure = Counter()
    // Only the main thread advances placement. The watchdog reads independent
    // volatile counters, never Compose state or the main-thread timing accumulators.
    enum class Position { IDLE, START, SEEK, FRAME, EMPTY, RETRY, OVERFLOW, PROJECTION, ALIGNED, ABORT }
    @Volatile private var position = Position.IDLE
    @Volatile private var starts = 0
    @Volatile private var retries = 0
    @Volatile private var overflows = 0
    @Volatile private var empty = 0
    @Volatile private var projections = 0
    @Volatile private var aborts = 0
    private val frames = Counter()
    private val seeks = Counter()
    private val corrections = Counter()
    private var current: Counter? = null
    private var since = 0L
    fun position(next: Position) {
        if (closed.get()) return
        current?.end(since)
        when (next) {
            Position.START -> starts++
            Position.EMPTY -> empty++
            Position.RETRY -> retries++
            Position.OVERFLOW -> overflows++
            Position.PROJECTION -> projections++
            Position.ABORT -> aborts++
            else -> Unit
        }
        current = when (next) {
            Position.START, Position.FRAME -> frames
            Position.SEEK, Position.RETRY -> seeks
            Position.OVERFLOW -> corrections
            else -> null
        }
        since = current?.begin() ?: 0L
        position = next
    }
    @Volatile var pageReady = false
    fun sampleStage() = when {
        position != Position.ALIGNED -> 0
        !pageReady -> 1
        else -> 2
    }
    fun placement() = "position=$position posStarts=$starts posRetries=$retries posOverflows=$overflows " +
        "posEmpty=$empty posProjections=$projections posAborts=$aborts" +
        (detail?.let { " " + it.fields() } ?: "")
    private fun mainTiming(): String {
        val now = Debug.threadCpuTimeNanos()
        val cpuUs = if (cpu > 0 && now >= cpu) (now - cpu) / 1000 else -1L
        return "mainCpuUs=$cpuUs publishWallUs=${(System.nanoTime() - start) / 1000}"
    }
    private val start = System.nanoTime()
    private val cpu = Debug.threadCpuTimeNanos()
    private val baseline = replay?.completedWork()

    // The ordinary motion matrix does not install the expanded text profiler.
    // Export the same brackets around work already done, including long pending
    // layouts, without enabling per-glyph timing or retaining measured objects.
    fun costs() = listMeasure.fields("list") + " " + listPlace.fields("place") + " " +
        tailMeasure.fields("tail") + " " + earlierMeasure.fields("prior") + " " +
        tailCompose.fields("tailCompose") + " " + earlierCompose.fields("priorCompose") + " " +
        frames.fields("posFrame") + " " + seeks.fields("posSeek") + " " + corrections.fields("posCorrect") +
        " " + placement() + " " + mainTiming()
    private val marks = mutableListOf<String>()

    fun mark(stage: String, missing: Int = -1) {
        if (replay == null || baseline == null) return
        if ((marks.size >= 10 && stage != "draw") || ScrollTextTiming.replay !== replay) return
        val wallUs = (System.nanoTime() - start) / 1000
        val now = Debug.threadCpuTimeNanos()
        val cpuUs = if (cpu > 0 && now >= cpu) (now - cpu) / 1000 else -1L
        val text = replay.completedWork()
        fun cost(part: ScrollTextTiming.Part): Long {
            val i = part.ordinal * 2 + 1
            return (text[i] - baseline[i]) / 1000
        }
        marks += "$stage,$missing,$wallUs,$cpuUs,${listMeasure.sample()},${tailCompose.sample()}," +
            "${earlierCompose.sample()},${tailMeasure.sample()},${earlierMeasure.sample()}," +
            "${cost(ScrollTextTiming.Part.MEASURE)},${cost(ScrollTextTiming.Part.WORD_WRAP)}"
    }

    fun describe() = "fromPublishUs=stage,missing,wall,cpu,listM,tailC,earlierC,tailM,earlierM,replayTextM,replayWrap " +
        "listPlace=${listPlace.sample()} peakUsHeight=${listMeasure.peak()},${listPlace.peak()}," +
        "${tailMeasure.peak()},${earlierMeasure.peak()} samples=${marks.joinToString(";")}"
}
