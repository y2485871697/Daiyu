package app.daiyu.android.diagnostics

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Process-wide, one instance per enabled diagnostic epoch. No task references or new events.
 * Counts are observations, not lock ownership, successful commits or physical disk writes.
 */
internal class CheckpointPressure {
    // Only a performance replay installs this receiver. Production never retains
    // a graph, weak reference, observation history or observer for these samples.
    internal interface VisitProbe {
        enum class Kind { HISTORY, RECENT, DISPLAY, INDEX, HEADER, MARKDOWN, MEDIA, FRAME, BITMAP, MAPPED, REBOUND, EARLY_TAIL, INDEX_TAIL }
        enum class Work { ARCHIVE, THUMB_WAIT, THUMB_LOAD, ARCHIVE_WAIT, RECENT_READ, GALLERY, CHECKPOINT, GALLERY_REUSE,
            COVER_DISK, COVER_SAVE, IMAGE_AUTH, IMAGE_BYTES, IMAGE_DECODE, VIDEO_OPEN, VIDEO_DECODE,
            FRAME_GENERAL, FRAME_QUESTION, FRAME_SNAPSHOT, FRAME_PARSE, FRAME_DECODE, DISPLAY_WAL, DISPLAY_TX, GALLERY_COLD,
            INDEX_SCAN, OUTPUT_TIME, GALLERY_EMPTY, INITIAL_WINDOW, DISPLAY_WINDOW, BACKGROUND_TAIL, CHAT_DETAILS,
            ARCHIVE_ROWS, ARCHIVE_MARKDOWN, ARCHIVE_LAYOUT, ARCHIVE_MEDIA }
        fun <T> during(kind: Work, block: () -> T): T {
            work(kind, 1)
            return try { block() } finally { work(kind, -1) }
        }
        fun work(kind: Work, delta: Int) {}
        fun prepared(kind: Kind, value: Any, count: Long)
        fun field(category: Int, length: Long)
        // Only completed, named buffers; the object and its contents never escape.
        fun buffer(site: HeapSite, bytes: Int) {}
        // Sum the logical inputs to actual full-card builds, not heap bytes.
        fun cardInput(chars: Long) {}
        // Raw statements bypass CursorFactory. Observe a successful partial read only;
        // the statement, its bytes, and the selected row never enter this callback.
        fun firstSlab(category: Int, count: Int, total: Int) {}
        // Distinct shape requests per edge pass vs completed native height probes.
        // No row, cell, geometry or display text enters either observation.
        fun shortEdgePass(shapes: Int) {}
        fun shortHeightMeasured() {}
        fun sealedTableSuffix(rows: Int) {}
        fun spentTableRow(cells: Int) {}
        fun visibleToolTurn(preparationNs: Long, totalNs: Long) {}
    }
    @Volatile internal var visitProbe: VisitProbe? = null

    // Opt-in cloud aggregate only; never attach row IDs, payloads or callers.
    internal class HistoryWindow {
        val receiptHits = AtomicLong()
        val runningHits = AtomicLong()
        val cold = AtomicLong()
        val requested = AtomicLong()
        val allocated = AtomicLong()
        val restored = AtomicLong()
        val streamed = AtomicLong()
        val captured = AtomicLong()
        val evicted = AtomicLong()
        val larger = AtomicLong()
        val single = AtomicLong()
        fun snapshot() = longArrayOf(receiptHits.get(), runningHits.get(), cold.get(), requested.get(),
            allocated.get(), restored.get())
    }
    @Volatile internal var historyWindow: HistoryWindow? = null

