package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.assistants.ConversationSkills
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import app.daiyu.android.domain.*
import app.daiyu.android.context.Utf8Payload
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.ContextMessageColumns
import app.daiyu.android.context.ContextStorage
import app.daiyu.android.model.MessagesRequest
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class ConversationDatabase internal constructor(context: Context, private val afterSendRowsWritten: () -> Unit) : SQLiteOpenHelper(context, "conversations.db", null, 36), ConversationStore {
    constructor(context: Context) : this(context, {})
    internal val checkpointWrites = CheckpointWriteWindow()
    internal val restoredDeliveries = app.daiyu.android.delivery.RestoredDeliveryFiles(context)
    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setOpenParams(SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                .setSynchronousMode("FULL")
                .build())
        }
    }
    private val assistantPreferences = context.getSharedPreferences("daiyu-assistants", Context.MODE_PRIVATE)
    private fun installAssistants(db: SQLiteDatabase) = app.daiyu.android.assistants.SqliteAssistantStore.install(
        db, assistantPreferences.getString(app.daiyu.android.assistants.LegacyAssistantCodec.KEY, null))
    internal val usageLaunchCount: Int get() = usagePreferences.getInt("launch_count", 0)
    private val usagePreferences = context.getSharedPreferences("usage-statistics-local", Context.MODE_PRIVATE)
    internal val runtimeLockFile = java.io.File(context.getDatabasePath("conversations.db").canonicalPath + ".runtime-owner")
    /** A message row keeps the v4 columns as the legacy projection.  This column is an
     * append-only, lossless history of the provider attempts.  Empty means an old row and
     * is deliberately handled by the v4 codec (important for old backup digests). */
    private val historyColumn = "history_segments"
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            db.execSQL("PRAGMA synchronous=FULL")
        }
    }
    private val initialDisplay = RetainedDisplayWindow()
    private val chatRows = ChatRowRevision()
    private val recentIndexes = RecentHistoryIndexes()

    @Volatile private var openPool: SQLiteDatabase? = null
    internal fun trimChatCaches() {
        initialDisplay.clear(); chatRows.clear(); recentIndexes.clear()
        openPool?.let { app.daiyu.android.context.HistoryReceiptEvidence.clear(it) }
    }

    private val draftWrites = DraftWrites()
    @Synchronized internal fun enqueueDraft(owner: ConversationId?, text: String, failed: () -> Unit) {
        draftWrites.enqueue(checkNotNull(openPool), owner, text, failed)
    }
    internal fun awaitDraftWrites() = draftWrites.await()
    @Synchronized override fun close() {
        awaitDraftWrites()
        initialDisplay.clear()
        chatRows.clear(); recentIndexes.clear()
        openPool?.let { app.daiyu.android.context.HistoryReceiptEvidence.clear(it) }
        openPool = null
        super.close()
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        app.daiyu.android.context.DatabaseTransactions { db }.run { transaction ->
            app.daiyu.android.context.CompressionHistoryRevision.install(transaction)
            app.daiyu.android.assistants.SqliteAssistantStore.installDeleteMemoryColumn(transaction)
            ConversationSkills.install(transaction)
            RetainedDisplayWindow.install(transaction)
            CheckpointDisplayEvidence.install(transaction)
            RunningHistoryFrame.install(transaction)
            // validateRunHistory enumerates this run again after every SQL write.
            // Lead with run_id so the regular conversation/seq tail keeps its index.
            // Store only identities, never the potentially multi-MiB message columns.
            transaction.execSQL("CREATE INDEX IF NOT EXISTS messages_run_sequence ON messages(run_id,conversation_id,seq,id)")
            ChatRowRevision.install(transaction)
            HistoryDisplaySlice.install(transaction)
            ConversationOutputTimes.install(transaction)
            SQLiteChildTaskStore.installAssignmentSchema(transaction)
            app.daiyu.android.timeline.ChatTimelineStore.installArchiveIndex(transaction)
            PreparedChatDisplayStore.install(transaction)
            PreparedChatDisplayStore.installIdentityInvalidation(transaction)
            SearchTextIndex.install(transaction)
            app.daiyu.android.model.usage.SQLiteChildUsageStore.installSchema(transaction)
        }
        openPool = db
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT NOT NULL,draft TEXT NOT NULL,updated INTEGER NOT NULL,folder TEXT NOT NULL DEFAULT '',pinned INTEGER NOT NULL DEFAULT 0,assistant_id TEXT,workspace_binding TEXT)")
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL,run_id TEXT NOT NULL,role TEXT NOT NULL,blocks TEXT NOT NULL,status TEXT NOT NULL,error TEXT,protocol TEXT NOT NULL,history_segments TEXT NOT NULL DEFAULT '[]',created_at INTEGER CHECK(created_at IS NULL OR (typeof(created_at)='integer' AND created_at>=0)))")
        db.execSQL("CREATE INDEX messages_tail ON messages(conversation_id,seq)")
        ConversationModelSelections.install(db)
        createUiFolders(db)
        createComposer(db)
        installAssistants(db)
        ContextStorage.installSchema(db)
        SQLiteRuntimeStore.installSchema(db)
        SQLiteChildTaskStore.installSchema(db)
        app.daiyu.android.model.usage.SQLiteChildUsageStore.installSchema(db)
        app.daiyu.android.context.RuntimePreparationSchema.install(db)
        app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.install(db)
        installGenerationSchema(db)
        app.daiyu.android.title.SqliteTitleCommitAdapter.installSchema(db)
        app.daiyu.android.platform.NotificationHistoryStore.installSchema(db)
        ConversationCompletionMarkers.installSchema(db)
        RecordedUsageHistory.install(db)
        AssistantReplyIdentities.install(db)
        app.daiyu.android.timeline.ChatTimelineStore.install(db)
        UsageStatisticsStore.install(db)
        ConversationSidebarDates.install(db)
        MessageDisplayStore.install(db)
    }
    private fun installGenerationSchema(db: SQLiteDatabase) {
        SQLiteGenerationAttemptStore.installSchema(db)
        SQLiteGenerationOutputStore.installSchema(db)
    }
    private fun createComposer(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE composer(id INTEGER PRIMARY KEY CHECK(id=1),draft TEXT NOT NULL,workspace_binding TEXT)")
        db.execSQL("INSERT INTO composer(id,draft) VALUES(1,'')")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..35 && newVersion == 36) { "不支持此数据库版本" }
        if (oldVersion >= 10) app.daiyu.android.assistants.SqliteAssistantStore.installAutoMemoryColumn(db)
        if (oldVersion >= 34) { migrateVideoBlocks(db); return }
        if (oldVersion == 33) {

            SQLiteGenerationOutputStore.upgradeProtocols(db)
            SQLiteGenerationAttemptStore.upgradeOutcomeLimit(db)
            migrateVideoBlocks(db)
            return
        }
        // Preserve installed receipts, including an authoritative empty v8 import.
        val needsUsageReceiptBackfill = !db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf("conversation_usage_receipts")
        ).use { it.moveToFirst() }
        app.daiyu.android.timeline.ChatTimelineStore.install(db)
        // Install before the >=13 early return; do not rewrite timestamps.
        app.daiyu.android.title.SqliteTitleCommitAdapter.installSchema(db)
        app.daiyu.android.platform.NotificationHistoryStore.installSchema(db)
        ConversationCompletionMarkers.installSchema(db)
        RecordedUsageHistory.install(db)
        AssistantReplyIdentities.install(db)
        // No backfill: conversation.updated is not evidence of any message's creation time.
        // Existing-column check also supports old-schema test fixtures retaining newer columns.
        val hasMessageTime = db.rawQuery("PRAGMA table_info(messages)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == "created_at") found = true
            found
        }
        if (!hasMessageTime) db.execSQL("ALTER TABLE messages ADD COLUMN created_at INTEGER CHECK(created_at IS NULL OR (typeof(created_at)='integer' AND created_at>=0))")
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN assistant_id TEXT")
            installAssistants(db)
            if(oldVersion==1) createComposer(db)
            if(oldVersion<=2) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN folder TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE conversations ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            }
            if(oldVersion<=4) db.execSQL("ALTER TABLE messages ADD COLUMN history_segments TEXT NOT NULL DEFAULT '[]'")
            ContextStorage.installSchema(db)
            SQLiteRuntimeStore.installSchema(db)
            SQLiteChildTaskStore.installSchema(db)
            app.daiyu.android.model.usage.SQLiteChildUsageStore.installSchema(db)
            createUiFolders(db)
        }
        if (oldVersion >= 10) {
            val hasDescription = db.rawQuery("PRAGMA table_info(assistants)", null).use { c ->
                var found = false
                while (c.moveToNext()) if (c.getString(1) == "description") found = true
                found
            }
            if (!hasDescription) db.execSQL("ALTER TABLE assistants ADD COLUMN description TEXT NOT NULL DEFAULT ''")
        }
        // Install AFTER legacy child tables exist and BEFORE the >=13 early return.
        app.daiyu.android.context.RuntimePreparationSchema.install(db)
        app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.install(db)
        if (oldVersion < 11) upgradeGenerationSchema(db)
        if (oldVersion < 14) SQLiteChildTaskStore.installCommandSchema(db)
        SQLiteChildTaskStore.installDisplaySchema(db)
        SQLiteChildTaskStore.installAccessSchema(db)
        installUsageCreationColumns(db)
        app.daiyu.android.model.usage.SQLiteChildUsageStore.installSchema(db)
        CloudContextUsageStore.installSchema(db)
        ConversationUsageStore.installSchema(db)
        if (needsUsageReceiptBackfill) ConversationUsageStore.backfill(db)
        UsageStatisticsStore.install(db)
        ConversationSidebarDates.install(db)
        installWorkspaceBindings(db)
        ConversationModelSelections.install(db)
        MessageDisplayStore.install(db)
        SQLiteGenerationOutputStore.upgradeProtocols(db)
        SQLiteGenerationAttemptStore.upgradeOutcomeLimit(db)
        migrateVideoBlocks(db)
    }

    private fun migrateVideoBlocks(db: SQLiteDatabase) {
        val legacy = SQLiteMessageVideoStore.legacyRows(db)
        val runs = legacy.keys.mapNotNull { id ->
            db.rawQuery("SELECT conversation_id,run_id FROM messages WHERE id=?", arrayOf(id)).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getString(1) else null
            }
        }.distinct()
        val migrated = mutableListOf<app.daiyu.android.model.videos.MessageVideoInput>()
        runs.forEach { (conversation, run) ->
            val ids = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? AND run_id=? ORDER BY seq",
                arrayOf(conversation, run)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            val rows = ids.map { storedMessage(db, ConversationId(conversation), it) }
            val inputs = rows.flatMap { row -> legacy[row.id.value]?.let { MessageVideoInputCodec.decode(row, it) }.orEmpty() }
                .groupBy { it.owner }.map { (owner, parts) ->
                    app.daiyu.android.model.videos.MessageVideoInput(owner, parts.flatMap { it.references }.distinct())
                }
            rows.forEach { row -> writeVideoBlocks(db, row, row.withVideoInputs(inputs)) }
            migrated += inputs
        }
        // Old checkpoints can own the same supplemental user segments as the message rows.
        // Update their copies as part of the upgrade so recovery cannot write the old blocks back.
        if (migrated.isNotEmpty()) {
            val byConversation = migrated.groupBy { it.owner.conversationId }
            val writer = CheckpointJsonWriter(retainUtf8Fragments = false)
            for ((conversation, inputs) in byConversation) {
                val ids = db.rawQuery("SELECT message_id FROM runtime_checkpoints WHERE conversation_id=?",
                    arrayOf(conversation)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                ids.forEach { id ->
                    val raw = checkNotNull(SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", id))
                    val decoded = RunCheckpointCodec.decodeWithRecovery(raw)
                    val checkpoint = decoded.checkpoint
                    val updated = checkpoint.copy(message = checkpoint.message.withVideoInputs(inputs),
                        history = checkpoint.history.map { it.withVideoInputs(inputs) },
                        supplements = checkpoint.supplements.map { it.withVideoInputs(inputs) })
                    if (updated != checkpoint) {
                        val bytes = RunCheckpointCodec.encodeUtf8(updated, writer, decoded.recoverySourceOwner)
                        db.compileStatement("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT) WHERE message_id=?").use {
                            it.bindBlob(1, bytes); it.bindString(2, id); check(it.executeUpdateDelete() == 1)
                        }
                    }
                }
            }
        }
        db.execSQL("DROP TABLE IF EXISTS message_video_witnesses")
        db.execSQL("DROP TABLE IF EXISTS message_video_inputs")
    }

    private fun writeVideoBlocks(db: SQLiteDatabase, before: Message, after: Message) {
        if (before == after) return
        check(db.update("messages", ContentValues().apply {
            put("blocks", encodeStoredBlocks(after.blocks).toString())
            put(historyColumn, MessageHistoryCodec.encode(after.historySegments).toString())
        }, "id=?", arrayOf(before.id.value)) == 1)
    }
    private fun installWorkspaceBindings(db: SQLiteDatabase) {
        // Legacy fixtures can keep newer columns while lowering user_version.
        // Run after v1 has created composer and before the >=13 early return.
        listOf("conversations", "composer").forEach { table ->
            val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                var found = false
                while (c.moveToNext()) if (c.getString(1) == "workspace_binding") found = true
                found
            }
            if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN workspace_binding TEXT")
        }
    }
    /** Opaque canonical binding descriptions only; authorization/JSON decoding belongs to workspace. */
    private fun validateWorkspaceBinding(value: String?) {
        if (value != null) {
            require(value.isNotBlank()) { "工作区绑定不能为空白" }
            Utf8Payload.byteCount(value, 4096)
        }
    }
    internal fun workspaceBinding(id: ConversationId?): String? = workspaceBinding(readableDatabase, id)
    private fun workspaceBinding(db: SQLiteDatabase, id: ConversationId?): String? {
        val table = if (id == null) "composer" else "conversations"
        return db.rawQuery("SELECT workspace_binding FROM $table WHERE id=?", arrayOf(id?.value ?: "1")).use {
            check(it.moveToFirst()) { "会话或新聊天草稿不存在" }
            if (it.isNull(0)) null else it.getString(0)
        }
    }
    internal fun bindWorkspace(id: ConversationId?, expected: String?, next: String?): Boolean {
        validateWorkspaceBinding(next)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val table = if (id == null) "composer" else "conversations"
            val args = if (expected == null) arrayOf(id?.value ?: "1") else arrayOf(id?.value ?: "1", expected)
            val predicate = if (expected == null) "workspace_binding IS NULL" else "workspace_binding=?"
            val changed = db.update(table, ContentValues().apply { put("workspace_binding", next) },
                "id=? AND $predicate", args) == 1
            if (!changed) return false // Do not commit even trigger side effects of a failed CAS.
            check(workspaceBinding(db, id) == next) { "工作区绑定回执不匹配" }
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }
    private fun installUsageCreationColumns(db: SQLiteDatabase) {
        listOf("child_request_usage", "runtime_preparations", "context_usage", RecordedUsageHistory.REQUESTS).forEach { table ->
            val columns = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            if ("cache_creation_tokens" !in columns) db.execSQL("ALTER TABLE $table ADD COLUMN cache_creation_tokens INTEGER")
        }
    }
    private fun upgradeGenerationSchema(db: SQLiteDatabase) {
        val hasOutputs = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf(SQLiteGenerationOutputStore.TABLE)).use { it.moveToFirst() }
        if (!hasOutputs) {
            installGenerationSchema(db)
            return
        }
        // Check the OLD storage classes before INTEGER/TEXT affinity can normalize bad data.
        val integerRanges = mapOf("output_index" to "0 AND 31", "byte_count" to "1 AND 9223372036854775807",
            "width" to "1 AND 2147483647", "height" to "1 AND 2147483647",
            "duration_ms" to "0 AND 9223372036854775807")
        val textColumns = listOf("operation_id", "item_id", "fingerprint", "protocol", "account_scope",
            "conversation_id", "assistant_id", "run_id", "tool_call_id", "tool_name", "receipt", "kind", "mime_type", "sha256")
        val invalid = (integerRanges.map { (column, range) ->
            "typeof($column)!='integer' OR $column NOT BETWEEN $range"
        } + textColumns.map { "typeof($it)!='text'" }).joinToString(" OR ")
        db.rawQuery("SELECT 1 FROM generation_outputs WHERE $invalid LIMIT 1", null).use {
            check(!it.moveToFirst()) { "生成数据类型无效，保留原数据库" }
        }
        // SQLiteOpenHelper owns this transaction. Reject invalid legacy rows without deleting them.
        db.execSQL("ALTER TABLE generation_outputs RENAME TO generation_outputs_v10")
        db.execSQL("DROP INDEX IF EXISTS generation_outputs_owner")
        installGenerationSchema(db)
        val columns = "operation_id,item_id,output_index,fingerprint,protocol,account_scope," +
            "conversation_id,assistant_id,run_id,tool_call_id,tool_name,receipt,kind,mime_type," +
            "byte_count,sha256,width,height,duration_ms"
        db.execSQL("INSERT INTO generation_outputs($columns) SELECT $columns FROM generation_outputs_v10")
        db.execSQL("DROP TABLE generation_outputs_v10")
    }
    private fun createUiFolders(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS conversation_folders(name TEXT PRIMARY KEY NOT NULL CHECK(length(name)>0 AND length(name)<=200))")
        db.execSQL("INSERT OR IGNORE INTO conversation_folders(name) SELECT DISTINCT folder FROM conversations WHERE folder<>''")
    }
    fun draft():String {
        awaitDraftWrites()
        val db=readableDatabase
        db.beginTransaction()
        try {
            val result=composerDraft(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }
    private fun composerDraft(db: SQLiteDatabase): String {
        // Same byte-based 64 KiB reads as SQLiteText; composer has no message-size ceiling.
        // Reading a whole draft into a CursorWindow breaks unrelated sends in old chats.
        val length=db.rawQuery("SELECT length(CAST(draft AS BLOB)) FROM composer WHERE id=1",null).use {
            check(it.moveToFirst()) {"发送草稿不存在"}; it.getLong(0)
        }
        val bytes=java.io.ByteArrayOutputStream(); var start=1L
        while(start<=length) {
            val part=db.rawQuery("SELECT substr(CAST(draft AS BLOB),?,65536) FROM composer WHERE id=1",arrayOf(start.toString())).use {
                check(it.moveToFirst()) {"发送草稿不存在"}; it.getBlob(0)
            }
            check(part.isNotEmpty() && bytes.size().toLong()+part.size<=length)
            bytes.write(part); start+=part.size
        }
        check(bytes.size().toLong()==length)
        return Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
    internal fun writeSuccessorDraft(owner: ConversationId?, successor: app.daiyu.android.ComposerSuccessorDraft,
        text: String) = draftTransaction { db ->
        val table = if (owner == null) "composer" else "conversations"
        val id = owner?.value ?: "1"
        check(db.update(table, ContentValues().apply { put("draft", text) }, "id=?", arrayOf(id)) == 1)
        successor.text = text
    }

    internal fun moveComposerSuccessor(id: ConversationId, text: String): Boolean {
        awaitDraftWrites()
        var moved = false
        transaction { db ->
            if (composerDraft(db) != text) return@transaction
            if (db.update("conversations", ContentValues().apply { put("draft", text) },
                    "id=? AND draft=''", arrayOf(id.value)) != 1) return@transaction
            check(db.update("composer", ContentValues().apply { put("draft", "") }, "id=1", null) == 1)
            moved = true
        }
        return moved
    }

    fun draft(text:String) {awaitDraftWrites();check(writableDatabase.update("composer",ContentValues().apply {put("draft",text)},"id=1",null)==1)}
    fun recover() { SQLiteRuntimeStore.acquire(this).use { it.recoverPending() } }
    internal fun recoverUncheckpointed(db: SQLiteDatabase) {
        db.execSQL("UPDATE messages SET status='INTERRUPTED',error='上次运行中断' WHERE status='RUNNING' AND NOT EXISTS (SELECT 1 FROM runtime_checkpoints WHERE message_id=messages.id)")
    }
    private fun conversationRow(c: Cursor) = Conversation(ConversationId(c.getString(0)), c.getString(1),
        c.getString(2), c.getLong(3), c.getString(4), c.getInt(5) != 0, c.getString(6), c.getString(7), c.getLong(8))

    internal fun readConversationTitle(id: ConversationId): String? =
        readableDatabase.rawQuery("SELECT title FROM conversations WHERE id=?",
            arrayOf(id.value)).use { if (it.moveToFirst()) it.getString(0) else null }

    internal fun visibleConversation(id: ConversationId, timing: RecentReadTiming? = null): Conversation? {
        awaitDraftWrites()
        timing?.apply { draftUs = lap() }
        return readableDatabase.rawQuery(
            "SELECT id,title,draft,updated,folder,pinned,assistant_id,workspace_binding,sidebar_date FROM conversations WHERE id=? AND id NOT GLOB 'voice-call-*'",
            arrayOf(id.value),
        ).use { if (it.moveToFirst()) conversationRow(it) else null }
    }

    fun conversations(query:String="",folder:String?=null): List<Conversation> {
        awaitDraftWrites()
        require(query.length<=1000 && (folder==null || folder.length<=200))
        val conditions=mutableListOf<String>("id NOT GLOB 'voice-call-*'");val args=mutableListOf<String>()
        if(folder!=null) {conditions.add("folder=?");args.add(folder)}
        val where=if(conditions.isEmpty()) "" else " WHERE "+conditions.joinToString(" AND ")
        val list=readableDatabase.rawQuery("SELECT id,title,draft,updated,folder,pinned,assistant_id,workspace_binding,sidebar_date FROM conversations$where ORDER BY pinned DESC,updated DESC,id ASC",args.toTypedArray()).use {c->
            buildList {while(c.moveToNext()) add(conversationRow(c))}
        }
        if(query.isEmpty()) return list
        val matches=mutableSetOf<String>()
        val candidates=list.map {it.id.value}.toSet()
        readableDatabase.rawQuery("SELECT conversation_id,id FROM messages ORDER BY seq",null).use {c->while(c.moveToNext()) {
            val id=c.getString(0)
            if(id in candidates && id !in matches && storedMessage(readableDatabase,ConversationId(id),c.getString(1)).blocks.any {block->when(block) {
                is MessageBlock.Text->query in block.text
                is MessageBlock.Video, is MessageBlock.Image->false // References are not searchable text or local paths.
                is MessageBlock.Tool->query in block.invocation.arguments || block.result?.contains(query)==true
            }}) matches.add(id)
        }}
        return list.filter {query in it.title || query in it.draft || it.id.value in matches}
    }
    fun organize(id:ConversationId,folder:String,pinned:Boolean) {
        require(folder.length<=200)
        check(writableDatabase.update("conversations",ContentValues().apply {put("folder",folder);put("pinned",if(pinned) 1 else 0)},"id=?",arrayOf(id.value))==1) {"会话不存在"}
    }
    internal fun initializeModelBindings(fallback: ConversationModelBinding?) = transaction { db ->
        ConversationModelSelections.initialize(db, fallback)
    }
    internal fun modelBinding(id: ConversationId?): ConversationModelBinding? = ConversationModelSelections.read(readableDatabase, id)
    internal fun inheritModelBinding(source: ConversationId?, target: ConversationId?) = transaction { db ->
        ConversationModelSelections.inherit(db, source, target)
    }
    internal fun bindModel(id: ConversationId?, expected: ConversationModelBinding?, replacement: ConversationModelBinding): Boolean {
        var changed = false
        transaction { db ->
            if (id != null) check(db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(id.value)).use { it.moveToFirst() }) { "会话不存在" }
            if (ConversationModelSelections.read(db, id) == expected) {
                ConversationModelSelections.write(db, id, replacement)
                if (id != null && isTemporaryVoice(id.value)) VoiceCallModelMemory.write(db, replacement)
                changed = true
            }
        }
        return changed
    }
    fun selectedAssistantId(): String = readableDatabase.rawQuery("SELECT selected_id FROM assistant_selection WHERE id=1", null).use {
        check(it.moveToFirst()) { "助手选择不存在" }; it.getString(0)
    }
    fun assistantId(id: ConversationId): String? = readableDatabase.rawQuery("SELECT assistant_id FROM conversations WHERE id=?", arrayOf(id.value)).use {
        check(it.moveToFirst()) { "会话不存在" }; it.getString(0)
    }
    private fun requireAssistant(db: SQLiteDatabase, id: String?) {
        if (id == null) throw app.daiyu.android.assistants.MissingAssistantBindingException()
        if (!db.rawQuery("SELECT 1 FROM assistants WHERE id=?", arrayOf(id)).use { it.moveToFirst() })
            throw app.daiyu.android.assistants.AssistantNotFoundException(id)
    }
    /** Explicit repair only. NULL and dangling IDs are distinct expected states. */
    fun bindAssistant(id: ConversationId, expected: String?, replacement: String): Boolean {
        var changed = false
        transaction { db ->
            requireAssistant(db, replacement)
            check(!db.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? AND status='RUNNING'", arrayOf(id.value)).use { it.moveToFirst() }) { "会话正在运行" }
            changed = db.update("conversations", ContentValues().apply { put("assistant_id", replacement) },
                if(expected==null) "id=? AND assistant_id IS NULL" else "id=? AND assistant_id=?",
                if(expected==null) arrayOf(id.value) else arrayOf(id.value, expected)) == 1
            if (changed) check(db.rawQuery("SELECT 1 FROM conversations WHERE id=? AND assistant_id=?", arrayOf(id.value, replacement)).use { it.moveToFirst() }) { "助手绑定回执不匹配" }
        }
        return changed
    }
    fun create(assistantId: String? = null, workspaceBinding: String? = null, modelSource: ConversationId? = null, temporaryVoice: Boolean = false):Conversation {
        validateWorkspaceBinding(workspaceBinding)
        val value=Conversation(ConversationId((if (temporaryVoice) "voice-call-" else "") + UUID.randomUUID().toString()),if (temporaryVoice) "语音对话" else "新会话","",System.currentTimeMillis(),assistantId=assistantId,workspaceBinding=workspaceBinding)
        transaction { db ->
            // NULL is reserved for explicit legacy/import fixtures, never a global fallback.
            if (assistantId != null) requireAssistant(db, assistantId)
            check(db.insertOrThrow("conversations",null,ContentValues().apply {put("id",value.id.value);put("title",value.title);put("draft","");put("updated",value.updatedAt);put("assistant_id",assistantId);put("workspace_binding",workspaceBinding)}) != -1L)
            UsageStatisticsStore.created(db, value.id.value, value.updatedAt)
            if (temporaryVoice) ConversationModelSelections.write(db, value.id,
                VoiceCallModelMemory.readOrInitialize(db) { ConversationModelSelections.read(db, modelSource) })
            else {
                ConversationModelSelections.inherit(db, modelSource, value.id)
                ConversationSkills.inherit(db, modelSource, value.id)
            }
            check(workspaceBinding(db, value.id) == workspaceBinding) { "创建工作区绑定回执不匹配" }
        }
        return value
    }
    internal fun temporaryVoiceConversations(limit: Int = 100): List<ConversationId> {
        require(limit in 1..100)
        return readableDatabase.rawQuery("SELECT id FROM conversations WHERE id GLOB 'voice-call-*' LIMIT ?",
            arrayOf(limit.toString())).use { c -> buildList {
            while (c.moveToNext()) {
                val id = c.getString(0)
                check(isTemporaryVoice(id)) { "invalid_voice_call_owner" }
                add(ConversationId(id))
            }
        } }
    }
    internal companion object {
        fun isTemporaryVoice(id: String): Boolean = id.startsWith("voice-call-") &&
            runCatching { UUID.fromString(id.removePrefix("voice-call-")).toString() == id.removePrefix("voice-call-") }.getOrDefault(false)
    }
    fun draft(id: ConversationId, text: String) {awaitDraftWrites();check(writableDatabase.update("conversations",ContentValues().apply {put("draft",text)},"id=?",arrayOf(id.value))==1) {"会话不存在"}}
    fun rename(id: ConversationId, title: String) { require(title.isNotBlank());check(writableDatabase.update("conversations",ContentValues().apply {put("title",title)},"id=?",arrayOf(id.value))==1) {"会话不存在"}}
    fun delete(id: ConversationId) {
        awaitDraftWrites()
        transaction { db ->
            deleteConversation(db, id)
            assertConversationDeleted(db, id)
            ConversationSpaceReclaim.deferLargeTrim(db)
        }
    }
    fun deleteConversations(ids: Set<ConversationId>) {
        awaitDraftWrites()
        require(ids.isNotEmpty())
        val trace = if (RuntimeDiagnostics.enabled) RuntimeDiagnostics.DeleteTrace() else null
        fun mark(code: RuntimeDiagnostics.Code) {
            if (trace == null) return
            val bytes = try { java.io.File(runtimeLockFile.path.removeSuffix(".runtime-owner") + "-wal").length() }
                catch (_: SecurityException) { -1L }
            trace.mark(code, bytes)
        }
        mark(RuntimeDiagnostics.Code.DELETE_TX_WAIT)
        transaction { db ->
            mark(RuntimeDiagnostics.Code.DELETE_TX_ENTERED)
            ids.forEach { id ->
                db.rawQuery("SELECT 1 FROM conversations WHERE id=? LIMIT 1", arrayOf(id.value)).use {
                    check(it.moveToFirst()) { "所选会话已变化，请重新选择" }
                }
            }
            ids.forEach { id ->
                check(deleteConversation(db, id) == 1) { "会话删除未确认" }
            }
            ids.forEach { id -> assertConversationDeleted(db, id) }
            ConversationSpaceReclaim.deferLargeTrim(db)
            mark(RuntimeDiagnostics.Code.DELETE_COMMIT_BEGIN)
        }
        mark(RuntimeDiagnostics.Code.DELETE_COMMIT_RETURNED)
    }
    private fun assertConversationDeleted(db: SQLiteDatabase, id: ConversationId) {
        db.rawQuery("SELECT 1 FROM conversations WHERE id=? LIMIT 1", arrayOf(id.value)).use {
            check(!it.moveToFirst()) { "会话删除未确认" }
        }
        db.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? LIMIT 1", arrayOf(id.value)).use {
            check(!it.moveToFirst()) { "消息删除未确认" }
        }
    }
    private fun deleteConversation(db: SQLiteDatabase, id: ConversationId): Int {
        UsageStatisticsStore.retire(db, id.value)
        db.delete(SQLiteGenerationOutputStore.TABLE, "conversation_id=?", arrayOf(id.value))
        db.rawQuery("SELECT 1 FROM generation_outputs WHERE conversation_id=? LIMIT 1", arrayOf(id.value)).use {
            check(!it.moveToFirst()) { "生成引用未删除，保留会话" }
        }
        // Paid-attempt tombstones outlive deleted messages; deletion never permits a new POST.
        db.execSQL("DELETE FROM neutral_assets WHERE message_id IN (SELECT id FROM messages WHERE conversation_id=?)", arrayOf(id.value))
        db.delete("context_archives","conversation_id=?",arrayOf(id.value))
        db.delete("context_branches","conversation_id=?",arrayOf(id.value))
        db.delete("context_usage","branch_id=?",arrayOf(id.value))
        db.delete("messages","conversation_id=?",arrayOf(id.value))
        ConversationModelSelections.delete(db, id)
        return db.delete("conversations","id=?",arrayOf(id.value))
    }
    internal fun storedMessage(db: SQLiteDatabase, conversation: ConversationId, messageId: String,
        decodeReuse: CommitMessageDecodeReuse? = null, strictBlocks: Boolean = false,
        compactRead: Boolean = false, runtimePoint: RuntimeRowRead.Point? = null,
        proofSource: Message? = null): Message =
        readMessageRow(db, conversation, messageId, decodeReuse, strictBlocks, compactRead, null,
            runtimePoint = runtimePoint, updated = proofSource)

    // The action index has already admitted this physical row, not a display
    // projection. Its byte count only selects a reader; never a revision or a
    // cached result. No mounted UI strings, checkpoint witnesses or send path.
    internal fun storedActionMessage(db: SQLiteDatabase, conversation: ConversationId, messageId: String,
        rowBytes: Long, compactRead: Boolean): Message {
        check(db.inTransaction())
        if (rowBytes < SQLiteText.CHUNK_BYTES) return storedMessage(db, conversation, messageId,
            strictBlocks = true, compactRead = compactRead)
        return readMessageRow(db, conversation, messageId, decodeReuse = null, strictBlocks = true,
            compactRead = false, boundHistory = null, window = WindowMessageColumns())
    }

    private fun readMessageRow(db: SQLiteDatabase, conversation: ConversationId, messageId: String,
        decodeReuse: CommitMessageDecodeReuse?, strictBlocks: Boolean, compactRead: Boolean,
        boundHistory: ByteArray?, boundBlocks: ByteArray? = null, textHint: String? = null,
        decodedPrior: Message? = null, priorWriter: CheckpointJsonWriter? = null,
        writtenText: MessageHistorySegment? = null, runtimePoint: RuntimeRowRead.Point? = null,
        candidate: RuntimeRowRead.Written? = null, updated: Message? = null,
        window: WindowMessageColumns? = null): Message {
        if (!strictBlocks && boundHistory == null && boundBlocks == null && db.inTransaction()) {
            decodeReuse?.runningRow(db, conversation.value, messageId)?.let { return it }
            if (runtimePoint != null) decodeReuse?.compactPrior(db, conversation.value, messageId, runtimePoint)?.let { return it }
        }
        // rawQuery binds strings; only a numeric comparison can exclude oversized rows.
        val compact = if (runtimePoint != null && !strictBlocks && decodeReuse != null && db.inTransaction() &&
            (boundHistory?.size ?: 0) < SQLiteText.CHUNK_BYTES && (boundBlocks?.size ?: 0) < SQLiteText.CHUNK_BYTES) {
            val transferred = if (runtimePoint == RuntimeRowRead.Point.AFTER_MESSAGE && candidate != null &&
                updated != null && updated.id.value == messageId && updated.conversationId == conversation && boundHistory != null)
                decodeReuse.compactWritten(db, updated, boundBlocks ?: candidate.detachedBody,
                    boundHistory, candidate, ::encodeStoredBlocks) else null
            transferred ?: RuntimeRowRead.read(db, messageId, conversation.value, runtimePoint, candidate)
        } else if (compactRead && db.inTransaction()) db.rawQuery(
            "SELECT run_id,role,status,created_at,blocks,error,protocol,history_segments FROM messages " +
                "WHERE id=? AND conversation_id=? AND ${ChatHistoryPayload.RAW_BYTES_SQL} < CAST(? AS INTEGER)",
            arrayOf(messageId, conversation.value, (SQLiteText.CHUNK_BYTES / 2).toString())).use { c ->
            if (!c.moveToFirst()) null else StoredMessageColumns(messageId, conversation.value, c.getString(0),
                c.getString(1), c.getString(2), if (c.isNull(3)) null else c.getLong(3), c.getString(4),
                c.getString(5), c.getString(6), c.getString(7))
        } else null
        if (compact != null) {
            fun decode(): Message {
                if (runtimePoint != null) RuntimeDiagnostics.checkpointPressure?.decodingRow(runtimePoint.ordinal)
                // A compact byte key has no parseable string fallback. Only a
                // matching local tree from this read may supply that decoder.
                check(compact.compactBody == null || candidate?.body != null)
                check(compact.compactHistory == null || candidate?.history != null)
                if (candidate == null || runtimePoint != RuntimeRowRead.Point.AFTER_MESSAGE || strictBlocks ||
                    decodeReuse == null || (candidate.body == null && candidate.history == null)) {
                    return decodeStoredMessage(compact, strictBlocks, receipts = decodeReuse?.historyReceipts)
                }
                RuntimeDiagnostics.checkpointPressure?.let { counter ->
                    if (candidate.body != null) counter.bodyTree.incrementAndGet()
                    if (candidate.history != null) counter.historyTree.incrementAndGet()
                }
                // The scalar values, protocol and cache key are still the fresh SQL read.
                // Run both domain decoders and the normal validation, not a write echo.
                return decodeStoredMessage(compact, false, receipts = decodeReuse.historyReceipts, verified = candidate)
            }
            fun validate(message: Message) {
                MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)
                MessageImages.validate(message)
            }
            return if (runtimePoint == RuntimeRowRead.Point.AFTER_MESSAGE && candidate != null && decodeReuse != null)
                decodeReuse.readRow(compact, boundBlocks ?: candidate.detachedBody, boundHistory, ::decode, ::validate)
            else decodeReuse?.read(compact, ::decode, ::validate) ?: decode().also(::validate)
        }
        // The same transaction still reads every admitted column below. Avoid
        // materializing the entire history again just to select its decoder.
        val historyLength = if (window != null) SQLiteText.historyLengthSql(db) else "length(CAST(history_segments AS BLOB))"
        val metadata = db.rawQuery("SELECT run_id,role,status,created_at," +
            "$historyLength FROM messages WHERE id=? AND conversation_id=?",
            arrayOf(messageId, conversation.value)).use { c ->
            check(c.moveToFirst()) { "消息不存在" }
            if (runtimePoint == RuntimeRowRead.Point.AFTER_MESSAGE && c.getString(2) == RunStatus.STOPPED.name) {
                // getLong alone silently rounds a trigger's REAL timestamp.
                check(c.isNull(3) || c.getType(3) == android.database.Cursor.FIELD_TYPE_INTEGER) { "消息创建时间无效" }
            }
            StoredRowMetadata(c.getString(0), c.getString(1), c.getString(2),
                if (c.isNull(3)) null else c.getLong(3), c.getLong(4))
        }
        val streamed = db.inTransaction() && metadata.historyBytes >= SQLiteText.CHUNK_BYTES
        // The preceding checkpoint, pre-trigger row or proposed UPDATE is a
        // source of candidate trees only, never a substitute for reading SQL.
        val hint = decodedPrior ?: updated
        // A running turn may be several MiB even though each SQL column is
        // below the streaming threshold. Under pressure neither the raw nor
        // decoded cache admits it. Prove the hint again at EACH read instead
        // of expanding three full sets of strings in one commit. Never change
        // the normal decoder or cache eligibility on a failed comparison.
        if (!strictBlocks && decodeReuse != null && hint != null &&
            metadata.historyBytes in (128L * 1024)..(64L * SQLiteText.CHUNK_BYTES) &&
            hint.id.value == messageId && hint.conversationId == conversation && hint.runId.value == metadata.runId &&
            metadata.role == Message.ASSISTANT_ROLE && hint.role == metadata.role &&
            metadata.status == RunStatus.RUNNING.name && hint.status == RunStatus.RUNNING &&
            hint.createdAt == metadata.createdAt && hint.error == null && hint.historySegments.isNotEmpty()) {
            val prove = when {
                !streamed -> db.inTransaction() && db !== SQLiteText.replayLegacyDb && decodeReuse.rowCachePaused
                // Older Android only maps oversized streamed histories with
                // an actual prior or post-write proposal, not a new delta.
                android.os.Build.VERSION.SDK_INT < 35 -> db !== SQLiteText.replayLegacyDb &&
                    metadata.historyBytes > CommitMessageDecodeReuse.MAX_WITNESS_BYTES &&
                    metadata.historyBytes <= HistoryRange.RAW_LIMIT && HistoryRange.canMapCopy &&
                    (runtimePoint != RuntimeRowRead.Point.BEFORE || decodedPrior != null)
                metadata.historyBytes > CommitMessageDecodeReuse.MAX_WITNESS_BYTES -> true
                // Keep hot witnesses and the post-UPDATE bound pair on their own paths.
                else -> boundHistory == null && boundBlocks == null && !decodeReuse.hasRow(messageId) &&
                    (hint.blocks.size > 1 || hint.historySegments.size > 1 ||
                        hint.historySegments.first().protocolItems.isNotEmpty() ||
                        hint.historySegments.first().blocks.size > 1)
            }
            if (prove) readOversizedRunning(db, hint, metadata.historyBytes, decodeReuse,
                runtimePoint ?: RuntimeRowRead.Point.AFTER_MESSAGE)?.let { return it }
        }
        val pair = if (streamed && !strictBlocks && metadata.status == RunStatus.RUNNING.name &&
            boundBlocks != null && boundHistory != null && metadata.historyBytes == boundHistory.size.toLong())
            decodeReuse?.takeWrittenPair(db, messageId, boundHistory, boundBlocks, textHint, priorWriter, writtenText,
                candidate?.takeIf { runtimePoint == RuntimeRowRead.Point.AFTER_MESSAGE })
        else if (streamed && !strictBlocks && metadata.status == RunStatus.RUNNING.name &&
            decodedPrior != null && priorWriter != null && decodedPrior.conversationId == conversation &&
            decodedPrior.runId.value == metadata.runId && decodedPrior.role == metadata.role &&
            decodedPrior.createdAt == metadata.createdAt && boundHistory == null && boundBlocks == null)
            decodeReuse?.coldPair(db, messageId, metadata.historyBytes, decodedPrior, priorWriter, ::encodeStoredBlocks)
        else null
        val bound = pair?.history ?: if (streamed && boundHistory != null && metadata.historyBytes == boundHistory.size.toLong())
            decodeReuse?.readBoundHistory(db, messageId, boundHistory) else null
        val verified = if (streamed && bound == null) decodeReuse?.verifiedHistory(db, messageId) else null
        // On a cold terminal read, decoding and owner validation both check the
        // same oversized screen receipt. Keep that proof local to this one row.
        val coldTerminal = streamed && decodeReuse == null && metadata.role == Message.ASSISTANT_ROLE &&
            (metadata.status == RunStatus.STOPPED.name || metadata.status == RunStatus.COMPLETED.name)
        val receipts = decodeReuse?.historyReceipts ?: if (coldTerminal) ScreenHistoryReceiptReuse(maxEntries = 1) else null
        val history = bound ?: if (streamed && verified == null) SQLiteText.readMeasuredHistory(db, messageId,
            metadata.historyBytes, decodeReuse?.historyWitnessLimit ?: 0) {
                if (window == null) MessageHistoryCodec.read(it, receipts)
                else MessageHistoryCodec.read(it, receipts, window.scratch)
            } else null
        if (coldTerminal && history != null) {
            val segment = history.value.singleOrNull()
            if (segment != null && segment.role == metadata.role && segment.messageId.value == messageId) {
                readTerminalOwner(db, conversation, metadata, segment, strictBlocks, checkNotNull(receipts))?.let { return it }
            }
        }
        // Large chat windows and admitted action rows stream the two independent
        // owner columns. Actions must use the archive decoder, not display rules.
        if (window != null) {
            check(db.inTransaction() && decodeReuse == null && runtimePoint == null)
            val segments = history?.value ?: MessageHistoryCodec.decode(storedArray(requireNotNull(
                SQLiteText.read(db, "messages", historyColumn, "id", messageId))), receipts)
            val blocks = if (strictBlocks) {
                // Same count and cross-block identity rules as ArchiveCodec.decodeBlocks.
                val tools = HashSet<String>()
                var count = 0
                window.blocks(db, messageId, segments) { block ->
                    require(++count <= ArchiveCodec.MAX_BLOCKS) { "消息块数量超限" }
                    ArchiveCodec.decodeBlock(block, tools)
                }
            } else window.blocks(db, messageId, segments, ::decodeStoredBlock)
            val owner = Message(MessageId(messageId), conversation, RunId(metadata.runId), metadata.role,
                blocks, RunStatus.valueOf(metadata.status),
                SQLiteText.read(db, "messages", "error", "id", messageId), window.protocol(db, messageId, segments),
                segments, createdAt = metadata.createdAt)
            MessageHistoryCodec.validate(owner, receipts)
            MessageImages.validate(owner)
            return owner
        }
        if (streamed && decodeReuse != null && bound == null && verified == null)
            RuntimeDiagnostics.checkpointPressure?.historyReread(metadata.historyBytes)
        fun text(column: String) = if (decodeReuse == null) SQLiteText.read(db, "messages", column, "id", messageId)
            else decodeReuse.textReads.read(db, messageId, column)
        // A private byte copy replaces the retained raw String, within the
        // existing charge. Decode and validate it normally on every cache miss.
        val copyEligible = bound != null && boundBlocks != null && boundBlocks.size >= SQLiteText.CHUNK_BYTES &&
            metadata.status == RunStatus.RUNNING.name && !strictBlocks
        val blockBytes = pair?.blocks ?: if (copyEligible) decodeReuse?.copyBoundBlocks(db, messageId, checkNotNull(boundBlocks))
            else verified?.blocks
        // Reuse only after proving all persisted fields at this read, including changes made by triggers.
        val columns = StoredMessageColumns(messageId, conversation.value, metadata.runId, metadata.role,
            metadata.status, metadata.createdAt,
            if (blockBytes != null) "" else (if (copyEligible) null else boundBlocks?.let {
                decodeReuse?.readBoundBlocks(db, messageId, it)
            }) ?: decodeReuse?.verifiedBlocks(db, messageId) ?: requireNotNull(text("blocks")), text("error"),
            requireNotNull(text("protocol")), if (streamed) "" else requireNotNull(text(historyColumn)),
            verified?.witness ?: history?.witness, blockBytes)
        fun decodeColumns(): Message {
            if (runtimePoint != null) RuntimeDiagnostics.checkpointPressure?.decodingRow(runtimePoint.ordinal)
            // Only these two arrays have a local proof. Metadata, protocol and
            // error still come from this SQL read; the normal cache charge is unchanged.
            if (pair?.verified != null) return decodeStoredMessage(columns, strictBlocks,
                pair.history.value, receipts, verified = pair.verified)
            return decodeStoredMessage(columns, strictBlocks,
                verified?.segments ?: history?.value, receipts, priorWriter)
        }
        fun validateRead(message: Message) {
            MessageHistoryCodec.validate(message, receipts)
            MessageImages.validate(message)
        }
        return if (decodeReuse == null) decodeColumns().also(::validateRead)
        else {
            check(db.inTransaction())
            if (streamed && columns.historyWitness == null) decodeReuse.readUncached(messageId, ::decodeColumns, ::validateRead)
            else decodeReuse.read(columns, ::decodeColumns, ::validateRead)
        }
    }
    private fun readOversizedRunning(db: SQLiteDatabase, hint: Message, historySize: Long,
        reuse: CommitMessageDecodeReuse, point: RuntimeRowRead.Point): Message? {
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        val receipts = reuse.historyReceipts
        val history = try { MessageHistoryCodec.encode(hint.historySegments, receipts) }
            catch (_: IllegalArgumentException) { return null }
        val body = encodeStoredBlocks(hint.blocks)
        val protocol = JSONArray(hint.protocolItems)
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF,
            revision = point.ordinal.toLong(), size = historySize) {
            RuntimeRowRead.matchesOversized(db, hint.id.value, historySize, body, protocol, history)
        }
        if (!same) return null
        // Rebuild lists and run exactly the ordinary validators, including
        // externally backed media. Do not publish a witness or cache this row.
        val result = heapSite(HeapSite.WORK_VALIDATE_ROW, historySize.toInt(), 3) {
            reuse.readUncached(hint.id.value, {
                RuntimeDiagnostics.checkpointPressure?.decodingRow(point.ordinal)
                Message(hint.id, hint.conversationId, hint.runId, hint.role, decode(body), RunStatus.RUNNING,
                    null, jsonStrings(protocol), MessageHistoryCodec.decode(history, receipts), createdAt = hint.createdAt)
            }, { row ->
                MessageHistoryCodec.validate(row, receipts)
                MessageImages.validate(row)
            })
        }
        reuse.recordOversizedProof()
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF, RuntimeDiagnostics.Code.OVERSIZED_ROW_VERIFIED,
            size = historySize, count = point.ordinal.toLong())
        return result
    }

    // Exact single-text grammar only; never accept a candidate based on a
    // prefix, a hash or a caller's unverified message. Only ASCII space padding.
    internal fun provenPlainText(raw: String, candidate: MessageBlock.Text): org.json.JSONArray? {
        val text = candidate.text
        if (text.length < 65536 || text.length > raw.length || candidate.itemId.length !in 1..200) return null
        if (candidate.itemId.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "-_." }) return null
        val head = "[{\"type\":\"text\",\"item\":\"${candidate.itemId}\",\"text\":\""
        if (!raw.startsWith(head) || raw.length - head.length - 3 < text.length) return null
        val end = head.length + text.length
        if (!raw.startsWith("\"}]", end) || raw.length - end - 3 >= CheckpointJsonWriter.COLUMN_BUCKET) return null
        for (i in end + 3 until raw.length) if (raw[i] != ' ') return null
        for (i in text.indices) {
            val c = text[i]
            if (c < ' ' || c == '"' || c == '\\' || c != raw[head.length + i]) return null
        }
        return org.json.JSONArray().put(org.json.JSONObject().put("type", "text")
            .put("item", candidate.itemId).put("text", text))
    }

    // Only a byte-for-byte writer match proves the SQL owner. Exact mode
    // rejects unpaired surrogates. No raw UTF-16 copy of the column on a hit.
    internal fun provenTextBytes(raw: ByteArray, candidate: MessageBlock.Text, proofWriter: CheckpointJsonWriter? = null): JSONArray? {
        if (candidate.text.length < 65536 || candidate.text.length > raw.size) return null
        if (proofWriter != null) return encodeStoredBlocks(listOf(candidate)).takeIf { proofWriter.matchesColumn(it, raw) }
        var end = raw.size
        while (end > 0 && raw[end - 1] == 32.toByte()) {
            end--
            if (raw.size - end >= CheckpointJsonWriter.COLUMN_BUCKET) return null
        }
        val value = encodeStoredBlocks(listOf(candidate))
        val source = java.io.ByteArrayInputStream(raw, 0, end)
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        return value.takeIf {
            writer.matchesUtf8(value, source) {
                if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            }
        }
    }

    // JSONArray(String) consumes only the first value on Android. A mismatch
    // in the last byte of a padded binding must not become a valid cold read.
    // Consume the suffix explicitly: nextClean() also skips comments and its
    // end marker cannot distinguish a literal NUL from the end of the input.
    private fun storedArray(raw: String): JSONArray {
        val parser = org.json.JSONTokener(raw)
        val array = parser.nextValue()
        // Keep the JSONArray(String) error contract without including the
        // offending column in our diagnostics. nextValue accepts bare literals.
        if (array !is JSONArray) throw org.json.JSONException("消息列须为数组")
        while (parser.more()) {
            when (parser.next()) {
                ' ', '\t', '\r', '\n' -> Unit
                else -> throw org.json.JSONException("消息列含多余内容")
            }
        }
        return array
    }

    private fun storedBlockArray(columns: StoredMessageColumns, strict: Boolean,
        segments: List<MessageHistorySegment>?, proofWriter: CheckpointJsonWriter?): JSONArray {
        val bytes = columns.blocksWitness
        if (bytes != null && !strict && columns.role == Message.ASSISTANT_ROLE && columns.status == RunStatus.RUNNING.name) {
            val owner = segments?.singleOrNull()?.takeIf { it.role == columns.role && it.messageId.value == columns.messageId }
            val text = owner?.blocks?.singleOrNull() as? MessageBlock.Text
            if (text != null) provenTextBytes(bytes, text, proofWriter)?.let { return it }
        }
        val raw = bytes?.let { SQLiteText.decodeBoundUtf8(it) } ?: columns.blocks
        // Only the strict streamed history read (or its byte-proven witness) can
        // lend a string. The actual owner column must match independently. Do
        // not borrow parser objects or cache an additional body or witness.
        if (!strict && columns.role == Message.ASSISTANT_ROLE && columns.status == RunStatus.RUNNING.name &&
            raw.length >= 65536) {
            val segment = segments?.singleOrNull()
            if (segment != null && segment.messageId.value == columns.messageId && segment.role == columns.role) {
                val block = segment.blocks.singleOrNull() as? MessageBlock.Text
                if (block != null) provenPlainText(raw, block)?.let { return it }
            }
        }
        return storedArray(raw)
    }

    private fun decodeStoredMessage(columns: StoredMessageColumns, strictBlocks: Boolean,
        segments: List<MessageHistorySegment>? = null, receipts: ScreenHistoryReceiptReuse? = null,
        proofWriter: CheckpointJsonWriter? = null, verified: RuntimeRowRead.Written? = null): Message =
        Message(MessageId(columns.messageId), ConversationId(columns.conversationId), RunId(columns.runId), columns.role,
            (verified?.body ?: storedBlockArray(columns, strictBlocks, segments, proofWriter)).let { if (strictBlocks) ArchiveCodec.decodeBlocks(it) else decode(it) },
            RunStatus.valueOf(columns.status), columns.error, jsonStrings(storedArray(columns.protocol)),
            segments ?: MessageHistoryCodec.decode(verified?.history ?: storedArray(columns.history), receipts), createdAt = columns.createdAt)

    // This segment came from a complete, strict SQL read, not a proposed write.
    // Compare BOTH physical owner columns to EOF in the same transaction. Only
    // immutable strings may be shared. Alternate JSON spellings, extra padding,
    // different data, or an unsuitable shape take the normal independent decoder.
    private fun readTerminalOwner(db: SQLiteDatabase, conversation: ConversationId, metadata: StoredRowMetadata,
        segment: MessageHistorySegment, strict: Boolean, receipts: ScreenHistoryReceiptReuse): Message? {
        val leaf = when (val block = segment.blocks.singleOrNull()) {
            is MessageBlock.Text -> block.text
            is MessageBlock.Tool -> block.result
            else -> null
        } ?: return null
        if (leaf.length < 64 * 1024) return null
        val id = segment.messageId
        val body = encodeStoredBlocks(segment.blocks)
        val protocol = JSONArray(segment.protocolItems)
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        fun active() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        fun exact(column: String, tree: JSONArray) = SQLiteText.withUtf8Bytes(db, "messages", column, "id", id.value,
            ::active) { writer.matchesUtf8(tree, it, ::active) } == true
        if (!exact("blocks", body) || !exact("protocol", protocol)) return null
        active()
        val owner = Message(id, conversation, RunId(metadata.runId), metadata.role,
            if (strict) ArchiveCodec.decodeBlocks(body) else decode(body), RunStatus.valueOf(metadata.status),
            SQLiteText.read(db, "messages", "error", "id", id.value), jsonStrings(protocol), listOf(segment),
            createdAt = metadata.createdAt)
        MessageHistoryCodec.validate(owner, receipts)
        MessageImages.validate(owner)
        active()
        return owner
    }

    private data class StoredRowMetadata(val runId: String, val role: String, val status: String,
        val createdAt: Long?, val historyBytes: Long)

    /** Compare all three spellings in the CURRENT transaction. Never carry a hit
     * over database.send(): inserts may have changed any column via triggers. */
    internal fun provenSendRow(db: SQLiteDatabase, id: ConversationId, row: Message, strictBlocks: Boolean,
        scratch: ContextMessageColumns.Proof, alternateBytes: Long? = null): Boolean {
        check(db.inTransaction())
        if (row.conversationId != id || row.reportedReasoning.isNotEmpty()) return false
        val same = db.rawQuery("SELECT id,conversation_id,run_id,role,status,created_at,error IS NULL FROM messages " +
            "WHERE id=? AND conversation_id=?", arrayOf(row.id.value, id.value)).use { c ->
            c.moveToFirst() && c.getString(0) == row.id.value && c.getString(1) == id.value &&
                c.getString(2) == row.runId.value && c.getString(3) == row.role && c.getString(4) == row.status.name &&
                (if (c.isNull(5)) null else c.getLong(5)) == row.createdAt &&
                (c.getInt(6) == 1) == (row.error == null) && !c.moveToNext()
        }
        if (!same || (row.error != null && !SendHistoryRead.sameError(db, row))) return false
        val receipts = ScreenHistoryReceiptReuse(maxEntries = 1)
        // A cold multi-segment owner can have thousands of unrelated output
        // strings. Constructing all three JSON trees first would pin every restored
        // leaf, even when the SQL spelling is not canonical. Metadata/error checks
        // above and the same strict element and END_DOCUMENT checks still apply.
        if (alternateBytes != null && alternateBytes >= 4L * SQLiteText.CHUNK_BYTES &&
            row.historySegments.size > 1 && (row.blocks is ColdHistoryList<*> ||
            row.protocolItems is ColdHistoryList<*> || row.historySegments.any {
                it.blocks is ColdHistoryList<*> || it.protocolItems is ColdHistoryList<*>
            })) {
            if (!SendHistoryRead.matchesAlternate(this, db, row, strictBlocks, receipts, scratch.cold)) return false
            MessageImages.validate(row)
            return true
        }
        val body = encodeStoredBlocks(row.blocks)
        val protocol = JSONArray(row.protocolItems)
        val history = try { MessageHistoryCodec.encode(row.historySegments, receipts) }
            catch (_: IllegalArgumentException) { return false }
        val source = ContextMessageColumns(db, row.id.value, null, row.historySegments, scratch)
        if (!source.exactSendColumns(body, protocol, history)) {
            return alternateBytes != null && SendHistoryRead.matchesAlternate(this, db, row,
                strictBlocks, receipts, scratch.cold)
        }
        // Canonical UTF-8 is now proven. Decode and validate the proven trees with
        // the same policies as a cold read. Never return the proposed row as data.
        val decoded = Message(row.id, id, row.runId, row.role,
            if (strictBlocks) ArchiveCodec.decodeBlocks(body) else decode(body), row.status, row.error,
            jsonStrings(protocol), MessageHistoryCodec.decode(history, receipts), createdAt = row.createdAt)
        MessageHistoryCodec.validate(decoded, receipts)
        MessageImages.validate(decoded)
        return decoded == row
    }

    internal fun matchesStoredHistory(db: SQLiteDatabase, id: ConversationId, expected: List<Message>,
        strictBlocks: Boolean = false, decodeReuse: CommitMessageDecodeReuse? = null): Boolean {
        check(db.inTransaction())
        var scratch: ContextMessageColumns.Proof? = null
        var verifiedBytes = 0L
        // Route by the bytes actually present, not the proposed message shape.
        // A trigger can replace a tiny row with a large one between the two passes.
        SendHistoryRead.checkInterrupted()
        return db.rawQuery("SELECT id,${ChatHistoryPayload.RAW_BYTES_SQL} FROM messages " +
            "WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { cursor ->
            for (row in expected) {
                if (!cursor.moveToNext() || cursor.getString(0) != row.id.value || cursor.isNull(1)) return@use false
                val bytes = cursor.getLong(1)
                verifiedBytes += bytes - ChatHistoryPayload.ROW_OVERHEAD
                if (bytes >= SendHistoryRead.LARGE || cursor.position % 16 == 0) SendHistoryRead.checkInterrupted()
                if (bytes >= SendHistoryRead.LARGE) {
                    val local = scratch ?: ContextMessageColumns.Proof().also { scratch = it }
                    if (!provenSendRow(db, id, row, strictBlocks, local, bytes)) return@use false
                    RuntimeDiagnostics.checkpointPressure?.sendWindow?.verifiedRows?.incrementAndGet()
                    RuntimeDiagnostics.checkpointPressure?.sendWindow?.rowMatched()
                    continue
                }
                if (storedMessage(db, id, row.id.value, decodeReuse, strictBlocks, compactRead = true) != row) return@use false
                RuntimeDiagnostics.checkpointPressure?.sendWindow?.rowMatched()
            }
            val complete = !cursor.moveToNext()
            if (complete) app.daiyu.android.diagnostics.TextSendTiming.current()?.verifiedBytes(verifiedBytes)
            if (complete) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_READ,
                RuntimeDiagnostics.Code.HISTORY_VERIFIED_BYTES, size = verifiedBytes, count = expected.size.toLong())
            complete
        }
    }

    internal fun videoInputs(messages: List<Message>): List<app.daiyu.android.model.videos.MessageVideoInput> {
        val db = readableDatabase
        db.beginTransaction()
        try {
            val result = messages.flatMap { expected ->
                val stored = storedMessage(db, expected.conversationId, expected.id.value)
                check(stored == expected) { "video_history_changed" }
                stored.inlineVideoInputs()
            }
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }
    private fun validateRunHistory(db: SQLiteDatabase, id: ConversationId, run: RunId,
        decodeReuse: CommitMessageDecodeReuse? = null, writtenId: String? = null, boundHistory: ByteArray? = null,
        boundBlocks: ByteArray? = null, textHint: String? = null, proofWriter: CheckpointJsonWriter? = null,
        writtenText: MessageHistorySegment? = null, written: Message? = null,
        candidate: RuntimeRowRead.Written? = null, stoppedTrimmed: List<String>? = null) {
        val ids = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? AND run_id=? ORDER BY seq",
            arrayOf(id.value,run.value)).use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
        val stopped = written?.takeIf { it.status == RunStatus.STOPPED }
        if (stopped != null) check(stopped.id.value == writtenId && stopped.conversationId == id &&
            stopped.runId == run && stopped.id.value in ids) { "停止消息不在本轮历史中" }
        MessageHistory.validate(ids.map { messageId ->
            if (stopped != null && stopped.id.value == messageId) {
                // A miss must not admit a terminal (or trigger-replaced) key into
                // another run's live rotation. Read it independently instead.
                val actual = stoppedTrimmed?.let { decodeReuse?.stoppedRow(db, stopped, it, boundHistory, candidate) }
                    ?: storedMessage(db, id, messageId, runtimePoint = RuntimeRowRead.Point.AFTER_MESSAGE)
                check(actual == stopped) { "停止消息与检查点不一致" }
                return@map actual
            }
            if (written != null && written.id.value == messageId && writtenId == messageId &&
                written.conversationId == id && written.runId == run && boundHistory != null &&
                boundBlocks != null && proofWriter != null) {
                decodeReuse?.writtenRow(db, written, boundBlocks, boundHistory, proofWriter, ::encodeStoredBlocks)
                    ?.let { return@map it }
            }
            if ((boundHistory != null || boundBlocks != null) && messageId == writtenId)
                readMessageRow(db, id, messageId, decodeReuse, strictBlocks = false, compactRead = false,
                    boundHistory = boundHistory, boundBlocks = boundBlocks, textHint = textHint, priorWriter = proofWriter,
                    writtenText = writtenText, runtimePoint = RuntimeRowRead.Point.AFTER_MESSAGE, candidate = candidate,
                    updated = written)
            else storedMessage(db, id, messageId, decodeReuse = decodeReuse, compactRead = messageId != writtenId && writtenId != null,
                runtimePoint = if (messageId == writtenId) RuntimeRowRead.Point.AFTER_MESSAGE else null,
                proofSource = written?.takeIf { it.id.value == messageId })
        })
    }
    /** Preserve the independent composer for child receipts and historical-message revisions.
     * A supplied history must already be verified in the enclosing write transaction. */
    internal fun send(user:Message,assistant:Message,newConversation:Boolean=false,
        expectedAssistantId:String? = if(newConversation) selectedAssistantId() else assistantId(user.conversationId),
        videoInputs: List<app.daiyu.android.model.videos.MessageVideoInput> = emptyList(),
        preserveDraft: Boolean = false,
        replyIdentity: app.daiyu.android.assistants.AssistantReplyIdentity? = null,
        expectedWorkspaceBinding: String? = null,
        expectedModelBinding: Pair<String, String>? = modelBinding(if (newConversation) null else user.conversationId)?.let {
            it.providerSlotId to it.localModelIdentity
        }, reuseStoredUser: Boolean = false,
        verifiedHistory: app.daiyu.android.ControllerVideoHistorySnapshot? = null,
        preserveComposerDraft: Boolean = false):Conversation {
        awaitDraftWrites()
        check(verifiedHistory == null || writableDatabase.inTransaction())
        val savedUser = user.withVideoInputs(videoInputs)
        require(savedUser.conversationId == assistant.conversationId && (reuseStoredUser || savedUser.runId == assistant.runId))
        require(!reuseStoredUser || preserveDraft && !newConversation)
        require(!preserveDraft || !newConversation)
        require(!preserveComposerDraft || newConversation && writableDatabase.inTransaction())
        require(replyIdentity == null || replyIdentity.assistantId == expectedAssistantId)
        require(savedUser.role=="user" && savedUser.status==RunStatus.COMPLETED && assistant.role=="assistant" && assistant.status==RunStatus.RUNNING)
        var conversation:Conversation?=null
        transaction { db ->
            val modelOwner = if (newConversation) null else savedUser.conversationId
            val expectedModel = expectedModelBinding?.let { ConversationModelBinding(it.first, it.second) }
            check(ConversationModelSelections.read(db, modelOwner) == expectedModel) { "会话模型已变化；草稿保留" }
            val composerModel = ConversationModelSelections.read(db, null)
            val videoHistory = verifiedHistory ?: app.daiyu.android.ControllerVideoHistory(this).capture(db, savedUser.conversationId)
            check(videoHistory.conversation == savedUser.conversationId && videoHistory.exists != newConversation)
            requireAssistant(db, expectedAssistantId)
            if (!newConversation) check(db.rawQuery("SELECT 1 FROM conversations WHERE id=? AND assistant_id=?",
                arrayOf(savedUser.conversationId.value, expectedAssistantId)).use { it.moveToFirst() }) { "会话助手绑定已变化；草稿保留" }
            val currentWorkspace = workspaceBinding(db, if (newConversation) null else savedUser.conversationId)
            validateWorkspaceBinding(currentWorkspace)
            check(currentWorkspace == expectedWorkspaceBinding) { "工作区绑定已变化；草稿保留" }
            val expectedComposerWorkspace = if (newConversation) currentWorkspace else workspaceBinding(db, null)
            val expectedComposer=if(newConversation && !preserveComposerDraft) "" else composerDraft(db)
            val retainedDraft = if (preserveDraft) db.rawQuery("SELECT draft FROM conversations WHERE id=?", arrayOf(savedUser.conversationId.value)).use {
                check(it.moveToFirst()); it.getString(0)
            } else ""
            var newConversationRowId:Long?=null
            if(newConversation) {
                val value=Conversation(savedUser.conversationId,"新会话","",System.currentTimeMillis(),assistantId=expectedAssistantId,workspaceBinding=currentWorkspace)
                newConversationRowId=db.insertOrThrow("conversations",null,ContentValues().apply {put("id",value.id.value);put("title",value.title);put("draft","");put("updated",value.updatedAt);put("assistant_id",expectedAssistantId);put("workspace_binding",currentWorkspace)})
                check(newConversationRowId != -1L) {"新会话未持久化"}
                UsageStatisticsStore.created(db, value.id.value, value.updatedAt)
                ConversationModelSelections.inherit(db, null, value.id)
                ConversationSkills.inherit(db, null, value.id)
                // Sending copies the workspace template; only the submitted text draft is consumed.
                if (!preserveComposerDraft) {
                    val composerPredicate = if (currentWorkspace == null) "workspace_binding IS NULL" else "workspace_binding=?"
                    val composerArgs = currentWorkspace?.let { arrayOf(it) }
                    check(db.update("composer", ContentValues().apply { put("draft", "") },
                        "id=1 AND $composerPredicate", composerArgs) == 1) { "新聊天工作区绑定已变化；草稿保留" }
                }
            }
            check(db.update("conversations",ContentValues().apply {if (!preserveDraft) put("draft","");put("updated",System.currentTimeMillis())},"id=?",arrayOf(savedUser.conversationId.value))==1) {"会话不存在"}
            // RAISE(IGNORE) can return -1 without throwing, even from insertOrThrow.
            val userRowId = if (reuseStoredUser) {
                check(MessageHistory.expand(videoHistory.rows).lastOrNull { it.role == Message.USER_ROLE } == savedUser) {
                    "重新生成的原用户消息已变化"
                }
                null
            } else db.insertOrThrow("messages", null, values(savedUser)).also {
                check(it != -1L) { "用户消息未持久化" }
            }
            val assistantRowId=db.insertOrThrow("messages",null,values(assistant))
            check(assistantRowId != -1L) {"运行消息未持久化"}
            if (replyIdentity != null) AssistantReplyIdentities.insert(db, assistant, replyIdentity)
            afterSendRowsWritten()
            // Verify both receipts after all inserts, so trigger side effects cannot leave a half-run.
            CommitMessageDecodeReuse().use { decodeReuse ->
                for((rowId,message) in listOfNotNull(userRowId?.let { it to savedUser }, assistantRowId to assistant)) {
                    check(db.rawQuery("SELECT 1 FROM messages WHERE seq=? AND id=? AND conversation_id=? AND run_id=? AND role=? AND status=?",
                        arrayOf(rowId.toString(),message.id.value,message.conversationId.value,message.runId.value,message.role,message.status.name)).use {it.moveToFirst()}) {"发送消息身份不匹配"}
                    // Reuse the chunked reader rather than putting large blocks in one CursorWindow.
                    check(storedMessage(db, message.conversationId, message.id.value, decodeReuse, compactRead = true) == message) {"发送消息内容不匹配"}
                }
                check(AssistantReplyIdentities.read(db, assistant) == replyIdentity) { "发送回复身份回执不一致" }
                validateRunHistory(db, assistant.conversationId, assistant.runId, decodeReuse)
                app.daiyu.android.ControllerVideoHistory(this).assertAppended(db, videoHistory,
                    savedUser.takeUnless { reuseStoredUser }, assistant, if (reuseStoredUser) emptyList() else videoInputs, decodeReuse)
            }
            conversation=db.rawQuery("SELECT title,updated,folder,pinned,rowid,length(CAST(draft AS BLOB))=0,assistant_id,workspace_binding,sidebar_date FROM conversations WHERE id=?",arrayOf(savedUser.conversationId.value)).use {
                check(it.moveToFirst() && (newConversationRowId==null || it.getLong(4)==newConversationRowId)) {"发送会话身份不匹配"}
                val nextDraft = if (preserveDraft) db.rawQuery("SELECT draft FROM conversations WHERE id=?", arrayOf(savedUser.conversationId.value)).use { c ->
                    check(c.moveToFirst()); c.getString(0)
                }.also { draft -> check(draft == retainedDraft) { "子任务命令改变了草稿" } }
                    else { check(it.getInt(5)==1) {"发送会话草稿未清空"}; "" }
                check(it.getString(6)==expectedAssistantId) { "发送助手绑定回执不匹配" }
                requireAssistant(db, expectedAssistantId)
                check(it.getString(7)==currentWorkspace) { "发送工作区绑定回执不匹配" }
                Conversation(savedUser.conversationId,it.getString(0),nextDraft,it.getLong(1),it.getString(2),it.getInt(3)!=0,it.getString(6),it.getString(7),it.getLong(8))
            }
            check(ConversationModelSelections.read(db, savedUser.conversationId) == expectedModel) { "发送模型绑定回执不匹配" }
            check(ConversationModelSelections.read(db, null) == composerModel) { "发送改变了新聊天模型绑定" }
            check(composerDraft(db)==expectedComposer) {"发送草稿不匹配"}
            check(workspaceBinding(db, null)==expectedComposerWorkspace) { "发送改变了新聊天工作区绑定" }
        }
        return checkNotNull(conversation)
    }
    fun replyIdentity(message: Message): app.daiyu.android.assistants.AssistantReplyIdentity? =
        AssistantReplyIdentities.read(readableDatabase, message)

    internal fun replyIdentity(conversation: ConversationId, run: RunId, message: MessageId) =
        AssistantReplyIdentities.read(readableDatabase, conversation, run, message)

    override fun save(message:Message) {
        try { transaction { db ->
            require(message.role == Message.ASSISTANT_ROLE) { "仅允许保存 assistant 运行回执" }
            check(!db.rawQuery("SELECT 1 FROM runtime_checkpoints WHERE message_id=?", arrayOf(message.id.value)).use { it.moveToFirst() }) {
                "运行已由原子检查点所有者管理，拒绝旧消息写入路径"
            }
            check(storedMessage(db, message.conversationId, message.id.value).createdAt == message.createdAt) {
                "消息创建时间不可更改"
            }
            val encoded = values(message)
            val count=db.update("messages",encoded,"id=? AND conversation_id=? AND run_id=? AND role=? AND status='RUNNING' AND EXISTS (SELECT 1 FROM conversations WHERE id=?)",
                arrayOf(message.id.value,message.conversationId.value,message.runId.value,message.role,message.conversationId.value))
            if (count==0) {
                val identical=db.rawQuery("SELECT conversation_id,run_id,role,status FROM messages WHERE id=?",arrayOf(message.id.value)).use {c ->
                    c.moveToFirst() && c.getString(0)==message.conversationId.value && c.getString(1)==message.runId.value &&
                        c.getString(2)==message.role && c.getString(3)==encoded.getAsString("status")
                } && listOf("blocks", "error", "protocol", historyColumn).all { column ->
                    SQLiteText.read(db, "messages", column, "id", message.id.value) == encoded.getAsString(column)
                }
                check(identical) {"消息已结束或所属会话不存在，拒绝迟到回执"}
            }
            validateRunHistory(db,message.conversationId,message.runId)
        } } catch(e:Exception) {throw PersistenceException(e)}
    }
    internal fun runtimeMessage(db: SQLiteDatabase, expected: Message,
        decodeReuse: CommitMessageDecodeReuse? = null, decodedPrior: Message? = null,
        priorWriter: CheckpointJsonWriter? = null, compareExpected: Boolean = false): Message {
        check(db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(expected.conversationId.value)).use { it.moveToFirst() }) {
            "所属会话已不存在"
        }
        return readMessageRow(db, expected.conversationId, expected.id.value, decodeReuse, strictBlocks = false,
            compactRead = false, boundHistory = null, decodedPrior = decodedPrior, priorWriter = priorWriter,
            updated = if (compareExpected) expected else null, runtimePoint = RuntimeRowRead.Point.BEFORE).also {
            require(it.runId == expected.runId && it.role == Message.ASSISTANT_ROLE)
        }
    }
    internal fun insertRuntimeSupplement(db: SQLiteDatabase, assistant: Message, supplement: Message) {
        check(db.inTransaction())
        require(supplement.conversationId == assistant.conversationId && supplement.runId == assistant.runId &&
            supplement.id != assistant.id && supplement.role == Message.USER_ROLE && supplement.status == RunStatus.COMPLETED &&
            supplement.error == null && supplement.historySegments.isEmpty() && supplement.protocolItems.isEmpty() &&
            supplement.blocks.isNotEmpty() && supplement.blocks.all { it is MessageBlock.Text || it is MessageBlock.Image || it is MessageBlock.Video })
        MessageImages.validate(supplement)
        check(db.insertOrThrow("messages", null, values(supplement)) != -1L)
    }
    internal fun writeRuntimeMessage(db: SQLiteDatabase, message: Message,
        decodeReuse: CommitMessageDecodeReuse? = null, writer: CheckpointJsonWriter = CheckpointJsonWriter(),
        allowUnchanged: Boolean = false, beforeCheckpoint: Message? = null, releasedPayload: ByteArray? = null,
        directColumns: Boolean = false) {
        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.MESSAGE_WRITE) {
            val pressure = RuntimeDiagnostics.checkpointPressure
            val secondStart = pressure?.mark() ?: 0L
            val prior = storedMessage(db, message.conversationId, message.id.value, decodeReuse = decodeReuse,
                runtimePoint = RuntimeRowRead.Point.AFTER_CHECKPOINT, proofSource = beforeCheckpoint)
            check(prior.createdAt == message.createdAt) { "消息创建时间不可更改" }
            check(prior.runId == message.runId && prior.role == Message.ASSISTANT_ROLE && prior.status == RunStatus.RUNNING) {
                "运行消息已结束，拒绝迟到检查点"
            }
            MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)
            MessageImages.validate(message)
            // The checkpoint may have fired SQL triggers. Only the second, fresh read above
            // can prove this row unchanged; even here revalidate all run / supplement rows.
            if (allowUnchanged && db.inTransaction() && prior == message) {
                validateRunHistory(db, message.conversationId, message.runId, decodeReuse, written = prior)
                if (RuntimeDiagnostics.enabled) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_WRITE,
                    RuntimeDiagnostics.Code.MESSAGE_UNCHANGED, size = 0, count = 0)
                return@measure
            }
            pressure?.secondChecked(secondStart)
            val columnsStart = pressure?.mark() ?: 0L
            val trace = pressure?.replayEvent?.get()?.ticket
            trace?.let {
                it.columnMeasures = writer.measuredLargeStrings
                it.columnScans = writer.utf8StringQuoteCalls
                it.columnPrefixBytes = writer.appendedPrefixBytes
            }
            val running = message.status == RunStatus.RUNNING
            fun column(array: JSONArray) = if (running) writer.writeRunningColumnUtf8(array, RunCheckpointCodec.MAX_BYTES)
                else writer.writeJsonUtf8(array, RunCheckpointCodec.MAX_BYTES)
            val changeBody = prior.blocks != message.blocks
            val changeHistory = prior.historySegments != message.historySegments
            if (running && changeBody && changeHistory) decodeReuse?.retirePair(message.id.value, writer, prior)
            val changed = ArrayList<Pair<String, ByteArray>>(3)
            val stopWithSameBody = message.status == RunStatus.STOPPED && message.error == null &&
                prior.blocks == message.blocks && prior.protocolItems == message.protocolItems
            val candidate = if ((allowUnchanged && running || stopWithSameBody) && decodeReuse != null && db.inTransaction())
                RuntimeRowRead.Written(writer) else null
            if (running && !changeBody && changeHistory && candidate != null && message.error == null &&
                message.protocolItems.isEmpty() && releasedPayload == null) {
                // No change to UPDATE columns. On a miss keep the original two
                // decoders. The body must match its entire BLOB again after UPDATE.
                decodeReuse?.detachHistory(prior, writer)?.let { unchanged ->
                    candidate.detachedBody = unchanged
                    candidate.body = encodeStoredBlocks(prior.blocks)
                }
            }
            // Only build both trees up front for the oversized path. No range
            // may be published as a witness: validateRunHistory reads fresh SQL.
            val stream = directColumns && releasedPayload != null && android.os.Build.VERSION.SDK_INT >= 35 && running &&
                allowUnchanged && candidate != null && message.error == null
            val canBorrow = !stream && android.os.Build.VERSION.SDK_INT >= 35 && running && allowUnchanged &&
                candidate != null && message.error == null && changeHistory && releasedPayload != null
            val body = if (canBorrow && changeBody) encodeStoredBlocks(message.blocks) else null
            fun encodeHistory() = MessageHistoryCodec.encode(message.historySegments, decodeReuse?.historyReceipts)
            val history = if (canBorrow) encodeHistory() else null
            val ranges = if (history != null && releasedPayload != null)
                writer.tryColumnRanges(releasedPayload, body, history) else null
            // The packed checkpoint may be smaller than the SUM of the raw
            // columns. Measure all of them before touching the retired array;
            // each binding must fit independently. Never lend it as evidence.
            var protocol: ByteArray? = null
            val streams: List<Pair<String, LargeSqlJson>>? = if (stream) {
                check(ranges == null)
                val capacity = checkNotNull(releasedPayload).size
                buildList<Pair<String, LargeSqlJson>> {
                    if (changeBody) add("blocks" to writer.streamColumn(encodeStoredBlocks(message.blocks), true))
                    if (prior.protocolItems != message.protocolItems)
                        add("protocol" to writer.streamColumn(JSONArray(message.protocolItems), false))
                    if (changeHistory) add(historyColumn to writer.streamColumn(encodeHistory(), true))
                }.takeIf { columns -> columns.all { it.second.size <= capacity } }
            } else null
            if (streams == null) {
                if (ranges == null && changeBody) changed += "blocks" to column(
                    (body ?: encodeStoredBlocks(message.blocks)).also { candidate?.body = it })
                if (prior.protocolItems != message.protocolItems) {
                    protocol = writer.writeJsonUtf8(JSONArray(message.protocolItems), RunCheckpointCodec.MAX_BYTES)
                    changed += "protocol" to protocol
                }
                if (ranges == null && changeHistory) changed += historyColumn to column(
                    (history ?: encodeHistory()).also { candidate?.history = it })
            }
            val trimmed = if (running) emptyList() else compactRunningColumns(db, message.id.value, changed)
            val columns = changed.joinToString("") { ",${it.first}=CAST(? AS TEXT)" } +
                trimmed.joinToString("") { ",$it=rtrim($it,' ')" }
            trace?.let {
                it.columnMeasures = writer.measuredLargeStrings - it.columnMeasures
                it.columnScans = writer.utf8StringQuoteCalls - it.columnScans
                it.columnPrefixBytes = writer.appendedPrefixBytes - it.columnPrefixBytes
                it.checkScans = writer.utf8StringQuoteCalls
            }
            pressure?.columnsBuilt(columnsStart)
            val updateStart = pressure?.mark() ?: 0L
            val streamedBytes = streams?.sumOf { it.second.size.toLong() } ?: 0L
            if (android.os.Build.VERSION.SDK_INT >= 35 && !streams.isNullOrEmpty()) {
                LargeSqlJson.updateColumns(db, message, streams, checkNotNull(releasedPayload))
                pressure?.reusedColumnBytes?.addAndGet(streamedBytes)
            } else if (ranges != null && android.os.Build.VERSION.SDK_INT >= 35) ranges.update(db, message, protocol)
            else db.compileStatement("UPDATE messages SET status=?,error=?$columns " +
                "WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' AND status='RUNNING'").use { statement ->
                statement.bindString(1, message.status.name)
                if (message.error == null) statement.bindNull(2) else statement.bindString(2, message.error)
                changed.forEachIndexed { index, (_, bytes) -> statement.bindBlob(index + 3, bytes) }
                statement.bindString(changed.size + 3, message.id.value)
                statement.bindString(changed.size + 4, message.conversationId.value)
                statement.bindString(changed.size + 5, message.runId.value)
                check(statement.executeUpdateDelete() == 1) { "运行消息已结束，拒绝迟到检查点" }
            }
            pressure?.updatedRow(updateStart)
            val verifyStart = pressure?.mark() ?: 0L
            // Transfer only fresh running columns after statement close. A stop
            // can borrow the new history binding for this single check, never retain it.
            val writtenHistory = if ((running || stopWithSameBody) && decodeReuse != null)
                changed.firstOrNull { it.first == historyColumn }?.second else null
            val writtenBlocks = if (running && decodeReuse != null) changed.firstOrNull { it.first == "blocks" }?.second else null
            val textHint = if (writtenBlocks != null && writtenHistory != null)
                (message.blocks.singleOrNull() as? MessageBlock.Text)?.text else null
            validateRunHistory(db, message.conversationId, message.runId, decodeReuse, message.id.value,
                writtenHistory, writtenBlocks, textHint, writer,
                if (textHint == null) null else message.historySegments.singleOrNull(), written = message, candidate = candidate,
                stoppedTrimmed = if (stopWithSameBody) trimmed else null)
            trace?.let { it.checkScans = writer.utf8StringQuoteCalls - it.checkScans }
            pressure?.verifiedRun(verifyStart)
            if (RuntimeDiagnostics.enabled) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_WRITE,
                RuntimeDiagnostics.Code.MESSAGE_BOUND_COLUMNS, size = changed.sumOf { it.second.size.toLong() } + (ranges?.size ?: 0) + streamedBytes,
                count = changed.size.toLong() + (ranges?.count ?: 0) + (streams?.size ?: 0))
        }
    }

    // Finalization (including process recovery) can change just the status. Remove trailing
    // ASCII padding from retained arrays in that same UPDATE. Never rewrite untouched protocol.
    private fun compactRunningColumns(db: SQLiteDatabase, id: String, changed: List<Pair<String, ByteArray>>): List<String> {
        val retained = listOf("blocks", historyColumn).filter { name -> changed.none { it.first == name } }
        if (retained.isEmpty()) return emptyList()
        val checks = retained.joinToString(",") { name ->
            val bytes = "length(CAST($name AS BLOB))"
            // Rows at exactly 64 KiB are aligned to both buckets. Keep the
            // large-column test unchanged for databases from older releases.
            "CASE WHEN $bytes >= ${CheckpointJsonWriter.SMALL_COLUMN_MIN_BYTES} AND " +
                "$bytes % (CASE WHEN $bytes >= ${CheckpointJsonWriter.COLUMN_MIN_BYTES} " +
                "THEN ${CheckpointJsonWriter.COLUMN_BUCKET} ELSE ${CheckpointJsonWriter.SMALL_COLUMN_BUCKET} END)=0 " +
                "THEN substr(CAST($name AS BLOB),-1)=x'20' ELSE 0 END"
        }
        return db.rawQuery("SELECT $checks FROM messages WHERE id=?", arrayOf(id)).use { row ->
            check(row.moveToFirst())
            retained.filterIndexed { index, _ -> row.getInt(index) == 1 }
        }
    }
    fun exportBackup():String = exportBackup(null)
    fun exportConversationBackup(conversationId:ConversationId):String = exportBackup(conversationId)
    internal fun exportBackupForVideoAssets(
        db: SQLiteDatabase,
        conversationId: ConversationId?,
        assets: app.daiyu.android.backup.BackupVideoAssets,
    ): String {
        check(db === writableDatabase && db.inTransaction())
        return exportBackup(conversationId, assets)
    }
    private fun exportBackup(conversationId:ConversationId?,
        videoAssets: app.daiyu.android.backup.BackupVideoAssets? = null):String {
        awaitDraftWrites()
        var result=""
        val conversationWhere=if(conversationId==null) " WHERE id NOT GLOB 'voice-call-*'" else " WHERE id=? AND id NOT GLOB 'voice-call-*'"
        val messageWhere=if(conversationId==null) " WHERE conversation_id NOT GLOB 'voice-call-*'" else " WHERE conversation_id=? AND conversation_id NOT GLOB 'voice-call-*'"
        val args=conversationId?.let {arrayOf(it.value)}
        transaction {db->
            check(videoAssets != null || !SQLiteMessageVideoStore.hasVideos(db, conversationId?.value)) {
                "文本备份不能保留原视频，请使用支持视频原件的备份格式"
            }
            val conversationCount=db.rawQuery("SELECT count(*) FROM conversations$conversationWhere",args).use {it.moveToFirst();it.getLong(0)}
            require(conversationId==null || conversationCount==1L) {"会话不存在或已删除"}
            val messageCount=db.rawQuery("SELECT count(*) FROM messages$messageWhere",args).use {it.moveToFirst();it.getLong(0)}
            require(conversationCount<=2000 && messageCount<=100000) {"backup_row_limit"}
            val composerBytes=if(conversationId==null) "(SELECT length(CAST(draft AS BLOB)) FROM composer WHERE id=1)" else "0"
            val rawBytes=db.rawQuery("SELECT (SELECT coalesce(sum(length(CAST(id AS BLOB))+length(CAST(title AS BLOB))+length(CAST(draft AS BLOB))+length(CAST(folder AS BLOB))+coalesce(length(CAST(workspace_binding AS BLOB)),0)),0) FROM conversations$conversationWhere)+(SELECT coalesce(sum(length(CAST(id AS BLOB))+length(CAST(conversation_id AS BLOB))+length(CAST(run_id AS BLOB))+length(CAST(blocks AS BLOB))+length(CAST(protocol AS BLOB))+coalesce(length(CAST(error AS BLOB)),0)+length(CAST(history_segments AS BLOB))),0) FROM messages$messageWhere)+$composerBytes",args?.let {it+it}).use {it.moveToFirst();it.getLong(0)}
            require(rawBytes<=32*1024*1024) {"备份超过32MiB上限"}
            var encodedBytes=0L
            fun reserve(value:JSONObject) {
                encodedBytes+=Utf8Payload.byteCount(value.toString(), 16L*1024*1024)+1
                require(encodedBytes<=32*1024*1024) {"备份超过32MiB上限"}
            }
            val conversations=JSONArray()
            db.rawQuery("SELECT id,title,updated,folder,pinned,assistant_id,workspace_binding,sidebar_date FROM conversations$conversationWhere ORDER BY id",args).use {c->while(c.moveToNext()) {
                val draft=checkNotNull(SQLiteText.read(db, "conversations", "draft", "id", c.getString(0), 16L*1024*1024))
                val value=JSONObject().put("id",c.getString(0)).put("title",c.getString(1)).put("draft",draft).put("updated",c.getLong(2)).put("folder",c.getString(3)).put("pinned",c.getInt(4)!=0).put("assistant_id",c.getString(5) ?: JSONObject.NULL).put("workspace_binding",c.getString(6) ?: JSONObject.NULL).put("sidebar_date",c.getLong(7))
                reserve(value);conversations.put(value)
            }}
            val messages=JSONArray()
            db.rawQuery("SELECT id,conversation_id,run_id,role,status,created_at FROM messages$messageWhere ORDER BY seq",args).use {c->while(c.moveToNext()) {
                fun text(column:String)=SQLiteText.read(db, "messages", column, "id", c.getString(0), 16L*1024*1024)
                val blocks=JSONArray(checkNotNull(text("blocks")));validateBlocks(blocks)
                val protocol=JSONArray(checkNotNull(text("protocol")))
                val error=text("error")
                val value=JSONObject().put("id",c.getString(0)).put("conversation_id",c.getString(1)).put("run_id",c.getString(2)).put("role",c.getString(3)).put("blocks",blocks).put("status",c.getString(4)).put("error",error ?: JSONObject.NULL).put("protocol",protocol)
                val createdAt = if (c.isNull(5)) null else c.getLong(5)
                MessageTimeCodec.write(value, createdAt)
                val rawSegments=checkNotNull(text(historyColumn))
                val segments=MessageHistoryCodec.decode(JSONArray(rawSegments))
                val projection=Message(MessageId(c.getString(0)),ConversationId(c.getString(1)),RunId(c.getString(2)),c.getString(3),decode(blocks),RunStatus.valueOf(c.getString(4)),error,jsonStrings(protocol),historySegments=segments,createdAt=createdAt)
                AssistantReplyIdentities.encode(db, projection)?.let { value.put("reply_identity", it) }
                MessageHistoryCodec.validate(projection)
                MessageImages.validate(projection)
                if (segments.isNotEmpty()) {
                    segments.forEach { validateProtocol(JSONArray(it.protocolItems), it.blocks, it.role) }
                    value.put("history_segments", JSONArray(rawSegments))
                }
                validateProtocol(protocol, if (JSONArray(rawSegments).length()==0) decode(blocks) else emptyList(), c.getString(3))
                reserve(value);messages.put(value)
            }}
            val draft=if(conversationId==null) composerDraft(db) else ""
            reserve(JSONObject().put("draft",draft))
            val payload=JSONObject().put("conversations",conversations).put("messages",messages).put("draft",draft).toString()
            result=JSONObject().put("format","daiyu-neutral-text").put("version",4).put("conversation_count",conversations.length()).put("message_count",messages.length()).put("sha256",backupDigest(payload)).put("payload",payload).toString()
        }
        Utf8Payload.byteCount(result, 32L*1024*1024)
        parseBackup(result)
        return result
    }
    private fun parseBackup(text:String):Triple<List<Conversation>,List<Message>,String> {
        Utf8Payload.byteCount(text, 32L*1024*1024)
        val envelope=backupObject(text)
        require(envelope.keys().asSequence().toSet()==setOf("format","version","conversation_count","message_count","sha256","payload"))
        val version=integer(envelope,"version")
        require(string(envelope,"format")=="daiyu-neutral-text" && version in 1L..4L)
        val payload=string(envelope,"payload");require(backupDigest(payload)==string(envelope,"sha256"))
        val data=backupObject(payload);require(data.keys().asSequence().toSet()==setOf("conversations","messages","draft"))
        val conversations=data.getJSONArray("conversations");val messages=data.getJSONArray("messages")
        require(conversations.length()<=2000 && messages.length()<=100000)
        require(conversations.length().toLong()==integer(envelope,"conversation_count") && messages.length().toLong()==integer(envelope,"message_count"))
        val ids=mutableSetOf<String>();val messageIds=mutableSetOf<String>()
        fun identity(value:String):String {require(value.isNotBlank() && value.length<=200);return value}
        val imported=(0 until conversations.length()).map {i->val c=conversations.getJSONObject(i)
            val fields=setOf("id","title","draft","updated","folder","pinned")
            require(c.keys().asSequence().toSet()==when(version) {
                1L -> fields
                2L -> fields+"assistant_id"
                3L -> fields+setOf("assistant_id", "workspace_binding")
                else -> fields+setOf("assistant_id", "workspace_binding", "sidebar_date")
            })
            val id=identity(string(c,"id"));require(!id.startsWith("voice-call-"));require(ids.add(id));val folder=string(c,"folder");require(folder.length<=200)
            // v1 has no binding: keep NULL. v2 retains the exact ID, including a deleted ID;
            // importing never selects the global assistant or creates replacement profiles.
            val assistantId=if(version==1L || c.isNull("assistant_id")) null else app.daiyu.android.assistants.AssistantStorage.id(string(c,"assistant_id"))
            // This remains an unapproved description. Import never resolves it or touches a directory.
            val workspace = if(version < 3L || c.isNull("workspace_binding")) null else string(c,"workspace_binding")
            validateWorkspaceBinding(workspace)
            Conversation(ConversationId(id),string(c,"title"),string(c,"draft"),integer(c,"updated"),folder,boolean(c,"pinned"),assistantId,workspace,
                if (version >= 4L) integer(c,"sidebar_date") else integer(c,"updated"))
        }
        val restored=(0 until messages.length()).map {i->val m=messages.getJSONObject(i)
            require((m.keys().asSequence().toSet() - MessageTimeCodec.FIELD - "reply_identity").let {it==setOf("id","conversation_id","run_id","role","blocks","status","error","protocol") || it==setOf("id","conversation_id","run_id","role","blocks","status","error","protocol","history_segments")})
            val id=identity(string(m,"id"));require(messageIds.add(id));val conversation=identity(string(m,"conversation_id"));require(conversation in ids)
            val role=string(m,"role");require(role in setOf("user","assistant"))
            if (m.has("reply_identity")) {
                require(role == Message.ASSISTANT_ROLE)
                AssistantReplyIdentities.decode(m.getJSONObject("reply_identity"))
            }
            val status=RunStatus.valueOf(string(m,"status"));val encoded=m.getJSONArray("blocks");validateBlocks(encoded);val blocks=decode(encoded)
            val protocol=m.getJSONArray("protocol")
            blocks.forEach {b->when(b) {
                is MessageBlock.Text->identity(b.itemId)
                is MessageBlock.Video, is MessageBlock.Image->Unit // Strict wire fields checked by validateBlocks; owner below.
                is MessageBlock.Tool->{require(role=="assistant");identity(b.invocation.id.value);identity(b.invocation.name)}
            }}
            require(blocks.filterIsInstance<MessageBlock.Tool>().map {it.invocation.id}.distinct().size==blocks.filterIsInstance<MessageBlock.Tool>().size)
            val originalError=if(m.isNull("error")) null else string(m,"error")
            val segments = if (m.has("history_segments")) {
                val encodedSegments = m.getJSONArray("history_segments")
                require(encodedSegments.length() > 0)
                MessageHistoryCodec.decode(encodedSegments).also { rows -> rows.forEach { validateProtocol(JSONArray(it.protocolItems), it.blocks, it.role) } }
            } else emptyList()
            validateProtocol(protocol, if (segments.isEmpty()) blocks else emptyList(), role)
            val restored = Message(MessageId(id),ConversationId(conversation),RunId(identity(string(m,"run_id"))),role,blocks,
                if(status==RunStatus.RUNNING) RunStatus.INTERRUPTED else status,
                if(status==RunStatus.RUNNING) "导入时原任务尚未结束" else originalError,jsonStrings(protocol),
                historySegments = segments, createdAt = MessageTimeCodec.read(m))
            MessageHistoryCodec.validate(restored)
            MessageImages.validate(restored)
            restored
        }
        MessageHistory.validate(restored)
        return Triple(imported,restored,string(data,"draft"))
    }
    private fun backupReplyIdentities(text: String, rows: List<Message>): Map<String, app.daiyu.android.assistants.AssistantReplyIdentity> {
        val messages = backupObject(string(backupObject(text), "payload")).getJSONArray("messages")
        return buildMap {
            repeat(messages.length()) { index ->
                val value = messages.getJSONObject(index)
                if (value.has("reply_identity")) {
                    val row = rows[index]
                    require(row.role == Message.ASSISTANT_ROLE)
                    put(row.id.value, AssistantReplyIdentities.decode(value.getJSONObject("reply_identity")))
                }
            }
        }
    }
    internal fun preflightBackup(text:String): List<Message> { val (_, rows, _) = parseBackup(text); backupReplyIdentities(text, rows); return rows }
    fun importBackup(text: String): Pair<Int, Int> = importBackup(text, restoreUsageRetirements = true)
    internal fun importBackupForPackage(db: SQLiteDatabase, text: String,
        legacyVideos: List<app.daiyu.android.backup.BackupVideoSidecar> = emptyList(),
        restoreOnly: Set<String>? = null): Pair<Int, Int> {
        check(db === writableDatabase && db.inTransaction())
        return importBackup(text, restoreUsageRetirements = false, legacyVideos = legacyVideos, restoreOnly = restoreOnly)
    }
    private fun importBackup(text: String, restoreUsageRetirements: Boolean,
        legacyVideos: List<app.daiyu.android.backup.BackupVideoSidecar> = emptyList(),
        restoreOnly: Set<String>? = null): Pair<Int, Int> {
        val (imported, rows, draft) = parseBackup(text)
        awaitDraftWrites()
        val restored = withLegacyBackupVideos(rows, legacyVideos)
        require(!restoreUsageRetirements || restored.none { it.inlineVideoInputs().isNotEmpty() }) {
            "请使用包含原视频的完整备份"
        }
        val replyIdentities = backupReplyIdentities(text, restored)
        transaction {db->
            val retirementRestores = if (restoreUsageRetirements)
                UsageStatisticsStore.prepareRetirementRestores(db, imported.map { it.id.value }.toSet())
                else emptyList()
            // Append only. Any identity collision aborts the entire transaction.
            imported.filter { restoreOnly == null || it.id.value in restoreOnly }.forEach {c->check(db.insertOrThrow("conversations",null,ContentValues().apply {
                put("id",c.id.value);put("title",c.title);put("draft",c.draft);put("updated",c.updatedAt);put("folder",c.folder);put("pinned",if(c.pinned) 1 else 0);put("assistant_id",c.assistantId);put("workspace_binding",c.workspaceBinding);put("sidebar_date",c.sidebarDateMillis)
            }) != -1L) { "备份会话未写入" }}
            restored.filter { restoreOnly == null || it.conversationId.value in restoreOnly }.forEach {
                check(db.insertOrThrow("messages",null,values(it)) != -1L) { "备份消息未写入" }
                replyIdentities[it.id.value]?.let { identity -> AssistantReplyIdentities.insert(db, it, identity) }
            }
            val composerWorkspace = workspaceBinding(db, null)
            val existing=composerDraft(db)
            if (restoreOnly == null) {
            require(draft.isEmpty() || existing.isEmpty() || draft==existing) {"新会话草稿冲突"}
            if(existing.isEmpty()) check(db.update("composer",ContentValues().apply {put("draft",draft)},"id=1",null)==1)
            check(db.rawQuery("SELECT 1 FROM composer WHERE id=1 AND draft=?",
                arrayOf(if (existing.isEmpty()) draft else existing)).use { it.moveToFirst() })
            }
            check(workspaceBinding(db, null) == composerWorkspace) { "导入改变了新聊天工作区绑定" }
            retirementRestores.forEach { UsageStatisticsStore.restoreRetirement(db, it) }
            verifyBackupRows(db, imported, restored)
            restored.forEach { check(AssistantReplyIdentities.read(db, it) == replyIdentities[it.id.value]) { "回复身份导入回执不一致" } }
            retirementRestores.forEach { UsageStatisticsStore.verifyRetirementRestore(db, it) }
        }
        return imported.size to restored.size
    }
    internal fun verifyRestoredBackup(db: SQLiteDatabase, text: String,
        legacyVideos: List<app.daiyu.android.backup.BackupVideoSidecar> = emptyList()) {
        check(db === writableDatabase && db.inTransaction())
        val (imported, rows, _) = parseBackup(text)
        val restored = withLegacyBackupVideos(rows, legacyVideos)
        verifyBackupRows(db, imported, restored)
        val identities = backupReplyIdentities(text, restored)
        restored.forEach { check(AssistantReplyIdentities.read(db, it) == identities[it.id.value]) { "回复身份导入回执不一致" } }
    }
    private fun withLegacyBackupVideos(rows: List<Message>, legacy: List<app.daiyu.android.backup.BackupVideoSidecar>): List<Message> {
        if (legacy.isEmpty()) return rows
        val byId = rows.associateBy { it.id.value }
        val inputs = legacy.flatMap { MessageVideoInputCodec.decode(byId.getValue(it.messageId), it.payload) }
            .distinctBy { it.owner }.groupBy { it.owner.conversationId }
        return rows.map { it.withVideoInputs(inputs[it.conversationId.value].orEmpty()) }.also(MessageHistory::validate)
    }
    private fun verifyBackupRows(db: SQLiteDatabase, imported: List<Conversation>, restored: List<Message>,
    ) {
        imported.forEach { c ->
            val args = mutableListOf(c.id.value, c.title, c.draft, c.updatedAt.toString(), c.folder,
                if (c.pinned) "1" else "0")
            val assistantId = c.assistantId
            val assistant = if (assistantId == null) "assistant_id IS NULL" else {
                args += assistantId
                "assistant_id IS ?"
            }
            val workspaceBinding = c.workspaceBinding
            val workspace = if (workspaceBinding == null) "workspace_binding IS NULL" else {
                args += workspaceBinding
                "workspace_binding IS ?"
            }
            check(db.rawQuery("SELECT 1 FROM conversations WHERE id=? AND title=? AND draft=? AND updated=? AND folder=? AND pinned=? AND $assistant AND $workspace AND sidebar_date=?",
                (args + c.sidebarDateMillis.toString()).toTypedArray()).use { it.moveToFirst() }) { "备份会话回执不匹配" }
        }
        restored.forEach { message ->
            check(storedMessage(db, message.conversationId, message.id.value) == message) { "备份消息回执不匹配" }
        }
    }
    private fun string(value:JSONObject,key:String):String = (value.get(key) as? String) ?: error("字段须为文本")
    private fun integer(value:JSONObject,key:String):Long {
        val number=value.get(key);require(number is Int || number is Long) {"字段须为整数"}
        return (number as Number).toLong()
    }
    private fun boolean(value:JSONObject,key:String):Boolean = (value.get(key) as? Boolean) ?: error("字段须为布尔值")
    private fun backupObject(text:String):JSONObject {
        var depth=0;var quoted=false;var escaped=false
        text.forEach {ch->
            if(quoted) {if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false}
            else when(ch) {'"'->quoted=true;'[','{'->{depth++;require(depth<=32) {"备份结构过深"}};']','}'->{depth--;require(depth>=0)}}
        }
        require(!quoted && depth==0)
        val parser=org.json.JSONTokener(text)
        val value=parser.nextValue();require(value is JSONObject && parser.nextClean()=='\u0000')
        return value
    }
    private fun validateBlocks(array:JSONArray) {
        repeat(array.length()) {i->val block=array.getJSONObject(i)
            when(string(block,"type")) {
                "video" -> MessageVideoBlockCodec.decodeBlock(block)
                "image" -> MessageImageReferenceCodec.decodeBlock(block)
                "text"->{require(block.keys().asSequence().toSet()==setOf("type","item","text"));string(block,"item");string(block,"text")}
                "tool"->{require(block.keys().asSequence().toSet()==setOf("type","id","name","arguments","result"));string(block,"id");string(block,"name");string(block,"arguments");if(!block.isNull("result")) string(block,"result")}
                else->error("文本备份不支持此消息块")
            }
        }
    }
    private fun validateProtocol(array:JSONArray, blocks:List<MessageBlock>, role:String) {
        if(array.length()==0) return
        val rawItems=(0 until array.length()).map { array.get(it).also { value -> require(value is String) } as String }
        val items=rawItems.map { raw ->
            val item=try {
                backupObject(raw)
            } catch(_:IllegalArgumentException) {
                MessagesRequest.jsonObject(raw, MessagesRequest.MAX_MESSAGE_CONTAINER_DEPTH)
                    .also { require(!it.has("type")) { "Responses 协议结构过深" } }
            }
            if(item.has("type")) item
            else MessagesRequest.jsonObject(raw, MessagesRequest.MAX_MESSAGE_CONTAINER_DEPTH)
        }
        if(items.any { !it.has("type") }) {
            require(items.all { !it.has("type") }) { "同一协议数组不可混用供应商格式" }
            // Validate wire history without changing the imported status or the saved raw items.
            val owner=Message(MessageId("backup-validation"), ConversationId("backup-validation"),
                RunId("backup-validation"), role, blocks, RunStatus.COMPLETED, protocolItems=rawItems)
            when {
                items.all { it.optJSONArray("content") != null && !it.has("parts") } -> MessagesRequest.replayHistory(owner, validateOnly = true)
                items.all { it.optJSONArray("parts") != null } -> app.daiyu.android.model.NativeCompletionRequest.history(
                    app.daiyu.android.model.ProviderProtocol.GEMINI, listOf(owner), allowPending = true)
                items.all { !it.has("parts") && (it.opt("content") is String || it.isNull("content")) } ->
                    app.daiyu.android.model.NativeCompletionRequest.history(
                        app.daiyu.android.model.ProviderProtocol.CHAT_COMPLETIONS, listOf(owner), allowPending = true)
                else -> throw IllegalArgumentException("文本备份包含不支持或混用的原生协议格式")
            }
            return
        }
        repeat(array.length()) {i->
            val item=items[i]
            fun fields(required:Set<String>,optional:Set<String> = emptySet()) {
                require(item.keys().asSequence().toSet().containsAll(required) && item.keys().asSequence().toSet().all {it in required || it in optional}) {"文本备份不支持此协议字段"}
            }
            if(item.has("id")) string(item,"id")
            if(item.has("status") && item.opt("type") != "web_search_call") require(string(item,"status") in setOf("completed","in_progress","incomplete"))
            when(string(item,"type")) {
                "message"->{
                    fields(setOf("type","role","content"),setOf("id","status"))
                    require(string(item,"role")=="assistant")
                    val content=item.getJSONArray("content")
                    repeat(content.length()) {j->val part=content.getJSONObject(j)
                        when(string(part,"type")) {
                            "output_text"->{require(part.keys().asSequence().toSet().containsAll(setOf("type","text")) && part.keys().asSequence().toSet().all {it in setOf("type","text","annotations","logprobs")});string(part,"text")
                                app.daiyu.android.model.ResponsesSearchProtocol.validateTextPart(part)
                                if(part.has("logprobs")) require(part.getJSONArray("logprobs").length()==0)
                            }
                            "refusal"->{require(part.keys().asSequence().toSet()==setOf("type","refusal"));string(part,"refusal")}
                            else->error("文本备份不支持附件或此内容类型")
                        }
                    }
                }
                "web_search_call"->app.daiyu.android.model.ResponsesSearchProtocol.validateItem(item)
                "function_call"->{fields(setOf("type","call_id","name","arguments"),setOf("id","status"));string(item,"call_id");string(item,"name");string(item,"arguments")}
                "function_call_output"->{fields(setOf("type","call_id","output"),setOf("id","status"));string(item,"call_id");string(item,"output")}
                "reasoning"->{
                    fields(setOf("type"),setOf("id","status","summary","content","encrypted_content"))
                    if(item.has("encrypted_content") && !item.isNull("encrypted_content")) string(item,"encrypted_content")
                    for(key in listOf("summary","content")) if(item.has(key)) {
                        val parts=item.getJSONArray(key)
                        repeat(parts.length()) {j->val part=parts.getJSONObject(j);require(part.keys().asSequence().toSet()==setOf("type","text"));require(string(part,"type")==if(key=="summary") "summary_text" else "reasoning_text");string(part,"text")}
                    }
                }
                else->error("文本备份不支持此协议类型")
            }
        }
    }
    private fun backupDigest(value:String)=Utf8Payload.sha256(value)
    private fun values(message:Message)=ContentValues().apply {
        MessageHistoryCodec.validate(message)
        MessageImages.validate(message)
        put("id",message.id.value);put("conversation_id",message.conversationId.value);put("run_id",message.runId.value)
        put("role",message.role);put("blocks",encodeStoredBlocks(message.blocks).toString());put("status",message.status.name);put("error",message.error);put("protocol",JSONArray(message.protocolItems).toString())
        put(historyColumn, if (message.historySegments.isEmpty()) "[]" else MessageHistoryCodec.encode(message.historySegments).toString())
        put("created_at", message.createdAt)
    }
    private fun draftTransaction(block: (SQLiteDatabase) -> Unit) {
        awaitDraftWrites()
        transaction(block)
    }
    private fun transaction(block:(SQLiteDatabase)->Unit) { val db=writableDatabase;db.beginTransaction();try {block(db);db.setTransactionSuccessful()} finally {db.endTransaction()} }
    internal fun initialChatDisplay(id: ConversationId, timing: RecentReadTiming? = null) =
        readDisplayMessages(id, Long.MAX_VALUE, 50, latestRunOnly = true, minimumTailRows = 12, timing = timing)

    internal fun chatHistoryIndex(id: ConversationId, previous: ChatHistoryIndex? = null,
        stats: IndexReadStats? = null): ChatHistoryIndex = stats.measure(IndexReadStats.Phase.TOTAL) {
        recentIndexes.read(readableDatabase, id, previous, stats)
    }

    internal fun nearChatHistoryIndex(id: ConversationId, before: Long, limit: Int, transfer: NearDisplaySegments? = null) =
        transfer?.timing.measure(IndexReadStats.Phase.TOTAL) {
            transfer?.useSlices = true
            recentIndexes.near(readableDatabase, id, before, limit, transfer)
        }

    // Only independently committed physical rows can cross the gap between
    // a read snapshot and a write. A group, caller transaction, legacy row or
    // separate pool continues on the original single-transaction path.
    private fun canStageDisplay(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row) =
        Build.VERSION.SDK_INT >= 35 && row.segmentBytes >= 64L * 1024 && row.revision > 0L &&
            index.belongsTo(db) && !db.inTransaction() && db.isWriteAheadLoggingEnabled

    private fun matchesDisplayRow(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row): Boolean {
        check(db.inTransaction())
        return db.rawQuery("SELECT coalesce(r.revision,0) FROM messages m LEFT JOIN chat_row_revision r " +
            "ON r.message_id=m.id WHERE m.seq=? AND m.id=? AND m.conversation_id=? AND m.run_id=? AND m.role=?",
            arrayOf(row.seq.toString(), row.id, index.conversation.value, row.run, row.role)).use {
            it.moveToFirst() && it.getLong(0) == row.revision
        }
    }

    private fun readIndexedSource(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row,
        transfer: NearDisplaySegments?, persist: Boolean): MessageDisplayWindow? {
        if (!matchesDisplayRow(db, index, row)) return null
        // The metadata index can reuse an existing row without scanning it.
        // Try the backfilled slice on this freshly verified snapshot before reading MBs.
        if (transfer?.useSlices == true && row.role == Message.ASSISTANT_ROLE &&
            row.segmentBytes >= SQLiteText.CHUNK_BYTES && row.segments.singleOrNull() == row.id) {
            transfer.restoreSlice(db, row)
        }
        val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
        val work = if (persist) app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.DISPLAY_TX
            else app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.DISPLAY_WAL
        probe?.work(work, 1)
        try {
            return MessageDisplayStore.read(db, index.conversation, row.seq + 1, 1,
                slice = transfer?.verifiedSlice(db, row), verifiedSegments = transfer?.take(db, row),
                rememberSliceBytes = row.segmentBytes.takeIf { transfer?.useSlices == true }, persistCache = persist)
        } finally { probe?.work(work, -1) }
    }

    internal fun indexedHistoryDisplay(index: ChatHistoryIndex, row: ChatHistoryIndex.Row,
        transfer: NearDisplaySegments? = null): MessageDisplayWindow? {
        val db = writableDatabase
        if (canStageDisplay(db, index, row)) return app.daiyu.android.context.DatabaseTransactions { db }.displaySnapshot {
            readIndexedSource(it, index, row, transfer, persist = false)
        }
        db.beginTransactionNonExclusive()
        try {
            val result = readIndexedSource(db, index, row, transfer, persist = true)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    // The body depends only on this physical revision. The reply identity
    // lives in a separate table; a change there also requires a fresh read.
    // Receipts, timeline and child tasks are always projected inside the writer.
    private fun stillCurrent(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row,
        source: MessageDisplayWindow): Boolean {
        val (seq, display) = source.rows.singleOrNull() ?: return false
        if (seq != row.seq || display.id.value != row.id || display.conversationId != index.conversation ||
            display.runId.value != row.run || display.role != row.role || !index.belongsTo(db) ||
            !matchesDisplayRow(db, index, row)) return false
        return row.role != Message.ASSISTANT_ROLE || display.assistantIdentity ==
            AssistantReplyIdentities.read(db, index.conversation, display.runId, display.id)
    }

    // Amortize cache commits only on a tiny, cold, already scanned near batch.
    // Hot hits retain their standalone lookup. Never hold this transaction while
    // decoding another history column, preparing Markdown or notifying the UI.
    internal fun <T> coldNearGroup(pass: PreparedDisplayPass, rows: List<ChatHistoryIndex.Row>,
        load: (ChatHistoryIndex.Row) -> T): List<T>? {
        val transfer = pass.transfer ?: return null
        if (rows.size !in 2..4) return null
        val db = writableDatabase
        if (db.inTransaction() || !pass.index.belongsTo(db) || !rows.all { transfer.readyForGroup(db, it) }) return null
        val marks = rows.joinToString(",") { "?" }
        val trace = NearDisplaySegments.onPhase
        val start = if (trace != null) System.nanoTime() else 0L
        db.beginTransactionNonExclusive()
        try {
            // Cap the other columns separately. indexedHistoryDisplay still checks
            // every physical revision on this snapshot before consuming a transfer.
            val sql = "SELECT count(*) FROM messages m WHERE m.id IN ($marks) AND status='COMPLETED' " +
                "AND error IS NULL AND length(CAST(blocks AS BLOB)) <= 8192 " +
                "AND NOT EXISTS(SELECT 1 FROM prepared_chat_display WHERE message_id=m.id)"
            val small = db.rawQuery(sql, rows.map { it.id }.toTypedArray()).use { it.moveToFirst() && it.getInt(0) == rows.size }
            if (!small) return null
            val values = rows.map { row -> HistoryReadStop.checkActive(); load(row) }
            HistoryReadStop.checkActive()
            db.setTransactionSuccessful()
            return values
        } finally {
            val end = if (trace != null) System.nanoTime() else 0L
            db.endTransaction()
            trace?.invoke("group_close", (System.nanoTime() - end) / 1000, (end - start) / 1000)
        }
    }

    internal fun preparedChatDisplay(pass: PreparedDisplayPass, row: ChatHistoryIndex.Row, checkActive: () -> Unit,
        project: (MessageDisplayWindow) -> app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory.Content) =
        pass.read(writableDatabase, row, checkActive) { preparedChatDisplayTransaction(pass, row, checkActive, project) }

    private fun preparedChatDisplayTransaction(pass: PreparedDisplayPass, row: ChatHistoryIndex.Row,
        checkActive: () -> Unit, project: (MessageDisplayWindow) -> app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory.Content):
        Pair<app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory.Content?, Boolean> {
        val db = writableDatabase
        val index = pass.index; val variant = pass.variant
        val trace = NearDisplaySegments.onPhase
        var lap = if (trace != null) System.nanoTime() else 0L
        fun phase(name: String) {
            if (trace == null) return
            val now = System.nanoTime()
            trace(name, (now - lap) / 1000, if (row.segmentBytes > 2L) 1L else 0L)
            lap = System.nanoTime()
        }
        val codec = app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryCodec
        fun cachedContent() = try { PreparedChatDisplayStore.read(db, index, row, variant, codec::decode) }
            catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
            catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
            catch (_: Exception) { null }
        // Never upgrade a read transaction. Only the inert single-row projection
        // crosses this boundary; no cursor, raw JSON, action or tool authority.
        // Already-transferred small trees keep their transactional slice backfill.
        var staged: MessageDisplayWindow? = null
        if (canStageDisplay(db, index, row) && pass.transfer?.readyForGroup(db, row) != true) {
            val hit = app.daiyu.android.context.DatabaseTransactions { db }.displaySnapshot {
                val prepared = cachedContent()
                if (prepared == null) staged = readIndexedSource(it, index, row, pass.transfer, persist = false)
                prepared
            }
            phase("source_snapshot")
            checkActive()
            if (hit != null) return hit to true
        }
        val probe = app.daiyu.android.diagnostics.ScrollTextTiming.replay != null && !db.inTransaction()
        val waiting = System.nanoTime()
        db.beginTransactionNonExclusive()
        val held = System.nanoTime()
        try {
            pass.lastBeginUs = (held - waiting) / 1000
            val cached = cachedContent()
            checkActive()
            if (cached != null) {
                db.setTransactionSuccessful()
                return cached to true
            }
            phase("open_miss")
            val source = staged?.takeIf { stillCurrent(db, index, row, it) }
                ?: indexedHistoryDisplay(index, row, pass.transfer) ?: return null to false
            phase("display")
            val result = project(source)
            phase("project")
            checkActive()
            if (result.bytes <= 2L * 1024 * 1024) PreparedChatDisplayStore.save(db, index, row, variant, codec.encode(result))
            db.setTransactionSuccessful()
            return result to false
        } finally {
            if (probe) RecentReadTiming.overlap(db, 2, held)
            db.endTransaction()
            phase("persist_close")
        }
    }

    /** Build the disk-backed projection in bounded, cancellable transactions. */
    internal fun prepareChatDisplay(id: ConversationId, checkActive: () -> Unit) {
        var before = Long.MAX_VALUE
        while (true) {
            checkActive()
            val db = writableDatabase
            val range = db.rawQuery("SELECT m.seq, d.message_id IS NULL FROM messages m " +
                "LEFT JOIN message_display d ON d.message_id=m.id WHERE m.conversation_id=? AND m.seq<? " +
                "ORDER BY m.seq DESC LIMIT 24", arrayOf(id.value, before.toString())).use { cursor ->
                var oldest: Long? = null
                var missing = false
                while (cursor.moveToNext()) {
                    oldest = cursor.getLong(0)
                    missing = missing || cursor.getInt(1) != 0
                }
                oldest?.let { it to missing }
            } ?: return
            before = if (range.second) {
                displayMessages(id, before, 24).rows.firstOrNull()?.first ?: return
            } else range.first
        }
    }

    internal fun displayMessages(id: ConversationId, before: Long = Long.MAX_VALUE, limit: Int = 50,
        latestRunOnly: Boolean = false, minimumTailRows: Int = 0): MessageDisplayWindow =
        readDisplayMessages(id, before, limit, latestRunOnly, minimumTailRows)

    // A second representation for the drawer, never cache maintenance. Keep the
    // same admission/ordering and validation as displayMessages, but don't lock
    // out a stream to re-encode and persist an already displayed history page.
    internal fun paneDisplayMessages(id: ConversationId, before: Long = Long.MAX_VALUE,
        limit: Int = ChatHistoryPayload.MAX_ROWS): MessageDisplayWindow =
        readDisplayMessages(id, before, limit, latestRunOnly = false, minimumTailRows = 0, pane = true)

    internal fun displayMessagesAfter(id: ConversationId, after: Long, limit: Int): MessageDisplayWindow =
        readDisplayMessages(id, after, limit, latestRunOnly = false, minimumTailRows = 0, newer = true)

    private fun readDisplayMessages(id: ConversationId, before: Long, limit: Int,
        latestRunOnly: Boolean, minimumTailRows: Int, newer: Boolean = false,
        timing: RecentReadTiming? = null, pane: Boolean = false): MessageDisplayWindow {
        require(limit in 1..200)
        val db = writableDatabase
        val key = RetainedDisplayWindow.Key(id, before, limit, minimumTailRows)
            .takeIf { latestRunOnly && before == Long.MAX_VALUE && !db.inTransaction() }
        // Keep metadata, payload and reply identity on one committed snapshot.
        // Only the initial tail gets a retained key. Explicit cache builds and
        // nested transactions stay on the original write/backfill path.
        val snapshot = (key != null || (pane && !db.inTransaction())) &&
            Build.VERSION.SDK_INT >= 35 && db.isWriteAheadLoggingEnabled
        timing?.apply { openUs = lap(); readOnly = snapshot }
        fun begin() {
            if (snapshot && Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly()
            else db.beginTransaction()
        }
        if (timing != null && app.daiyu.android.diagnostics.ScrollTextTiming.replay != null)
            timing.begin(db) { begin() }
        else begin()
        try {
            timing?.apply { beginUs = lap() }
            val revision = key?.let { RetainedDisplayWindow.revision(db) }
            val cached = if (key != null && revision != null) initialDisplay.get(key, revision) else null
            timing?.apply { lookupUs = lap(); memoryHit = cached != null }
            val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
            fun load() = MessageDisplayStore.read(db, id, before, limit,
                latestRunOnly = latestRunOnly, minimumTailRows = minimumTailRows, newer = newer, timing = timing,
                persistCache = !snapshot)
            val result = cached ?: if (probe == null) load() else probe.during(
                if (key != null) app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.INITIAL_WINDOW
                else app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.DISPLAY_WINDOW
            ) { load() }
            HistoryReadStop.checkActive()
            if (cached != null) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_RESTORE,
                RuntimeDiagnostics.Code.CHAT_DISPLAY_MEMORY_HIT, size = cached.rows.size.toLong())
            else if (cached == null && key != null && revision != null) initialDisplay.put(key, revision, result)
            db.setTransactionSuccessful()
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.DISPLAY, result, result.rows.size.toLong())
            timing?.apply { finishUs += lap() }
            return result
        } finally {
            db.endTransaction()
            timing?.apply { endUs = lap() }
        }
    }
    // Same frozen, validated rows as chatMessages, not live overlays. Recheck
    // each physical owner in the gallery transaction. Never used to open files.
    // Null means a proven absence of both image and video blocks, not a
    // missing physical row. A changed, absent or ambiguous witness falls back.
    internal fun galleryMessage(db: SQLiteDatabase, id: ConversationId, key: String): Message? {
        check(db.inTransaction())
        val empty = if (db === openPool) chatRows.emptyMediaRevision(id, key) else null
        val borrow = if (db === openPool && empty == null) chatRows.borrow(id, key) else null
        borrow.use { borrowed ->
            val cached = borrowed?.rows?.get(key)?.takeIf {
                it.message.id.value == key && it.message.conversationId == id
            }
            val revision = empty ?: cached?.revision
            if (revision != null && revision > 0L) {
                val same = db.rawQuery("SELECT r.revision FROM messages m JOIN chat_row_revision r ON r.message_id=m.id " +
                    "WHERE m.id=? AND m.conversation_id=?", arrayOf(key, id.value)).use { cursor ->
                    cursor.moveToFirst() && cursor.getLong(0) == revision && !cursor.moveToNext()
                }
                if (same) {
                    val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
                    if (probe != null) {
                        val kind = if (empty != null) app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.GALLERY_EMPTY
                            else app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.GALLERY_REUSE
                        return probe.during(kind) { cached?.message }
                    }
                    return cached?.message
                }
            }
        }
        val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
        if (probe != null) return probe.during(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.GALLERY_COLD) {
            storedMessage(db, id, key)
        }
        return storedMessage(db, id, key)
    }

    internal fun chatMessages(id: ConversationId, before: Long = Long.MAX_VALUE, limit: Int = 50,
        first: Long? = null, displayed: List<Pair<Long, Message>> = emptyList()): List<Pair<Long, Message>> =
        ChatHistoryPayload.readOne {
            val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
            if (probe == null) readMessages(id, before, limit, bounded = true, first = first, displayed = displayed)
            else probe.during(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.RECENT_READ) {
                readMessages(id, before, limit, bounded = true, first = first, displayed = displayed)
            }
        }

    internal fun hasChatMessagesAfter(id: ConversationId, after: Long): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? AND seq>? LIMIT 1",
            arrayOf(id.value, after.toString())).use { it.moveToFirst() }

    internal fun chatMessagesAfter(id: ConversationId, after: Long, limit: Int): List<Pair<Long, Message>> =
        ChatHistoryPayload.readOne { readMessages(id, after, limit, bounded = true, newer = true) }

    fun messages(id: ConversationId, before: Long = Long.MAX_VALUE, limit: Int = 50): List<Pair<Long, Message>> =
        readMessages(id, before, limit, bounded = false)

    private fun readMessages(id: ConversationId, before: Long, limit: Int, bounded: Boolean, newer: Boolean = false,
        first: Long? = null, displayed: List<Pair<Long, Message>> = emptyList()): List<Pair<Long,Message>> {
        require(first == null || bounded && !newer)
        require(limit in 1..200) {"分页数量须为1至200"}
        val db=readableDatabase
        val cacheable = bounded && !db.inTransaction()
        val borrow = if (cacheable) chatRows.borrow(id) else null
        val result = borrow.use { borrowed ->
            val previous = borrowed?.rows.orEmpty()
            val next = linkedMapOf<String, ChatRowRevision.Entry>()
            // Bounded display hydration only: pin ids, byte admission, original columns
            // and supplement order together, without serializing unrelated live saves.
            if (cacheable && Build.VERSION.SDK_INT >= 35 && db.isWriteAheadLoggingEnabled)
                db.beginTransactionReadOnly()
            else db.beginTransaction()
            val result = try {
                val sizeColumn = if (bounded) ",coalesce((SELECT revision FROM chat_row_revision WHERE message_id=messages.id),0)" else ""
                val comparison = if (newer) ">" else "<"
                val order = if (newer) "ASC" else "DESC"
                // The retained window has an inclusive lower edge. Apply it before sizing or
                // decoding: an unrelated older receipt must not consume this refresh's budget.
                val floor = if (first == null) "" else " AND seq>=?"
                val args = if (first == null) arrayOf(id.value, before.toString(), limit.toString())
                    else arrayOf(id.value, before.toString(), first.toString(), limit.toString())
                val ids = db.rawQuery("SELECT seq,id$sizeColumn FROM messages WHERE conversation_id=? AND seq$comparison?$floor ORDER BY seq $order LIMIT ?",
                    args).use { c ->
                    buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getString(1), if (bounded) c.getLong(2) else -1L)) }
                }
                val uncached = if (bounded) ids.filter { (_, key, revision) -> previous[key]?.revision != revision }.map { it.second }
                    else emptyList()
                val bytes = if (uncached.isEmpty()) emptyMap() else db.rawQuery(
                    "SELECT id,${ChatHistoryPayload.windowBytesSql(db)} FROM messages WHERE id IN (${uncached.joinToString(",") { "?" }})",
                    uncached.toTypedArray()).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) } }
                fun cost(key: String, revision: Long) = previous[key]?.takeIf { it.revision == revision }?.wireBytes
                    ?: bytes.getValue(key)
                val page = if (!bounded) ids else ChatHistoryPayload.page(db, ids, { it.second }, { cost(it.second, it.third) })
                check(page.isNotEmpty() || ids.isEmpty()) { "单条消息超出历史页面读取上限" }
                val result = buildList {
                    for ((seq, key, revision) in page) {
                        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                        val cached = previous[key]?.takeIf { it.revision == revision }
                        val wireBytes = if (bounded) cost(key, revision) else 0L
                        val entry = cached ?: run {
                            val decoded = if (bounded && wireBytes >= SQLiteText.CHUNK_BYTES) {
                                // Candidate strings only, never a cached row. Keep the page
                                // and its revision/byte admission entirely SQL-owned.
                                val hint = displayed.takeIf { it.size <= ChatHistoryPayload.MAX_ROWS }?.singleOrNull { (position, row) ->
                                    position == seq && row.id.value == key && row.conversationId == id
                                }?.second
                                readMessageRow(db, id, key, decodeReuse = null, strictBlocks = false,
                                    compactRead = false, boundHistory = null, window = WindowMessageColumns(hint))
                            } else storedMessage(db, id, key, compactRead = bounded && wireBytes < SQLiteText.CHUNK_BYTES / 2)
                            val stored = if (newer) decoded else shareTerminalHistoryLeaves(decoded)
                            val message = if (cacheable) app.daiyu.android.context.freezeContextMessages(listOf(stored)).single() else stored
                            app.daiyu.android.model.LegacySearchDisplay.prepare(message)
                            ChatRowRevision.Entry(revision, message, wireBytes)
                        }
                        if (cacheable) next[key] = entry
                        add(seq to entry.message)
                    }
                }.let { if (newer) it else it.asReversed() }
                val ordered = if (bounded && !newer) RecentSupplementOrder.hydrated(db, id, result) else result
                db.setTransactionSuccessful()
                ordered
            } finally { db.endTransaction() }
            if (borrowed != null) chatRows.put(id, next + previous.filterKeys { it !in next }, borrowed.generation)
            result
        }
        if (result.isNotEmpty()) app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.RECENT, result, result.size.toLong())
        return result
    }
    private fun jsonStrings(array:JSONArray) = (0 until array.length()).map {array.getString(it)}
    internal fun encodeStoredBlocks(blocks:List<MessageBlock>)=JSONArray().apply { blocks.forEach { b -> put(when(b) {
        is MessageBlock.Video -> MessageVideoBlockCodec.encodeBlock(b)
        is MessageBlock.Image -> MessageImageReferenceCodec.encodeBlock(b)
        is MessageBlock.Text -> JSONObject().put("type","text").put("item",b.itemId).put("text",b.text)
        is MessageBlock.Tool -> JSONObject().put("type","tool").put("id",b.invocation.id.value).put("name",b.invocation.name).put("arguments",b.invocation.arguments).put("result",b.result ?: JSONObject.NULL)
    }) } }
    private fun decode(array:JSONArray):List<MessageBlock> =
        (0 until array.length()).map { decodeStoredBlock(array.getJSONObject(it)) }

    internal fun decodeStoredBlock(b: JSONObject): MessageBlock = when(b.getString("type")) {
        "video" -> MessageVideoBlockCodec.decodeBlock(b)
        "image" -> MessageImageReferenceCodec.decodeBlock(b)
        "text" -> MessageBlock.Text(b.getString("item"),b.getString("text"))
        "tool" -> MessageBlock.Tool(ToolInvocation(ToolCallId(b.getString("id")),b.getString("name"),b.getString("arguments")),if(b.isNull("result")) null else b.getString("result"))
        else -> error("无法识别的消息块，保留数据")
    }
}
