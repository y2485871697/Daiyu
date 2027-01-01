package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea

/** Avoid the API26 CursorWindow row limit without truncating a persisted JSON field. */
internal object SQLiteText {
    // Leave room for row overhead in the default API26 2 MiB CursorWindow.
    internal const val CHUNK_BYTES = 1024 * 1024
    // Independent of the cursor chunk limit. Avoid a full column String +
    // UTF-16 staging array before decoding medium checkpoint JSON trees.
    internal const val CHECKPOINT_STREAM_BYTES = 128 * 1024

    fun read(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        maxBytes: Long = 64L * 1024 * 1024, cancellationSignal: CancellationSignal? = null): String? =
        System.nanoTime().let { started ->
            try { readInternal(db, table, column, key, id, maxBytes, cancellationSignal) }
            finally { RuntimeDiagnostics.slow(RuntimeDiagnostics.Stage.SQL_TEXT_READ, started, 4) }
        }

    private fun readInternal(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        maxBytes: Long, cancellationSignal: CancellationSignal?): String? {
        val initial = firstChunk(db, table, column, key, id, maxBytes, cancellationSignal) ?: return null
        fun cancelled() {
            cancellationSignal?.throwIfCanceled()
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        fun decode(): String {
            // firstChunk already checked the identifier allowlist, SQL byte limit and null.
            // Never change snapshots or replace a signal-aware SQL continuation with an
            // uncancellable statement. Only large, transactional runtime fields qualify.
            if (initial.first > CHUNK_BYTES && cancellationSignal == null &&
                (table == "runtime_checkpoints" || table == "messages" && (column == "blocks" || column == "history_segments" || column == "protocol")) &&
                android.os.Build.VERSION.SDK_INT >= 35 && db.inTransaction()) {
                cancelled()
                return db.createRawStatement("SELECT CAST($column AS BLOB) FROM $table WHERE $key=?").use { query ->
                    query.bindText(1, id)
                    check(query.step() && query.getColumnLength(0).toLong() == initial.first)
                    decodeColumnSlabs(initial.first.toInt(), initial.second, ::cancelled) { slab, offset, count ->
                        query.readColumnBlob(0, slab, 0, count, offset)
                    }
                }
            }
            return decodeChunks(initial.first, initial.second, ::cancelled) { consumed ->
                nextChunk(db, table, column, key, id, cancellationSignal, consumed)
            }
        }
        // Only large fields need a dedicated before/after heap sample. Fixed numeric source
        // categories and byte lengths only: no row identity, SQL content or decoded text.
        if (initial.first < CHUNK_BYTES) return decode()
        return RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
            revision = diagnosticField(table, column), size = initial.first) { decode() }
    }

    private fun newSlab(size: Int, field: Long) = heapSite(HeapSite.NEW_SQL_SLAB, size, field) { ByteArray(size) }

    // The framework SQLite version varies by device. Only use column metadata
    // when the built-in byte count handles multibyte text and embedded NULs.
    // A missing function must never turn a real history read into an empty page.
    @Volatile internal var replayLegacyDb: SQLiteDatabase? = null
    @Volatile private var octets: Boolean? = null
    fun historyLengthSql(db: SQLiteDatabase): String = if (supportsOctets(db))
        "octet_length(history_segments)" else "length(CAST(history_segments AS BLOB))"

