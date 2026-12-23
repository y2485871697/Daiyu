package app.daiyu.android.timeline

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import org.json.JSONObject

data class SummaryModelIdentity(val providerId: String, val model: String, val protocol: String,
    val providerName: String? = null) {
    val displayLabel: String get() = "${providerName?.takeIf { it.isNotBlank() } ?: providerId.takeUnless { it.contains(":v1:") || it == "frozen-chat-summary" } ?: "供应商未记录"} · $model"
}
data class CompressionActivity(val id: String, val conversationId: String,
    val messages: Int, val model: SummaryModelIdentity?, val running: Boolean = true,
    val agentLabel: String = "主代理", val runId: String? = null, val taskId: String? = null,
    val waiting: Boolean = false, val failure: String? = null, val anchor: TimelineAnchor? = null,
    val succeeded: Boolean = false)

data class TimelineAnchor(val conversationId: String, val runId: String,
    val messageId: String, val segment: Int) {
    val listKey: String get() = app.daiyu.android.references.MessageQuote.turnKey(conversationId, runId, messageId, segment)
    companion object {
        fun keys(history: List<Message>): Set<String> {
            val keys = hashSetOf<String>()
            forEachExpandedKey(MessageHistory.expand(history)) { _, key -> keys.add(key) }
            return keys
        }

        // Callers supply validated logical history, never the unexpanded physical rows.
        internal inline fun forEachExpandedKey(history: List<Message>, emit: (Int, String) -> Unit) {
            val counts = hashMapOf<Triple<ConversationId, RunId, MessageId>, Int>()
            for (message in history) {
                val owner = Triple(message.conversationId, message.runId, message.id)
                val segment = counts[owner] ?: 0
                counts[owner] = segment + 1
                emit(segment, app.daiyu.android.references.MessageQuote.turnKey(
                    message.conversationId.value, message.runId.value, message.id.value, segment))
            }
        }
        fun at(history: List<Message>, index: Int): TimelineAnchor {
            val message = history[index]
            val segment = history.take(index).count { it.id == message.id && it.runId == message.runId &&
                it.conversationId == message.conversationId }
            return TimelineAnchor(message.conversationId.value, message.runId.value, message.id.value, segment)
        }
    }
}

sealed interface ChatTimelineEntry {
    val id: String
    val anchor: TimelineAnchor
    val created: Long
    data class Compression(override val id: String, override val anchor: TimelineAnchor,
        override val created: Long, val summary: String, val model: SummaryModelIdentity?,
        val messages: Int, val beforeTokens: Long?, val afterTokens: Long?,
        val agentLabel: String = "主代理", val failure: String? = null,
        val countIsPerCompression: Boolean = true) : ChatTimelineEntry
    data class ContextLimit(override val id: String, override val anchor: TimelineAnchor,
        override val created: Long, val estimatedTokens: Long, val windowTokens: Long,
        val budgetTokens: Long, val agentLabel: String = "主代理") : ChatTimelineEntry
    /** Derived from the durable message status; never stored as a timeline wire event. */
    data class Stopped(override val id: String, override val anchor: TimelineAnchor,
        override val created: Long) : ChatTimelineEntry
    data class Reconnect(override val id: String, override val anchor: TimelineAnchor,
        override val created: Long, val status: String, val elapsedMs: Long, val reason: String,
        val round: Int, val model: String, val position: ReconnectPosition? = null,
        /** Derived display state; the accepted cut survives when the stop notice replaces its label. */
        val noticeVisible: Boolean = true) : ChatTimelineEntry
}

/** Only the original live budget may resume a stopped display row; terminal owners are fenced. */
internal fun reconnectTransitionAllowed(previous: String, next: String): Boolean =
    previous == "running" || previous == "stopped" && next in setOf("stopped", "running")