    // Installed only during the isolated send replay. No messages, IDs or callbacks retained.
    internal class SendWindow {
        enum class Step { START, READ, FREEZE, REVISION, EFFECTIVE, MEDIA, REFERENCES, IMAGES,
            TOOLS, ADMIT, VERIFY_REVISION, VERIFY_ROWS, INSERT, COMMITTED, INSTALL }
        @Volatile private var step = Step.START
        // First entrance relative to this admission. A timeout is a censored
        // measurement, not an accepted/rejected result. No wall clock or owner.
        private val began = System.nanoTime()
        private val firstAt = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        fun elapsedUs() = (System.nanoTime() - began).coerceAtLeast(0L) / 1000L
        fun lastStep() = step.ordinal
        fun enteredUs(phase: Step) = firstAt.get(phase.ordinal)
        // Window-wide work, not a retained-size estimate or ownership claim.
        // Split protocol rebuilding from restoring the packed source text.
        private val paged = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        fun revisionPages(units: Int) { paged.addAndGet(step.ordinal, units.toLong()) }
        fun pagedUnits(phase: Step) = paged.get(phase.ordinal)
        private val compared = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        fun compared(units: Int) { compared.addAndGet(step.ordinal, units.toLong()) }
        fun comparedUnits(phase: Step) = compared.get(phase.ordinal)
        private val restored = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        private val rebuilt = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        fun restoration(units: Int, wire: Boolean) {
            (if (wire) rebuilt else restored).addAndGet(step.ordinal, units.toLong())
        }
        fun restoredUnits(phase: Step) = restored.get(phase.ordinal)
        fun rebuiltUnits(phase: Step) = rebuilt.get(phase.ordinal)
        @Volatile var callbackUs = 0L
        // Independent, nested samples. INSTALL remains inclusive. Only the worker
        // starting this send can advance the first-slice detail; no ID is logged.
        enum class Startup { QUEUED, SLICE, FIRST_WAIT, FIRST_ENCODE, FIRST_SQL, FIRST_TAIL, FIRST_DONE, MODEL, NEXT }
        private val detail = java.util.concurrent.atomic.AtomicLongArray(Startup.entries.size)
        private val since = java.util.concurrent.atomic.AtomicLongArray(Startup.entries.size)
        private val worker = ThreadLocal<Boolean>()
        @Volatile private var current = -1
        fun start(next: Startup) {
            if (next != Startup.QUEUED && worker.get() != true) return
            if (step != Step.INSTALL || next.ordinal <= current) return
            observe()
            since.set(next.ordinal, System.nanoTime())
            current = next.ordinal
            observe()
        }
        fun <T> firstSlice(work: () -> T): T {
            worker.set(true)
            try {
                start(Startup.SLICE)
                return work()
            } finally { worker.remove() }
        }
        fun startupReport() = JSONObject().apply {
            for (s in Startup.entries) put(s.name, org.json.JSONArray().put(since.get(s.ordinal)).put(detail.get(s.ordinal)))
        }
        private val peaks = java.util.concurrent.atomic.AtomicLongArray(Step.entries.size)
        // A process-wide heap sample overlapping a phase is not causal attribution.
        // Never retain a thread, request, or history reference for attribution.
        fun enter(next: Step) {
            observe()
            firstAt.compareAndSet(next.ordinal, 0L, elapsedUs().coerceAtLeast(1L))
            step = next
            observe()
        }
        fun observe() {
            val slot = step.ordinal
            val sub = current
            val rt = Runtime.getRuntime()
            val used = rt.totalMemory() - rt.freeMemory()
            if (sub >= 0 && slot == Step.INSTALL.ordinal) while (true) {
                val previous = detail.get(sub)
                if (previous >= used || detail.compareAndSet(sub, previous, used)) break
            }
            while (true) {
                val last = peaks.get(slot)
                if (used <= last || peaks.compareAndSet(slot, last, used)) return
            }
        }
        fun phasePeaks() = JSONObject().apply {
            Step.entries.forEach { phase -> put(phase.name, peaks.get(phase.ordinal)) }
        }
        // Keep the existing large-row counter comparable with earlier runs.
        // Count all matched rows separately on each side of the write.
        val beforeWriteRows = AtomicInteger()
        // Counts of scoped SQLite copies, not live heap, bytes compared or hits.
        val rawAttempts = AtomicInteger()
        val rawCopies = AtomicInteger()
        val rawBytes = AtomicLong()
        val rawOpenNs = AtomicLong()
        val rawConsumeNs = AtomicLong()
        val alternateRows = AtomicInteger()
        val alternateNs = AtomicLong()
        val afterWriteRows = AtomicInteger()
        fun rowMatched() {
            when (step) {
                Step.VERIFY_ROWS -> beforeWriteRows.incrementAndGet()
                Step.INSERT -> afterWriteRows.incrementAndGet()
                else -> Unit
            }
        }
        val verifiedRows = AtomicInteger()
        val reads = AtomicInteger()
        val rows = AtomicInteger()
        val samples = AtomicInteger()
        val peak = AtomicLong()
        fun sample() {
            val rt = Runtime.getRuntime()
            val used = rt.totalMemory() - rt.freeMemory()
            samples.incrementAndGet()
            while (true) {
                val last = peak.get()
                if (used <= last || peak.compareAndSet(last, used)) return
            }
        }
    }
    @Volatile internal var sendWindow: SendWindow? = null
    // Isolated replay only. A synchronous event may straddle either window edge.
    // Track just numeric durations on its delivering thread, never thread/owner IDs.
    internal class EventClock {
        // Isolated replay only. Called on actual return from the runner, never on enqueue.
        var delivered: (() -> Unit)? = null
        private var enteredAt = 0L
        private var acquiredAt = 0L
        private var waitNs = 0L
        private var heldNs = 0L
        private var count = 0L
        // Only an explicitly installed, one-call replay clock can read these
        // boundaries. Keep the existing aggregate snapshot for multi-call users.
        // Only the single-call diagnostic opts into the ticket timeline. A
        // grant is stamped by the releasing thread immediately before wakeup.
        // No callback into the caller or acquisition of its clock monitor.
        internal class TicketTimes {
            var queued = 0L
            var granted = 0L
            // Existing timer starts, not sums of rounded microsecond counters.
            // Only the single-call fixture allocates a ticket. Keep the nested
            // SQL / spelling proof separate from its enclosing verification.
            var enterSql = 0L
            var prior = 0L
            var row = 0L
            var payload = 0L
            var second = 0L
            var columns = 0L
            var update = 0L
            var verify = 0L
            var pairs = 0L
            var pairStart = 0L
            var sqlEnd = 0L
            var bodyEnd = 0L
            var historyEnd = 0L
            // Only for the opt-in tail trace. Never retain text or a buffer.
            var checkpointPrefixBytes = 0
            var columnMeasures = 0L
            var columnScans = 0L
            var checkScans = 0L
            var columnPrefixBytes = 0L
            var endBegin = 0L
            var endDone = 0L
        }
        var ticket: TicketTimes? = null
        private var tailStart = 0L
        private var tailEnd = 0L
        private var returned = 0L
        fun tail(start: Long) { tailStart = start; tailEnd = System.nanoTime() }
        // Called on the same writer thread. Ignore any inner transactions
        // before the checkpoint tail and all work after its outer return.
        fun closingTicket(): TicketTimes? = ticket?.takeIf { tailEnd != 0L && returned == 0L && it.endBegin == 0L }
        fun returned() { returned = System.nanoTime() }
        private var begin = 0L
        private var ready = 0L
        private var acquired = 0L
        private var finish = 0L
        // From submission to entry of the existing monitor timer. The replay
        // samples both ends even when this call straddles a visit. No changes
        // to the single-ticket tail trace or to wait/held semantics.
        private var submitted = 0L
        private var preEntryNs = 0L
        @Synchronized fun submitting() { submitted = System.nanoTime() }
        @Synchronized fun beforeEntryNs(): Long = preEntryNs +
            if (submitted == 0L) 0L else System.nanoTime() - submitted
        // A rejected ticket must not keep accruing time in later visits.
        @Synchronized fun endSubmission() {
            if (submitted != 0L) finishSubmission(System.nanoTime())
        }
        private fun finishSubmission(now: Long) {
            if (submitted == 0L) return
            preEntryNs += now - submitted
            submitted = 0L
        }
        @Synchronized fun enter() {
            enteredAt = System.nanoTime()
            finishSubmission(enteredAt)
            begin = enteredAt
            count++
        }
        @Synchronized fun prepared() { ready = System.nanoTime() }
        @Synchronized fun acquired() {
            acquiredAt = System.nanoTime()
            acquired = acquiredAt
            waitNs += acquiredAt - enteredAt
            enteredAt = 0L
        }
        @Synchronized fun end() {
            val now = System.nanoTime()
            finish = now
            if (enteredAt != 0L) waitNs += now - enteredAt
            if (acquiredAt != 0L) heldNs += now - acquiredAt
            enteredAt = 0L; acquiredAt = 0L
        }
        @Synchronized fun completedCall(): LongArray {
            check(count == 1L && enteredAt == 0L && acquiredAt == 0L)
            check(begin <= ready && ready <= acquired && acquired <= finish)
            check(waitNs == acquired - begin && heldNs == finish - acquired)
            val admission = checkNotNull(ticket)
            check(admission.queued <= admission.granted && admission.granted <= begin)
            check(acquired <= tailStart && tailStart <= tailEnd && tailEnd <= returned && returned <= finish)
            return longArrayOf(begin, ready, acquired, finish, admission.queued, admission.granted,
                tailStart, tailEnd, returned)
        }
        @Synchronized fun snapshot(): LongArray {
            val now = System.nanoTime()
            return longArrayOf(waitNs + (if (enteredAt == 0L) 0L else now - enteredAt),
                heldNs + (if (acquiredAt == 0L) 0L else now - acquiredAt), count)
        }
    }
    // Concurrent readouts are watermarks, not a drained equality proof.
    val streamPieces = AtomicLong()
    val streamUnits = AtomicLong()
    val streamEmits = AtomicLong()
    val streamEmitUnits = AtomicLong()
    val streamDirect = AtomicLong()
    val streamIdle = AtomicLong()
    val replayEvent = ThreadLocal<EventClock>()
    // Published only by the synthetic runner. Subtimers are nested; do not sum
    // them with their parents. A reused projected range is not a cache byte saving.
    private val preMonitorUs = AtomicLong()
    fun preMonitor(start: Long) = add(preMonitorUs, start)
    // Nested in pack/restore, not additional transaction costs. Includes
    // in-flight attempts and fallback. Keep the two sides of the same span apart.
    private val compareSpanUs = AtomicLong()
    private val directRanges = AtomicLong()
    private val slabRanges = AtomicLong()
    fun rangeCompared(direct: Boolean) {
        if (direct) directRanges.incrementAndGet() else slabRanges.incrementAndGet()
    }
    private val inflateSpanUs = AtomicLong()
    private val compressEndsUs = AtomicLong()
    fun spanCompared(start: Long) = add(compareSpanUs, start)
    fun spanInflated(start: Long) = add(inflateSpanUs, start)
    fun endsPacked(start: Long) = add(compressEndsUs, start)
    private val packingUs = AtomicLong()
    private val inflateUs = AtomicLong()
    private val tailWorkUs = AtomicLong()
    private val packCount = AtomicLong()
    private val deflatedCount = AtomicLong()
    private val packBytes = AtomicLong()
    private val historyBytes = AtomicLong()
    private val packedCharge = AtomicLong()
    private val largeRanges = AtomicLong()
    // Every exact-size lookup: output first, then restore. Each six-tuple is
    // primary hit, alternate hit, empty, only primary wrong, only alternate
    // wrong, both wrong. A retired weak hit can still satisfy an output miss.
    // 12..15: rejected optional slots by first reason: mixed/retired, >2 MiB,
    // insufficient slack for even one, or room for just one but not both.
    // 16..18: discarded restore at publish, overwritten output, overwritten restore.
    // 19..20: one-slot retentions after 15 (output, restore). Not a reuse hit.
    private val bufferCounts = Array(21) { AtomicLong() }
    fun lookupBuffer(restore: Boolean, size: Int, primary: Int?, alternate: Int?) {
        val reason = when {
            primary == size -> 0
            alternate == size -> 1
            primary == null && alternate == null -> 2
            alternate == null -> 3
            primary == null -> 4
            else -> 5
        }
        bufferCounts[(if (restore) 6 else 0) + reason].incrementAndGet()
    }
    fun rejectedBuffers(mixed: Boolean, output: Int, restore: Int, room: Int) {
        val reason = when {
            mixed -> 12
            output + restore > 2 * 1024 * 1024 -> 13
            output in 1..room || restore in 1..room -> 15
            else -> 14
        }
        bufferCounts[reason].incrementAndGet()
    }
    fun keptAlternate(restore: Boolean) { bufferCounts[if (restore) 20 else 19].incrementAndGet() }
    fun lostScratch() { bufferCounts[16].incrementAndGet() }
    fun replacedBuffer(restore: Boolean) { bufferCounts[if (restore) 18 else 17].incrementAndGet() }
    fun bufferSnapshot() = LongArray(bufferCounts.size) { bufferCounts[it].get() }
    val compactBefore = AtomicLong()
    val compactAfter = AtomicLong()
    val priorNoEntry = AtomicLong()
    val priorIneligible = AtomicLong()
    val priorByteRange = AtomicLong()
    val priorSqlChanged = AtomicLong()
    val compactByteHits = AtomicLong()
    val compactBound = AtomicLong()
    val compactUnchangedBody = AtomicLong()
    val compactBoundBytes = AtomicLong()
    val bodyTree = AtomicLong()
    val historyTree = AtomicLong()
    // Replay only: [proven wide pairs, actual domain decoder entries], each
    // ordered BEFORE / AFTER_CHECKPOINT / AFTER_MESSAGE. No row identifiers.
    private val runtimeDetail = Array(6) { AtomicLong() }
    fun extendedRow(point: Int) { runtimeDetail[point].incrementAndGet() }
    fun decodingRow(point: Int) { runtimeDetail[3 + point].incrementAndGet() }
    fun runtimeDetailSnapshot() = LongArray(runtimeDetail.size) { runtimeDetail[it].get() }
    private val runtimeReads = Array(6) { AtomicLong() }
    fun observedRuntimeRow(point: Int, hit: Boolean) {
        runtimeReads[point * 2 + if (hit) 0 else 1].incrementAndGet()
    }
    fun runtimeReadSnapshot() = LongArray(runtimeReads.size) { runtimeReads[it].get() }
    private val splitFrames = AtomicLong()
    private val reusedFrames = AtomicLong()
    private val reusedHistory = AtomicLong()
    fun historyFrame(reused: Boolean, length: Int) {
        splitFrames.incrementAndGet()
        if (reused) {
            reusedFrames.incrementAndGet()
            reusedHistory.addAndGet(length.toLong())
        }
    }
    fun packFinished(start: Long, size: Int, span: Int, charge: Int, deflated: Boolean) {
        add(packingUs, start)
        packCount.incrementAndGet()
        packBytes.addAndGet(size.toLong())
        historyBytes.addAndGet(span.toLong())
        packedCharge.addAndGet(charge.toLong())
        if (deflated) deflatedCount.incrementAndGet()
        if (deflated && span >= 256 * 1024 && span >= size / 2) largeRanges.incrementAndGet()
    }
    fun restoredBytes(start: Long) = add(inflateUs, start)
    fun tailWork(start: Long) = add(tailWorkUs, start)
    fun replayCosts() = JSONObject().put("pack_us", packingUs.get()).put("restore_us", inflateUs.get())
        .put("tail_work_us", tailWorkUs.get()).put("count", packCount.get()).put("deflated", deflatedCount.get())
        .put("input", packBytes.get()).put("span", historyBytes.get()).put("charge", packedCharge.get())
        .put("pre_monitor_us", preMonitorUs.get()).put("span_compare_us", compareSpanUs.get())
        .put("direct_ranges", directRanges.get()).put("slab_ranges", slabRanges.get())
        .put("span_inflate_us", inflateSpanUs.get()).put("ends_pack_us", compressEndsUs.get())
        .put("large_ranges", largeRanges.get()).put("split", splitFrames.get())
        .put("shared", reusedFrames.get()).put("shared_bytes", reusedHistory.get())
    private val pending = AtomicInteger()
    private val waitUs = AtomicLong()
    private val admissions = AtomicLong()
    private val heldUs = AtomicLong()
    private val encodeUs = AtomicLong()
    private val priorUs = AtomicLong()
    private val cohorts = Array(5) { AtomicLong() }
    val linkedCold = AtomicLong()
    val indexChargeHigh = AtomicLong()
    val linkedWrites = AtomicLong()
    val frameReads = AtomicLong()
    val frameReadBytes = AtomicLong()
    fun committedProof(bytes: Int, packed: Boolean, slots: Int) {
        val bucket = when {
            packed -> 0
            bytes <= 256 * 1024 -> 1
            bytes < 512 * 1024 -> 2
            else -> 3
        }
        cohorts[bucket].incrementAndGet()
        if (slots == 4) cohorts[4].incrementAndGet()
    }
    private val rowUs = AtomicLong()
    private val writeUs = AtomicLong()
    private val beforeRowsUs = AtomicLong()
    private val finishTransactionUs = AtomicLong()
    private val publishUs = AtomicLong()
    fun beforeRows(start: Long) {
        add(beforeRowsUs, start)
        replayEvent.get()?.ticket?.enterSql = start
    }
    fun transactionFinished(start: Long) = add(finishTransactionUs, start)
    fun published(start: Long) = add(publishUs, start)
    // Numeric totals for opt-in pressure instrumentation only. Never reset the
    // originals or change admission, wait, held, or the runner's scoring windows.
    fun timingSnapshot() = longArrayOf(waitUs.get(), heldUs.get(), encodeUs.get(), beforeRowsUs.get(),
        priorUs.get(), rowUs.get(), writeUs.get(), finishTransactionUs.get(), publishUs.get())
    // Nested subsets of encode and verify only. No new event or user data.
    private val comparisons = Array(5) { AtomicLong() }
    fun comparisonSnapshot() = LongArray(5) { comparisons[it].get() }
    fun preparedRow(start: Long) = add(comparisons[1], start)
    fun verifiedPair(start: Long, sql: Long, body: Long) {
        replayEvent.get()?.ticket?.let {
            it.pairs++
            it.pairStart = start
            it.sqlEnd = sql
            it.bodyEnd = body
            it.historyEnd = System.nanoTime()
        }
        comparisons[0].incrementAndGet()
        comparisons[2].addAndGet((sql - start).coerceAtLeast(0L) / 1000L)
        comparisons[3].addAndGet((body - sql).coerceAtLeast(0L) / 1000L)
        add(comparisons[4], body)
    }
    private val proven = AtomicLong()
    private val absent = AtomicLong()
    private val mismatch = AtomicLong()
    private val retireBudget = AtomicLong()
    private val retireAdded = AtomicLong()
    private val retireCleared = AtomicLong()
    private val retireOtherSize = AtomicLong()
    private val retireHit = AtomicLong()
    private val boundBlocksBytes = AtomicLong()
    private val historyReadBytes = AtomicLong()
    private val transferred = AtomicLong()
    fun transferredBlock(size: Int) { transferred.addAndGet(size.toLong()) }
    fun transferredBytes() = transferred.get()
    private val coldPairs = AtomicLong()
    fun coldPair() { coldPairs.incrementAndGet() }
    fun coldPairCount() = coldPairs.get()

