package app.daiyu.android.ui

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.util.LruCache
import app.daiyu.android.domain.*
import app.daiyu.android.storage.HistoryMemoryBudget
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.SearchTextIndex
import app.daiyu.android.ui.model.SearchConversationRevision
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONException

/** Disposable body-only projection. Never used for replay, sending or history validation. */
internal class SearchBodies {
    data class Body(val id: String, val role: String, val owner: String, val segment: Int, val text: String)
    private data class Row(val id: String, val run: String, val role: String, val status: String, val revision: Long)
    private data class Key(val conversation: String, val revision: String, val run: String)
    private class Run(val rows: Map<String, List<Body>>) {
        val bytes = (512L + rows.entries.sumOf { (id, bodies) ->
            192L + id.length * 2L + bodies.sumOf { 160L + (it.id.length + it.text.length) * 2L }
        }).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    private val cache = object : LruCache<Key, Run>(HistoryMemoryBudget.current().pageBytes.toInt()) {
        override fun sizeOf(key: Key, value: Run) = value.bytes
    }

    /** Supplements can refer to earlier physical rows, but only inside the same run. Expand
     * one whole run at a time, emitting its owners in physical order even if runs interleave. */
    fun scan(db: SQLiteDatabase, conversation: SearchConversationRevision, start: Int,
        signal: CancellationSignal, batch: SearchTextIndex.Batch, visit: (Int, List<Body>) -> Boolean): Boolean {
        check(db.inTransaction())
        val rows = db.rawQuery("SELECT m.id,m.run_id,m.role,m.status,coalesce(r.revision,0) FROM messages m " +
            "LEFT JOIN chat_row_revision r ON r.message_id=m.id WHERE m.conversation_id=? ORDER BY m.seq",
            arrayOf(conversation.id), signal).use { c -> buildList {
            while (c.moveToNext()) {
                signal.throwIfCanceled()
                add(Row(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        } }
        val runs = rows.groupBy { it.run }
        val pending = mutableMapOf<String, Run>()
        for (index in start until rows.size) {
            signal.throwIfCanceled()
            val row = rows[index]
            val members = runs.getValue(row.run)
            val run = pending.getOrPut(row.run) {
                val key = Key(conversation.id, conversation.revision, row.run)
                cache.get(key) ?: project(db, conversation.id, members, signal, batch).also {
                    signal.throwIfCanceled()
                    if (it.bytes <= cache.maxSize()) cache.put(key, it)
                }
            }
            if (!visit(index, run.rows[row.id].orEmpty())) return false
            if (row === members.last()) pending.remove(row.run)
        }
        return true
    }

    // Warm only missing rows, newest first. Never hold a write transaction while decoding.
    fun prepare(db: SQLiteDatabase, before: Long, signal: CancellationSignal, batch: SearchTextIndex.Batch): Long? {
        check(db.inTransaction())
        val rows = db.rawQuery("SELECT m.seq,m.id,coalesce(r.revision,0) FROM messages m " +
            "LEFT JOIN chat_row_revision r ON r.message_id=m.id " +
            "WHERE m.seq<? AND m.conversation_id NOT GLOB 'voice-call-*' AND m.status<>'RUNNING' " +
            "AND NOT EXISTS (SELECT 1 FROM search_text_v1 s WHERE s.message_id=m.id) ORDER BY m.seq DESC LIMIT 16",
            arrayOf(before.toString()), signal).use { c -> buildList {
            while (c.moveToNext()) add(Triple(c.getLong(0), c.getString(1), c.getLong(2)))
        } }
        val start = System.nanoTime()
        var last: Long? = null
        for ((seq, id, revision) in rows) {
            signal.throwIfCanceled()
            batch.add(id, revision, sourceParts(db, id, signal))
            last = seq
            if (System.nanoTime() - start > 80_000_000L) break
        }
        return last
    }

    private fun sourceParts(db: SQLiteDatabase, id: String, signal: CancellationSignal): SearchTextIndex.Parts {
        fun <T : Any> read(column: String, decode: (JsonReader) -> T): T = checkNotNull(
            SQLiteText.withReader(db, "messages", column, "id", id, signal) { source ->
                val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
                try {
                    decode(reader).also { require(reader.peek() == JsonToken.END_DOCUMENT) }
                } catch (_: com.google.gson.stream.MalformedJsonException) {
                    throw JSONException("消息正文格式错误")
                }
            })
        val history = read("history_segments") { segments(it, signal) }
        // Non-empty history replaces the legacy owner blocks. Never load the separate
        // protocol or error fields; skip nested protocol/tool payloads in the JSON stream.
        val blocks = if (history.isEmpty()) read("blocks") { texts(it, signal) } else emptyList()
        return SearchTextIndex.Parts(blocks, history)
    }

    private fun project(db: SQLiteDatabase, conversation: String, members: List<Row>, signal: CancellationSignal,
        batch: SearchTextIndex.Batch): Run {
        val messages = members.map { row ->
            signal.throwIfCanceled()
            val parts = SearchTextIndex.read(db, row.id, signal) ?: sourceParts(db, row.id, signal).also {
                if (row.status != RunStatus.RUNNING.name) batch.add(row.id, row.revision, it)
            }
            Message(MessageId(row.id), ConversationId(conversation), RunId(row.run), row.role, parts.blocks,
                RunStatus.valueOf(row.status), historySegments = parts.history)
        }
        val occurrences = mutableMapOf<String, Int>()
        val bodies = linkedMapOf<String, MutableList<Body>>()
        for ((message, source) in MessageHistory.expandWithSources(messages)) {
            signal.throwIfCanceled()
            val owner = members[source].id
            val id = message.id.value
            val segment = occurrences[id] ?: 0
            occurrences[id] = segment + 1 // Count tool-only segments for exact jump targets.
            if (message.blocks.isEmpty()) continue
            bodies.getOrPut(owner) { mutableListOf() }.add(Body(id, message.role, owner, segment,
                retainedSearchText(message.blocks)))
        }
        return Run(bodies)
    }

    private fun segments(reader: JsonReader, signal: CancellationSignal): List<MessageHistorySegment> = buildList {
        reader.beginArray()
        while (reader.hasNext()) {
            signal.throwIfCanceled()
            var id: String? = null
            var role: String? = null
            var blocks: List<MessageBlock.Text>? = null
            reader.beginObject()
            while (reader.hasNext()) when (reader.nextName()) {
                "message_id" -> id = reader.stringField()
                "role" -> role = reader.stringField()
                "blocks" -> blocks = texts(reader, signal)
                else -> reader.skipValue()
            }
            reader.endObject()
            add(MessageHistorySegment(MessageId(requireNotNull(id)), requireNotNull(role), requireNotNull(blocks)))
        }
        reader.endArray()
    }

    private fun texts(reader: JsonReader, signal: CancellationSignal): List<MessageBlock.Text> = buildList {
        reader.beginArray()
        while (reader.hasNext()) {
            signal.throwIfCanceled()
            var type: String? = null
            var item: String? = null
            var text: String? = null
            reader.beginObject()
            while (reader.hasNext()) when (reader.nextName()) {
                "type" -> type = reader.stringField()
                "item" -> item = reader.stringField()
                "text" -> text = reader.stringField()
                else -> reader.skipValue()
            }
            reader.endObject()
            when (type) {
                "text" -> add(MessageBlock.Text(requireNotNull(item), requireNotNull(text)))
                "tool", "image", "video" -> Unit
                else -> throw JSONException("未知消息块")
            }
        }
        reader.endArray()
    }

    private fun JsonReader.stringField(): String {
        require(peek() == JsonToken.STRING)
        return nextString()
    }
}
