package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/** 序列化已构建并经 Archive 规范化的检查点，缓存完整字符串或 UTF-8 片段。
 * 缓存限当前 OS 租约串行使用，释放时清空；每次写入仍须校验检查点。
 */
internal class CheckpointJsonWriter(
    private val maxEntries: Int = 64,
    private val maxRetainedChars: Int = 4 * 1024 * 1024,
    private val minCacheChars: Int = 1024,
    private val retainUtf8Fragments: Boolean = true,
    private val checkpointBuffers: RuntimeCheckpointReuse? = null,
    private val pressure: CheckpointCachePressure? = checkpointBuffers?.let { it.memory?.gate ?: CheckpointCachePressure() },
    private val bindings: DmrCheckpoint? = checkpointBuffers?.memory,
) {
    init {
        require(maxEntries >= 0 && maxRetainedChars >= 0 && minCacheChars >= 1)
    }

    internal var reusedPayload = false
        private set
    internal var paddingBytes = 0
        private set
    // Only the OS-lease writer publishes caches. Initial-frame preparation
    // has independent binding accounting but no cache or heap gate.
    private val memory = checkpointBuffers?.memory
    private val quoteTicket = DmrCheckpoint.Slot()
    private val quoted = LinkedHashMap<String, String>(16, 0.75f, true)
    internal val cachedEntryCount: Int get() = quoted.size
    // UTF-16 characters in BOTH retained sources and complete quoted fragments.
    internal var retainedChars: Long = 0
        private set
    // 测试用缓存计数。
    internal var quoteCalls: Long = 0
        private set
    internal var largeStringQuoteCalls: Long = 0
        private set

    private data class Utf8String(val chunks: List<ByteArray>, val bytes: Int, val lossless: Boolean)
    // Only the bounded fragment and length caches use this index. A lookup
    // always compares the complete immutable String, including any collision.
    private class FragmentKey(val source: String) {
        // Length and spelling indexes use distinct keys, possibly for equal
        // but non-identical Strings. Charge each source conservatively.
        var ticket: DmrLease? = null
        override fun equals(other: Any?) = other is FragmentKey && source == other.source
        override fun hashCode(): Int {
            val n = source.length
            if (n < 65536) return source.hashCode()
            var hash = n
            for (i in 0 until 8) {
                hash = hash * 31 + source[n - 1 - i].code
                hash = hash * 31 + source[(n ushr 3) * i].code
            }
            return hash
        }
    }
    private val utf8Strings = LinkedHashMap<FragmentKey, Utf8String>(16, 0.75f, true)
    internal var recycledFragmentBytes = 0L
        private set
    internal var retainedUtf8Bytes = 0L
        private set
    internal var utf8StringQuoteCalls = 0L
        private set
    private val utf8Lengths = LinkedHashMap<FragmentKey, Int>(16, 0.75f, true)
    internal var utf8LengthChars = 0L
        private set
    internal var measuredLargeStrings = 0L
        private set

    // Span within the private, fully matched history witness. This is an encoding
    // hint only: it never grants an SQL hit or permission to overwrite that witness.
    internal class Spelling(val source: String, val start: Int, val bytes: Int)
    private class Append(val next: String, val old: Spelling, val raw: ByteArray)
    private var append: Append? = null
    private var prefixStart = false
    private var copiedSpan: Spelling? = null
    internal fun copiedSpan(): Spelling? = copiedSpan
    // This is the new checkpoint output, never the old SQL witness. Publish a
    // loan only after all bytes and padding have been written successfully.
    private var completedPrefix: ColumnPrefix? = null
    internal class ColumnPrefix internal constructor(
        internal val next: String, internal val old: Spelling, internal val output: ByteArray,
    )
    internal fun columnPrefix(): ColumnPrefix? = completedPrefix
    private var columnPrefix: ColumnPrefix? = null

    internal fun withColumnPrefix(prefix: ColumnPrefix?, encoded: ByteArray?, write: () -> Unit) {
        check(append == null && columnPrefix == null)
        columnPrefix = prefix?.takeIf { it.output === encoded }
        try { write() } finally { columnPrefix = null }
    }
    internal var appendedPrefixBytes = 0L
        private set
    // Only these immutable operands can consume the result of the full scan.
    // Do not pin an evicted spelling (or an obsolete input) while queued.
    internal class PrefixCheck private constructor(old: Spelling, next: String) {
        private val previous = java.lang.ref.WeakReference(old)
        private val incoming = java.lang.ref.WeakReference(next)
        fun covers(old: Spelling, next: String) = previous.get() === old && incoming.get() === next
        companion object {
            fun inspect(old: Spelling, next: String): PrefixCheck? {
                if (old.source.length < 65536 || next.length <= old.source.length ||
                    !next.startsWith(old.source)) return null
                return PrefixCheck(old, next)
            }
        }
    }
    internal fun beginAppend(next: String, old: Spelling, raw: ByteArray, checked: PrefixCheck? = null) {
        check(append == null)
        if (old.start < 0 || old.bytes <= 0 || old.start > raw.size - old.bytes ||
            next.length <= old.source.length) return
        if (checked?.covers(old, next) != true && !next.startsWith(old.source)) return
        append = Append(next, old, raw)
    }
    internal class Accepted private constructor(val next: String, val old: Spelling) {
        companion object {
            fun from(writer: CheckpointJsonWriter): Accepted? = writer.append?.let { Accepted(it.next, it.old) }
        }
    }
    internal fun endAppend() { append = null; prefixStart = false; copiedSpan = null; completedPrefix = null }

    private var firstColumn: ByteArray? = null
    private var secondColumn: ByteArray? = null
    internal fun lendColumns(history: ByteArray, body: ByteArray) {
        require(history !== body)
        bindings?.hold(history.size); bindings?.hold(body.size)
        firstColumn = body; secondColumn = history
    }
    internal fun lendHistory(history: ByteArray) {
        // Unlike a paired rewrite the old body is still a proposed SQL witness.
        bindings?.hold(history.size)
        firstColumn = null; secondColumn = history
    }
    internal fun releaseColumns() { firstColumn = null; secondColumn = null }
    private fun takeColumn(size: Int): ByteArray? {
        firstColumn?.takeIf { it.size == size }?.let { firstColumn = null; return it }
        secondColumn?.takeIf { it.size == size }?.let { secondColumn = null; return it }
        return null
    }
    // Never call clear() during a write: append, projection, SQL witnesses, borrowed
    // columns and output offsets must survive even if every optional cache is lost.
    private fun dropStrings() {
        utf8Strings.keys.forEach { it.ticket?.close() }
        utf8Strings.clear(); retainedUtf8Bytes = 0
        utf8Lengths.keys.forEach { it.ticket?.close() }
        utf8Lengths.clear(); utf8LengthChars = 0
        quoteTicket.close(); quoted.clear(); retainedChars = 0
    }

    internal val optionalTextBytes: Long get() = retainedUtf8Bytes +
        2L * (retainedChars + utf8LengthChars + utf8Strings.keys.sumOf { it.source.length.toLong() })

    internal fun trimOptionalText(limit: Long) {
        // Between transactions only. Discard size-only keys first; preserve the hot
        // quoted fragment when possible. No projection, loan or SQL witness is touched.
        if (utf8Lengths.isNotEmpty() && optionalTextBytes > limit) {
            utf8Lengths.keys.forEach { it.ticket?.close() }
            utf8Lengths.clear(); utf8LengthChars = 0
        }
        if (quoted.isNotEmpty() && optionalTextBytes > limit) {
            quoteTicket.close(); quoted.clear(); retainedChars = 0
        }
        var used = optionalTextBytes
        val it = utf8Strings.entries.iterator()
        while (used > limit && it.hasNext()) {
            val entry = it.next()
            used -= entry.value.bytes + 2L * entry.key.source.length
            retainedUtf8Bytes -= entry.value.bytes
            entry.key.ticket?.close(); it.remove()
        }
    }

    internal fun trimBeforeCheckpoint() {
        val paused = pressure?.inspect(0, boundary = true) == true
        if ((memory?.pressure() ?: 0) > 0) pressure?.pause()
        if (paused || pressure?.paused == true) dropStrings()
    }

    private fun allowCopy(pending: Int): Boolean {
        // The injected gate retains its exact probe sequence. On the store path
        // small tokens share the boundary sample; long copies recheck per 64 KiB.
        if (pending >= COLUMN_MIN_BYTES && (memory?.pressure() ?: 0) > 0) pressure?.pause()
        if (pressure?.inspect(pending, boundary = false) != true) return true
        dropStrings()
        return false
    }

    fun clear() {
        endAppend(); appendedPrefixBytes = 0L
        releaseColumns()
        reusedPayload = false
        paddingBytes = 0
        dropStrings()
        recycledFragmentBytes = 0
        utf8StringQuoteCalls = 0
        measuredLargeStrings = 0
        quoteCalls = 0
        largeStringQuoteCalls = 0
    }

    fun write(root: JSONObject): String = StringBuilder().also { appendValue(it, root) }.toString()

    // The SQLite path owns one exact UTF-8 buffer and one reusable encoding scratch.
    // Quoting follows this runtime's rules without substring/quote/UTF-8 copies per chunk.
    internal var utf8FragmentBytes: Int = 0
        private set
    internal var utf8PayloadBytes: Int = 0
        private set

    fun writeUtf8(root: JSONObject, maxBytes: Int): ByteArray = writeJsonUtf8(root, maxBytes)

    fun writeRunningUtf8(root: JSONObject, maxBytes: Int): ByteArray = encodeUtf8(root, maxBytes, running = true)

    fun writeJsonUtf8(root: Any, maxBytes: Int): ByteArray = encodeUtf8(root, maxBytes, running = false)

    /** One independently validated part of a private archive. The caller owns
     * the aggregate size limit and the sink; never borrow a checkpoint buffer. */
    internal fun emitArchivePart(value: Any, sink: (ByteArray, Int, Int) -> Unit) {
        check(maxEntries == 0 && !retainUtf8Fragments && checkpointBuffers == null)
        appendUtf8(value, emit = sink)
    }

    // Keep the mutable tree and the measured size within one synchronous operation.
    // Never allocate an out-of-window frame or lend it a retired hot buffer.
    private var frameTokens: TerminalHistorySeal.Recorder? = null
    private var templateArrays: ((JSONArray, Int) -> Unit)? = null

    internal fun writeTemplate(root: JSONObject, arrays: (JSONArray, Int) -> Unit): ByteArray {
        check(templateArrays == null)
        templateArrays = arrays
        return try { writeJsonUtf8(root, RunCheckpointCodec.MAX_BYTES) }
        finally { templateArrays = null }
    }

    internal fun writeFrameUtf8(rows: JSONArray, window: IntRange,
        recorder: TerminalHistorySeal.Recorder? = null): ByteArray? {
        resetOutput()
        val size = measureUtf8(rows, RunCheckpointCodec.MAX_BYTES)
        if (size !in window) return null
        check(frameTokens == null)
        frameTokens = recorder
        return try { writeMeasuredUtf8(rows, size, size, running = false, runningColumn = false) }
        finally { frameTokens = null }
    }

    // Running assistant columns are JSON arrays, never checkpoint envelopes. Do not reorder
    // their elements or keys. Bound each column independently so later fields stay in place.
    fun writeRunningColumnUtf8(root: JSONArray, maxBytes: Int): ByteArray {
        val loan = columnPrefix ?: return encodeUtf8(root, maxBytes, running = false, runningColumn = true)
        // Only this encoding call can borrow. Readback has no active append,
        // even on the fallback path, and checks the entire canonical spelling.
        check(append == null && loan.output !== firstColumn && loan.output !== secondColumn)
        append = Append(loan.next, loan.old, loan.output)
        return try { encodeUtf8(root, maxBytes, running = false, runningColumn = true) }
        finally { endAppend() }
    }

    // Cold prior proposals are NOT required UPDATE bindings. Measure them with
    // the same padding and limits, but do not make a copy that cannot be used.
    internal fun proposedColumn(root: JSONArray, window: LongRange): ByteArray? {
        if (append != null || columnPrefix != null || firstColumn != null || secondColumn != null) return null
        val limit = RunCheckpointCodec.MAX_BYTES
        resetOutput()
        val size = measureUtf8(root, limit)
        val total = size.toLong() + paddingFor(size, limit, stable = false, runningColumn = true)
        if (total !in window || bindings?.speculate(total) == false) return null
        return writeMeasuredUtf8(root, size, limit, running = false, runningColumn = true, proposed = true)
    }

    // Only after the full checkpoint and its readback statement have closed. No
    // prefix or SQL witness may point into the retired output. Measure BOTH ranges
    // before touching it; an ineligible pair follows the normal writer unchanged.
    internal fun tryColumnRanges(released: ByteArray, body: JSONArray?, history: JSONArray): RunningColumnRanges? {
        val buffers = checkpointBuffers ?: return null
        if (!buffers.exceedsBudget(released.size) || append != null || columnPrefix != null ||
            firstColumn === released || secondColumn === released) return null
        val limit = RunCheckpointCodec.MAX_BYTES
        fun padded(bytes: Int) = bytes + paddingFor(bytes, limit, stable = false, runningColumn = true)
        resetOutput()
        val historyBytes = measureUtf8(history, limit)
        val historyEnd = padded(historyBytes)
        if (historyEnd <= CommitMessageDecodeReuse.MAX_WITNESS_BYTES || historyEnd > released.size) return null
        val bodyBytes = body?.let { measureUtf8(it, limit) } ?: 0
        val bodyEnd = padded(bodyBytes)
        if (bodyEnd > released.size - historyEnd) return null
        fun write(tree: JSONArray, offset: Int, bytes: Int, total: Int) {
            var at = offset
            outputPosition = 0
            appendUtf8(tree) { chunk, start, count ->
                check(count <= offset + bytes - at)
                chunk.copyInto(released, at, start, start + count)
                at += count
                outputPosition = at - offset
            }
            check(at == offset + bytes)
            if (bytes < total) released.fill(0x20.toByte(), at, offset + total)
            if (total >= COLUMN_MIN_BYTES) buffers.observeOutput(total, column = true, reused = true)
        }
        if (body != null) heapSite(HeapSite.RANGE_COLUMN, bodyEnd, 1) { write(body, 0, bodyBytes, bodyEnd) }
        heapSite(HeapSite.RANGE_COLUMN, historyEnd, 3) { write(history, bodyEnd, historyBytes, historyEnd) }
        return RunningColumnRanges(released, bodyEnd, historyEnd)
    }

    // Own the normalized tree through both passes; never cache sizes for mutable JSON.
    private inline fun <T> measuredCheckpoint(root: JSONObject, maxBytes: Int, running: Boolean,
        encode: (JSONObject, Int) -> T): T {
        resetOutput()
        val scan = CheckpointStringPool.Scan()
        val expanded = measureUtf8(root, maxBytes, scan)
        val packed = scan.pack(root, if (running) expanded else 0)
        // Only an actual envelope needs a second size check. Validate both before allocation.
        val size = if (packed === root) expanded else measureUtf8(packed, maxBytes)
        return encode(packed, size)
    }

    // Only the lease writer issues linked snapshots. Other callers retain exact
    // lengths, including cold frames, SQL columns and terminal checkpoints.
    fun writeLinkedUtf8(root: JSONObject, maxBytes: Int): ByteArray =
        measuredCheckpoint(root, maxBytes, running = true) { packed, size ->
            writeMeasuredUtf8(packed, size, maxBytes, running = true, runningColumn = false, linked = true)
        }

    private var projected: ProjectedHistoryPrefix.Plan? = null
    private var outputPosition = 0
    fun writeCheckpointUtf8(root: JSONObject, maxBytes: Int, running: Boolean,
        projection: ProjectedHistoryPrefix.Plan? = null): ByteArray {
        check(projected == null)
        projected = projection
        try {
            return measuredCheckpoint(root, maxBytes, running) { packed, size ->
                writeMeasuredUtf8(packed, size, maxBytes, running, runningColumn = false)
            }
        } finally { projected = null }
    }

    // A projected hit can contain deliberate null placeholders referring to an
    // earlier payload. Only stream self-contained trees, never prefix loans.
    internal fun stageRunning(root: JSONObject, maxBytes: Int, projection: ProjectedHistoryPrefix.Plan?): CheckpointPayload {
        check(projected == null)
        projected = projection
        try {
            return measuredCheckpoint(root, maxBytes, running = true) { packed, size ->
                val padding = paddingFor(size, maxBytes, stable = size >= STABLE_MIN_BYTES, runningColumn = false)
                if (append == null && projection?.reused != true && checkpointBuffers?.exceedsBudget(size + padding) == true) {
                    paddingBytes = padding
                    utf8PayloadBytes = size + padding
                    val recipe = LargeCheckpointRecipe.capture(packed, size + padding, padding, memory)
                    CheckpointPayload(LargeCheckpoint(size + padding, recipe) {
                        check(append == null && columnPrefix == null && projected == null)
                        writeMeasuredUtf8(packed, size, maxBytes, running = true, runningColumn = false)
                    })
                } else if (pressure?.paused == true && size >= 2 * 1024 * 1024 &&
                    append == null && projection?.reused != true && checkpointBuffers != null) {
                    // A cold prior read may rebuild several MiB while this new binding
                    // would otherwise already be live. Keep only the frozen JSON view
                    // through validation, then emit ONCE at the existing finish point.
                    // This is not the oversized path: preserve normal SQL and publication.
                    paddingBytes = padding
                    utf8PayloadBytes = size + padding
                    CheckpointPayload(size + padding) {
                        check(append == null && columnPrefix == null && projected == null)
                        writeMeasuredUtf8(packed, size, maxBytes, running = true, runningColumn = false)
                    }
                } else CheckpointPayload(writeMeasuredUtf8(packed, size, maxBytes, running = true, runningColumn = false))
            }
        } finally { projected = null }
    }

    internal fun streamColumn(root: JSONArray, padded: Boolean): LargeSqlJson {
        check(append == null && columnPrefix == null && projected == null)
        val limit = RunCheckpointCodec.MAX_BYTES
        val size = measureUtf8(root, limit)
        val padding = paddingFor(size, limit, stable = false, runningColumn = padded)
        return LargeSqlJson(size + padding, padding) { sink ->
            check(append == null && columnPrefix == null && projected == null)
            appendUtf8(root, emit = sink)
        }
    }

    internal fun stageAppend(root: JSONObject, maxBytes: Int, previous: ByteArray): CheckpointPayload =
        measuredCheckpoint(root, maxBytes, running = true) { packed, size ->
            val padding = paddingFor(size, maxBytes, stable = size >= STABLE_MIN_BYTES, runningColumn = false)
            if (size < STABLE_MIN_BYTES || previous.size != size + padding) {
                CheckpointPayload(writeMeasuredUtf8(packed, size, maxBytes, running = true, runningColumn = false))
            } else {
                val prefix = CheckpointPayload.Prefix(previous, size, bindings)
                appendUtf8(packed, stable = true) { bytes, start, length ->
                    utf8FragmentBytes = maxOf(utf8FragmentBytes, length)
                    prefix.append(bytes, start, length)
                }
                paddingBytes = padding
                utf8PayloadBytes = size + padding
                prefix.complete()
            }
        }

    private fun encodeUtf8(root: Any, maxBytes: Int, running: Boolean, runningColumn: Boolean = false): ByteArray {
        resetOutput()
        val size = measureUtf8(root, maxBytes)
        return writeMeasuredUtf8(root, size, maxBytes, running, runningColumn)
    }

    private fun resetOutput() {
        trimBeforeCheckpoint()
        copiedSpan = null; prefixStart = false; completedPrefix = null
        reusedPayload = false
        paddingBytes = 0
        utf8FragmentBytes = 0
        recycledFragmentBytes = 0
        utf8PayloadBytes = 0
    }

    private fun paddingFor(size: Int, maxBytes: Int, stable: Boolean, runningColumn: Boolean): Int {
        // SQLite can skip unchanged overflow pages on equal-length row updates. JSON whitespace
        // absorbs small deltas without a second buffer or consuming the recovery reserve.
        val bucket = when {
            // Keep padding below 1/32. Interleaved sub-MiB checkpoints otherwise
            // cycle through more exact lengths than the writer can retain. No
            // change to message columns, terminal rows, or the recovery reserve.
            stable && size >= 4 * 1024 * 1024 -> 128 * 1024
            stable && size >= 2 * 1024 * 1024 -> 64 * 1024
            stable && size < 1024 * 1024 -> 16 * 1024
            stable -> BUCKET
            // Small growing replies previously changed array length on every
            // delta, so neither just-retired binding could be reused. Keep the
            // existing 4 KiB alignment for large columns. Below it allow <1/32
            // slack, never change the protocol, terminal bytes or size limit.
            runningColumn && size >= COLUMN_MIN_BYTES -> COLUMN_BUCKET
            runningColumn && size >= SMALL_COLUMN_MIN_BYTES -> SMALL_COLUMN_BUCKET
            else -> 1
        }
        return minOf(maxBytes - size, (bucket - size % bucket) % bucket)
    }

    private fun writeMeasuredUtf8(root: Any, size: Int, maxBytes: Int, running: Boolean, runningColumn: Boolean,
        linked: Boolean = false, proposed: Boolean = false): ByteArray {
        val stable = running && size >= STABLE_MIN_BYTES
        val shortLink = linked && checkpointBuffers != null && size in RuntimeCheckpointReuse.HOT_MIN until STABLE_MIN_BYTES
        // Round a linked delta only, never its history. Keep slack below 1/32.
        val padding = if (shortLink) {
            val bucket = minOf(4096, Integer.highestOneBit(size) / 32)
            minOf(maxBytes - size, (bucket - size % bucket) % bucket)
        } else paddingFor(size, maxBytes, stable, runningColumn)
        // Only the store's running snapshot may borrow an exact-size retired array.
        // Every byte is overwritten, including padding when the new JSON is shorter.
        val payload = if (stable || shortLink) checkpointBuffers?.takeRetired(size + padding) else null
        val recycled = if (runningColumn) takeColumn(size + padding) else payload
        reusedPayload = payload != null
        if (recycled == null) allowCopy(size + padding)
        if (bindings == null) {
            if (recycled == null) Dmr.observe(DmrArea.CHECKPOINT, size.toLong() + padding)
        } else if (!proposed && (!runningColumn || recycled == null)) bindings.hold(size + padding)
        val site = when {
            runningColumn -> if (recycled == null) HeapSite.NEW_COLUMN else HeapSite.REUSE_COLUMN
            recycled != null -> HeapSite.REUSE_PAYLOAD
            running || linked -> HeapSite.NEW_PAYLOAD
            else -> HeapSite.NEW_JSON_OUTPUT
        }
        val result = heapSite(site, size + padding) {
            val result = recycled ?: ByteArray(size + padding)
            if (stable || shortLink || runningColumn) checkpointBuffers?.observeOutput(result.size, runningColumn, recycled != null)
            result
        }
        var offset = 0
        outputPosition = 0
        appendUtf8(root, stable = stable) { bytes, start, length ->
            utf8FragmentBytes = maxOf(utf8FragmentBytes, length)
            check(length <= size - offset)
            if (prefixStart) {
                // Offset is in the actual output, not a second serialization.
                // Only a full slab emitted directly from the checked lossless
                // history span starts a reusable range. Never infer from length.
                prefixStart = false
                val active = checkNotNull(append)
                if (stable && bytes === active.raw && start == active.old.start && length == utf8Scratch.size &&
                    active.old.bytes >= length && active.old.bytes <= size - offset) {
                    copiedSpan = Spelling(active.next, offset, active.old.bytes)
                }
            }
            bytes.copyInto(result, offset, start, start + length)
            offset += length
            outputPosition = offset
        }
        check(offset == size)
        if (padding != 0) result.fill(0x20.toByte(), size)
        paddingBytes = padding
        utf8PayloadBytes = result.size
        copiedSpan?.let { span ->
            val active = checkNotNull(append)
            // span.source is the NEW string but span.bytes covers the OLD
            // spelling only. Start the suffix at the old UTF-16 boundary.
            completedPrefix = ColumnPrefix(active.next, Spelling(active.old.source, span.start, span.bytes), result)
        }
        return result
    }

    // Only this exact pass knows the position of a JSON string value. A full
    // comparison still works after all optional chunks have been evicted. The
    // range is local; no mutable output, scratch array or JSON tree escapes.
    private class ColumnRange(val source: String, val checkPlain: () -> Int) {
        var position = 0
        var start = -1
        var end = -1
    }

    internal fun matchesColumn(array: JSONArray, raw: ByteArray, text: String? = null,
        capture: ((Spelling) -> Unit)? = null): Boolean {
        fun cancelled() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        cancelled()
        var offset = 0
        // Large Android 15+ columns: compare the two actual ranges, including
        // an unaligned last fragment. No temporary copy or new retained data.
        val compare = if (android.os.Build.VERSION.SDK_INT >= 35 && raw.size >= 65536) null
            else comparisonScratch
        val range = if (text != null && text.length >= 65536 && capture != null) ColumnRange(text) {
            val count = comparePlainPrefix(text, raw, offset)
            offset += count
            count
        } else null
        return try {
            appendUtf8(array, exact = true, range = range) { bytes, start, count ->
                cancelled()
                if (count > raw.size - offset) throw UnequalUtf8()
                if (compare == null && count >= 64 && android.os.Build.VERSION.SDK_INT >= 35) {
                    if (!java.util.Arrays.equals(raw, offset, offset + count, bytes, start, start + count))
                        throw UnequalUtf8()
                } else if (compare != null && count == compare.size && start == 0 && bytes.size == count) {
                    raw.copyInto(compare, 0, offset, offset + count)
                    if (!compare.contentEquals(bytes)) throw UnequalUtf8()
                } else {
                    for (i in 0 until count) if (raw[offset + i] != bytes[start + i]) throw UnequalUtf8()
                }
                offset += count
                if (range != null) range.position = offset
            }
            cancelled()
            val equal = raw.size - offset < COLUMN_BUCKET && (offset until raw.size).all { raw[it] == 32.toByte() }
            // A bad suffix, non-space padding or lossy surrogate anywhere
            // invalidates the entire column, even after observing the text.
            if (equal && range != null && range.start >= 0 && range.end > range.start) {
                capture?.invoke(Spelling(range.source, range.start, range.end - range.start))
            }
            equal
        } catch (_: UnequalUtf8) { false }
    }

    /** Check the writer's canonical bytes without retaining another full JSON payload. */
    fun matchesUtf8(root: Any, source: InputStream, checkCancelled: () -> Unit): Boolean {
        // Only comparison instances disable the fragment cache. Lossy surrogate replacement
        // must never let the bytes for '?' prove equality with a different String.
        check(!retainUtf8Fragments)
        val scratch = ByteArray(UTF8_CHUNK_CHARS)
        return try {
            appendUtf8(root, exact = true) { bytes, start, length ->
                checkCancelled()
                var offset = 0
                while (offset < length) {
                    val count = source.read(scratch, 0, minOf(scratch.size, length - offset))
                    if (count == -1) throw UnequalUtf8()
                    for (index in 0 until count) if (scratch[index] != bytes[start + offset + index]) {
                        throw UnequalUtf8()
                    }
                    offset += count
                }
            }
            checkCancelled()
            source.read() == -1
        } catch (_: UnequalUtf8) { false }
    }

    // The last slab may be full. Defer its check until the next nonempty
    // emission or EOF so the SQL consumer can enforce the exact final length.
    internal fun matchesChunks(root: Any, slab: ByteArray, checkCancelled: () -> Unit,
        compare: (offset: Long, count: Int, last: Boolean) -> Boolean): Boolean {
        check(!retainUtf8Fragments && slab.isNotEmpty())
        var offset = 0L
        var used = 0
        return try {
            appendUtf8(root, exact = true) { bytes, start, length ->
                checkCancelled()
                var index = start
                while (index < start + length) {
                    if (used == slab.size) {
                        if (!compare(offset, used, false)) throw UnequalUtf8()
                        offset += used
                        used = 0
                    }
                    val n = minOf(slab.size - used, start + length - index)
                    bytes.copyInto(slab, used, index, index + n)
                    used += n
                    index += n
                }
            }
            checkCancelled()
            compare(offset, used, true)
        } catch (_: UnequalUtf8) { false }
    }

    private class UnequalUtf8 : RuntimeException()

    /** Private, normalized message columns and versioned display projections. Each value gets
     * its own complete sizing and emission pass. The only shared storage is one scratch
     * array for this row, never a checkpoint buffer, SQL proof or saved fragment. */
    internal class MessageColumnText {
        private val encoder = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        // Display callers have no close boundary. A large array may be reused
        // if still live, but never pinned between projections by this helper.
        private var scratchHint: java.lang.ref.WeakReference<ByteArray>? = null

        fun write(column: JSONArray): String = encode(column)
        fun writeDisplay(value: JSONObject): String = encode(value)

        private fun encode(column: Any): String {
            // This is an optimization bound, not a new storage or submission limit.
            val size = try { encoder.measureUtf8(column, 4 * 1024 * 1024) }
                catch (_: ByteLimitExceeded) { return column.toString() }
            val rounded = (size + 4095) and -4096
            val previous = scratchHint?.get()?.takeIf {
                it.size >= size && (it.size == rounded || it.size < COLUMN_MIN_BYTES || Dmr.pressure() == 0)
            }
            val capacity = previous?.size ?: rounded
            val lease = if (capacity >= COLUMN_MIN_BYTES) Dmr.track(DmrArea.CHECKPOINT, capacity.toLong()) else null
            try {
                val scratch = previous ?: heapSite(HeapSite.NEW_DISPLAY_SCRATCH, capacity) {
                    ByteArray(capacity).also { scratchHint = java.lang.ref.WeakReference(it) }
                }
                return encodeInto(column, size, scratch)
            } finally { lease?.close() }
        }

        private fun encodeInto(column: Any, size: Int, scratch: ByteArray): String {
            var offset = 0
            try {
                encoder.appendUtf8(column, exact = true) { bytes, at, count ->
                    check(count <= size - offset)
                    bytes.copyInto(scratch, offset, at, at + count)
                    offset += count
                }
            } catch (_: UnequalUtf8) {
                // Preserve even unpaired UTF-16 code units exactly like the platform
                // String path. Do not substitute the checkpoint writer's '?' byte.
                return column.toString()
            }
            check(offset == size)
            return String(scratch, 0, size, Charsets.UTF_8)
        }
    }

    internal class ByteLimitExceeded : IllegalArgumentException("检查点超过字节上限")

    fun measureUtf8(root: Any, maxBytes: Int): Int = measureUtf8(root, maxBytes, null)

    internal fun measureUtf8(root: Any, maxBytes: Int, scan: CheckpointStringPool.Scan?): Int {
        require(maxBytes >= 0)
        var size = 0
        fun charge(bytes: Int) {
            if (bytes > maxBytes - size) throw ByteLimitExceeded()
            size += bytes
        }
        // No callback, token array or boxed length per structural token in either
        // sizing pass. Preserve traversal order, pool depth and the exact byte cap.
        fun visit(value: Any?, depth: Int) {
            scan?.visit(value, depth)
            when {
                value == null || value === JSONObject.NULL -> charge(4)
                value is JSONObject -> {
                    charge(1)
                    val keys = value.keys()
                    var first = true
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (!first) charge(1)
                        first = false
                        val field = if (key.length < minCacheChars && key.length <= 20) FIELD_TOKENS[key] else null
                        if (field != null) charge(field.size) else { charge(stringByteCount(key)); charge(1) }
                        visit(value.opt(key), depth + 1)
                    }
                    charge(1)
                }
                value is JSONArray -> {
                    charge(1)
                    val skip = projected?.skipped(value) ?: 0
                    if (skip != 0) charge(checkNotNull(projected).sourceLength())
                    for (idx in skip until value.length()) {
                        if (idx != 0) charge(1)
                        visit(value.opt(idx), depth + 1)
                    }
                    charge(1)
                }
                value is String -> charge(stringByteCount(value))
                value is Boolean -> charge(if (value) 4 else 5)
                value is Number -> charge(JSONObject.numberToString(value).toByteArray(Charsets.UTF_8).size)
                else -> error("Unsupported checkpoint JSON value")
            }
        }
        visit(root, 0)
        return size
    }

    // Private cache-free writers only. Record the position *between* the two
    // quotes. Re-emission uses exactly the same escaping and surrogate policy.
    private var largeLeaf: ((String) -> Unit)? = null
    internal fun emitLarge(root: JSONObject, divert: ((String) -> Unit)? = null, sink: JsonSink) {
        check(maxEntries == 0 && !retainUtf8Fragments && checkpointBuffers == null && largeLeaf == null)
        largeLeaf = divert
        try { appendUtf8(root, stable = true, emit = sink) } finally { largeLeaf = null }
    }
    internal fun emitStringBody(text: String, sink: JsonSink) {
        check(append == null && columnPrefix == null)
        scanStringUtf8(text, emit = sink)
    }

    private fun appendUtf8(value: Any?, exact: Boolean = false, stable: Boolean = false,
        range: ColumnRange? = null, emit: (ByteArray, Int, Int) -> Unit) {
        fun token(text: String) {
            // Reuse the same token bytes for output and exact comparisons.
            val bytes = when (text) {
                "\"" -> QUOTE
                ":" -> COLON
                "," -> COMMA
                "{" -> OBJECT_START
                "}" -> OBJECT_END
                "[" -> ARRAY_START
                "]" -> ARRAY_END
                "null" -> NULL_LITERAL
                "true" -> TRUE_LITERAL
                "false" -> FALSE_LITERAL
                else -> text.toByteArray(Charsets.UTF_8)
            }
            emit(bytes, 0, bytes.size)
        }
        fun string(source: String) {
            token("\"")
            val divert = largeLeaf
            // Real empty tokens share the ordinal space of diverted leaves.
            if (divert != null && (source.isEmpty() || source.length >= LargeCheckpointRecipe.LEAF)) {
                divert(source)
                token("\"")
                return
            }
            val key = if (maxEntries > 0 && source.length >= minCacheChars && pressure?.paused != true) FragmentKey(source) else null
            val cached = key?.let { utf8Strings[it] }
            if (cached != null) {
                if (exact && !cached.lossless) throw UnequalUtf8()
                cached.chunks.forEach { emit(it, 0, it.size) }
                token("\"")
                return
            }
            // Don't turn a column loan into its own readback evidence.
            val cacheBytes = if (!exact && columnPrefix == null && retainUtf8Fragments && key != null && maxEntries > 0 &&
                source.length <= maxRetainedChars) stringByteCount(source) - 2 else -1
            // Only borrow full slabs released by this insertion. Never keep a free list
            // across strings, or expose cached bytes as a payload or a SQL witness.
            var spare: ArrayList<ByteArray>? = null
            val ceiling = if (cacheBytes < 0) MAX_UTF8_CACHE_BYTES else fragmentBudget(source.length)
            val chunks = if (cacheBytes in 0..(ceiling - 2) && allowCopy(cacheBytes)) {
                // Evict before allocating fragment copies, not after the peak has already occurred.
                while (utf8Strings.isNotEmpty() && (utf8Strings.size >= maxEntries ||
                    retainedUtf8Bytes + cacheBytes > ceiling)) {
                    val entries = utf8Strings.entries.iterator()
                    val victim = entries.next()
                    val removed = victim.value
                    victim.key.ticket?.close()
                    entries.remove()
                    retainedUtf8Bytes -= removed.bytes
                    if (cacheBytes >= UTF8_CHUNK_CHARS && removed.bytes >= UTF8_CHUNK_CHARS) {
                        val pool = spare ?: ArrayList<ByteArray>().also { spare = it }
                        for (part in removed.chunks) {
                            if (pool.size >= cacheBytes / UTF8_CHUNK_CHARS) break
                            if (part.size == UTF8_CHUNK_CHARS) pool.add(part)
                        }
                    }
                }
                val parts = ArrayList<ByteArray>()
                val ticket = memory?.cache(cacheBytes + 2L * source.length)
                if (memory != null && ticket == null) {
                    spare?.clear()
                    null
                } else parts.also { checkNotNull(key).ticket = ticket }
            } else null
            if (source.length >= minCacheChars) utf8StringQuoteCalls++
            // Only the first marked JSON value, after its opening quote. Never
            // use the checkpoint output (or the other column) as evidence here.
            if (exact && range != null && source === range.source && range.start == range.position) {
                val checked = range.checkPlain()
                if (checked != 0) {
                    // The very next emit (at latest the closing quote) records
                    // the updated byte position. Keep the original String index
                    // for contextual </ escaping and surrogate validation.
                    scanStringUtf8(source, exact = true, verifiedAscii = checked, emit = emit)
                    token("\"")
                    return
                }
            }
            // No fragment is being built for ordinary small fields or an exact
            // readback. Avoid the capture lambdas and boxed mutable counters for
            // every string. The scanner still checks every surrogate in exact mode.
            if (chunks == null) {
                scanStringUtf8(source, exact, emit = emit)
                token("\"")
                return
            }
            var published = false
            try {
                var bytesTotal = 0
                var lossless = true
                scanStringUtf8(source, exact, onReplacement = { lossless = false }) { bytes, start, length ->
                    emit(bytes, start, length)
                    // Emit first, exactly once. Never catch a failure of the actual output.
                    // Recheck long captures every 16 full slabs while other threads allocate.
                    if (pressure?.paused != true) {
                        val pool = spare
                        if (bytesTotal > 0 && bytesTotal % (16 * UTF8_CHUNK_CHARS) == 0 &&
                            !allowCopy(cacheBytes - bytesTotal)) {
                            chunks.clear(); pool?.clear()
                        } else try {
                            if (length == UTF8_CHUNK_CHARS && pool != null && pool.isNotEmpty()) {
                                val reused = pool.removeAt(pool.lastIndex)
                                bytes.copyInto(reused, 0, start, start + length)
                                chunks.add(reused)
                                recycledFragmentBytes += length.toLong()
                            } else chunks.add(bytes.copyOfRange(start, start + length))
                        } catch (failure: OutOfMemoryError) {
                            // A concurrent allocation can win just after the check. Only
                            // this redundant slab copy is expendable, never the payload.
                            if (pressure == null) throw failure
                            pressure.pause()
                            chunks.clear(); pool?.clear(); dropStrings()
                        }
                    }
                    bytesTotal += length
                }
                if (pressure?.paused != true) {
                    check(bytesTotal == cacheBytes)
                    utf8Strings[checkNotNull(key)] = Utf8String(chunks, bytesTotal, lossless)
                    retainedUtf8Bytes += bytesTotal
                    published = true
                }
            } finally {
                // Includes a cancelled sink, a pressure spike and partial copies.
                if (!published) key?.ticket?.close()
            }
            token("\"")
        }
        when {
            value == null || value === JSONObject.NULL -> token("null")
            value is JSONObject -> {
                token("{")
                // Reorder only the storage envelope and its checkpoint, never user objects.
                // Keep pooled strings and old history before changing text, revision and transport.
                val keys = if (!stable) value.keys() else value.keys().asSequence().sortedBy {
                    when (it) {
                        "strings", "tools" -> 0
                        "outputs" -> 1
                        "history" -> 2
                        "message" -> 3
                        "payload" -> 5
                        else -> 4
                    }
                }.iterator()
                var first = true
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!first) token(",")
                    first = false
                    // Known immutable field names have one exact ASCII spelling. Combine
                    // quotes and colon; never cache input or skip validation of its value.
                    val field = if (key.length < minCacheChars && key.length <= 20) FIELD_TOKENS[key] else null
                    if (field != null) emit(field, 0, field.size)
                    else { string(key); token(":") }
                    appendUtf8(value.opt(key), exact, stable && key == "payload", range, emit)
                }
                token("}")
            }
            value is JSONArray -> {
                templateArrays?.invoke(value, outputPosition)
                token("[")
                val plan = projected
                val count = plan?.countFor(value) ?: 0
                var first = 0
                if (count > 0 && plan != null) {
                    plan.start(outputPosition)
                    if (plan.reused) {
                        plan.emit(utf8Scratch.size, emit)
                        first = count
                        plan.finish(outputPosition)
                    }
                }
                for (index in first until value.length()) {
                    if (index != 0) token(",")
                    appendUtf8(value.opt(index), exact, false, range, emit)
                    if (index + 1 == count) checkNotNull(plan).finish(outputPosition)
                }
                token("]")
            }
            value is String -> {
                // Observe the actual value, never a key, an equal sibling or a
                // matching byte sequence. Exclude both one-byte JSON quotes.
                if (range != null && value === range.source && range.start == -1) {
                    range.start = range.position + 1
                    string(value)
                    range.end = range.position - 1
                } else if (frameTokens != null && value.length >= CheckpointStringPool.MIN_CHARS) {
                    val start = outputPosition
                    string(value)
                    frameTokens?.record(value, start, outputPosition)
                } else string(value)
            }
            value is Number -> token(JSONObject.numberToString(value))
            value is Boolean -> token(value.toString())
            else -> error("Unsupported checkpoint JSON value")
        }
    }

    // A rotating writer can otherwise retain seven multi-megabyte UTF-16 keys
    // as well as their UTF-8 fragments. Under heap pressure make room for the
    // active old/new pair only. Leave any cache-ineligible wide value uncached.
    // This is a soft insertion ceiling, never permission to enlarge the cache.
    internal fun insertionBudget(used: Long, heap: Long): Int =
        if (heap > 0 && used >= heap - heap / 4) 3 * 1024 * 1024 else MAX_UTF8_CACHE_BYTES

    private fun fragmentBudget(chars: Int): Int {
        if (pressure == null || chars < 512 * 1024) return MAX_UTF8_CACHE_BYTES
        val ceiling = insertionBudget(pressure.used, pressure.stopAt)
        // During a verified append the old spelling is already independently
        // owned. Retain space for one active pair, never grow a cache for it.
        return if (append != null && chars <= 1536 * 1024) minOf(ceiling, 3 * 1024 * 1024) else ceiling
    }

    private fun stringByteCount(source: String): Int {
        val large = source.length >= minCacheChars
        val key = if (maxEntries > 0 && large && pressure?.paused != true) FragmentKey(source) else null
        if (key != null) {
            utf8Strings[key]?.let { return it.bytes + 2 }
            utf8Lengths[key]?.let { return it }
        }
        if (large) measuredLargeStrings++
        val size = scanStringUtf8(source) + 2L
        require(size <= Int.MAX_VALUE)
        val charBudget = minOf(maxRetainedChars, fragmentBudget(source.length))
        if (key != null && maxEntries > 0 && source.length <= charBudget) {
            while (utf8Lengths.size >= maxEntries || utf8LengthChars + source.length > charBudget) {
                val entries = utf8Lengths.entries.iterator()
                val removed = entries.next().key
                utf8LengthChars -= removed.source.length
                entries.remove(); removed.ticket?.close()
            }
            if (memory != null) key.ticket = memory.cache(2L * source.length) ?: return size.toInt()
            try { utf8Lengths[key] = size.toInt() } catch (failure: Throwable) {
                key.ticket?.close(); throw failure
            }
            utf8LengthChars += source.length
        }
        return size.toInt()
    }

    private val comparisonScratch by lazy(LazyThreadSafetyMode.NONE) { ByteArray(UTF8_CHUNK_CHARS) }
    private val utf8Scratch = ByteArray(UTF8_CHUNK_CHARS)

    private fun plainAscii(c: Char): Boolean =
        c in ' '..'~' && c != '"' && c != '\\' && c != '/'

    // Every lane must belong to one safe band: 0x30..0x4f or 0x5d..0x7c.
    // A negative difference or any high bit rejects the group; scalar escape
    // logic still handles all mixed windows and contextual slashes.
    private fun plainGroup(source: String, at: Int): Boolean {
        val base = if (source[at] < ']') 48 else 93
        if (base == 48 && source[at] > 'O') return false
        return ((source[at].code - base) or (source[at + 1].code - base) or
            (source[at + 2].code - base) or (source[at + 3].code - base) or
            (source[at + 4].code - base) or (source[at + 5].code - base) or
            (source[at + 6].code - base) or (source[at + 7].code - base)) in 0..31
    }

    // Compare canonical one-byte characters directly to THIS column. Stop at
    // the first potential escape. Never copy to a scratch slab just to copy
    // the SQL bytes to another slab and compare the two. A short raw input
    // falls back at its boundary and is rejected by the regular emitter.
    private fun comparePlainPrefix(source: String, raw: ByteArray, start: Int): Int {
        val limit = minOf(source.length, raw.size - start)
        var i = 0
        while (i < limit) {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            val end = i + minOf(UTF8_CHUNK_CHARS, limit - i)
            while (i <= end - 8 && plainGroup(source, i)) {
                for (lane in 0 until 8) {
                    if (raw[start + i + lane].toInt() != source[i + lane].code) throw UnequalUtf8()
                }
                i += 8
            }
            while (i < end) {
                val c = source[i]
                if (!plainAscii(c)) return i
                if (raw[start + i].toInt() != c.code) throw UnequalUtf8()
                i++
            }
        }
        return i
    }

    /** Count and write share exactly the same escaping and malformed-surrogate policy. */
    private fun scanStringUtf8(source: String, exact: Boolean = false, verifiedAscii: Int = 0,
        onReplacement: (() -> Unit)? = null, emit: ((ByteArray, Int, Int) -> Unit)? = null): Long {
        var count = verifiedAscii.toLong()
        var used = 0
        fun byte(value: Int) {
            count++
            if (emit == null) return
            utf8Scratch[used++] = value.toByte()
            if (used == utf8Scratch.size) {
                emit(utf8Scratch, 0, used)
                used = 0
            }
        }
        var offset = verifiedAscii
        // Exact prefix comparison was on immutable UTF-16. A lossless spelling
        // cannot end inside a surrogate pair. Continue at the original index to
        // preserve contextual </ escaping, and fill the partial slab normally.
        val previous = append
        if (!exact && previous != null && previous.next === source) {
            val old = previous.old
            offset = old.source.length
            count = old.bytes.toLong()
            if (emit != null) {
                var at = old.start
                val end = at + old.bytes
                prefixStart = old.bytes >= utf8Scratch.size
                while (end - at >= utf8Scratch.size) {
                    emit(previous.raw, at, utf8Scratch.size)
                    at += utf8Scratch.size
                }
                prefixStart = false
                used = end - at
                if (used > 0) previous.raw.copyInto(utf8Scratch, 0, at, end)
                appendedPrefixBytes += old.bytes
            }
        }
        while (offset < source.length) {
            // Measure or copy ordinary ASCII runs directly in the existing slab. Stop
            // before even a potentially contextual slash; the common scalar path below
            // remains authoritative for escaping, surrogate pairs and invalid input.
            if (source.length >= UTF8_CHUNK_CHARS && plainAscii(source[offset])) {
                val start = offset
                if (emit == null) {
                    while (offset <= source.length - 8 && plainGroup(source, offset)) offset += 8
                    while (offset < source.length && plainAscii(source[offset])) offset++
                } else {
                    val end = offset + minOf(source.length - offset, utf8Scratch.size - used)
                    var dest = used
                    while (offset <= end - 8 && plainGroup(source, offset)) {
                        for (lane in 0..7) utf8Scratch[dest + lane] = source[offset + lane].code.toByte()
                        offset += 8
                        dest += 8
                    }
                    while (offset < end && plainAscii(source[offset])) utf8Scratch[dest++] = source[offset++].code.toByte()
                    if (dest == utf8Scratch.size) {
                        emit(utf8Scratch, 0, dest)
                        dest = 0
                    }
                    used = dest
                }
                count += (offset - start).toLong()
                continue
            }
            val char = source[offset++]
            val shortEscape = when (char) {
                '"', '\\' -> char
                '/' -> if (ESCAPE_SLASH || offset > 1 && source[offset - 2] == '<') char else null
                '\b' -> 'b'
                '\t' -> 't'
                '\n' -> 'n'
                '\u000c' -> 'f'
                '\r' -> 'r'
                else -> null
            }
            when {
                shortEscape != null -> { byte('\\'.code); byte(shortEscape.code) }
                char < ' ' || ESCAPE_EXTRA_UNICODE && (char in '\u0080'..'\u009f' || char in '\u2000'..'\u20ff') -> {
                    byte('\\'.code); byte('u'.code)
                    byte(HEX[(char.code ushr 12) and 15].code)
                    byte(HEX[(char.code ushr 8) and 15].code)
                    byte(HEX[(char.code ushr 4) and 15].code)
                    byte(HEX[char.code and 15].code)
                }
                char.code < 0x80 -> byte(char.code)
                char.code < 0x800 -> {
                    byte(0xc0 or (char.code ushr 6))
                    byte(0x80 or (char.code and 0x3f))
                }
                Character.isHighSurrogate(char) && offset < source.length && Character.isLowSurrogate(source[offset]) -> {
                    val point = Character.toCodePoint(char, source[offset++])
                    byte(0xf0 or (point ushr 18))
                    byte(0x80 or ((point ushr 12) and 0x3f))
                    byte(0x80 or ((point ushr 6) and 0x3f))
                    byte(0x80 or (point and 0x3f))
                }
                Character.isSurrogate(char) -> if (exact) throw UnequalUtf8() else { onReplacement?.invoke(); byte('?'.code) }
                else -> {
                    byte(0xe0 or (char.code ushr 12))
                    byte(0x80 or ((char.code ushr 6) and 0x3f))
                    byte(0x80 or (char.code and 0x3f))
                }
            }
        }
        if (used != 0) emit?.invoke(utf8Scratch, 0, used)
        return count
    }

    companion object {
        private const val STABLE_MIN_BYTES = 512 * 1024
        private const val BUCKET = 8192
        internal const val SMALL_COLUMN_MIN_BYTES = 16 * 1024
        internal const val SMALL_COLUMN_BUCKET = 512
        internal const val COLUMN_MIN_BYTES = 64 * 1024
        internal const val COLUMN_BUCKET = 4096
        private val FIELD_TOKENS = listOf(
            "id", "conversation", "run", "role", "status", "error", "protocol", "blocks", "created_at",
            "history_segments", "reported_reasoning", "type", "item", "text", "name", "arguments", "result",
            "message_id", "protocol_items", "item_id", "block_offset", "duration_ms", "call_id", "output",
            "elapsed_ms", "version", "message", "history", "phase", "tools", "outputs", "disposition",
            "supplements", "round", "request_unconfirmed", "message_reconciled", "owner", "revision",
            "request", "context", "transport", "usage_requests", "usage", "pending", "payload", "strings"
        ).associateWith { key -> ("\"" + key + "\":").toByteArray(Charsets.US_ASCII) }
        private val QUOTE = "\"".toByteArray()
        private val COLON = ":".toByteArray()
        private val COMMA = ",".toByteArray()
        private val OBJECT_START = "{".toByteArray()
        private val OBJECT_END = "}".toByteArray()
        private val ARRAY_START = "[".toByteArray()
        private val ARRAY_END = "]".toByteArray()
        private val NULL_LITERAL = "null".toByteArray()
        private val TRUE_LITERAL = "true".toByteArray()
        private val FALSE_LITERAL = "false".toByteArray()
        private const val HEX = "0123456789abcdef"
        private val ESCAPE_SLASH = JSONObject.quote("/") == "\"\\/\""
        private val ESCAPE_EXTRA_UNICODE = JSONObject.quote("\u0080") == "\"\\u0080\""
        internal const val UTF8_CHUNK_CHARS = 4096
        internal const val MAX_UTF8_CACHE_BYTES = 8 * 1024 * 1024
    }

    private fun appendValue(out: StringBuilder, value: Any?) {
        when {
            value == null || value === JSONObject.NULL -> out.append("null")
            value is JSONObject -> {
                out.append('{')
                val keys = value.keys()
                var first = true
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!first) out.append(',')
                    first = false
                    out.append(quote(key)).append(':')
                    appendValue(out, value.opt(key))
                }
                out.append('}')
            }
            value is JSONArray -> {
                out.append('[')
                for (index in 0 until value.length()) {
                    if (index != 0) out.append(',')
                    appendValue(out, value.opt(index))
                }
                out.append(']')
            }
            value is String -> out.append(quote(value))
            // numberToString is also the platform serializer's rule, including -0,
            // integral Doubles, exponent notation, and rejection of non-finite values.
            value is Number -> out.append(JSONObject.numberToString(value))
            value is Boolean -> out.append(value.toString())
            else -> error("Unsupported checkpoint JSON value")
        }
    }

    private fun quote(source: String): String {
        val large = source.length >= minCacheChars
        val enabled = large && maxEntries > 0 && maxRetainedChars > 0 && pressure?.paused != true
        if (enabled) quoted[source]?.let { return it }
        quoteCalls++
        if (large) largeStringQuoteCalls++
        val fragment = JSONObject.quote(source)
        if (!enabled) return fragment
        val cost = source.length.toLong() + fragment.length.toLong()
        // Oversized one-offs must not evict useful results. Small keys and streaming
        // deltas are not admitted at all; access-order eviction protects hot results.
        if (cost > maxRetainedChars.toLong()) return fragment
        while (quoted.size >= maxEntries || retainedChars + cost > maxRetainedChars.toLong()) {
            val entries = quoted.entries.iterator()
            val oldest = entries.next()
            retainedChars -= oldest.key.length.toLong() + oldest.value.length.toLong()
            entries.remove()
        }
        if (!quoteTicket.admit(memory, 2L * (retainedChars + cost))) {
            quoted.clear(); retainedChars = 0
            return fragment
        }
        quoted[source] = fragment
        retainedChars += cost
        return fragment
    }
}
