package app.daiyu.android.diagnostics

import android.os.Debug
import java.util.concurrent.atomic.AtomicBoolean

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

    val listMeasure = Counter()
    val listPlace = Counter()
    val tailCompose = Counter()
    val earlierCompose = Counter()
    val tailMeasure = Counter()
    val earlierMeasure = Counter()
    private val start = System.nanoTime()
    private val cpu = Debug.threadCpuTimeNanos()
    private val baseline = replay?.completedWork()

    // The ordinary motion matrix does not install the expanded text profiler.
    // Export the same brackets around work already done, including long pending
    // layouts, without enabling per-glyph timing or retaining measured objects.
    fun costs() = listMeasure.fields("list") + " " + listPlace.fields("place") + " " +
        tailMeasure.fields("tail") + " " + earlierMeasure.fields("prior") + " " +
        tailCompose.fields("tailCompose") + " " + earlierCompose.fields("priorCompose")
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