    fun boundBlocks(bytes: Int) { boundBlocksBytes.addAndGet(bytes.toLong()) }
    fun historyReread(bytes: Long) { historyReadBytes.addAndGet(bytes) }

    // Lifecycle counters, not mutually exclusive reasons for a single allocation.
    fun retireBudgetRejected() { retireBudget.incrementAndGet() }
    fun retirePublished() { retireAdded.incrementAndGet() }
    fun retireReferenceCleared() { retireCleared.incrementAndGet() }
    fun retireLengthMiss() { retireOtherSize.incrementAndGet() }
    fun retireReused() { retireHit.incrementAndGet() }

    // Completed intervals only. The monitor total includes exceptional exits and
    // wraps the individual stages; a transaction can still roll back later.
    val projectedHits = AtomicLong()
    // Exact output lengths, not live heap or disk bytes. Reused columns also
    // include only their bound ranges in a retired oversized checkpoint.
    // The frame worker keeps the token, never the counter owner or its probes.
    internal val frameBufferEpoch = Any()
    internal val measuredHistorySlabBytes = AtomicLong()
    internal val measuredHistoryWitnessBytes = AtomicLong()
    // Exact prior matches and row candidates rebuilt after weak-row loss.
    // Neither counts a SQL row proof or output allocation.
    val widePriorBytes = AtomicLong()
    val wideRebuiltRows = AtomicLong()
    val freshPayloadBytes = AtomicLong()
    val reusedPayloadBytes = AtomicLong()
    val freshColumnBytes = AtomicLong()
    val reusedColumnBytes = AtomicLong()
    val freshScratchBytes = AtomicLong()
    val reusedScratchBytes = AtomicLong()
    fun mark() = System.nanoTime()
    private fun add(total: AtomicLong, start: Long) {
        total.addAndGet((System.nanoTime() - start).coerceAtLeast(0L) / 1_000L)
    }
    fun held(start: Long) = add(heldUs, start)
    fun encoded(start: Long) = add(encodeUs, start)
    fun priorChecked(start: Long) {
        add(priorUs, start)
        replayEvent.get()?.ticket?.prior = start
    }
    fun rowChecked(start: Long) {
        add(rowUs, start)
        replayEvent.get()?.ticket?.row = start
    }
    fun written(start: Long) = add(writeUs, start)