/** Timeline data is for display; the runtime owns request and recovery state. */
internal object ChatTimelineStore {
    // Explicit whole-store invalidation, not the normal per-entry write path.
    val revision = java.util.concurrent.atomic.AtomicLong()
    private val owners = ArchiveRevisions()
    fun version(owner: String?) = owners.read(owner) + revision.get()
    fun changed(owner: String) = owners.changed(owner)
    fun kind(entry: ChatTimelineEntry): String = when (entry) {
        is ChatTimelineEntry.Compression -> "compression"
        is ChatTimelineEntry.Reconnect -> "reconnect"
        is ChatTimelineEntry.ContextLimit -> "context_limit"
        is ChatTimelineEntry.Stopped -> error("display_only_timeline_entry")
    }
    fun contextLimit(checkpoint: app.daiyu.android.domain.runtime.RunCheckpoint,
        agentLabel: String = "主代理", anchor: TimelineAnchor? = null): ChatTimelineEntry.ContextLimit? =
        checkpoint.context?.capacity?.let { capacity ->
            val message = checkpoint.message
            ChatTimelineEntry.ContextLimit("context-limit:${capacity.id}", anchor ?: TimelineAnchor(
                message.conversationId.value, message.runId.value, message.id.value, capacity.segment),
                capacity.created, capacity.estimatedTokens, capacity.windowTokens, capacity.budgetTokens, agentLabel)
        }
    val columns = listOf("id", "conversation_id", "message_id", "kind", "payload", "created")
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS chat_timeline_events(id TEXT PRIMARY KEY,conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,message_id TEXT NOT NULL,kind TEXT NOT NULL,payload TEXT NOT NULL,created INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS chat_timeline_owner ON chat_timeline_events(conversation_id,created,id)")
    }
    // Installed on open for existing databases as well as new ones. The full conversation
    // reader still uses chat_timeline_owner; archive rows look up their own message IDs.
    fun installArchiveIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS chat_timeline_by_message ON chat_timeline_events(conversation_id,message_id,created,id)")
    }
    fun write(db: SQLiteDatabase, entry: ChatTimelineEntry) {
        val kind = kind(entry)
        if (entry !is ChatTimelineEntry.Reconnect && db.rawQuery("SELECT 1 FROM chat_timeline_events WHERE id=?", arrayOf(entry.id)).use { it.moveToFirst() }) return
        var saved = entry
        if (entry is ChatTimelineEntry.Reconnect) {
            // Pause and resume update the same row; successful/failed rows remain final.
            val prior = db.rawQuery("SELECT created,payload FROM chat_timeline_events WHERE id=?", arrayOf(entry.id)).use {
                if (it.moveToFirst()) decode(entry.id, it.getLong(0), JSONObject(it.getString(1))) as ChatTimelineEntry.Reconnect else null
            }
            if (prior != null) {
                if (!reconnectTransitionAllowed(prior.status, entry.status)) return
                saved = entry.keepPositionOf(prior)
            }
        }
        val values = ContentValues().apply {
            put("id", saved.id); put("conversation_id", saved.anchor.conversationId)
            put("message_id", saved.anchor.messageId); put("kind", kind)
            put("payload", encode(saved).toString()); put("created", saved.created)
        }
        db.insertWithOnConflict("chat_timeline_events", null, values, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        changed(saved.anchor.conversationId)
    }

    private const val READ_EVENTS = "SELECT id,created,payload FROM chat_timeline_events WHERE conversation_id=?"
    private const val EVENT_ORDER = " ORDER BY created,id"

    fun read(db: SQLiteDatabase, conversationId: String, archiveMessageIds: Set<String>? = null): List<ChatTimelineEntry> {
        // Only restrict candidates. The caller still checks the full anchor. A single
        // stored reply can exceed the bind budget: fall back, never truncate.
        val cursor = when {
            archiveMessageIds == null || archiveMessageIds.size > app.daiyu.android.storage.ChatHistoryPayload.MAX_ROWS ->
                db.rawQuery(READ_EVENTS + EVENT_ORDER, arrayOf(conversationId))
            archiveMessageIds.isEmpty() -> return emptyList()
            archiveMessageIds.size == 1 -> db.rawQuery(READ_EVENTS + " AND message_id=?" + EVENT_ORDER,
                arrayOf(conversationId, archiveMessageIds.first()))
            else -> {
                val clause = archiveMessageIds.joinToString(",", prefix = " AND message_id IN (", postfix = ")") { "?" }
                db.rawQuery(READ_EVENTS + clause + EVENT_ORDER, arrayOf(conversationId) + archiveMessageIds)
            }
        }
        return cursor.use { c ->
            buildList { while (c.moveToNext()) add(decode(c.getString(0), c.getLong(1), JSONObject(c.getString(2)))) }
        }
    }
    fun encode(entry: ChatTimelineEntry): JSONObject = JSONObject().put("conversation", entry.anchor.conversationId)
        .put("run", entry.anchor.runId).put("message", entry.anchor.messageId).put("segment", entry.anchor.segment)
        .apply { when (entry) {
            is ChatTimelineEntry.Stopped -> error("display_only_timeline_entry")
            is ChatTimelineEntry.Compression -> {
                put("kind", "compression"); put("summary", entry.summary); put("messages", entry.messages)
                put("agentLabel", entry.agentLabel); put("failure", entry.failure ?: JSONObject.NULL)
                if (entry.countIsPerCompression) put("countIsPerCompression", true)
                put("before", entry.beforeTokens ?: JSONObject.NULL); put("after", entry.afterTokens ?: JSONObject.NULL)
                put("model", entry.model?.let { JSONObject().put("provider", it.providerId).put("model", it.model).put("protocol", it.protocol).put("providerName", it.providerName ?: JSONObject.NULL) } ?: JSONObject.NULL)
            }
            is ChatTimelineEntry.ContextLimit -> {
                put("kind", "context_limit"); put("estimated", entry.estimatedTokens)
                put("window", entry.windowTokens); put("budget", entry.budgetTokens); put("agentLabel", entry.agentLabel)
            }
            is ChatTimelineEntry.Reconnect -> {
                put("kind", "reconnect"); put("status", entry.status); put("elapsed", entry.elapsedMs)
                put("reason", entry.reason); put("round", entry.round); put("model", entry.model)
                entry.position?.let { put("offset", it.offset) }
            }
        } }
    fun decode(id: String, created: Long, row: JSONObject): ChatTimelineEntry {
        require(id.isNotBlank() && id.length <= 500 && created >= 0)
        fun text(key: String) = (row.get(key) as? String ?: error("timeline_text_required")).also { require(it.isNotBlank()) }
        fun number(key: String): Long { val value = row.get(key); require(value is Int || value is Long); return (value as Number).toLong().also { require(it >= 0) } }
        val kind = text("kind")
        val common = setOf("conversation", "run", "message", "segment", "kind")
        val detail = when (kind) {
            "compression" -> setOf("summary", "messages", "before", "after", "model")
            "reconnect" -> setOf("status", "elapsed", "reason", "round", "model")
            "context_limit" -> setOf("estimated", "window", "budget", "agentLabel")
            else -> error("unknown_timeline_kind")
        }
        val keys = row.keys().asSequence().toSet()
        require(keys == common + detail || (kind == "compression" && (keys == common + detail + setOf("agentLabel", "failure") ||
            keys == common + detail + setOf("agentLabel", "failure", "countIsPerCompression"))) ||
            (kind == "reconnect" && keys == common + detail + "offset"))
        val anchor = TimelineAnchor(text("conversation"), text("run"), text("message"), number("segment").also { require(it <= Int.MAX_VALUE) }.toInt())
        return when (kind) {
            "compression" -> {
                val model = if (row.isNull("model")) null else row.getJSONObject("model").let {
                    require(it.keys().asSequence().toSet() in setOf(setOf("provider", "model", "protocol"),
                        setOf("provider", "model", "protocol", "providerName")))
                    fun field(key: String) = (it.get(key) as? String ?: error("timeline_model_text_required")).also { require(it.isNotBlank()) }
                    SummaryModelIdentity(field("provider"), field("model"), field("protocol"),
                        if (it.has("providerName") && !it.isNull("providerName")) field("providerName") else null)
                }
                ChatTimelineEntry.Compression(id, anchor, created, text("summary"), model,
                    number("messages").also { require(it in 0..50000) }.toInt(),
                    if (row.isNull("before")) null else number("before"), if (row.isNull("after")) null else number("after"),
                    if (row.has("agentLabel")) text("agentLabel") else "主代理",
                    if (row.has("failure") && !row.isNull("failure")) text("failure") else null,
                    countIsPerCompression = row.has("countIsPerCompression").also { present ->
                        if (present) require(row.get("countIsPerCompression") == true)
                    })
            }
            "context_limit" -> {
                val estimated = number("estimated"); val window = number("window"); val budget = number("budget")
                require(budget > 0 && window >= budget && estimated > budget)
                ChatTimelineEntry.ContextLimit(id, anchor, created, estimated, window, budget, text("agentLabel"))
            }
            "reconnect" -> ChatTimelineEntry.Reconnect(id, anchor, created,
                text("status").also { require(it in setOf("running", "succeeded", "failed", "stopped")) },
                number("elapsed"), text("reason"), number("round").also { require(it <= Int.MAX_VALUE) }.toInt(), text("model"),
                if (row.has("offset")) ReconnectPosition(number("offset")) else null)
            else -> error("unknown_timeline_kind")
        }
    }
}
