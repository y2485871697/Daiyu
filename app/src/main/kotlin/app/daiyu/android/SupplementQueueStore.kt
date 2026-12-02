package app.daiyu.android

import android.content.SharedPreferences
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.domain.*
import app.daiyu.android.model.videos.MessageVideoInput
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.MessageVideoInputCodec
import org.json.JSONArray
import org.json.JSONObject

internal class SupplementQueueStore(private val preferences: SharedPreferences) {
    enum class State { QUEUED, REJECTED, UNCONFIRMED, INTERRUPTED }
    data class Entry(val assistantId: MessageId, val message: Message,
        val videos: List<MessageVideoInput> = emptyList(), val state: State = State.QUEUED)

    private val entries = linkedMapOf<MessageId, Entry>()
    init {
        val encoded = preferences.getString(KEY, null)
        if (encoded != null) {
            require(encoded.length <= 2_000_000)
            val rows = JSONArray(encoded)
            require(rows.length() <= 64)
            repeat(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val message = ArchiveCodec.decodeCheckpointArray(row.getJSONArray("message")).single()
                val savedState = State.valueOf(row.optString("state", State.QUEUED.name))
                val entry = Entry(MessageId(row.getString("assistant")), message,
                    MessageVideoInputCodec.decode(message, row.getString("videos")),
                    if (savedState == State.UNCONFIRMED) savedState else State.INTERRUPTED)
                require(entries.put(message.id, entry) == null)
            }
        }
    }

    @Synchronized fun list(conversation: ConversationId? = null): List<Entry> =
        entries.values.filter { conversation == null || it.message.conversationId == conversation }

    @Synchronized fun inputs(message: Message): List<MessageVideoInput> =
        entries[message.id]?.takeIf { it.message == message }?.videos.orEmpty()

    @Synchronized fun add(entry: Entry) {
        require(entries.size < 64 && entry.message.id !in entries)
        save(entries.values + entry)
        entries[entry.message.id] = entry
    }

    @Synchronized fun state(id: MessageId, state: State) {
        val entry = entries[id] ?: return
        val next = entry.copy(state = state)
        save(entries.values.map { if (it.message.id == id) next else it })
        entries[id] = next
    }

    @Synchronized fun remove(id: MessageId): Entry? {
        val entry = entries[id] ?: return null
        save(entries.values.filter { it.message.id != id })
        entries.remove(id)
        return entry
    }

    /** Read after process recovery; a lost receipt never becomes a second send. */
    @Synchronized fun recover(database: ConversationDatabase) {
        val accepted = DatabaseTransactions { database.readableDatabase }.run { db ->
            entries.values.filter { entry ->
                val present = db.rawQuery("SELECT 1 FROM messages WHERE id=?", arrayOf(entry.message.id.value))
                    .use { it.moveToFirst() }
                present && database.storedMessage(db, entry.message.conversationId, entry.message.id.value) == entry.message &&
                    database.videoInputs(listOf(entry.message)).map { it.owner to it.references } ==
                        entry.videos.map { it.owner to it.references }
            }.map { it.message.id }.toSet()
        }
        save(entries.values.filter { it.message.id !in accepted })
        accepted.forEach(entries::remove)
    }

    private fun save(values: Collection<Entry>) {
        val rows = JSONArray()
        values.forEach { entry -> rows.put(JSONObject()
            .put("assistant", entry.assistantId.value).put("state", entry.state.name)
            .put("message", ArchiveCodec.checkpointArray(listOf(entry.message)))
            .put("videos", MessageVideoInputCodec.encode(entry.message, entry.videos))) }
        val encoded = rows.toString()
        require(encoded.length <= 2_000_000)
        check(preferences.edit().putString(KEY, encoded).commit()) { "排队消息保存失败" }
    }

    companion object { private const val KEY = "queued_supplement_messages_v1" }
}