    // Disjoint subsets of the write timer in an isolated writer run. Only
    // exposed to the synthetic tests; do not change the on-device log schema.
    private val payloadUs = AtomicLong()
    private val secondUs = AtomicLong()
    private val columnsUs = AtomicLong()
    private val updateUs = AtomicLong()
    private val verifyUs = AtomicLong()
    fun payloadWritten(start: Long) {
        add(payloadUs, start)
        replayEvent.get()?.ticket?.payload = start
    }
    fun secondChecked(start: Long) {
        add(secondUs, start)
        replayEvent.get()?.ticket?.second = start
    }
    fun columnsBuilt(start: Long) {
        add(columnsUs, start)
        replayEvent.get()?.ticket?.columns = start
    }
    fun updatedRow(start: Long) {
        add(updateUs, start)
        replayEvent.get()?.ticket?.update = start
    }
    fun verifiedRun(start: Long) {
        add(verifyUs, start)
        replayEvent.get()?.ticket?.verify = start
    }
    fun writeIntervals() = longArrayOf(payloadUs.get(), secondUs.get(), columnsUs.get(), updateUs.get(), verifyUs.get())

    fun entering() { pending.incrementAndGet() }
    fun abandoned() { pending.decrementAndGet() }
    fun acquired(elapsedNs: Long) {
        pending.decrementAndGet()
        waitUs.addAndGet(elapsedNs.coerceAtLeast(0) / 1_000L)
        admissions.incrementAndGet()
    }

