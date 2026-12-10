package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject

/** Resolve one logical user message without materializing unrelated provider history. */
internal object StoredImageMessage {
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
        // Every writer serializes message IDs as JSON strings, including the checkpoint writer.
        // The substring test only selects candidates; the JSON parser proves the exact segment.
        val owners = db.rawQuery("SELECT id,run_id,role FROM messages WHERE conversation_id=? AND instr(history_segments,?)>0",
            arrayOf(conversation.value, JSONObject.quote(messageId))).use { cursor ->
            buildList { while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))) }
        }
        var logical: Message? = null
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
            check(indexes.size == 1 && logical == null && role == Message.ASSISTANT_ROLE && owner != messageId)
            val segment = scan(db, owner, checkCancelled) { reader, index ->
                if (index == indexes.single()) {
                    val objectValue = readValue(reader) as JSONObject
                    check(objectValue.optString("role") == Message.USER_ROLE)
                    // An image-bearing user message cannot have provider replay items.
                    check(objectValue.getJSONArray("protocol").length() == 0)
                    MessageHistoryCodec.decode(JSONArray().put(objectValue)).single()
                } else { reader.skipValue(); null }
            }.single()
            check(segment.messageId.value == messageId)
            check(direct == null || (direct.runId.value == run && direct.historySegments.isEmpty() &&
                direct.status == RunStatus.COMPLETED && direct.error == null &&
                direct.blocks == segment.blocks && direct.protocolItems == segment.protocolItems &&
                (direct.createdAt == null || segment.createdAt == null || direct.createdAt == segment.createdAt)))
            logical = Message(segment.messageId, conversation, RunId(run), Message.USER_ROLE, segment.blocks,
                RunStatus.COMPLETED, createdAt = segment.createdAt ?: direct?.createdAt).also(MessageImages::validate)
        }
        return logical ?: direct?.also { check(it.historySegments.isEmpty()) }
    }

    private fun <T : Any> scan(db: SQLiteDatabase, owner: String, checkCancelled: () -> Unit,
        segment: (JsonReader, Int) -> T?): List<T> = checkNotNull(
        SQLiteText.withReader(db, "messages", "history_segments", "id", owner) { input ->
            JsonReader(input).use { reader ->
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
        })

    private fun readValue(reader: JsonReader): Any = when (reader.peek()) {
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray(); while (reader.hasNext()) put(readValue(reader)); reader.endArray()
        }
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                check(!has(key))
                put(key, readValue(reader))
            }
            reader.endObject()
        }
        JsonToken.STRING -> reader.nextString()
        JsonToken.NUMBER -> reader.nextString().let { it.toLongOrNull() ?: it.toDouble() }
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("Invalid image history JSON")
    }
}
