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
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** 从当前应用数据库读取会话列表、搜索结果和用量统计。 */
internal class RetainedConversationData(private val database: ConversationDatabase, private val context: ContextService) {
    data class PaneSnapshot(
        val conversations: List<ConversationSummaryUi>,
        val folders: List<ConversationFolderUi>,
    )

    fun paneSnapshot(activeConversationId: ConversationId?): PaneSnapshot =
        PaneSnapshot(summaryRows(activeConversationId), folders())

    fun summaries(active: Message?): List<ConversationSummaryUi> = summaryRows(active?.conversationId)

    private fun summaryRows(activeConversationId: ConversationId?): List<ConversationSummaryUi> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val lastMessages = DatabaseTransactions { database.readableDatabase }.run(
            app.daiyu.android.storage.ConversationOutputTimes::read)
        return database.conversations().map { conversation ->
            val date = Instant.ofEpochMilli(conversation.updatedAt).atZone(zone)
            val groupDate = Instant.ofEpochMilli(conversation.sidebarDateMillis).atZone(zone).toLocalDate()
            val lastMessageAt = lastMessages[conversation.id.value]
            ConversationSummaryUi(
                id = conversation.id.value, title = conversation.title,
                preview = latestPreview(conversation.id),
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
    private fun latestPreview(id: ConversationId): String = DatabaseTransactions { database.readableDatabase }.run { db ->
        val messageId = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq DESC LIMIT 1",
            arrayOf(id.value)).use { if (it.moveToFirst()) it.getString(0) else null } ?: return@run ""
        val blocks = JSONArray(checkNotNull(SQLiteText.read(db, "messages", "blocks", "id", messageId)))
        buildString {
            var first = true
            for (index in 0 until blocks.length()) {
                val block = blocks.getJSONObject(index)
                if (block.getString("type") != "text") continue
                if (!first) append(' ')
                first = false
                val text = block.getString("text")
                append(text, 0, minOf(text.length, 160 - length))
                if (length == 160) break
            }
        }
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
