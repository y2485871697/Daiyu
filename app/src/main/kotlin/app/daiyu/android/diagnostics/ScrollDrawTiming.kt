package app.daiyu.android.diagnostics

/** Separate from the layout ring so a long draw cannot evict the corresponding measurements.
 * Completed slices are ordered by end, not start. Nested costs are inclusive, never additive.
 * No content, identifiers, coordinates or references to composables. */
internal class ScrollDrawTiming {
    enum class Kind { COMPLETE_INK, PARTIAL_INK, WORKFLOW_INK, GEOMETRY, CARD_INSIDE, CARD_OUTSIDE,
        PLAIN_COMPOSE, RECONNECT_COMPOSE, RECONNECT_MEASURE, RECONNECT_PLACE, WORKFLOW_COMPOSE,
        INDEXED_TURNS, CARD_HEADER }
    class Sample(val draws: LongArray?, val cards: LongArray?, val rows: LongArray?, val uiRows: LongArray?,
        val uiComposition: LongArray?)
    private val starts = LongArray(1024)
    private val ends = LongArray(starts.size)
    private val kinds = IntArray(starts.size)
    private var next = 0
    private var size = 0
    private var evictedEnd = Long.MIN_VALUE
    private val work = LongArray(Kind.entries.size * 2)
    fun completedWork(): LongArray = synchronized(work) { work.copyOf() }
    private fun completed(kind: Kind, ns: Long) = synchronized(work) {
        work[kind.ordinal * 2]++
        work[kind.ordinal * 2 + 1] += ns
    }

    @Synchronized fun add(kind: Kind, start: Long, end: Long) {
        val owner = ScrollTextTiming.replay
        owner?.draws?.completed(kind, end - start)
        owner?.frameWorkTap?.draw(kind, start, end)
        if (size == starts.size) evictedEnd = ends[next] else size++
        starts[next] = start
        ends[next] = end
        kinds[next] = kind.ordinal
        next = (next + 1) % starts.size
    }

    // Per-kind [overlapping calls, wall ns clipped to the frame], then a lost-prefix bit.
    // One walk of the existing ring. Keep the older draw and card schemas independent.
    @Synchronized fun sample(from: Long, until: Long, input: Long = from, drawEnd: Long = from): Sample {
        val split = input >= from && drawEnd > input && drawEnd <= until
        val cards = Kind.CARD_INSIDE.ordinal
        val rows = Kind.PLAIN_COMPOSE.ordinal
        val partial = evictedEnd > from
        fun group(width: Int) = LongArray(width * 2 + 1).also { if (partial) it[it.lastIndex] = 1L }
        var ink = if (partial) group(cards) else null
        var surfaces = if (partial) group(rows - cards) else null
        // Retain the full window for compatibility. A backlogged frame can include
        // the previous dispatch and a subsequent one; clip UI work independently.
        val composition = Kind.INDEXED_TURNS.ordinal
        var uiRows = if (partial && split) group(composition - rows) else null
        var phases = if (partial) group(composition - rows) else null
        // Keep the existing phase layout (including its lost bit) unchanged.
        // Subcomposition slices are inclusive and restricted to the UI interval.
        var uiComposition = if (partial && split) group(Kind.entries.size - composition) else null
        for (i in 0 until size) {
            val index = (next - 1 - i + starts.size) % starts.size
            if (ends[index] <= from) break
            val elapsed = minOf(until, ends[index]) - maxOf(from, starts[index])
            if (elapsed <= 0) continue
            val kind = kinds[index]
            if (kind >= composition) {
                if (!split) continue
                val overlap = minOf(drawEnd, ends[index]) - maxOf(input, starts[index])
                if (overlap <= 0) continue
                val ui = uiComposition ?: group(Kind.entries.size - composition).also { uiComposition = it }
                val at = (kind - composition) * 2
                ui[at]++
                ui[at + 1] += overlap
                continue
            }
            val start = when {
                kind >= rows -> rows
                kind >= cards -> cards
                else -> 0
            }
            val row = when (start) {
                rows -> phases ?: group(composition - rows).also { phases = it }
                cards -> surfaces ?: group(rows - cards).also { surfaces = it }
                else -> ink ?: group(cards).also { ink = it }
            }
            val at = (kind - start) * 2
            row[at]++
            row[at + 1] += elapsed
            if (split && kind >= rows) {
                val ui = uiRows ?: group(composition - rows).also { uiRows = it }
                val overlap = minOf(drawEnd, ends[index]) - maxOf(input, starts[index])
                if (overlap > 0) {
                    ui[at]++
                    ui[at + 1] += overlap
                }
            }
        }
        return Sample(ink, surfaces, phases, uiRows, uiComposition)
    }

    companion object {
        fun cardKind(top: Float, height: Float, viewport: Int): Kind? = when {
            !top.isFinite() || !height.isFinite() || height <= 0f || viewport <= 0 -> null
            top >= viewport || top + height <= 0f -> Kind.CARD_OUTSIDE
            else -> Kind.CARD_INSIDE
        }

        inline fun timed(kind: Kind, work: () -> Unit) {
            val recorder = ScrollTextTiming.active?.draws
            if (recorder == null) { work(); return }
            val start = System.nanoTime()
            try { work() } finally { recorder.add(kind, start, System.nanoTime()) }
        }
    }
}
