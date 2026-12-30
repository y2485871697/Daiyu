package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.lang.ref.WeakReference
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.timeline.TimelineAnchor

/** Stable metadata for the lazy historical prefix; no message or presentation payload. */
class ChatHistoryIndex internal constructor(
    internal val conversation: ConversationId,
    internal val rows: List<Row>,
    private val source: WeakReference<SQLiteDatabase>? = null,
    internal val nearLowerBound: Long? = null,
    private val nearUpperBound: Long? = null,
    internal val nearExhausted: Boolean = false,
) {
    // Join only adjacent physical pages from the same database. The checkpoints
    // in the caller still control whether the result belongs to the active visit.
    internal fun prependNear(older: ChatHistoryIndex): ChatHistoryIndex? {
        val db = source?.get() ?: return null
        if (!older.belongsTo(db) || older.conversation != conversation || older.nearUpperBound == null ||
            older.nearUpperBound != nearLowerBound || nearUpperBound == null || older.nearLowerBound == null) return null
        return ChatHistoryIndex(conversation, older.rows + rows, source, older.nearLowerBound, nearUpperBound, older.nearExhausted)
    }
    internal data class Row(val seq: Long, val id: String, val run: String, val role: String,
        val revision: Long, val segments: List<String>, val key: String, val segmentBytes: Long = -1L) {
        fun matches(messageId: String?, segment: Int?, listKey: String?, conversation: ConversationId): Boolean {
            if (listKey == null) {
                if (messageId == null) return false
                if (segments.isEmpty()) return id == messageId && (segment == null || segment == 0)
                var occurrence = 0
                for (i in segments.indices) if (segments[i] == messageId) {
                    if (segment == null || occurrence == segment) return true
                    occurrence++
                }
                return false
            }
            // TimelineAnchor embeds the raw run and source verbatim. These cheap
            // negatives never establish a match: still require the exact framed key.
            if (!listKey.contains(run)) return false
            if (segments.size <= 1) {
                val source = segments.firstOrNull() ?: id
                return listKey.contains(source) && TimelineAnchor(conversation.value, run, source, 0).listKey == listKey
            }
            val occurrences = HashMap<String, Int>()
            for (source in segments) {
                if (!listKey.contains(source)) continue
                val ordinal = occurrences.getOrDefault(source, 0)
                occurrences[source] = ordinal + 1
                if (TimelineAnchor(conversation.value, run, source, ordinal).listKey == listKey) return true
            }
            return false
        }
    }

    internal fun belongsTo(db: SQLiteDatabase) = source?.get() === db

    internal fun prefixSize(before: Long?): Int {
        if (before == null) return 0
        val index = rows.binarySearchBy(before) { it.seq }
        return if (index >= 0) index else -index - 1
    }

    internal companion object {
        fun read(db: SQLiteDatabase, id: ConversationId, previous: ChatHistoryIndex? = null,
            stats: IndexReadStats? = null, cached: ChatHistoryIndex? = null): ChatHistoryIndex =
            checkNotNull(readSnapshot(db, id, previous, stats, null, cached = cached))

        private const val NEAR_ROWS = 4

        fun readNear(db: SQLiteDatabase, id: ConversationId, before: Long, limit: Int = NEAR_ROWS,
            previous: ChatHistoryIndex? = null, transfer: NearDisplaySegments? = null): ChatHistoryIndex? =
            readSnapshot(db, id, previous, transfer?.timing, before, limit, transfer)

        private fun readSnapshot(db: SQLiteDatabase, id: ConversationId, previous: ChatHistoryIndex?,
            stats: IndexReadStats?, before: Long?, limit: Int = NEAR_ROWS,
            transfer: NearDisplaySegments? = null, cached: ChatHistoryIndex? = null): ChatHistoryIndex? {
            require(limit > 0)
            // Never promote uncommitted metadata or share across databases. ChatRowRevision
            // changes on every message mutation, including direct writes and re-insertion.
            val standalone = !db.inTransaction()
            val old = previous?.takeIf { standalone && it.conversation == id && it.source?.get() === db }?.rows
            val hints = cached?.takeIf { standalone && it !== previous && it.conversation == id && it.belongsTo(db) }?.rows
            var at = 0
            // One WAL snapshot for identities and virtual user segments. Skip all segment bodies.
            // Even the near transfer is read-only here: slice backfill and prepared
            // records belong to the later, revision-checked display transaction.
            // Do not reserve the WAL writer for the duration of a segment scan.
            stats.measure(IndexReadStats.Phase.BEGIN) {
                if (standalone && android.os.Build.VERSION.SDK_INT >= 35 && db.isWriteAheadLoggingEnabled)
                    db.beginTransactionReadOnly()
                else db.beginTransactionNonExclusive()
            }
            val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
            val work = app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.INDEX_SCAN
            try {
                probe?.work(work, 1)
                // Casting TEXT to BLOB for length on *every* hot row can still
                // touch the large payload. Fetch the size only on a revision miss.
                checkActive()
                val scratch = SQLiteText.IndexScratch()
                val segmentSize = SQLiteText.historyLengthSql(db)
                val sliced = standalone && before != null && transfer?.useSlices == true
                val inlineSize = old == null && hints == null && !sliced
                val size = if (inlineSize) segmentSize else "-1"
                // A fixed four-row cut can separate a supplementary user from
                // its segmented answer. Grow only across the cut run, by at most
                // eight physical rows, without reading any out-of-window bodies.
                // This is not proof of ownership: the global ambiguity check below
                // still applies to split, non-contiguous and live runs.
                val pageLimit = if (before == null || transfer == null || limit > Int.MAX_VALUE - 8) limit else {
                    val extra = db.rawQuery("SELECT run_id FROM messages WHERE conversation_id=? AND seq<? " +
                        "ORDER BY seq DESC LIMIT 9 OFFSET ${limit - 1}", arrayOf(id.value, before.toString())).use { c ->
                        if (!c.moveToFirst()) return@use 0
                        val run = c.getString(0)
                        var n = 0
                        while (c.moveToNext() && c.getString(0) == run) n++
                        n
                    }
                    if (extra > 0) transfer.boundary = NearDisplaySegments.Boundary.ALIGNED
                    limit + extra
                }
                val physical = stats.measure(IndexReadStats.Phase.ROWS) {
                    val ascending = before == null
                    val boundary = if (ascending) "ORDER BY seq" else "AND seq<? ORDER BY seq DESC LIMIT $pageLimit"
                    val args = if (before == null) arrayOf(id.value) else arrayOf(id.value, before.toString())
                    db.rawQuery("SELECT seq,id,run_id,role,coalesce(r.revision,0),$size " +
                        "FROM messages m LEFT JOIN chat_row_revision r " +
                        "ON r.message_id=m.id WHERE conversation_id=? $boundary", args).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) {
                                checkActive()
                                val seq = cursor.getLong(0)
                                val rowId = cursor.getString(1)
                                val run = cursor.getString(2)
                                val role = cursor.getString(3)
                                val revision = cursor.getLong(4)
                                // Filtered embedded users may be absent from the previous index.
                                if (old != null) {
                                    // Near pages walk DESC, unlike the final ASC validation pass.
                                    if (!ascending) at = old.binarySearchBy(seq) { it.seq }
                                    else while (at < old.size && old[at].seq < seq) at++
                                }
                                fun matches(candidate: Row): Boolean = revision > 0 && candidate.seq == seq &&
                                    candidate.id == rowId && candidate.run == run && candidate.role == role &&
                                    candidate.revision == revision && candidate.segmentBytes >= 0 &&
                                    (candidate.segmentBytes > 2) == candidate.segments.isNotEmpty()
                                val exact = old?.getOrNull(at)?.takeIf { matches(it) }
                                val prior = exact ?: hints?.let { list ->
                                    list.getOrNull(list.binarySearchBy(seq) { it.seq })?.takeIf { matches(it) }
                                }
                                if (prior != null) {
                                    if (stats != null) {
                                        stats.reused++
                                        if (prior.segmentBytes > 2) {
                                            stats.reusedBytes += prior.segmentBytes
                                            if (exact == null) stats.cachedBytes += prior.segmentBytes
                                        }
                                    }
                                    add(prior)
                                } else {
                                    val slice = if (sliced && role == Message.ASSISTANT_ROLE) transfer?.slice(db, rowId, revision) else null
                                    val bytes = slice ?: if (inlineSize) cursor.getLong(5) else db.compileStatement(
                                        "SELECT $segmentSize FROM messages WHERE seq=?").use {
                                        it.bindLong(1, seq); it.simpleQueryForLong()
                                    }
                                    val segments = if (slice != null) listOf(rowId) else if (bytes <= 2) emptyList() else {
                                        if (stats != null) { stats.scannedBytes += bytes; stats.scannedSegments++ }
                                        stats.measure(IndexReadStats.Phase.SEGMENTS) {
                                            val shared = if (standalone && before != null) transfer?.scan(db, rowId, revision, bytes) else null
                                            shared ?: readSegments(db, rowId, bytes, stats, scratch)
                                        }
                                    }
                                    add(Row(seq, rowId, run, role, revision, segments,
                                        TimelineAnchor(id.value, run, segments.firstOrNull() ?: rowId, 0).listKey, bytes))
                                }
                            }
                        }.let { if (ascending) it else it.reversed() }
                    }
                }
                val embeddedUsers = HashSet<Pair<String, String>>()
                for (row in physical) for (i in row.segments.indices) {
                    val segment = row.segments[i]
                    if (segment != row.id) embeddedUsers.add(row.run to segment)
                }
                val rows = if (embeddedUsers.isEmpty()) physical else physical.filterNot {
                    it.role == Message.USER_ROLE && (it.run to it.id) in embeddedUsers
                }
                // The full index suppresses physical users embedded by an owner with the same run.
                // If such an owner may be outside the bounded read, use the normal full path;
                // never publish an approximate suffix or parse those out-of-range bodies here.
                val valid = before == null || rows.isNotEmpty() &&
                    !hasUnseenSegmentOwner(db, id, rows, physical.first().seq, before)
                if (!valid && transfer != null) transfer.boundary = if (rows.isEmpty())
                    NearDisplaySegments.Boundary.EMPTY else NearDisplaySegments.Boundary.AMBIGUOUS
                db.setTransactionSuccessful()
                return if (valid) ChatHistoryIndex(id, rows, if (standalone) WeakReference(db) else null,
                    nearLowerBound = before?.let { physical.first().seq }, nearUpperBound = before,
                    nearExhausted = before != null && physical.size < pageLimit) else null
            } finally {
                try { stats.measure(IndexReadStats.Phase.END) { db.endTransaction() } }
                finally { probe?.work(work, -1) }
            }
        }

        private fun hasUnseenSegmentOwner(db: SQLiteDatabase, id: ConversationId, rows: List<Row>,
            first: Long, before: Long): Boolean {
            val runs = rows.filter { it.role == Message.USER_ROLE }.map { it.run }.distinct()
            if (runs.isEmpty()) return false
            // Keep the SQL bind count bounded even for very deep archives.
            return runs.chunked(256).any { batch ->
                checkActive()
                val placeholders = batch.joinToString(",") { "?" }
                val args = (listOf(id.value) + batch + first.toString() + before.toString()).toTypedArray()
                db.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? AND run_id IN ($placeholders) " +
                    "AND (seq<? OR seq>=?) AND history_segments<>'[]' LIMIT 1", args).use { it.moveToFirst() }
            }
        }

        internal fun readSegments(db: SQLiteDatabase, id: String, bytes: Long, stats: IndexReadStats?,
            scratch: SQLiteText.IndexScratch? = null): List<String> = try {
            SQLiteText.readSegments(db, id, bytes, stats, indexScratch = scratch) { source -> scanIds(source, id) }.orEmpty()
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
        catch (_: Exception) { emptyList() } // Corrupt payload must not hide other indexed owners.

        internal fun scanIds(source: java.io.Reader, id: String): List<String> {
            // android.util.JsonReader.skipValue can still grow a StringBuilder for
            // escaped strings. Gson skips quoted bodies in the reader buffer. Only
            // direct segment IDs and property names are materialized by this scan.
            val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
            reader.beginArray()
            return buildList {
                while (reader.hasNext()) {
                    checkActive()
                    var messageId: String? = null
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "message_id") messageId = reader.nextString()
                        else reader.skipValue()
                    }
                    reader.endObject()
                    val sourceId = requireNotNull(messageId)
                    add(if (sourceId == id) id else sourceId)
                }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
        }

        private fun checkActive() {
            HistoryReadStop.checkActive()
        }
    }
}

