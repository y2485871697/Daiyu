package app.daiyu.android.ui

import android.content.ContentValues
import android.os.Build
import android.os.CancellationSignal
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.storage.UsageStatisticsStore
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.SearchTextIndex
import app.daiyu.android.storage.RecordedUsageReader
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.model.*
import app.daiyu.android.data.repository.UsageStatsSnapshot
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** 从当前应用数据库读取会话列表、搜索结果和用量统计。 */
internal class RetainedConversationData(private val database: ConversationDatabase, private val context: ContextService) {
    // A proof belongs to one published pane, not to a separate message/preview cache.
    // Only the existing 160-character UI string is reused. No message bodies survive the read.
    internal data class PreviewSource(val messageId: String, val revision: Long, val row: Int)
    internal class PreviewProofs(db: android.database.sqlite.SQLiteDatabase) {
        val database = java.lang.ref.WeakReference(db)
        val sources = mutableMapOf<String, PreviewSource>()
    }
    data class PaneSnapshot(
        val conversations: List<ConversationSummaryUi>,
        val folders: List<ConversationFolderUi>,
        internal val proofs: PreviewProofs? = null,
    )

    fun paneSnapshot(activeConversationId: ConversationId?, previous: PaneSnapshot? = null): PaneSnapshot {
        val db = database.readableDatabase
        // Never publish a proof from an outer transaction that might still be rolled back.
        val proofs = if (db.inTransaction()) null else PreviewProofs(db)
        return PaneSnapshot(summaryRows(activeConversationId, previous, proofs), folders(), proofs)
    }

    fun summaries(active: Message?): List<ConversationSummaryUi> = summaryRows(active?.conversationId)

