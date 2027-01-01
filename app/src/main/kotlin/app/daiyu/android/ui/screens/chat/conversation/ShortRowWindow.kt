package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ScrollTextTiming

// A fixed band keeps the same subcomposition across vertical moves, selection
// expansion and prefix retraction. Its id must not alias the ordinary row ids.
internal const val ROW_BAND = 4
private data class NativeBandKey(val number: Int)
private data class NativeRowKey(val index: Int)

// Slot identity, not its contents, determines whether native children survive.
// The factory gets only the specific seat and frozen band it is rendering.
internal interface ShortRowSlots<S : Any> {
    fun allocate(count: Int): Array<S?>
    fun row(index: Int, mask: Int, seat: ShortRowSeat?): S
    fun band(start: Int, slots: Array<out S?>): S
}

/** Single writer for a mounted short grid. Each pass picks admissions first,
 * optionally parks disjoint previous slots, then seals the native child order.
 * Only admissions are visited for placement. No scroll, draw or playback authority. */
internal class ShortRowWindow<S : Any>(
    private val count: Int, private val seats: Array<ShortRowSeat>?,
    private val widen: Boolean, val separateRows: Boolean, private val content: ShortRowSlots<S>,
) {
    private val rowKeys = if (separateRows) Array(count) { NativeRowKey(it) } else null
    private val keys = Array((count + ROW_BAND - 1) / ROW_BAND) { NativeBandKey(it) }
    fun rowKey(index: Int): Any = checkNotNull(rowKeys)[index]
    fun bandKey(index: Int): Any = keys[index]

    private val slots = content.allocate(count)
    private val masks = IntArray(count) { -1 }
    // slots[] also contains wrappers after disposal. It is NOT the mounted set.
    val hadWindow get() = previous != null
    private fun current(index: Int) = previous?.get(index)
    private fun row(index: Int, mask: Int): S {
        val existing = slots[index]
        val probe = ReplayFrameProbe.sink
        if (existing != null && masks[index] == mask) {
            if (probe != null) {
                if (current(index) == null) incomingKinds = incomingKinds or 2
                probe.event(ReplayFrameProbe.Event.SLOT_REUSED)
            }
            return existing
        }
        if (probe != null) {
            incomingKinds = incomingKinds or if (existing == null) 1 else 4
            probe.event(if (existing == null) ReplayFrameProbe.Event.SLOT_NEW else ReplayFrameProbe.Event.SLOT_MASK)
            if (existing != null) ReplayFrameProbe.point(if (mask == -1) ReplayFrameProbe.Work.COLUMNS_GROWN
                else ReplayFrameProbe.Work.COLUMNS_SHIFTED)
        }
        val render = content.row(index, mask, seats?.get(index))
        masks[index] = mask
        slots[index] = render
        return render
    }

    // Only multi-band content sees private four-slot copies. Its two comparison
    // buffers can rotate even across empty windows; neither escapes to a child.
    private var scratch: Array<S?>? = null
    private var retired: Array<S?>? = null // Cleared prior only while previous == null.
    private val positions = IntArray(count)
    private val active = IntArray(count)
    private var picked = 0
    var admittedCount = 0
        private set
    var fullCount = 0
        private set
    val hasAdmissions get() = admittedCount != 0
    private var sameSlots = false
    private var previous: Array<S?>? = null
    var windowSize = 0
        private set
    var firstRow = 0
        private set
    var lastRow = 0
        private set

    // Only a lambda whose entire set of slots survived by reference may be
    // reused. Removing a whole band doesn't recompose a neighbour.
    private var bands: Array<S?>? = null
    private val full = BooleanArray(count)

    // A return or selection can require a wider set than the horizontal clip.
    // Do not immediately tear down those real anchors if the same row continues
    // to be placed. Only widen; never omit a column requested by this pass.
    // full is updated on each pick (false for a parked row). Entries outside
    // the previous window are scratch, never evidence of continuous placement.
    fun cover(index: Int, requested: Int) =
        if (widen && full[index] && current(index) != null) -1 else requested

    // Diagnostic labels only. Do not keep old lambdas, coordinates or composition handles.
    private var bandLabels: Array<ReplayFrameProbe.Work?>? = null
    fun finishBand(index: Int, started: Long) {
        if (started == 0L) return
        val label = if (incomingKinds == -1) ReplayFrameProbe.Work.BAND_KEPT
            else bandLabels?.get(index) ?: ReplayFrameProbe.Work.BAND_UNSEEN
        ReplayFrameProbe.finishSample(label, started)
    }

    private var incomingKinds = 0
    val windowWork get() = when (incomingKinds) {
        -1 -> ReplayFrameProbe.Work.WINDOW_SAME
        0 -> ReplayFrameProbe.Work.WINDOW_TRIM
        1 -> ReplayFrameProbe.Work.WINDOW_FRESH
        2 -> ReplayFrameProbe.Work.WINDOW_REENTER
        4 -> ReplayFrameProbe.Work.WINDOW_REBIND
        else -> ReplayFrameProbe.Work.WINDOW_MIXED
    }

    private var renewing = false

    fun begin() {
        // A real pass (including eager and lookahead) owns its own seat transitions.
        renewing = false
        incomingKinds = 0
        picked = 0
        admittedCount = 0
        fullCount = 0
        sameSlots = previous != null
    }

    private fun pick(index: Int, render: S, wide: Boolean) {
        if (sameSlots && current(index) !== render) sameSlots = false
        active[picked++] = index
        full[index] = wide
    }

    // Re-arm the mounted owner before selecting its content, even on eager
    // selection / lookahead. Neither path may inherit a previous placement.
    internal inline fun admit(index: Int, mask: Int, onReturn: (Int) -> Unit = {}) {
        val gap = seats?.get(index)?.returning() ?: 0
        if (gap > 0) onReturn(gap)
        select(index, mask)
    }

    private fun select(index: Int, mask: Int) {
        pick(index, row(index, mask), mask == -1)
        admittedCount++
        if (mask == -1) fullCount++
    }

    // Preserve the short-circuit order: a remote or empty window does not
    // subscribe to playback, selection, the live fence or either ink frontier.
    internal inline fun keepOmitted(prefixEnd: Int, suffixStart: Int, edges: IntArray, top: Float,
        height: Int, margin: Int, clock: ScrollTextTiming.RowClock? = null, allowed: () -> Boolean,
    ) {
        val seats = this.seats ?: return
        if (!hadWindow || !top.isFinite()) return
        val prefix = minOf(prefixEnd, lastRow + 1)
        val suffix = maxOf(suffixStart, firstRow)
        if (prefix <= firstRow && suffix > lastRow) return
        val reach = height.toFloat() + margin
        if (top >= height + reach || top + edges.last() <= -reach) return
        if (!allowed()) return
        timedKeep(clock) {
            retain(seats, prefix, suffix, top, edges, height, reach)
            picked - admittedCount
        }
    }

    private inline fun timedKeep(clock: ScrollTextTiming.RowClock?, keep: () -> Int) {
        val start = if (clock != null) System.nanoTime() else 0L
        val kept = keep()
        if (clock != null) {
            val until = System.nanoTime()
            clock.kept(kept, until - start)
            ReplayFrameProbe.sink?.region(ReplayFrameProbe.Area.TABLE_KEEP, start, until)
        }
    }

    private fun expiringBand(seats: Array<ShortRowSeat>, band: Int): Boolean {
        val start = band * ROW_BAND
        for (i in start until minOf(start + ROW_BAND, count)) if (seats[i].expires) return true
        return false
    }

    // The host has proved the same two physical cuts and the live detached grant.
    // Admissions precede parked picks in active[], even for a reused band. Only
    // mounted slots can be retained: if *every* omitted pick survives, there can
    // be neither a new claim nor a removal. Do not age anything on a failed proof.
    fun prepareHeldTranslation(first: Int, end: Int, edges: IntArray, top: Float, height: Int, margin: Int): Boolean {
        renewing = false
        val seats = this.seats ?: return false
        if (picked != windowSize || picked <= admittedCount || admittedCount != end - first ||
            !top.isFinite() || height <= 0) return false
        for (p in 0 until admittedCount) {
            val i = active[p]
            if (i != first + p || !seats[i].stillPlaced) return false
        }
        val reach = height.toFloat() + margin
        if (top >= height + reach || top + edges.last() <= -reach) return false
        for (p in admittedCount until picked) {
            val i = active[p]
            if (!seats[i].held || seats[i].expires || !separateRows && expiringBand(seats, i / ROW_BAND)) return false
            if (i < first) {
                if (top + edges[i + 1] <= -reach) return false
            } else if (i < end || top + edges[i] >= height + reach) return false
        }
        renewing = true
        return true
    }

    fun cancelHeldTranslation() { renewing = false }

    // Same synchronous placement, after child.place. An independent child
    // invalidation consumes the turn via begin() instead, never a second skip.
    fun finishHeldTranslation(clock: ScrollTextTiming.RowClock? = null) {
        if (!renewing) return
        renewing = false
        val seats = checkNotNull(this.seats)
        // A dispose/rebind during descent must not partially renew the other side.
        for (p in 0 until admittedCount) if (!seats[active[p]].stillPlaced) return
        for (p in admittedCount until picked) if (!seats[active[p]].held) return
        timedKeep(clock) {
            for (p in admittedCount until picked) {
                // Already held: no new claim or user callback during this loop.
                if (seats[active[p]].keep()) ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.SLOT_KEPT)
            }
            picked - admittedCount
        }
    }

    private fun retain(seats: Array<ShortRowSeat>, prefix: Int, suffix: Int, top: Float,
        edges: IntArray, height: Int, reach: Float,
    ) {
        // Active seats have returned. Freeze expiry before aging either side:
        // prefix and suffix can share a band, even the final (sign-bit) band.
        var checkedBands = 0
        var expiringBands = 0
        fun keep(i: Int) {
            val existing = current(i) ?: return
            val band = i / ROW_BAND
            val bit = 1 shl band
            if (rowKeys == null && checkedBands and bit == 0) {
                checkedBands = checkedBands or bit
                if (expiringBand(seats, band)) expiringBands = expiringBands or bit
            }
            if (expiringBands and bit != 0 && seats[i].held) return
            if (seats[i].keep()) {
                ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.SLOT_KEPT)
                pick(i, existing, false)
            }
        }
        for (i in prefix - 1 downTo firstRow) {
            if (top + edges[i + 1] <= -reach) break
            keep(i)
        }
        for (i in suffix..lastRow) {
            if (top + edges[i] >= height + reach) break
            keep(i)
        }
    }

    fun position(index: Int) = positions[index]

    // Only mark the seat after a successful, real native placement. Eager
    // measurement and parked slots do not pass through this callback.
    internal inline fun placeAdmitted(place: (Int) -> Unit) {
        repeat(admittedCount) {
            val index = active[it]
            place(index)
            seats?.get(index)?.placed()
        }
    }

    fun contiguousFrom(first: Int) = windowSize == admittedCount &&
        (admittedCount == 0 || firstRow == first && lastRow == first + admittedCount - 1)

    // Only the immutable content crosses passes. Flatten native children in
    // ascending row order in the current subcompose pass (including held rows).
    // Expose the frozen array read-only, never the mutable working set or a
    // view that can change underneath a consumer during subcomposition.
    fun window(): Array<out S?>? {
        val prior = previous
        // A completely absent grid normally stays absent for many placements.
        // Forget the prior window once, then avoid touching any per-row arrays.
        if (picked == 0) {
            if (prior != null) {
                if (rowKeys == null && keys.size > 1) {
                    prior.fill(null, firstRow, lastRow + 1)
                    retired = prior
                }
                windowSize = 0
                previous = null
                bands = null
            }
            return null
        }
        // Each index is picked at most once. Equal cardinality plus the exact
        // reference at every picked index also rules out any missing old slot.
        // A parked/active transition alone doesn't change child positions.
        val same = sameSlots && picked == windowSize
        ReplayFrameProbe.sink?.event(if (same)
            ReplayFrameProbe.Event.WINDOW_REUSED else ReplayFrameProbe.Event.WINDOW_CHANGED)
        if (same) {
            incomingKinds = -1
            return checkNotNull(bands)
        }
        val frozen = retired ?: scratch ?: content.allocate(count)
        if (retired != null) retired = null else scratch = null
        val oldFirst = firstRow
        val oldLast = lastRow
        firstRow = count
        lastRow = -1
        repeat(picked) {
            val index = active[it]
            // Admissions are picked before parked rows. The latter must always
            // come from the mounted window, never an uncommitted mask wrapper.
            frozen[index] = if (it < admittedCount) slots[index] else checkNotNull(prior)[index]
            firstRow = minOf(firstRow, index)
            lastRow = maxOf(lastRow, index)
        }
        if (rowKeys != null) {
            // Keep logical selection order across gaps and parked seats without
            // replacing sibling lambdas when a single row changes.
            var n = 0
            for (i in firstRow..lastRow) if (frozen[i] != null) positions[i] = n++
            windowSize = n
            previous = frozen
            bands = frozen
            return frozen
        }
        val nextBands = content.allocate(keys.size)
        val labels = if (ReplayFrameProbe.sink == null) null else bandLabels
            ?: arrayOfNulls<ReplayFrameProbe.Work>(keys.size).also { bandLabels = it }
        var n = 0
        for (band in firstRow / ROW_BAND..lastRow / ROW_BAND) {
            val start = band * ROW_BAND
            val stop = minOf(start + ROW_BAND, frozen.size)
            val before = n
            var unchanged = prior != null && keys.size > 1
            for (i in start until stop) {
                val next = frozen[i]
                if (next != null) positions[i] = n++
                if (!unchanged) continue
                if (prior?.get(i) !== frozen[i]) unchanged = false
            }
            val occupied = n != before
            if (!occupied) continue
            if (labels != null) labels[band] = ReplayFrameProbe.band(unchanged, bands?.get(band) != null)
            // Capture this band only, not a chain of retired windows.
            nextBands[band] = if (unchanged) checkNotNull(bands)[band]
                else if (keys.size == 1) content.band(start, frozen)
                else content.band(start, frozen.copyOfRange(start, stop))
        }
        // Single-band content may retain the whole vector. Separate rows return
        // it directly above. Neither vector may ever be cleared or recycled.
        if (keys.size > 1 && prior != null) {
            prior.fill(null, oldFirst, oldLast + 1)
            scratch = prior
        }
        windowSize = n
        bands = nextBands
        previous = frozen
        return nextBands
    }
}