/** Per-read counters and wall-clock intervals. No chat identifiers, message bodies or snapshots. */
internal class IndexReadStats(private val timing: Boolean = false) {
    enum class Phase { TOTAL, BEGIN, ROWS, SEGMENTS, SEGMENT_SQL, END }
    private val spans = if (timing) LongArray(Phase.entries.size) else null
    var reused = 0
    var scannedBytes = 0L
    var reusedBytes = 0L
    var cachedBytes = 0L // subset of reusedBytes found outside the explicit previous index
    var scannedSegments = 0
    // A row SELECT on the raw path or the initial cursor chunk on the legacy path.
    var segmentStarts = 0
    var mappedDisplayBytes = 0L // Completed raw display reads, once even on a decoder restart.
    var mappedIndexBytes = 0L // Completed raw descriptor scans only, not projected display reads.

    fun start(): Long? = if (spans != null) System.nanoTime() else null
    fun finish(phase: Phase, started: Long) {
        val sums = checkNotNull(spans)
        sums[phase.ordinal] += System.nanoTime() - started
    }

    fun diagnosticFields(): Array<Pair<String, Any?>> {
        val sums = spans ?: return emptyArray()
        fun ns(phase: Phase) = sums[phase.ordinal]
        // Subtract nested work before rounding to microseconds. Row enumeration includes
        // cursor/length queries and per-row metadata; reader time also includes UTF-8 decoding.
        return arrayOf(
            "index_us" to ns(Phase.TOTAL) / 1_000,
            "index_begin_us" to ns(Phase.BEGIN) / 1_000,
            "index_row_scan_us" to (ns(Phase.ROWS) - ns(Phase.SEGMENTS)) / 1_000,
            "index_segment_sql_us" to ns(Phase.SEGMENT_SQL) / 1_000,
            "index_segment_reader_us" to (ns(Phase.SEGMENTS) - ns(Phase.SEGMENT_SQL)) / 1_000,
            "index_end_us" to ns(Phase.END) / 1_000,
            "index_other_us" to (ns(Phase.TOTAL) - ns(Phase.BEGIN) - ns(Phase.ROWS) - ns(Phase.END)) / 1_000,
            "index_segment_rows" to scannedSegments,
            "index_scan_bytes" to scannedBytes,
            "index_reused_rows" to reused,
        )
    }
}

internal inline fun <T> IndexReadStats?.measure(phase: IndexReadStats.Phase, block: () -> T): T {
    val stats = this ?: return block()
    val started = stats.start() ?: return block()
    try { return block() } finally { stats.finish(phase, started) }
}
