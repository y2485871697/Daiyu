package app.daiyu.android.ui

import android.content.ContentValues
import android.os.Build
import android.os.CancellationSignal
import app.daiyu.android.domain.context.ContextRevision
import java.security.MessageDigest
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.storage.UsageStatisticsStore
import app.daiyu.android.storage.SQLiteText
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
    }

    fun search(query: String): List<MessageSearchHit> = searchPage(query).results

    fun searchCurrentConversation(query: String, conversationId: String): List<MessageSearchHit> {
        require(conversationId.isNotBlank())
        return searchPage(query, conversationId).results
    }

    /**
     * 先完整读取并展开搜索范围内的会话历史，再对命中结果分页。
     * 每页在同一个 SQLite 快照内核对所有相关会话的版本，因此每次仍需读取完整会话历史。
     */
    fun searchPage(
        query: String,
        conversationId: String? = null,
        cursor: MessageSearchCursor? = null,
        cancellationSignal: CancellationSignal = CancellationSignal(),
        pageSize: Int = SEARCH_RESULT_LIMIT,
    ): MessageSearchPage {
        val needle = query.trim()
        require(needle.length <= 1000 && pageSize in 1..SEARCH_RESULT_LIMIT)
        require(conversationId == null || conversationId.isNotBlank())
        cancellationSignal.throwIfCanceled()
        if (cursor != null && (cursor.query != needle || cursor.conversationId != conversationId))
            throw SearchCursorInvalidatedException()
        if (needle.isEmpty()) return MessageSearchPage(emptyList())
        return context.searchRead(cancellationSignal) { db ->
            val conversations = db.rawQuery(
                "SELECT id,title FROM conversations WHERE id NOT GLOB 'voice-call-*'" +
                    (if (conversationId == null) "" else " AND id=?") +
                    " ORDER BY pinned DESC,updated DESC,id ASC",
                conversationId?.let { arrayOf(it) }, cancellationSignal,
            ).use { rows -> buildList {
                while (rows.moveToNext()) {
                    cancellationSignal.throwIfCanceled()
                    add(rows.getString(0) to rows.getString(1))
                }
            } }
            if (cursor != null && conversations != cursor.conversations.map { it.id to it.title })
                throw SearchCursorInvalidatedException()
            check(conversationId == null || conversations.size == 1) { "会话已不存在" }
            val revisions = ArrayList<SearchConversationRevision>(conversations.size)
            val hits = ArrayList<MessageSearchHit>(pageSize)
            var nextConversation = 0
            var nextExpanded = 0
            var hasMore = false
            for ((conversationIndex, conversation) in conversations.withIndex()) {
                cancellationSignal.throwIfCanceled()
                val (id, title) = conversation
                val stored = context.displayHistoryForSearch(db, ConversationId(id), cancellationSignal)
                val revision = searchRevision(stored, cancellationSignal)
                if (cursor != null && cursor.conversations[conversationIndex].revision != revision)
                    throw SearchCursorInvalidatedException()
                revisions.add(SearchConversationRevision(id, title, revision))
                val owners = buildMap {
                    for (owner in stored) for (segment in owner.historySegments) {
                        cancellationSignal.throwIfCanceled()
                        put(owner.runId.value to segment.messageId.value, owner.id.value)
                    }
                }
                val occurrences = mutableMapOf<Pair<String, String>, Int>()
                for ((expandedIndex, message) in MessageHistory.expand(stored).withIndex()) {
                    cancellationSignal.throwIfCanceled()
                    val identity = message.runId.value to message.id.value
                    val segmentIndex = occurrences[identity] ?: 0
                    occurrences[identity] = segmentIndex + 1
                    // Count occurrences even before the cursor: same-owner segments across pages
                    // must retain the exact segmentIndex used by the chat navigation mapper.
                    if (cursor != null && (conversationIndex < cursor.nextConversation ||
                            conversationIndex == cursor.nextConversation && expandedIndex < cursor.nextExpanded)) continue
                    val text = retainedSearchText(message.blocks)
                    val at = text.indexOf(needle, ignoreCase = true)
                    if (at < 0) continue
                    if (hits.size == pageSize) { hasMore = true; continue }
                    hits.add(MessageSearchHit(id, title, message.id.value,
                        retainedSearchSnippet(text, at, needle.length),
                        if (message.role == "user") "用户" else "助手",
                        owners[identity] ?: message.id.value, segmentIndex))
                    nextConversation = conversationIndex
                    nextExpanded = expandedIndex + 1
                }
            }
            cancellationSignal.throwIfCanceled()
            MessageSearchPage(hits.toList(), if (hasMore) MessageSearchCursor(
                needle, conversationId, revisions.toList(), nextConversation, nextExpanded,
            ) else null)
        }
    }

    private fun searchRevision(stored: List<Message>, signal: CancellationSignal): String {
        // ContextRevision includes blocks/protocol/segments/status, but deliberately omits time.
        // Frame each owner's fixed-size content digest and its timestamp metadata separately.
        val hash = MessageDigest.getInstance("SHA-256")
        fun field(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        for (message in stored) {
            signal.throwIfCanceled()
            field(ContextRevision.digest(listOf(message)))
            field("${message.createdAt}")
            field(message.historySegments.size.toString())
            for (segment in message.historySegments) {
                signal.throwIfCanceled()
                field("${segment.createdAt}")
            }
        }
        signal.throwIfCanceled()
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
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
