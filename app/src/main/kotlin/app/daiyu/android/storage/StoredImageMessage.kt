package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.domain.*
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject

/** Resolve one logical user message without materializing unrelated provider history. */
internal object StoredImageMessage {
    enum class Match { MISSING, EXACT, DIFFERENT }

    /** Verify against the caller's already-materialized row, never reconstruct a standalone
     * Message just for equality. MISSING is distinct from a contradictory persisted identity. */
    fun compare(database: ConversationDatabase, db: SQLiteDatabase, row: Message,
        editOriginal: Message?, checkCancelled: () -> Unit): Match {
        check(db.inTransaction())
        val conversation = row.conversationId
        val messageId = row.id.value
        check(editOriginal == null || editOriginal.id == row.id && editOriginal.conversationId == conversation)
        val direct = db.rawQuery("SELECT run_id,role,status,created_at,error IS NULL,protocol='[]',history_segments='[]' " +
            "FROM messages WHERE conversation_id=? AND id=?", arrayOf(conversation.value, messageId)).use { cursor ->
            if (!cursor.moveToFirst()) null else {
                check(cursor.getString(1) == Message.USER_ROLE) { "image_row_not_authorized" }
                DirectRow(cursor.getString(0), RunStatus.valueOf(cursor.getString(2)),
                    if (cursor.isNull(3)) null else cursor.getLong(3), cursor.getInt(4) != 0,
                    cursor.getInt(5) != 0, cursor.getInt(6) != 0)
            }
        }
        val source = findSegment(db, conversation, messageId, checkCancelled)
        if (direct == null && source == null) return Match.MISSING
        val expected = listOfNotNull(editOriginal, row)
        if (source == null) {
            val physical = checkNotNull(direct)
            return if (expected.any { matchesDirect(database, db, physical, it, checkCancelled) }) Match.EXACT
            else Match.DIFFERENT
        }

        val segment = readSegment(db, source, messageId, checkCancelled, expected.map { it.blocks })
            ?: return Match.DIFFERENT
        val logical = logicalMessage(conversation, source, segment, direct?.createdAt)
        if (logical !in expected) return Match.DIFFERENT
        MessageHistoryCodec.validate(logical)
        // A segment cannot hide a conflicting physical supplement. Compare all its data even
        // when the request matched the segment, preserving the legacy nullable-time rule.
        if (direct != null && (!compatibleTimes(direct.createdAt, segment.createdAt) ||
                !matchesDirect(database, db, direct, logical.copy(createdAt = direct.createdAt), checkCancelled))) {
            return Match.DIFFERENT
        }
        return Match.EXACT
    }

    private data class DirectRow(val run: String, val status: RunStatus, val createdAt: Long?,
        val errorIsNull: Boolean, val emptyProtocol: Boolean, val emptyHistory: Boolean)

    private fun matchesDirect(database: ConversationDatabase, db: SQLiteDatabase, direct: DirectRow,
        expected: Message, checkCancelled: () -> Unit): Boolean {
        checkCancelled()
        if (expected.role != Message.USER_ROLE || expected.runId.value != direct.run || expected.status != direct.status ||
            expected.createdAt != direct.createdAt || (expected.error == null) != direct.errorIsNull ||
            expected.historySegments.isNotEmpty() || expected.reportedReasoning.isNotEmpty()) return false
        val id = expected.id.value
        if (!direct.emptyHistory && !readJson(db, "history_segments", id) {
                it.beginArray()
                if (it.hasNext()) false else { it.endArray(); it.peek() == JsonToken.END_DOCUMENT }
            }) return false
        if (!(direct.emptyProtocol && expected.protocolItems.isEmpty()) &&
            !matchesArray(db, "protocol", id, expected.protocolItems, checkCancelled) {
                // Same JSON-to-string conversion as the ordinary row decoder.
                JSONArray().put(readJsonValue(it, 0, Int.MAX_VALUE)).getString(0)
            }) return false
        if (expected.error?.let { !matchesError(db, id, it, checkCancelled) } == true) return false
        // The persisted row normally uses the same encoder. A byte match proves every value,
        // including block order and image metadata, without parsing a second large String.
        val canonical = expected.blocks.any { it is MessageBlock.Text && it.text.length >= 64 * 1024 } &&
            SQLiteText.withUtf8Bytes(db, "messages", "blocks", "id", id, checkCancelled) { source ->
                CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
                    .matchesUtf8(database.encodeStoredBlocks(expected.blocks), source, checkCancelled)
            } == true
        // Different JSON spelling is not a mismatch in message values: retain the exact decoder
        // fallback for legacy whitespace, key order, escaping, and other equivalent spellings.
        if (!canonical && !matchesArray(db, "blocks", id, expected.blocks, checkCancelled) {
                database.decodeStoredBlock(readJsonValue(it, 0, Int.MAX_VALUE) as JSONObject)
            }) return false
        // Equality vouches for the decoded values, not for their validity/owner. Use the
        // ordinary row validator on exactly those values before accepting them as authority.
        MessageHistoryCodec.validate(expected)
        return true
    }