    private fun summaryRows(activeConversationId: ConversationId?, previous: PaneSnapshot? = null,
        proofs: PreviewProofs? = null): List<ConversationSummaryUi> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val lastMessages = DatabaseTransactions { database.readableDatabase }.run(
            app.daiyu.android.storage.ConversationOutputTimes::read)
        return database.conversations().mapIndexed { index, conversation ->
            val date = Instant.ofEpochMilli(conversation.updatedAt).atZone(zone)
            val groupDate = Instant.ofEpochMilli(conversation.sidebarDateMillis).atZone(zone).toLocalDate()
            val lastMessageAt = lastMessages[conversation.id.value]
            ConversationSummaryUi(
                id = conversation.id.value, title = conversation.title,
                preview = latestPreview(conversation.id, index, previous, proofs),
                timeLabel = date.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)),
                updatedAtMillis = conversation.updatedAt, mode = ConversationModeUi.Chat,
                isPinned = conversation.pinned, isActiveRun = activeConversationId == conversation.id,
                hasCompletionMarker = app.daiyu.android.storage.ConversationCompletionMarkers.read(
                    database.readableDatabase, conversation.id) != null,
                folderId = conversation.folder.takeIf { it.isNotEmpty() }, isToday = groupDate == today,
                dateGroupMillis = conversation.sidebarDateMillis,
                lastMessageAtMillis = lastMessageAt,
                lastMessageIsToday = lastMessageAt?.let {
                    Instant.ofEpochMilli(it).atZone(zone).toLocalDate() == today
                } ?: false,
            )
        }
    }

    // Sidebar display needs only text blocks, not provider protocol, receipts or expanded history.
    private fun latestPreview(id: ConversationId, index: Int, previous: PaneSnapshot?, proofs: PreviewProofs?): String =
        DatabaseTransactions { database.readableDatabase }.run { db ->
            app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.PREVIEW)
            // Read the tail identity and its trigger-backed revision in the same transaction as
            // the payload. A title, run status or list position is not a message change witness.
            val source = db.rawQuery("SELECT m.id,r.revision FROM messages m LEFT JOIN chat_row_revision r " +
                "ON r.message_id=m.id WHERE m.conversation_id=? ORDER BY m.seq DESC LIMIT 1",
                arrayOf(id.value)).use { cursor ->
                if (!cursor.moveToFirst()) return@run ""
                PreviewSource(cursor.getString(0), if (cursor.isNull(1)) -1L else cursor.getLong(1), index)
            }
            if (proofs != null && proofs.database.get() === db && source.revision > 0L) {
                proofs.sources[id.value] = source
                val prior = previous?.proofs
                val old = prior?.sources?.get(id.value)
                if (previous != null && prior != null && old != null && prior.database.get() === db &&
                    old.messageId == source.messageId &&
                    old.revision == source.revision) {
                    val row = previous.conversations.getOrNull(old.row)
                    if (row != null && row.id == id.value) return@run row.preview
                }
            }
            checkNotNull(SQLiteText.withReader(db, "messages", "blocks", "id", source.messageId, ::readPreview))
        }

    // Skip tool payloads without constructing a JSONArray or decoding every result string.
    // Serialized members can arrive in either order. Stop fetching chunks once the prefix is full.
    internal fun readPreview(input: java.io.Reader): String {
        val out = StringBuilder(160)
        var first = true
        val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
        reader.beginArray()
        while (reader.hasNext()) {
            reader.beginObject()
            var type: String? = null
            var text: String? = null
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "type" -> type = reader.nextString()
                    "text" -> if ((type == null || type == "text") && reader.peek() == JsonToken.STRING)
                        text = reader.nextString() else reader.skipValue()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (checkNotNull(type) != "text") continue
            if (!first) out.append(' ')
            first = false
            val value = checkNotNull(text)
            out.append(value, 0, minOf(value.length, 160 - out.length))
            if (out.length == 160) return out.toString()
        }
        reader.endArray()
        return out.toString()
    }

    companion object {
        // Compatibility readers below return the first page only. Production uses searchPage.
        const val SEARCH_RESULT_LIMIT = 200
        const val SEARCH_FIRST_PAGE = 20
    }

    fun search(query: String): List<MessageSearchHit> = searchPage(query).results

    fun searchCurrentConversation(query: String, conversationId: String): List<MessageSearchHit> {
        require(conversationId.isNotBlank())
        return searchPage(query, conversationId).results
    }

    private val searchBodies = SearchBodies()

    internal fun prepareSearchBatch(before: Long, signal: CancellationSignal): Long? {
        val batch = SearchTextIndex.Batch()
        val next = context.searchRead(signal) { db -> searchBodies.prepare(db, before, signal, batch) }
        batch.save(database, signal)
        return next
    }

    /** The trigger-backed revision covers even conversations beyond the page boundary. */
    fun searchPage(
        query: String,
        conversationId: String? = null,
        cursor: MessageSearchCursor? = null,
        cancellationSignal: CancellationSignal = CancellationSignal(),
        pageSize: Int = SEARCH_RESULT_LIMIT,
        // Interactive searches keep one SQLite snapshot through the last hit. A published
        // prefix has a resume point only for recovery, not a request to fetch the next page.
        publish: ((MessageSearchPage) -> Unit)? = null,
    ): MessageSearchPage {
        val needle = query.trim()
        require(needle.length <= 1000 && pageSize in 1..SEARCH_RESULT_LIMIT)
        require(conversationId == null || conversationId.isNotBlank())
        cancellationSignal.throwIfCanceled()
        if (cursor != null && (cursor.query != needle || cursor.conversationId != conversationId))
            throw SearchCursorInvalidatedException()
        if (needle.isEmpty()) return MessageSearchPage(emptyList())
        return RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.HISTORY_SEARCH_READ,
            revision = if (cursor == null) 0L else 1L, size = pageSize.toLong()) {
            val batch = SearchTextIndex.Batch()
            context.searchRead(cancellationSignal) { db ->
                val revisions = db.rawQuery(
                    "SELECT c.id,c.title,coalesce(r.revision,0) FROM conversations c " +
                        "LEFT JOIN compression_history_revision r ON r.conversation_id=c.id " +
                        "WHERE c.id NOT GLOB 'voice-call-*'" + (if (conversationId == null) "" else " AND c.id=?") +
                        " ORDER BY c.pinned DESC,c.updated DESC,c.id ASC",
                    conversationId?.let { arrayOf(it) }, cancellationSignal,
                ).use { rows -> buildList {
                    while (rows.moveToNext()) {
                        cancellationSignal.throwIfCanceled()
                        add(SearchConversationRevision(rows.getString(0), rows.getString(1), rows.getLong(2).toString()))
                    }
                } }
                if (cursor != null && revisions != cursor.conversations) throw SearchCursorInvalidatedException()
                check(conversationId == null || revisions.size == 1) { "会话已不存在" }
                val hits = ArrayList<MessageSearchHit>(pageSize)
                var next: MessageSearchCursor? = null
                var published = 0
                var lastPublish = System.nanoTime()
                fun preview(index: Int, row: Int, ordinal: Int) {
                    if (publish == null || hits.size == published) return
                    val now = System.nanoTime()
                    // Show the first screen promptly even for sparse matches. Bound copies
                    // and recompositions on large inventories; the final list is never capped.
                    if (published == 0) {
                        if (hits.size < SEARCH_FIRST_PAGE && now - lastPublish < 100_000_000L) return
                    } else if (now - lastPublish < 150_000_000L) return
                    cancellationSignal.throwIfCanceled()
                    publish(MessageSearchPage(hits.toList(),
                        MessageSearchCursor(needle, conversationId, revisions, index, ordinal, row)))
                    published = hits.size
                    lastPublish = now
                }
                for (index in (cursor?.nextConversation ?: 0) until revisions.size) {
                    cancellationSignal.throwIfCanceled()
                    val conversation = revisions[index]
                    val resume = cursor?.takeIf { it.nextConversation == index }
                    val finished = searchBodies.scan(db, conversation, resume?.nextPhysical ?: 0, cancellationSignal, batch) { row, bodies ->
                        val start = if (resume != null && row == resume.nextPhysical) resume.nextExpanded else 0
                        for (ordinal in start until bodies.size) {
                            cancellationSignal.throwIfCanceled()
                            val body = bodies[ordinal]
                            val text = body.text
                            val at = text.indexOf(needle, ignoreCase = true)
                            if (at < 0) continue
                            if (publish == null && hits.size == pageSize) {
                                // Resume at the first unreturned match, not the previous page's last hit.
                                next = MessageSearchCursor(needle, conversationId, revisions, index, ordinal, row)
                                return@scan false
                            }
                            hits.add(MessageSearchHit(conversation.id, conversation.title, body.id,
                                retainedSearchSnippet(text, at, needle.length),
                                if (body.role == "user") "用户" else "助手", body.owner, body.segment))
                            preview(index, row, ordinal + 1)
                        }
                        preview(index, row + 1, 0)
                        true
                    }
                    if (!finished) break
                }
                MessageSearchPage(hits, next)
            }.also {
                cancellationSignal.throwIfCanceled()
                try { batch.save(database, cancellationSignal) }
                catch (_: android.database.sqlite.SQLiteException) { /* Derived data is optional. */ }
                cancellationSignal.throwIfCanceled()
            }
        }
    }

    private val messageVisibility = UsageStatisticsStore.MessageVisibility()

    // The complete diagnostic reader remains available to callers that need request coverage.
    fun stats(): UsageStatsSnapshot = readStats { db ->
        val usage = RecordedUsageReader.readAttributed(db)
        UsageStatisticsStore.snapshot(db, database.usageLaunchCount).copy(
            recordedUsage = usage.parentCoverage, attributedUsage = usage,
            accountingFailure = app.daiyu.android.model.usage.UsageAccounting.failures.value != null)
    }

    // The page uses the independent accounting ledger, never the runtime checkpoint payloads.
    // Publish it before inspecting message bodies, keeping both parts on one committed snapshot.
    fun pageStats(publish: (UsageStatsSnapshot) -> Unit, checkActive: () -> Unit): UsageStatsSnapshot {
        check(!database.readableDatabase.inTransaction())
        return readStats { db ->
            checkActive()
            val preview = UsageStatisticsStore.snapshot(db, database.usageLaunchCount, deferMessages = true)
                .copy(accountingFailure = app.daiyu.android.model.usage.UsageAccounting.failures.value != null)
            checkActive()
            publish(preview)
            messageVisibility.finish(db, preview, checkActive)
        }
    }

    private fun readStats(read: (android.database.sqlite.SQLiteDatabase) -> UsageStatsSnapshot): UsageStatsSnapshot {
        val db = database.readableDatabase
        // Keep the accounting queries on one snapshot without occupying WAL's writer
        // connection while scanning history. On older Android keep the existing transaction.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) db.beginTransactionReadOnly()
        else db.beginTransaction()
        try {
            val result = read(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun folders(): List<ConversationFolderUi> {
        val names = database.readableDatabase.rawQuery(
            "SELECT name FROM conversation_folders UNION SELECT folder FROM conversations WHERE folder<>'' ORDER BY 1", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return names.mapIndexed { index, name -> ConversationFolderUi(name, name, index) }
    }

    fun createFolder(name: String) {
        require(name.isNotBlank() && name.length <= 200)
        database.writableDatabase.insertOrThrow("conversation_folders", null, ContentValues().apply { put("name", name) })
    }

    fun changeFolder(name: String, replacement: String?) {
        require(name.isNotEmpty() && (replacement == null || replacement.isNotBlank() && replacement.length <= 200))
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            if (replacement != null) {
                check(folders().none { it.name == replacement }) { "文件夹名称已存在" }
                db.insertOrThrow("conversation_folders", null, ContentValues().apply { put("name", replacement) })
            }
            db.update("conversations", ContentValues().apply { put("folder", replacement.orEmpty()) }, "folder=?", arrayOf(name))
            db.delete("conversation_folders", "name=?", arrayOf(name))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun deleteAll() {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            database.conversations().forEach { database.delete(it.id) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
