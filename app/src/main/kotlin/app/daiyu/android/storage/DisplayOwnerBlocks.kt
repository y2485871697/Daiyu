package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.Message
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray

/** A large display miss must not turn a whole SQL column into both a CharArray
 * and a String next to the already decoded segments. Nothing here authorizes
 * a provider, action or media read. The caller still decodes both trees. */
internal object DisplayOwnerBlocks {
    fun read(db: SQLiteDatabase, id: String, terminalSegments: JSONArray?): JSONArray {
        check(db.inTransaction())
        HistoryReadStop.checkActive()
        val candidate = terminalSegments?.let { ordered(id, it) }
        fun decode(source: java.io.Reader): JSONArray {
            val leaves = CheckpointReadStrings(null)
            if (candidate != null) for (i in 0 until candidate.length()) {
                val block = candidate.getJSONObject(i)
                (block.opt("text") as? String)?.let(leaves::add)
                (block.opt("arguments") as? String)?.let(leaves::add)
                (block.opt("result") as? String)?.let(leaves::add)
            }
            val input = HistoryStringReader(source, HistoryStringReader.Scratch(checkpoint = leaves, windowColumn = true))
            val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
            val value = readJsonValue(reader, 0, Int.MAX_VALUE, input::restore, preserveInt = true) as JSONArray
            require(reader.peek() == JsonToken.END_DOCUMENT)
            input.finish()
            HistoryReadStop.checkActive()
            return value
        }
        if (candidate != null) {
            // Old Android otherwise copies a MiB through CursorWindow on every
            // continuation, even when the owner is identical. Compare the exact
            // bytes; on a miss restart a strict decoder on this very same copy.
            if (android.os.Build.VERSION.SDK_INT < 35 && HistoryRange.canMapCopy) {
                fun active() {
                    HistoryReadStop.checkActive()
                    if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
                }
                SQLiteText.rawMessageCopy(db, id, "blocks", null, ::active) { bytes, load ->
                    RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(1, bytes.toLong())
                    val equal = heapSite(HeapSite.WORK_DISPLAY_COMPARE, -1, 1) {
                        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF, revision = 1, size = bytes.toLong()) {
                            val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
                            val expected = heapSite(HeapSite.NEW_SQL_SLAB, 65536, 1) { ByteArray(65536) }
                            val actual = heapSite(HeapSite.NEW_SQL_SLAB, 65536, 1) { ByteArray(65536) }
                            try {
                                writer.matchesChunks(candidate, expected, ::active) { offset, count, last ->
                                    active()
                                    if (offset + count > bytes || last != (offset + count == bytes.toLong())) return@matchesChunks false
                                    check(load(actual, offset.toInt(), count) == count)
                                    // Range-based Arrays.equals isn't available on all legacy APIs.
                                    if (count == actual.size) actual.contentEquals(expected) else {
                                        for (i in 0 until count) if (actual[i] != expected[i]) return@matchesChunks false
                                        true
                                    }
                                }
                            } finally { actual.fill(0); expected.fill(0) }
                        }
                    }
                    active()
                    if (equal) candidate else heapSite(HeapSite.WORK_DISPLAY_STREAM, -1, 1) {
                        SQLiteText.decodeMappedBlocks(bytes, ::active, load, ::decode)
                    }
                }?.let { return it }
            }
            if (heapSite(HeapSite.WORK_DISPLAY_COMPARE, -1, 1) { matches(db, id, candidate) }) return candidate
        }
        return heapSite(HeapSite.WORK_DISPLAY_STREAM, -1, 1) {
            SQLiteText.readWindowColumn(db, id, "blocks", ::decode)
        }
    }

    // No concatenated text. Keep block order, omit user supplements from the
    // proposal, and check every short sibling too. Size is only a cost filter.
    private fun ordered(id: String, segments: JSONArray): JSONArray? {
        val blocks = JSONArray()
        var chars = 0L
        for (i in 0 until segments.length()) {
            HistoryReadStop.checkActive()
            val segment = segments.optJSONObject(i) ?: return null
            if (segment.opt("role") == Message.USER_ROLE) continue
            if (segment.opt("role") != Message.ASSISTANT_ROLE || segment.opt("message_id") != id) return null
            val part = segment.optJSONArray("blocks") ?: return null
            if (part.length() > MessageHistoryCodec.MAX_BLOCKS - blocks.length()) return null
            for (j in 0 until part.length()) {
                val block = part.optJSONObject(j) ?: return null
                when (block.opt("type")) {
                    "text" -> chars += (block.opt("text") as? String)?.length ?: 0
                    "tool" -> {
                        chars += (block.opt("arguments") as? String)?.length ?: 0
                        chars += (block.opt("result") as? String)?.length ?: 0
                    }
                    else -> return null
                }
                blocks.put(block)
            }
        }
        return blocks.takeIf { chars >= 64 * 1024 }
    }

    private fun matches(db: SQLiteDatabase, id: String, blocks: JSONArray): Boolean {
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val active = HistoryReadStop::checkActive
        if (android.os.Build.VERSION.SDK_INT < 35 || db === SQLiteText.replayLegacyDb) {
            return SQLiteText.withUtf8Bytes(db, "messages", "blocks", "id", id, active) {
                writer.matchesUtf8(blocks, it, active)
            }.also { active() } == true
        }
        // Pin a single raw statement on the existing transaction. A mismatch,
        // additional byte (including padding), or short column is never a hit.
        return db.createRawStatement("SELECT CAST(blocks AS BLOB) FROM messages WHERE id=?").use { query ->
            query.bindText(1, id)
            check(query.step())
            val bytes = query.getColumnLength(0)
            require(bytes in 1..64 * SQLiteText.CHUNK_BYTES)
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF, revision = 1, size = bytes.toLong()) {
                val expected = heapSite(HeapSite.NEW_SQL_SLAB, 65536, 1) { ByteArray(65536) }
                val actual = heapSite(HeapSite.NEW_SQL_SLAB, 65536, 1) { ByteArray(65536) }
                try {
                    writer.matchesChunks(blocks, expected, active) { offset, count, last ->
                        active()
                        if (offset + count > bytes || last != (offset + count == bytes.toLong())) return@matchesChunks false
                        check(query.readColumnBlob(0, actual, 0, count, offset.toInt()) == count)
                        java.util.Arrays.equals(expected, 0, count, actual, 0, count)
                    }.also { active() }
                } finally { actual.fill(0); expected.fill(0) }
            }
        }
    }
}