    fun supportsOctets(db: SQLiteDatabase): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 35 || db === replayLegacyDb) return false
        return octets ?: try {
            db.compileStatement("SELECT octet_length(char(20013,0,97))").use { it.simpleQueryForLong() == 5L }
                .also { octets = it }
        } catch (_: android.database.sqlite.SQLiteException) { octets = false; false }
    }

    // Pre-35 substr(CAST(... AS BLOB)) re-materializes a large TEXT for
    // every cursor chunk. For a bounded near row only, pin one SQLite copy
    // and use the same strict decoder and cancellation checks as on 35+.
    // No PFD, pointer, or byte witness is kept in a display receipt.
    private fun <T> projectedCopy(db: SQLiteDatabase, id: String, bytes: Int, stats: IndexReadStats?,
        onBudget: (java.io.Reader) -> T, read: (java.io.Reader) -> T): Streamed<T>? {
        fun active() {
            HistoryReadStop.checkActive()
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        active()
        if (!HistoryRange.canMapCopy) return null
        val copy = stats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
            try {
                db.compileStatement("SELECT CAST(history_segments AS BLOB) FROM messages WHERE id=?").use {
                    it.bindString(1, id)
                    it.simpleQueryForBlobFileDescriptor()
                }
            } catch (_: java.io.IOException) { null }
        } ?: return null
        return copy.use { descriptor ->
            active()
            HistoryRange.withCopy(descriptor.fd, bytes, ::active) { small, load ->
                if (stats != null) stats.segmentStarts++
                NearDisplaySegments.onPhase?.invoke("mapped_bytes", bytes.toLong(), 0L)
                val field = diagnosticField("messages", "history_segments")
                RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), bytes.toLong())
                fun pass(project: Boolean, parse: (java.io.Reader) -> T): T {
                    if (project && small != null) {
                        NearDisplaySegments.onPhase?.invoke("compact_bytes", bytes.toLong(), small.size.toLong())
                        return try {
                            readBoundUtf8(small) { input -> parse(input).also { check(input.read() == -1); active() } }
                        } finally { small.fill(0) }
                    }
                    val slab = newSlab(64 * 1024, field)
                    return readSlabs(bytes, slab, ::active, { offset, count -> load(slab, offset, count) }, project, parse)
                }
                val result = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                    revision = field, size = bytes.toLong()) {
                    try { pass(true, read) }
                    catch (_: NearDisplaySegments.BudgetExceeded) { active(); pass(false, onBudget) }
                }
                Streamed(result, null)
            }
        }
    }

    // Index and display both consume the complete, strictly decoded column.
    // Allocated lazily once per index pass, not once per message. A reader,
    // statement and UTF-8 decoder never outlive their column. withSlabReader
    // wipes the buffer even when a row ends with a partial code point.
    internal class IndexScratch {
        val slab by lazy(LazyThreadSafetyMode.NONE) { newSlab(64 * 1024, 3) }
    }

    // The bound comes from this transaction (exact column or whole display row).
    // Never carry a statement or body across the index/display revision check.
    fun <T> readSegments(db: SQLiteDatabase, id: String, bound: Long, stats: IndexReadStats?,
        displayProjection: Boolean = false,
        onBudget: ((java.io.Reader) -> T)? = null,
        indexScratch: IndexScratch? = null,
        read: (java.io.Reader) -> T): T? {
        check(db.inTransaction())
        check(onBudget == null || displayProjection)
        HistoryReadStop.checkActive()
        if (android.os.Build.VERSION.SDK_INT < 35 && db !== replayLegacyDb && displayProjection &&
            onBudget != null && bound in CHUNK_BYTES.toLong()..8L * CHUNK_BYTES) {
            projectedCopy(db, id, bound.toInt(), stats, onBudget, read)?.let { return it.value }
            HistoryReadStop.checkActive()
        }
        // For metadata-only scans the previous sub-MiB path materialized
        // nearly an entire BLOB just to skip it. Keep other callers unchanged.
        val indexOnly = indexScratch != null && !displayProjection && onBudget == null
        // Before API 35 the metadata-only scan used one getBlob array per MiB,
        // and SQLite had to materialize the TEXT again for each continuation.
        // Only an index scan has the exact byte count and its own scratch. Do
        // not compact protocol strings or retain any byte witness here.
        if (indexOnly && android.os.Build.VERSION.SDK_INT < 35 && db !== replayLegacyDb &&
            bound in CHUNK_BYTES.toLong()..HistoryRange.RAW_LIMIT.toLong()) {
            fun active() {
                HistoryReadStop.checkActive()
                if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            }
            rawMessageCopy(db, id, "history_segments", bound, ::active, stats) { size, load ->
                if (stats != null) stats.segmentStarts++
                val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
                probe?.field(3, bound)
                RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = 3L, size = bound) {
                    val slab = checkNotNull(indexScratch).slab
                    // A successful nullable decode must not restart the consumer.
                    val value = readSlabs(size, slab, ::active, { offset, count ->
                        load(slab, offset, count).also { n ->
                            if (offset == 0 && n == count) probe?.firstSlab(3, n, size)
                        }
                    }, read = read)
                    if (stats != null) stats.mappedIndexBytes += bound
                    Streamed(value, null)
                }
            }?.let { return it.value }
            active()
        }
        // A near scan above the compact projection cap used to copy every MiB
        // through CursorWindow, sometimes twice on BudgetExceeded. The ordinary
        // display fallback also did that even when reading the very same field.
        // Pin one *raw* SQL copy per transaction. Keep the 8 MiB native projection
        // limit: only the decoder's private input may be projected here.
        val wideNear = displayProjection && onBudget != null && bound > 8L * CHUNK_BYTES
        val displayRead = !displayProjection && !indexOnly && bound >= CHUNK_BYTES
        if ((wideNear || displayRead) && android.os.Build.VERSION.SDK_INT < 35 &&
            db !== replayLegacyDb && HistoryRange.canMapCopy) {
            fun active() {
                HistoryReadStop.checkActive()
                if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            }
            // The ordinary caller supplies the size of the whole display row,
            // not the size of history_segments. Measure inside this transaction.
            rawMessageCopy(db, id, "history_segments", if (wideNear) bound else null, ::active, stats) { size, load ->
                check(size.toLong() <= bound)
                if (stats != null) stats.segmentStarts++
                val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
                probe?.field(3, size.toLong())
                RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = 3L, size = size.toLong()) {
                    val slab = newSlab(64 * 1024, 3)
                    fun pass(project: Boolean, parse: (java.io.Reader) -> T): T =
                        readSlabs(size, slab, ::active, { offset, count ->
                            load(slab, offset, count).also { n ->
                                if (offset == 0 && n == count) probe?.firstSlab(3, n, size)
                            }
                        }, project, parse)
                    val value = try { pass(wideNear, read) }
                    catch (limit: NearDisplaySegments.BudgetExceeded) {
                        active()
                        // A new strict decoder at byte zero, never the projected bytes.
                        pass(false, onBudget ?: throw limit)
                    }
                    if (stats != null) stats.mappedDisplayBytes += size.toLong()
                    Streamed(value, null)
                }
            }?.let { return it.value }
            active()
        }
        val minimum = if (indexOnly) 64L * 1024 else CHUNK_BYTES.toLong()
        if (android.os.Build.VERSION.SDK_INT < 35 || db === replayLegacyDb || bound !in minimum..64L * CHUNK_BYTES)
            return readStream(db, "messages", "history_segments", "id", id, witnessLimit = 0,
                indexStats = stats, displayProjection = displayProjection, onBudget = onBudget, read = read)?.value
        fun cancelled() {
            if (HistoryReadStop.cancelled() || CheckpointInterrupt.shouldCancel())
                throw java.util.concurrent.CancellationException()
        }
        cancelled()
        if (stats != null) stats.segmentStarts++
        return db.createRawStatement("SELECT CAST(history_segments AS BLOB) FROM messages WHERE id=?").use { query ->
            val size = stats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
                query.bindText(1, id)
                check(query.step())
                query.getColumnLength(0)
            }
            check(size.toLong() in 0L..bound)
            val field = diagnosticField("messages", "history_segments")
            RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), size.toLong())
            fun decode(): T {
                val slab = if (indexOnly) checkNotNull(indexScratch).slab else newSlab(minOf(size, 64 * 1024), field)
                fun pass(project: Boolean, parse: (java.io.Reader) -> T) =
                    readSlabs(size, slab, ::cancelled, { offset, count ->
                        stats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
                            query.readColumnBlob(0, slab, 0, count, offset)
                        }
                    }, project, parse)
                return try { pass(displayProjection, read) }
                catch (limit: NearDisplaySegments.BudgetExceeded) {
                    cancelled()
                    // Fresh strict decoder at byte zero; no second SELECT / BLOB materialization.
                    pass(false, onBudget ?: throw limit)
                }
            }
            if (size < CHUNK_BYTES) decode() else RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                revision = field, size = size.toLong(), work = ::decode)
        }
    }

    // Only the runtime snapshot path has already measured this exact BLOB in
    // the same transaction. No first-chunk copy or whole-column witness on 35+.
    // Never substitute this reader for cancellable queries outside that path.
    internal fun <T> withCheckpointReader(db: SQLiteDatabase, id: String, bytes: Int,
        read: (java.io.Reader) -> T): T {
        check(db.inTransaction())
        require(bytes in CHECKPOINT_STREAM_BYTES..RunCheckpointCodec.MAX_BYTES)
        fun cancelled() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        cancelled()
        val started = System.nanoTime()
        try {
            return RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                revision = diagnosticField("runtime_checkpoints", "payload"), size = bytes.toLong()) {
                if (android.os.Build.VERSION.SDK_INT >= 35) {
                    db.createRawStatement("SELECT CAST(payload AS BLOB) FROM runtime_checkpoints WHERE message_id=?").use { query ->
                        query.bindText(1, id)
                        check(query.step() && query.getColumnLength(0).toLong() == bytes.toLong())
                        RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(5, bytes.toLong())
                        val slab = newSlab(64 * 1024, 5)
                        readSlabs(bytes, slab, ::cancelled, { offset, count ->
                            query.readColumnBlob(0, slab, 0, count, offset).also { n ->
                                if (offset == 0 && n == count && n < bytes)
                                    RuntimeDiagnostics.checkpointPressure?.visitProbe?.firstSlab(5, n, bytes)
                            }
                        }, read = read)
                    }
                } else {
                    val (length, first) = checkNotNull(firstChunk(db, "runtime_checkpoints", "payload",
                        "message_id", id, bytes.toLong(), null))
                    check(length == bytes.toLong())
                    chunkReader(length, first, ::cancelled) { offset ->
                        nextChunk(db, "runtime_checkpoints", "payload", "message_id", id, null, offset)
                    }.use { source -> read(source).also { check(source.read() == -1); cancelled() } }
                }
            }
        } finally { RuntimeDiagnostics.slow(RuntimeDiagnostics.Stage.SQL_TEXT_READ, started, 4) }
    }

    // Strict readers and byte proofs only. The optional size is from this field in
    // this transaction. It selects a path, never a match. Native code also checks
    // the exact descriptor size before mapping. Never catch consumer failures:
    // null means no consumer ran, so the existing cursor path may safely take over.
    internal fun <T : Any> rawMessageCopy(db: SQLiteDatabase, id: String, column: String,
        measured: Long?, active: () -> Unit, stats: IndexReadStats? = null,
        consume: (Int, (ByteArray, Int, Int) -> Int) -> T): T? {
        if (android.os.Build.VERSION.SDK_INT >= 35 || db === replayLegacyDb) return null
        check(db.inTransaction() && (column == "blocks" || column == "protocol" || column == "history_segments"))
        active()
        val bytes = measured ?: db.compileStatement(
            "SELECT coalesce(length(CAST($column AS BLOB)),0) FROM messages WHERE id=?").use {
            it.bindString(1, id)
            it.simpleQueryForLong()
        }
        active()
        if (bytes !in CHUNK_BYTES.toLong()..HistoryRange.RAW_LIMIT.toLong() || !HistoryRange.canMapCopy) return null
        val window = RuntimeDiagnostics.checkpointPressure?.sendWindow
        window?.rawAttempts?.incrementAndGet()
        val start = if (window != null) System.nanoTime() else 0L
        val copy = stats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
            try {
                db.compileStatement("SELECT CAST($column AS BLOB) FROM messages WHERE id=?").use {
                    it.bindString(1, id)
                    it.simpleQueryForBlobFileDescriptor()
                }
            } catch (_: java.io.IOException) { null }
        } ?: return null
        return copy.use { descriptor ->
            HistoryRange.withRawCopy(descriptor.fd, bytes.toInt(), active) { load ->
                val opened = if (window != null) System.nanoTime() else 0L
                window?.rawOpenNs?.addAndGet(opened - start)
                window?.rawCopies?.incrementAndGet()
                window?.rawBytes?.addAndGet(bytes)
                try { consume(bytes.toInt(), load).also { active() } }
                finally { window?.rawConsumeNs?.addAndGet(System.nanoTime() - opened) }
            }
        }
    }

    // Only the ordinary message decoder has already measured this precise field in
    // its transaction. The index, cancellable readers and receipt folding keep their
    // own contracts. Never substitute a parsed tree for the persisted byte witness.
    internal fun <T> readMeasuredHistory(db: SQLiteDatabase, id: String, bytes: Long, witnessLimit: Long,
        read: (java.io.Reader) -> T): Streamed<T> {
        check(db.inTransaction())
        require(bytes in CHUNK_BYTES.toLong()..64L * CHUNK_BYTES)
        fun cancelled() {
            if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled())
                throw java.util.concurrent.CancellationException()
        }
        if (android.os.Build.VERSION.SDK_INT < 35 || db === replayLegacyDb) {
            rawMessageCopy(db, id, "history_segments", bytes, ::cancelled) { size, load ->
                val field = diagnosticField("messages", "history_segments")
                RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), bytes)
                RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = field, size = bytes) {
                    streamHistorySlabs(size, witnessLimit, ::cancelled, load, read)
                }
            }?.let { return it }
            return requireNotNull(readStream(db, "messages", "history_segments", "id", id, witnessLimit, read = read))
        }
        cancelled()
        return db.createRawStatement("SELECT CAST(history_segments AS BLOB) FROM messages WHERE id=?").use { query ->
            query.bindText(1, id)
            check(query.step() && query.getColumnLength(0).toLong() == bytes)
            val field = diagnosticField("messages", "history_segments")
            RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), bytes)
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = field, size = bytes) {
                streamHistorySlabs(bytes.toInt(), witnessLimit, ::cancelled, { slab, offset, count ->
                    query.readColumnBlob(0, slab, 0, count, offset)
                }, read)
            }
        }
    }

    internal fun <T> streamHistorySlabs(length: Int, witnessLimit: Long, checkCancelled: () -> Unit,
        load: (ByteArray, Int, Int) -> Int, read: (java.io.Reader) -> T): Streamed<T> {
        require(length in CHUNK_BYTES..64 * CHUNK_BYTES)
        checkCancelled()
        val witness = if (length.toLong() <= witnessLimit)
            heapSite(HeapSite.NEW_HISTORY_WITNESS, length, 3) { ByteArray(length) } else null
        if (witness != null) Dmr.observe(DmrArea.SQL, witness.size.toLong())
        val slab = heapSite(HeapSite.NEW_HISTORY_SLAB, 64 * 1024, 3) { ByteArray(64 * 1024) }
        RuntimeDiagnostics.checkpointPressure?.let { counters ->
            counters.measuredHistorySlabBytes.addAndGet(slab.size.toLong())
            if (witness != null) counters.measuredHistoryWitnessBytes.addAndGet(length.toLong())
        }
        val value = readSlabs(length, slab, checkCancelled, { offset, count ->
            val n = load(slab, offset, count)
            check(n == count)
            witness?.let { slab.copyInto(it, offset, 0, n) }
            n
        }, read = read)
        // readSlabs requires strict UTF-8 through EOF and wipes the scratch even on failure.
        return Streamed(value, witness)
    }

    // DisplayOwnerBlocks holds the same raw, unprojected descriptor through
    // comparison and fallback. No cursor restart and no prefix from the proposal.
    internal fun <T : Any> decodeMappedBlocks(bytes: Int, active: () -> Unit,
        load: (ByteArray, Int, Int) -> Int, read: (java.io.Reader) -> T): T =
        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = 1L, size = bytes.toLong()) {
            val slab = newSlab(64 * 1024, 1L)
            readSlabs(bytes, slab, active, { offset, count -> load(slab, offset, count) }, read = read)
        }

    // A window knows the size of the whole row, not each owner column. Check the
    // exact length on the pinned statement, then consume only a bounded slab.
    internal fun <T : Any> readWindowColumn(db: SQLiteDatabase, id: String, column: String,
        read: (java.io.Reader) -> T): T {
        check(db.inTransaction() && (column == "blocks" || column == "protocol"))
        fun active() {
            if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled())
                throw java.util.concurrent.CancellationException()
        }
        active()
        if (android.os.Build.VERSION.SDK_INT < 35 || db === replayLegacyDb)
            return requireNotNull(withReader(db, "messages", column, "id", id, read))
        return db.createRawStatement("SELECT CAST($column AS BLOB) FROM messages WHERE id=?").use { query ->
            query.bindText(1, id)
            check(query.step())
            val size = query.getColumnLength(0)
            require(size in 1..64 * CHUNK_BYTES)
            val field = diagnosticField("messages", column)
            RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), size.toLong())
            fun decode(): T {
                val slab = readerSlab(size, field)
                return readSlabs(size, slab, ::active, { offset, count ->
                    query.readColumnBlob(0, slab, 0, count, offset)
                }, read = read)
            }
            if (size < CHUNK_BYTES) decode() else RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                revision = field, size = size.toLong(), work = ::decode)
        }
    }

    /** Stream from the same transaction; an optional bounded byte witness is filled as chunks arrive. */
    fun <T> withReader(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        read: (java.io.Reader) -> T): T? = withReader(db, table, column, key, id, null, read)

    fun <T> withReader(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        cancellationSignal: CancellationSignal?, read: (java.io.Reader) -> T): T? {
        // Plain decodes and both pre/post-insert comparisons have no byte witness.
        // Pin one SQL row per column; repeated substr(CAST(...)) otherwise reloads
        // the entire large field for every MiB. Never share a cursor across writes.
        if (db === replayLegacyDb || cancellationSignal != null || table != "messages" || key != "id" ||
            (column != "blocks" && column != "protocol" && column != "history_segments")) {
            return readStream(db, table, column, key, id, 0, cancellationSignal, read = read)?.value
        }
        check(db.inTransaction())
        fun active() {
            if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled())
                throw java.util.concurrent.CancellationException()
        }
        active()
        if (android.os.Build.VERSION.SDK_INT < 35) {
            rawMessageCopy(db, id, column, null, ::active) { size, load ->
                val field = diagnosticField(table, column)
                RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), size.toLong())
                RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = field, size = size.toLong()) {
                    val slab = readerSlab(size, field)
                    // A nullable decode result is distinct from an unavailable mapping.
                    Streamed(withSlabReader(size, slab, ::active, { offset, count ->
                        load(slab, offset, count)
                    }, false, read), null)
                }
            }?.let { return it.value }
            return readStream(db, table, column, key, id, 0, cancellationSignal, read = read)?.value
        }
        return db.createRawStatement("SELECT CAST($column AS BLOB), $column IS NULL FROM messages WHERE id=?").use { q ->
            q.bindText(1, id)
            check(q.step())
            if (q.getColumnInt(1) != 0) return@use null
            val size = q.getColumnLength(0)
            require(size in 0..64 * CHUNK_BYTES) { "单个文本字段超过64MiB读取上限" }
            val field = diagnosticField(table, column)
            RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), size.toLong())
            fun decode(): T {
                val slab = readerSlab(size, field)
                // Like the chunk reader, comparisons may reject a prefix early.
                // Only the caller's strict parser can establish an exact match.
                return withSlabReader(size, slab, ::active, { offset, count ->
                    q.readColumnBlob(0, slab, 0, count, offset)
                }, false, read)
            }
            if (size < CHUNK_BYTES) decode() else RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                revision = field, size = size.toLong(), work = ::decode)
        }
    }

    // Ordinary owner/context readers have no page-alignment requirement.
    // Measured witnesses and matched-column folds retain their fixed widths.
    private fun readerSlab(bytes: Int, field: Long): ByteArray {
        val limit = if (bytes <= 8192) bytes else Dmr.chunkBytes(minOf(bytes, 64 * 1024))
        return newSlab(limit, field)
    }

    /** Same transactional snapshot, UTF-8 size budget and chunk boundary as withReader. */
    fun <T> withUtf8Bytes(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        checkCancelled: () -> Unit, cancellationSignal: CancellationSignal? = null,
        read: (java.io.InputStream) -> T): T? {
        check(db.inTransaction())
        checkCancelled()
        val (length, first) = firstChunk(db, table, column, key, id, 64L * 1024 * 1024, cancellationSignal) ?: return null
        fun work() = chunkInput(length, first, {
            checkCancelled()
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }) { offset -> nextChunk(db, table, column, key, id, cancellationSignal, offset) }.use(read)
        return if (length < CHUNK_BYTES) work() else RuntimeDiagnostics.measure(
            RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = diagnosticField(table, column), size = length, work = ::work)
    }

    internal data class Streamed<T>(val value: T, val witness: ByteArray?,
        val foldedHistory: PackedSqlBytes? = null)
    internal fun <T> readStream(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        witnessLimit: Long, cancellationSignal: CancellationSignal? = null,
        maxBytes: Long = 64L * 1024 * 1024,
        beginHistory: (() -> PackedSqlBytes.Encoder.MatchedColumn)? = null,
        indexStats: IndexReadStats? = null,
        displayProjection: Boolean = false,
        onBudget: ((java.io.Reader) -> T)? = null,
        read: (java.io.Reader) -> T): Streamed<T>? {
        check(db.inTransaction())
        check(onBudget == null || displayProjection && cancellationSignal == null)
        check(!displayProjection || (table == "messages" && column == "history_segments" &&
            key == "id" && witnessLimit == 0L && beginHistory == null))
        check(beginHistory == null || (table == "messages" && column == "history_segments" &&
            key == "id" && witnessLimit == 0L && cancellationSignal == null))
        if (indexStats != null) indexStats.segmentStarts++
        val (length, first) = indexStats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
            firstChunk(db, table, column, key, id, maxBytes, cancellationSignal)
        } ?: return null
        val witness = if (length in 1..witnessLimit)
            heapSite(HeapSite.NEW_SQL_WITNESS, length.toInt(), diagnosticField(table, column)) { ByteArray(length.toInt()) } else null
        witness?.let { Dmr.observe(DmrArea.SQL, it.size.toLong()); first.copyInto(it) }
        // Keep the exact SQL spelling, not a re-encoding of the parsed row. Only
        // the original strict reader can finish this read, including its EOF.
        val fold = if (length in CHUNK_BYTES.toLong()..(4L * CHUNK_BYTES)) beginHistory?.invoke() else null
        var packed = fold?.append(first, 0L, first.size, first.size.toLong() == length)
        fun pass(project: Boolean, parse: (java.io.Reader) -> T): T = run {
            chunkReader(length, first, {
                cancellationSignal?.throwIfCanceled()
                if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled())
                    throw java.util.concurrent.CancellationException()
            }, project) { consumed ->
                indexStats.measure(IndexReadStats.Phase.SEGMENT_SQL) {
                    nextChunk(db, table, column, key, id, cancellationSignal, consumed)
                }.also { part ->
                    witness?.let { part.copyInto(it, consumed.toInt()) }
                    if (fold != null) packed = fold.append(part, consumed, part.size, consumed + part.size == length)
                }
            }.use { source -> parse(source).also {
                if (witness != null || fold != null || onBudget != null) check(source.read() == -1)
                cancellationSignal?.throwIfCanceled()
                SendHistoryRead.checkInterrupted()
            } }
        }
        fun decode(): T = try { pass(displayProjection, read) }
        catch (limit: NearDisplaySegments.BudgetExceeded) {
            if (HistoryReadStop.cancelled() || CheckpointInterrupt.shouldCancel())
                throw java.util.concurrent.CancellationException()
            // Projection compacts decoder-owned bytes only. Reuse the unmodified
            // first cursor chunk; any later chunks still come from this transaction.
            pass(false, onBudget ?: throw limit)
        }
        val result = if (length < CHUNK_BYTES) decode() else RuntimeDiagnostics.measure(
            RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = diagnosticField(table, column), size = length, work = ::decode)
        return Streamed(result, witness, packed?.takeIf { it.size.toLong() == length })
    }

    // A transaction-local native BLOB is consumed through one reusable, page-aligned
    // slab. Read-ahead is not evidence of a complete decode: the strict reader must
    // also reach EOF. Neither the unused suffix nor a partial fold can escape.
    internal fun <T> readHistorySlab(length: Int, slab: ByteArray, fold: PackedSqlBytes.Encoder.MatchedColumn,
        checkCancelled: () -> Unit, load: (offset: Int, count: Int) -> Int,
        read: (java.io.Reader) -> T): Streamed<T> {
        require(length in CHUNK_BYTES..4 * CHUNK_BYTES && slab.size == 64 * 1024)
        var packed: PackedSqlBytes? = null
        val value = readSlabs(length, slab, checkCancelled, { offset, count ->
            val n = load(offset, count)
            check(n == count)
            if (offset == 0 && n < length) RuntimeDiagnostics.checkpointPressure?.visitProbe?.firstSlab(3, n, length)
            packed = fold.append(slab, offset.toLong(), count, offset + count == length)
            n
        }, read = read)
        return Streamed(value, null, packed?.takeIf { it.size == length })
    }

    private fun <T> readSlabs(length: Int, slab: ByteArray, checkCancelled: () -> Unit,
        load: (Int, Int) -> Int, displayProjection: Boolean = false, read: (java.io.Reader) -> T): T =
        withSlabReader(length, slab, checkCancelled, load, displayProjection) { source ->
            read(source).also { check(source.read() == -1) }
        }

    private fun <T> withSlabReader(length: Int, slab: ByteArray, checkCancelled: () -> Unit,
        load: (Int, Int) -> Int, displayProjection: Boolean, read: (java.io.Reader) -> T): T {
        val input = object : java.io.InputStream() {
            private var consumed = 0
            private var position = 0
            private var end = 0
            private val single = ByteArray(1)
            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
            override fun read(target: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > target.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                checkCancelled()
                if (consumed == length) return -1
                if (position == end) {
                    end = minOf(slab.size, length - consumed)
                    check(load(consumed, end) == end)
                    position = 0
                }
                val n = minOf(len, end - position)
                slab.copyInto(target, off, position, position + n)
                position += n
                consumed += n
                return n
            }
        }
        val loan = if (slab.size >= 8192) Dmr.track(DmrArea.SQL, slab.size.toLong()) else null
        return try {
            java.io.InputStreamReader(if (displayProjection) HistoryRange.displayInput(input) else input, strictDecoder()).use { source ->
                read(source).also { checkCancelled() }
            }
        } finally {
            slab.fill(0)
            loan?.close()
        }
    }

    // The native statement stays on a single row. A sizing pass over its bytes
    // avoids a UTF-16 builder reserved for the entire UTF-8 byte length. The
    // second pass is the only decoder; a predicted size never proves validity.
    internal fun decodeColumnSlabs(length: Int, first: ByteArray, checkCancelled: () -> Unit,
        load: (ByteArray, Int, Int) -> Int): String {
        require(length in (CHUNK_BYTES + 1)..(64 * CHUNK_BYTES) && first.size == CHUNK_BYTES)
        val slab = newSlab(64 * 1024, 0)
        var ascii = true
        fun savings(bytes: ByteArray, n: Int): Int {
            val saved = utf16Savings(bytes, n, checkCancelled, signalAscii = true)
            if (saved < 0) return 0
            ascii = false
            return saved
        }
        val units = try {
            var count = length - savings(first, first.size)
            var offset = first.size
            while (offset < length) {
                checkCancelled()
                val n = minOf(slab.size, length - offset)
                check(load(slab, offset, n) == n)
                count -= savings(slab, n)
                offset += n
            }
            checkCancelled()
            if (count < 0) throw java.nio.charset.MalformedInputException(1)
            count
        } finally { slab.fill(0) }
        val work = if (ascii) units else 2 * units
        val owner = Dmr.owner()
        return Dmr.track(DmrArea.SQL, work.toLong(), owner).use {
            // The second pass is still mandatory, including strict UTF-8
            // and exact EOF. A sizing scan grants no authority over input.
            val output = DmrHistoryOutput(units, ascii)
            val chars = CharArray(8192)
            readSlabs(length, slab, checkCancelled, { offset, count ->
                if (offset < first.size) {
                    first.copyInto(slab, 0, offset, offset + count)
                    count
                } else load(slab, offset, count)
            }) { reader ->
                var at = 0
                while (at < units) {
                    checkCancelled()
                    val n = reader.read(chars, 0, minOf(chars.size, units - at))
                    if (n <= 0) throw java.nio.charset.MalformedInputException(1)
                    if (ascii) for (i in 0 until n) {
                        if (chars[i].code >= 128) throw java.nio.charset.MalformedInputException(1)
                    }
                    output.append(chars, n)
                    at += n
                }
                if (reader.read() != -1) throw java.nio.charset.MalformedInputException(1)
            }
            heapSite(HeapSite.WORK_SQL_STRING, work) { output.string() }.also {
                Dmr.observe(DmrArea.SQL, work.toLong(), owner)
                checkCancelled()
            }
        }
    }

    private fun firstChunk(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        maxBytes: Long, cancellationSignal: CancellationSignal?): Pair<Long, ByteArray>? {
        cancellationSignal?.throwIfCanceled()
        require(table == "messages" && key == "id" && column in setOf("blocks", "protocol", "history_segments", "error") ||
            (table == "runtime_checkpoints" || table == "runtime_history_frames") && key == "message_id" && column == "payload" ||
            table == "message_video_inputs" && key == "message_id" && column == "payload" ||
            table in setOf("message_display", "prepared_chat_display") && key == "message_id" && column == "payload" ||
            table in setOf("composer", "conversations") && key == "id" && column == "draft")
        require(maxBytes in 1..(64L * 1024 * 1024))
        return db.rawQuery("SELECT length(CAST($column AS BLOB)),substr(CAST($column AS BLOB),1,$CHUNK_BYTES) FROM $table WHERE $key=?",
            arrayOf(id), cancellationSignal).use {
            check(it.moveToFirst())
            if (it.isNull(0)) null else {
                val length = it.getLong(0)
                require(length in 0..maxBytes) {
                    // A field can exceed its own cap well before the whole backup does.
                    // Report the actual bound without including any row identity or text.
                    val mib = 1024L * 1024
                    val limit = if (maxBytes % mib == 0L) "${maxBytes / mib}MiB" else "$maxBytes 字节"
                    "单个文本字段超过${limit}读取上限"
                }
                RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(diagnosticField(table, column).toInt(), length)
                length to if (length == 0L) ByteArray(0) else heapSite(HeapSite.NEW_SQL_FIRST_BLOB,
                    minOf(length.toInt(), CHUNK_BYTES), diagnosticField(table, column)) { it.getBlob(1) }
            }
        }
    }

    private fun nextChunk(db: SQLiteDatabase, table: String, column: String, key: String, id: String,
        cancellationSignal: CancellationSignal?, consumed: Long): ByteArray =
        db.rawQuery("SELECT substr(CAST($column AS BLOB),?,$CHUNK_BYTES) FROM $table WHERE $key=?",
            arrayOf((consumed + 1).toString(), id), cancellationSignal).use {
            check(it.moveToFirst())
            heapSite(HeapSite.NEW_SQL_NEXT_BLOB, -1, diagnosticField(table, column)) { it.getBlob(0) }
        }

    // Stable diagnostic codes (revision_or_count), not schema identifiers from user input.
    internal fun diagnosticField(table: String, column: String): Long = when (table) {
        "messages" -> when (column) {
            "blocks" -> 1L
            "protocol" -> 2L
            "history_segments" -> 3L
            "error" -> 4L
            else -> 0L
        }
        "runtime_checkpoints" -> 5L
        "message_display" -> 6L
        "message_video_inputs" -> 7L
        "composer" -> 8L
        "conversations" -> 9L
        "runtime_history_frames" -> 10L
        "prepared_chat_display" -> 11L
        else -> 0L
    }

    // Decode a whole, SQL-proven writer buffer. Increase the readable limit, not
    // the array: a split code point remains at the original decoder position.
    internal fun decodeBoundUtf8(bytes: ByteArray): String = decodeSingleBlob(bytes) {
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
    }

    private fun utf16Savings(bytes: ByteArray, length: Int, checkCancelled: () -> Unit,
        signalAscii: Boolean = false, input: java.nio.ByteBuffer = java.nio.ByteBuffer.wrap(bytes)): Int {
        var savings = 0
        var ascii = true
        var at = 0
        while (at < length) {
            checkCancelled()
            val end = at + minOf(8192, length - at)
            // Absolute reads leave the strict decoder's position at zero. The
            // high-bit mask is lane-local and independent of byte order. 11xxxxxx
            // saves one unit; 111xxxxx saves one more. Neither proves validity.
            val high = 0x0101010101010101L shl 7
            while (at <= end - 8) {
                val word = input.getLong(at)
                at += 8
                if ((word and high) == 0L) continue
                ascii = false
                val leads = word and (word shl 1) and high
                savings += java.lang.Long.bitCount(leads) + java.lang.Long.bitCount(leads and (word shl 2))
            }
            while (at < end) {
                val c = bytes[at++].toInt()
                if (c < 0) {
                    ascii = false
                    if (c >= -32) savings += 2 else if (c >= -64) savings++
                }
            }
        }
        return if (signalAscii && ascii) -1 else savings
    }

    // A medium cursor blob is often almost entirely ASCII. Avoid a second
    // input-sized UTF-16 scratch; no non-ASCII input bypasses strict decoding.
    private const val MEASURE_FROM = 4096

    private fun decodeSingleBlob(bytes: ByteArray, checkCancelled: () -> Unit): String {
        checkCancelled()
        // This SQL-proven array is private and never recycled. For valid UTF-8 each
        // 2-byte lead saves one UTF-16 unit, 3- and 4-byte leads save two. Only
        // all-ASCII input is unconditionally valid; every other input still goes
        // through the strict decoder, including truncated and overlong sequences.
        var units = bytes.size
        // Reuse the same wrapper for the sizing scan and strict decode. Creating
        // a second ByteBuffer here erased the small but real savings for nearly-ASCII text.
        val input = java.nio.ByteBuffer.wrap(bytes)
        if (bytes.size >= MEASURE_FROM) {
            val savings = utf16Savings(bytes, bytes.size, checkCancelled, signalAscii = true, input = input)
            if (savings >= 0) units -= savings
            checkCancelled()
            if (savings == -1) return heapSite(HeapSite.WORK_SQL_STRING, bytes.size) {
                String(bytes, Charsets.UTF_8)
            }.also { checkCancelled() }
            // Corrupt input can predict too little space. Never accept it as a prefix.
            if (units < 0) throw java.nio.charset.MalformedInputException(1)
        }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val output = heapSite(HeapSite.NEW_SQL_CHARS, units * 2) { java.nio.CharBuffer.allocate(units) }
        var end = 0
        do {
            checkCancelled()
            end += minOf(8192, bytes.size - end)
            input.limit(end)
            val result = decoder.decode(input, output, end == bytes.size)
            if (result.isOverflow) throw java.nio.charset.MalformedInputException(1)
            if (!result.isUnderflow) result.throwException()
        } while (end < bytes.size)
        // A platform decoder may leave an incomplete sequence unread or
        // report it on flush. Both are invalid input, not a state failure.
        if (input.hasRemaining()) throw java.nio.charset.MalformedInputException(input.remaining())
        val finalResult = decoder.flush(output)
        if (finalResult.isOverflow) throw java.nio.charset.MalformedInputException(1)
        if (!finalResult.isUnderflow) finalResult.throwException()
        checkCancelled()
        output.flip()
        return heapSite(HeapSite.WORK_SQL_STRING, units * 2) { output.toString() }.also { checkCancelled() }
    }

    // Each unread byte costs at most one UTF-16 unit. Charge the lead of a
    // split scalar to the prefix, including its savings; the continuation
    // bytes are included in length. Never fetch a second copy to size a field.
    // This is allocation sizing only: chunkReader still validates every byte.
    internal fun chunkCapacity(length: Int, first: ByteArray, checkCancelled: () -> Unit): Int {
        require(length > first.size)
        val capacity = length - utf16Savings(first, first.size, checkCancelled)
        checkCancelled()
        if (capacity < 0) throw java.nio.charset.MalformedInputException(1)
        return capacity
    }

    internal fun decodeChunks(length: Long, first: ByteArray, checkCancelled: () -> Unit,
        load: (Long) -> ByteArray): String {
        check(first.size.toLong() == minOf(length, CHUNK_BYTES.toLong()))
        checkCancelled()
        if (length <= CHUNK_BYTES) {
            // first is a private SQLite blob, never a loan. Avoid an input-sized
            // UTF-16 scratch for large ASCII and multi-byte JSON columns.
            val text = if (length >= MEASURE_FROM) decodeSingleBlob(first, checkCancelled) else
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(first)).toString()
            checkCancelled()
            return text
        }
        // With a cursor there is no pinned statement for a sizing pass.
        // Each continuation is read once. Stage decoded runs instead of
        // reserving one UTF-16 unit per remaining UTF-8 BYTE for the builder.
        return chunkReader(length, first, checkCancelled, load = load).use { reader ->
            val chars = CharArray(8192)
            DmrHistoryText(DmrArea.SQL, Dmr.owner(), checkCancelled).use { result ->
                while (true) {
                    checkCancelled()
                    val count = reader.read(chars)
                    if (count == -1) break
                    result.append(chars, 0, count)
                }
                result.finish(chars, 0)
            }
        }
    }

    // Avoid an 8 KiB stream buffer for tiny records. Larger cursor blobs are
    // borrowed only for the duration of the parse; the original bytes remain intact.
    internal fun <T> readBoundUtf8(bytes: ByteArray, read: (java.io.Reader) -> T): T {
        if (bytes.size <= 4096) return decodeBoundUtf8(bytes).reader().use(read)
        return chunkReader(bytes.size.toLong(), bytes, {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }) { error("Expected a single cursor blob") }.use(read)
    }

    private fun chunkReader(length: Long, first: ByteArray, checkCancelled: () -> Unit,
        displayProjection: Boolean = false,
        load: (Long) -> ByteArray): java.io.Reader {
        val source = chunkInput(length, first, checkCancelled, load)
        val decoder = strictDecoder()
        if (!displayProjection) return java.io.InputStreamReader(source, decoder)
        return java.io.InputStreamReader(HistoryRange.displayInput(source), decoder)
    }

    private fun strictDecoder() = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)

    private val EMPTY = ByteArray(0)

    private fun chunkInput(length: Long, first: ByteArray, checkCancelled: () -> Unit,
        load: (Long) -> ByteArray): java.io.InputStream {
        check(first.size.toLong() == minOf(length, CHUNK_BYTES.toLong()))
        return object : java.io.InputStream() {
            private var consumed = 0L
            private var part = first
            private var offset = 0
            private val one = ByteArray(1)
            private val loan = if (first.size >= 8192) Dmr.track(DmrArea.SQL, first.size.toLong()) else null
            override fun close() {
                loan?.close()
                part = EMPTY
            }
            override fun read(): Int {
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
            }
            override fun read(target: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > target.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                checkCancelled()
                if (consumed == length) return -1
                if (offset == part.size) {
                    // Do not pin the previous getBlob array during a cursor refill.
                    part = EMPTY
                    loan?.resize(minOf(length - consumed, CHUNK_BYTES.toLong()))
                    part = load(consumed)
                    check(part.size.toLong() == minOf(length - consumed, CHUNK_BYTES.toLong()))
                    offset = 0
                }
                val count = minOf(len, part.size - offset)
                part.copyInto(target, off, offset, offset + count)
                offset += count
                consumed += count
                return count
            }
        }
    }
}