    // Only count existing, identity-checked rows. The fallback may itself stall or fail.
    fun prior(reusable: Boolean, hasCandidate: Boolean) {
        when {
            reusable -> proven
            !hasCandidate -> absent
            else -> mismatch
        }.incrementAndGet()
    }

    fun appendTo(row: JSONObject) {
        row.put("cp_pending", pending.get()).put("cp_admitted_total", admissions.get())
            .put("cp_index_charge_high", indexChargeHigh.get())
            .put("cp_link_cold", linkedCold.get()).put("cp_link_writes", linkedWrites.get())
            .put("cp_frame_reads", frameReads.get()).put("cp_frame_bytes", frameReadBytes.get())
            .put("cp_wait_us_total", waitUs.get()).put("cp_proven_total", proven.get())
            .put("cp_absent_total", absent.get()).put("cp_mismatch_total", mismatch.get())
            .put("cp_retire_budget_total", retireBudget.get()).put("cp_retire_added_total", retireAdded.get())
            .put("cp_retire_cleared_total", retireCleared.get()).put("cp_retire_other_size_total", retireOtherSize.get())
            .put("cp_retire_hit_total", retireHit.get())
            .put("cp_bound_blocks_bytes_total", boundBlocksBytes.get())
            .put("cp_history_read_bytes_total", historyReadBytes.get())
            .put("cp_held_us_total", heldUs.get()).put("cp_encode_us_total", encodeUs.get())
            .put("cp_prior_us_total", priorUs.get()).put("cp_row_us_total", rowUs.get())
            .put("cp_write_us_total", writeUs.get())
            .put("cp_projected", projectedHits.get())
            .put("cp_wide_prior_b", widePriorBytes.get()).put("cp_wide_rebuilt_total", wideRebuiltRows.get())
            .put("cp_new_payload_b", freshPayloadBytes.get()).put("cp_reuse_payload_b", reusedPayloadBytes.get())
            .put("cp_new_column_b", freshColumnBytes.get()).put("cp_reuse_column_b", reusedColumnBytes.get())
            .put("cp_new_scratch_b", freshScratchBytes.get()).put("cp_reuse_scratch_b", reusedScratchBytes.get())
            .put("cp_packed", cohorts[0].get()).put("cp_small", cohorts[1].get())
            .put("cp_medium", cohorts[2].get()).put("cp_large", cohorts[3].get()).put("cp_four", cohorts[4].get())
            .put("cp_before_rows_us", beforeRowsUs.get()).put("cp_finish_us", finishTransactionUs.get())
            .put("cp_publish_us", publishUs.get())
    }
}

/** Same reentrant store monitor with diagnostics on or off. Start before monitor entry,
 * outside the existing transaction timer. Conservatively charge any speculative
 * prefix scan to wait as well; it must never disappear between timers.
 */
internal inline fun <T> withCheckpointMonitor(monitor: Any, pressure: CheckpointPressure?,
    crossinline beforeLock: () -> Unit = {}, work: () -> T): T {
    val started = if (pressure == null) 0L else {
        pressure.entering()
        System.nanoTime()
    }
    val clock = pressure?.replayEvent?.get()
    clock?.enter()
    try { beforeLock() } catch (failure: Throwable) {
        clock?.end()
        pressure?.abandoned()
        throw failure
    }
    pressure?.preMonitor(started)
    clock?.prepared()
    return synchronized(monitor) {
        pressure?.acquired(System.nanoTime() - started)
        val acquired = pressure?.mark() ?: 0L
        clock?.acquired()
        try { work() } finally { clock?.end(); pressure?.held(acquired) }
    }
}