    private fun matchesError(db: SQLiteDatabase, id: String, expected: String, checkCancelled: () -> Unit): Boolean =
        SQLiteText.withReader(db, "messages", "error", "id", id) { input ->
            val buffer = CharArray(8192)
            var offset = 0
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count == -1) break
                if (count > expected.length - offset || (0 until count).any { buffer[it] != expected[offset + it] })
                    return@withReader false
                offset += count
            }
            offset == expected.length
        } == true

    private fun <T> matchesArray(db: SQLiteDatabase, column: String, id: String, expected: List<T>,
        checkCancelled: () -> Unit, element: (JsonReader) -> T): Boolean = readJson(db, column, id) { reader ->
        reader.beginArray()
        for (value in expected) {
            checkCancelled()
            if (!reader.hasNext() || element(reader) != value) return@readJson false
        }
        if (reader.hasNext()) return@readJson false
        reader.endArray()
        reader.peek() == JsonToken.END_DOCUMENT
    }

    fun read(database: ConversationDatabase, db: SQLiteDatabase, conversation: ConversationId,
        messageId: String, checkCancelled: () -> Unit = {}): Message? {
        check(db.inTransaction())
        val direct = db.rawQuery("SELECT role FROM messages WHERE conversation_id=? AND id=?",
            arrayOf(conversation.value, messageId)).use { cursor ->
            if (!cursor.moveToFirst()) null else {
                check(cursor.getString(0) == Message.USER_ROLE) { "image_row_not_authorized" }
                database.storedMessage(db, conversation, messageId)
            }
        }
        val source = findSegment(db, conversation, messageId, checkCancelled)
            ?: return direct?.also { check(it.historySegments.isEmpty()) }
        val segment = checkNotNull(readSegment(db, source, messageId, checkCancelled))
        check(direct == null || (direct.runId.value == source.run && direct.historySegments.isEmpty() &&
            direct.status == RunStatus.COMPLETED && direct.error == null &&
            direct.blocks == segment.blocks && direct.protocolItems == segment.protocolItems &&
            compatibleTimes(direct.createdAt, segment.createdAt)))
        return logicalMessage(conversation, source, segment, direct?.createdAt)
    }

    private fun compatibleTimes(a: Long?, b: Long?) = a == null || b == null || a == b

    private fun logicalMessage(conversation: ConversationId, source: SegmentSource, segment: MessageHistorySegment,
        directTime: Long?): Message = Message(segment.messageId, conversation, RunId(source.run), Message.USER_ROLE,
        segment.blocks, RunStatus.COMPLETED, createdAt = segment.createdAt ?: directTime).also(MessageImages::validate)

    private data class SegmentSource(val owner: String, val run: String, val index: Int)

    private fun findSegment(db: SQLiteDatabase, conversation: ConversationId, messageId: String,
        checkCancelled: () -> Unit): SegmentSource? {
        // Every writer serializes message IDs as JSON strings, including the checkpoint writer.
        // The substring test only selects candidates; the JSON parser proves the exact segment.
        val owners = db.rawQuery("SELECT id,run_id,role FROM messages WHERE conversation_id=? AND instr(history_segments,?)>0",
            arrayOf(conversation.value, JSONObject.quote(messageId))).use { cursor ->
            buildList { while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))) }
        }
        var source: SegmentSource? = null
        owners.forEach { (owner, run, role) ->
            checkCancelled()
            val indexes = scan(db, owner, checkCancelled) { reader, index ->
                var id: String? = null
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "message_id") {
                        check(id == null && reader.peek() == JsonToken.STRING)
                        id = reader.nextString()
                    } else reader.skipValue()
                }
                reader.endObject()
                index.takeIf { id == messageId }
            }
            if (indexes.isEmpty()) return@forEach
            check(indexes.size == 1 && source == null && role == Message.ASSISTANT_ROLE && owner != messageId)
            source = SegmentSource(owner, run, indexes.single())
        }
        return source
    }

    private fun readSegment(db: SQLiteDatabase, source: SegmentSource, messageId: String,
        checkCancelled: () -> Unit, expectedBlocks: List<List<MessageBlock>>? = null): MessageHistorySegment? =
        scan(db, source.owner, checkCancelled) { reader, index ->
            if (index != source.index) { reader.skipValue(); return@scan null }
            val value = JSONObject()
            var verifiedBlocks: List<MessageBlock>? = null
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                check(!value.has(key))
                when (key) {
                    "protocol" -> {
                        // A user segment cannot replay protocol items; reject before decoding any.
                        reader.beginArray()
                        check(!reader.hasNext())
                        reader.endArray()
                        value.put(key, JSONArray())
                    }
                    "blocks" -> if (expectedBlocks != null) {
                        verifiedBlocks = matchSegmentBlocks(reader, expectedBlocks, checkCancelled)
                        value.put(key, JSONArray()) // Only metadata goes through the segment decoder here.
                    } else value.put(key, readJsonValue(reader, 0, Int.MAX_VALUE))
                    "message_id", "role", MessageTimeCodec.FIELD -> value.put(key, readJsonValue(reader, 0, Int.MAX_VALUE))
                    // Reported reasoning is assistant-only, and the segment wire shape is closed.
                    else -> error("Invalid user history segment field")
                }
            }
            reader.endObject()
            check(value.optString("role") == Message.USER_ROLE)
            val segment = MessageHistoryCodec.decode(JSONArray().put(value)).single()
            check(segment.messageId.value == messageId)
            if (expectedBlocks == null) segment else verifiedBlocks?.let {
                segment.copy(blocks = it).also { verified -> MessageHistoryCodec.validateSegment(verified) }
            }
        }.singleOrNull()

    private fun matchSegmentBlocks(reader: JsonReader, expected: List<List<MessageBlock>>,
        checkCancelled: () -> Unit): List<MessageBlock>? {
        val remaining = expected.toMutableList()
        reader.beginArray()
        var index = 0
        while (reader.hasNext()) {
            checkCancelled()
            require(index < MessageHistoryCodec.MAX_BLOCKS)
            remaining.removeAll { it.size <= index }
            if (remaining.isEmpty()) reader.skipValue() else {
                val block = MessageHistoryCodec.decodeBlock(readJsonValue(reader, 0, Int.MAX_VALUE) as JSONObject)
                remaining.removeAll { it[index] != block }
            }
            index++
        }
        reader.endArray()
        return remaining.firstOrNull { it.size == index }
    }

    private fun <T : Any> scan(db: SQLiteDatabase, owner: String, checkCancelled: () -> Unit,
        segment: (JsonReader, Int) -> T?): List<T> = readJson(db, "history_segments", owner) { reader ->
        buildList {
            reader.beginArray()
            var index = 0
            while (reader.hasNext()) {
                checkCancelled()
                segment(reader, index++)?.let(::add)
            }
            reader.endArray()
            check(reader.peek() == JsonToken.END_DOCUMENT)
        }
    }

    private fun <T : Any> readJson(db: SQLiteDatabase, column: String, id: String, read: (JsonReader) -> T): T =
        checkNotNull(SQLiteText.withReader(db, "messages", column, "id", id) { input ->
            JsonReader(input).apply { strictness = Strictness.STRICT }.use(read)
        })
}
