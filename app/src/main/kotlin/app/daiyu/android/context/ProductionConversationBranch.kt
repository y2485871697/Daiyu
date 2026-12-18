package app.daiyu.android.context

import app.daiyu.android.storage.inlineVideoInputs
import app.daiyu.android.storage.rebindVideoBlocks
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.backup.*
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.domain.context.isHistoryClosedPrefix
import app.daiyu.android.media.StaticGenerationPublicationUnknown
import app.daiyu.android.media.StaticGenerationSettlement
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.VideoAssetStore
import app.daiyu.android.model.videos.MessageVideoInput
import app.daiyu.android.storage.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

/** Lightweight topologies plus media and tool identities, never retained message bodies.
 * Scalar fields omitted by the message revision have a separate source witness. */
internal data class AuthorizedBranchSource(val rows: List<Message>, val metadataRevision: String)

internal data class BranchLocator(val conversationId: ConversationId, val staticIdentities: List<String>)
internal class BranchRolledBack(cause: Throwable) : IllegalStateException("分支未提交", cause)
internal class BranchOutcomeUnknown(val locator: BranchLocator, cause: Throwable) :
    RuntimeException("无法确认分支或原件是否已保存，请刷新查看", cause)

/** The production path has no enclosing SQL transaction. T1 captures a complete scalar snapshot;
 * all original reads/copies occur after it ends; T2 does only CAS and inserts/readback. The caller
 * retains the Controller acceptance/deletion reservation, never its monitor or a reader fence. */
internal class ProductionConversationBranch(private val store: ConversationDatabase, private val blobs: PrivateBlobs,
    private val transactions: DatabaseTransactions, private val videos: VideoAssetStore?,
    private val generation: StaticGenerationBranch?, private val cancelled: () -> Boolean) {
    private fun checkCancelled() { if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException() }
    private fun requireNoGenerationOriginals(sql: SQLiteDatabase, prefix: List<Message>) {
        prefix.forEach { m ->
            require(!sql.rawQuery("SELECT 1 FROM generation_outputs WHERE assistant_id=?", arrayOf(m.id.value)).use { it.moveToFirst() }) { "静态生成原件复制能力未接入" }
            require(!BackupHistoryRows.exists(sql, "neutral_backup_history") || !sql.rawQuery(
                "SELECT 1 FROM neutral_backup_history WHERE owner_message_id=? AND kind IN ('generation_output','generation_static_output')",
                arrayOf(m.id.value)).use { it.moveToFirst() }) { "静态生成原件复制能力未接入" }
        }
    }
    fun branch(id: ConversationId, requestedThrough: MessageId?, authorize: (SQLiteDatabase) -> Unit,
        copyImages: (List<Message>, List<Message>) -> List<Message>,
        selectPrefix: ((List<Message>) -> List<Message>)? = null,
        stablePrefixOnly: Boolean = false,
        loadAuthorizedSource: ((SQLiteDatabase) -> AuthorizedBranchSource)? = null): BranchLocator {
        val db = transactions.database()
        check(!db.inTransaction()) { "分支原件读取不能在外层SQL事务内" }
        val copy = ConversationId(UUID.randomUUID().toString())
        data class Snapshot(val through: MessageId, val history: List<Message>, val metadataRevision: String?, val prefix: List<Message>, val mapped: List<Message>,
            val sourceValues: List<JSONObject>, val attachments: List<JSONObject>, val archives: List<JSONObject>,
            val generation: StaticGenerationBranch.Capture?,
            val replyIdentities: List<String?>,
            val modelBinding: ConversationModelBinding?)
        fun sourceValues(sql: SQLiteDatabase) = BackupHistoryRows.read(sql, "conversations",
            listOf("id", "title", "folder", "assistant_id", "workspace_binding", "pinned", "draft", "updated"), " WHERE id=?", arrayOf(id.value))
        fun attachments(sql: SQLiteDatabase) = BackupHistoryRows.read(sql, "neutral_assets",
            listOf("id", "message_id", "kind", "mime", "bytes", "blob_hash"),
            " WHERE message_id IN (SELECT id FROM messages WHERE conversation_id=?)", arrayOf(id.value))
        fun archives(sql: SQLiteDatabase) = BackupHistoryRows.read(sql, "context_archives",
            listOf("id", "conversation_id", "prefix_count", "revision", "summary", "blob_hash", "created", "active"),
            " WHERE conversation_id=?", arrayOf(id.value))
        fun replyWitness(identity: app.daiyu.android.assistants.AssistantReplyIdentity?): String? = identity?.let {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            fun field(value: String?) {
                val bytes = value?.toByteArray(Charsets.UTF_8)
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
                if (bytes != null) digest.update(bytes)
            }
            field(it.assistantId); field(it.name); field(it.avatarPng)
            digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
        }
        fun readSource(sql: SQLiteDatabase): Pair<List<Message>, String?> {
            checkCancelled(); authorize(sql)
            val authorized = loadAuthorizedSource?.invoke(sql)
            return if (authorized != null) authorized.rows to authorized.metadataRevision else ContextService.read(sql, id) to null
        }
        val streamed = loadAuthorizedSource != null
        val accountScope = generation?.freezeAccount(db)
        val snapshot = transactions.run { sql ->
            val (original, metadataRevision) = readSource(sql)
            if (!stablePrefixOnly) require(original.none { it.status == RunStatus.RUNNING })
            val prefix = if (selectPrefix != null) selectPrefix(original) else {
                val end = original.indexOfFirst { it.id == requestedThrough } + 1
                require(end > 0 && isHistoryClosedPrefix(original, end)) { "不能分离工具批次或补充消息" }
                original.take(end)
            }
            require(prefix.isNotEmpty())
            val through = requestedThrough ?: prefix.last().id
            require(original.any { it.id == through }) { "分支截点不存在" }
            require(MessageHistory.expand(prefix) ==
                MessageHistory.expand(original).take(MessageHistory.expand(prefix).size))
            require(prefix.none { it.status == RunStatus.RUNNING }) { "运行中不能分支" }
            require(MessageHistory.expand(prefix).all { m -> m.blocks.none { it is MessageBlock.Tool && it.result == null } })
            val runs = mutableMapOf<RunId, RunId>()
            val ids = mutableMapOf<Triple<ConversationId, RunId, MessageId>, MessageId>()
            fun remap(m: Message, old: MessageId) = ids.getOrPut(Triple(m.conversationId, m.runId, old)) { MessageId(UUID.randomUUID().toString()) }
            val mapped = prefix.map { m -> m.copy(id = remap(m, m.id), conversationId = copy,
                runId = runs.getOrPut(m.runId) { RunId(UUID.randomUUID().toString()) },
                historySegments = m.historySegments.map { it.copy(messageId = remap(m, it.messageId)) }) }
            val originalById = if (streamed) original.associateBy { it.id.value } else emptyMap()
            val capture = generation?.capture(sql, prefix, mapped, checkNotNull(accountScope), stablePrefixOnly) { owner ->
                checkCancelled()
                if (streamed) originalById[owner] else if (sql.rawQuery(
                        "SELECT 1 FROM messages WHERE conversation_id=? AND id=?", arrayOf(id.value, owner))
                        .use { it.moveToFirst() }) store.storedMessage(sql, id, owner, strictBlocks = true) else null
            }
            if (generation == null) requireNoGenerationOriginals(sql, prefix)
            val comparedHistory = if (stablePrefixOnly) {
                val byId = original.associateBy { it.id }
                prefix.map { selected -> byId.getValue(selected.id) }
            } else original
            val prefixIds = prefix.mapTo(hashSetOf()) { it.id.value }
            val assets = attachments(sql).filter { row -> !stablePrefixOnly || row.getString("message_id") in prefixIds }
            Snapshot(through, comparedHistory, metadataRevision, prefix, mapped, sourceValues(sql), assets, archives(sql),
                capture,
                prefix.map { replyWitness(AssistantReplyIdentities.read(sql, it)) }, ConversationModelSelections.read(sql, id))
        }
        val through = snapshot.through
        val prefixIds = snapshot.prefix.mapTo(hashSetOf()) { it.id.value }
        val copiedAssets = snapshot.attachments.filter { it.getString("message_id") in prefixIds }
        val assetsByOwner = copiedAssets.groupBy { it.getString("message_id") }
        val selectedVideoInputs = snapshot.prefix.map { it.inlineVideoInputs() }
        val locator = BranchLocator(copy, snapshot.generation?.outputs?.map { it.identity }.orEmpty())
        var settlement = StaticGenerationSettlement.UNKNOWN
        var attemptedT2 = false
        var rollbackConfirmed = false
        var committed = false
        // Own only video batches successfully published by this attempt. If DB outcome is
        // unknown, keep them: the destination may already refer to them.
        val publishedVideos = linkedMapOf<MessageVideoOwner, Pair<MessageVideoInput, MessageVideoInput>>()
        try {
            // Verify legacy files outside T2. Keep only prefix witnesses, never their bodies.
            val legacy = mutableMapOf<String, BranchSummaryCut>()
            snapshot.archives.forEach { row ->
                checkCancelled()
                if (SummaryReference.from(row.getString("blob_hash")) != null) return@forEach
                val document = blobs.readArchive(row.getString("blob_hash"), snapshot.history)
                val archived = document.messages
                MessageHistory.expand(archived)
                require(archived.all { it.conversationId == id } && ContextRevision.digest(archived) == row.getString("revision"))
                if (!row.getString("id").startsWith("tool-prune-", ignoreCase = true)) {
                    require(archived.size.toLong() == row.getLong("prefix_count"))
                    legacy[row.getString("id")] = BranchSummaryCut.legacy(document)
                }
            }
            copiedAssets.forEach { row ->
                blobs.verifyOriginal(row.getString("blob_hash"), row.getLong("bytes"), ::checkCancelled)
            }
            checkCancelled()
            val copiedImages = copyImages(snapshot.prefix, snapshot.mapped)
            require(copiedImages.size == snapshot.mapped.size && copiedImages.zip(snapshot.mapped).all { (a, b) ->
                a.id == b.id && a.conversationId == b.conversationId && a.runId == b.runId && a.role == b.role &&
                    a.historySegments.map { it.messageId to it.role } == b.historySegments.map { it.messageId to it.role }
            })
            MessageHistory.expand(copiedImages)
            val ownerMap = mutableMapOf<String, String>()
            snapshot.prefix.zip(copiedImages).forEach { (old, new) ->
                ownerMap[old.id.value] = new.id.value
                old.historySegments.zip(new.historySegments).forEach { (a, b) -> ownerMap[a.messageId.value] = b.messageId.value }
            }
            val copiedVideos = snapshot.prefix.indices.map { position ->
                selectedVideoInputs[position].map { input ->
                    checkCancelled()
                    val owner = MessageVideoOwner(copy.value, ownerMap.getValue(input.owner.messageId))
                    val previous = publishedVideos[owner]
                    if (previous != null) {
                        // A supplemental message may be present both as a history segment and a
                        // physical row. Each decode creates a new MessageVideoInput wrapper.
                        check(previous.first.owner == input.owner && previous.first.references == input.references) {
                            "分支视频来源记录不一致"
                        }
                        previous.second
                    } else {
                        val assets = checkNotNull(videos) { "视频原件复制能力未接入" }
                        val references = assets.copyForBranch(input.owner, input.references, owner, cancelled)
                        MessageVideoInput(owner, references).also { publishedVideos[owner] = input to it }
                    }
                }
            }
            val copied = copiedImages.zip(copiedVideos).map { (row, inputs) -> row.rebindVideoBlocks(inputs) }
            fun sourceRow(position: Int): Message {
                checkCancelled()
                check(db.inTransaction())
                val shape = snapshot.prefix[position]
                return if (!streamed) shape else MessageHistoryCut.retainSegments(
                    store.storedMessage(db, id, shape.id.value, strictBlocks = true, compactRead = true), shape.historySegments.size)
            }
            fun destinationRow(position: Int): Message {
                val shape = copied[position]
                if (!streamed) return shape
                val source = sourceRow(position)
                fun remapBlocks(blocks: List<MessageBlock>) = blocks.map { block ->
                    if (block is MessageBlock.Image) block.copy(reference = block.reference.copy(owner =
                        MessageImageOwner(copy.value, ownerMap.getValue(block.reference.owner.messageId)))) else block
                }
                return source.copy(id = shape.id, conversationId = copy, runId = shape.runId,
                    blocks = remapBlocks(source.blocks), historySegments = source.historySegments.mapIndexed { index, segment ->
                        segment.copy(messageId = shape.historySegments[index].messageId, blocks = remapBlocks(segment.blocks))
                    }).rebindVideoBlocks(copiedVideos[position])
            }
            snapshot.generation?.let { generation!!.prepareAndPublish(it) }
            snapshot.generation?.let { generation!!.verifyAccountAndPrepareSchema(db, it) }
            check(!db.inTransaction()); attemptedT2 = true
            db.beginTransaction()
            var successful = false
            try {
                fun verifySource() {
                    val (currentHistory, currentMetadataRevision) = readSource(db)
                    if (stablePrefixOnly) {
                        check(checkNotNull(selectPrefix).invoke(currentHistory) == snapshot.prefix &&
                            (!streamed || currentMetadataRevision == snapshot.metadataRevision)) { "来源消息前缀已变化" }
                    }
                    else check(currentHistory == snapshot.history && currentMetadataRevision == snapshot.metadataRevision) { "来源历史已变化" }
                    check(ConversationModelSelections.read(db, id) == snapshot.modelBinding) { "来源模型绑定已变化" }
                    if (stablePrefixOnly) {
                        val current = sourceValues(db).single()
                        val frozen = snapshot.sourceValues.single()
                        check(listOf("id", "folder", "assistant_id", "workspace_binding", "pinned").all {
                            current.get(it) == frozen.get(it)
                        }) { "分支来源配置已变化" }
                    } else check(sourceValues(db).map { it.toString() } == snapshot.sourceValues.map { it.toString() })
                    val currentAssets = attachments(db).filter { row -> !stablePrefixOnly || row.getString("message_id") in prefixIds }
                    check(currentAssets.map { it.toString() } == snapshot.attachments.map { it.toString() })
                    if (!stablePrefixOnly) check(archives(db).map { it.toString() } == snapshot.archives.map { it.toString() })
                    check(snapshot.prefix.map { replyWitness(AssistantReplyIdentities.read(db, it)) } == snapshot.replyIdentities) { "来源回复身份已变化" }
                    if (generation == null) requireNoGenerationOriginals(db, snapshot.prefix)
                    else snapshot.generation?.let { generation.verifySource(db, it) }
                }
                verifySource(); checkCancelled()
                val source = snapshot.sourceValues.single()
                val values = ContentValues().apply {
                    put("id", copy.value); put("title", source.getString("title") + " · 分支")
                    if (source.isNull("folder")) putNull("folder") else put("folder", source.getString("folder"))
                    if (source.isNull("assistant_id")) putNull("assistant_id") else put("assistant_id", source.getString("assistant_id"))
                    if (source.isNull("workspace_binding")) putNull("workspace_binding") else put("workspace_binding", source.getString("workspace_binding"))
                    put("pinned", 0); put("draft", ""); put("updated", System.currentTimeMillis())
                }
                check(db.insertOrThrow("conversations", null, values) != -1L)
                ConversationModelSelections.write(db, copy, snapshot.modelBinding)
                app.daiyu.android.storage.UsageStatisticsStore.created(db, copy.value, values.getAsLong("updated"))
                val parentRevision = ContextRevision.digest(copied.indices.asSequence().map(::sourceRow))
                copied.indices.forEach { position ->
                    val mapped = destinationRow(position)
                    check(db.insertOrThrow("messages", null, ContextService.messageValues(mapped)) != -1L)
                    val identity = AssistantReplyIdentities.read(db, snapshot.prefix[position])
                    check(replyWitness(identity) == snapshot.replyIdentities[position]) { "来源回复身份已变化" }
                    identity?.let { AssistantReplyIdentities.insert(db, mapped, it) }
                    assetsByOwner[snapshot.prefix[position].id.value].orEmpty().forEach { row ->
                        check(db.insertOrThrow("neutral_assets", null, ContentValues().apply {
                            put("id", UUID.randomUUID().toString()); put("message_id", mapped.id.value); put("kind", row.getString("kind"))
                            put("mime", row.getString("mime")); put("bytes", row.getLong("bytes")); put("blob_hash", row.getString("blob_hash"))
                        }) != -1L)
                    }
                }
                check(db.insertOrThrow("context_branches", null, ContentValues().apply {
                    put("conversation_id", copy.value); put("parent_id", id.value); put("through_message", through.value)
                    put("parent_revision", parentRevision)
                }) != -1L)
                snapshot.generation?.let { generation!!.save(db, it, copied) }
                inheritBranchSummaries(db, snapshot.prefix, copied, legacy, ::sourceRow, ::destinationRow,
                    snapshot.archives.associateBy { it.getString("id") })
                // Verify actual physical row order and contents after all writes, one owner at a time.
                db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(copy.value)).use { cursor ->
                    copied.indices.forEach { index ->
                        val expected = destinationRow(index)
                        check(cursor.moveToNext() && cursor.getString(0) == expected.id.value) { "分支消息顺序读回不匹配" }
                        val actual = store.storedMessage(db, copy, expected.id.value, strictBlocks = true, compactRead = true)
                        check(actual == expected) { "分支消息读回不匹配" }
                        check(replyWitness(AssistantReplyIdentities.read(db, actual)) == snapshot.replyIdentities[index]) { "分支回复身份读回不匹配" }
                    }
                    check(!cursor.moveToNext()) { "分支含有多余消息" }
                }
                check(ConversationModelSelections.read(db, copy) == snapshot.modelBinding) { "分支模型绑定读回不匹配" }
                values.keySet().forEach { key ->
                    val value = values.getAsString(key)
                    val predicate = if (value == null) "$key IS NULL" else "$key IS ?"
                    val args = if (value == null) arrayOf(copy.value) else arrayOf(copy.value, value)
                    check(db.rawQuery("SELECT 1 FROM conversations WHERE id=? AND $predicate",
                        args).use { it.moveToFirst() })
                }
                check(db.rawQuery("SELECT 1 FROM context_branches WHERE conversation_id=? AND parent_id=? AND through_message=? AND parent_revision=?",
                    arrayOf(copy.value, id.value, through.value, parentRevision)).use { it.moveToFirst() })
                val expectedAssets = copiedAssets
                    .map { row -> listOf(ownerMap.getValue(row.getString("message_id")), row.getString("kind"), row.getString("mime"), row.getLong("bytes").toString(), row.getString("blob_hash")) }
                val actualAssets = BackupHistoryRows.read(db, "neutral_assets", listOf("message_id", "kind", "mime", "bytes", "blob_hash"),
                    " WHERE message_id IN (SELECT id FROM messages WHERE conversation_id=?)", arrayOf(copy.value))
                    .map { row -> listOf(row.getString("message_id"), row.getString("kind"), row.getString("mime"), row.getLong("bytes").toString(), row.getString("blob_hash")) }
                check(actualAssets.groupingBy { it }.eachCount() == expectedAssets.groupingBy { it }.eachCount())
                snapshot.generation?.let { generation!!.verifyDestination(db, it, copied) }
                verifySource(); checkCancelled()
                db.setTransactionSuccessful(); successful = true
            } finally {
                // A thrown endTransaction is UNKNOWN, even if a prior body error looked benign.
                db.endTransaction()
                if (successful) committed = true else rollbackConfirmed = true
            }
            settlement = StaticGenerationSettlement.COMMITTED
            return locator
        } catch (failure: Throwable) {
            val publicationUnknown = failure is StaticGenerationPublicationUnknown
            val absent = !committed && (!attemptedT2 || rollbackConfirmed) && !publicationUnknown && runCatching {
                check(!db.inTransaction())
                transactions.run { sql ->
                    !sql.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(copy.value)).use { it.moveToFirst() } &&
                        locator.staticIdentities.all { StaticGenerationCodec.find(sql, it) == null }
                }
            }.getOrDefault(false)
            if (absent) {
                settlement = StaticGenerationSettlement.ROLLED_BACK_UNREFERENCED
                publishedVideos.values.toList().asReversed().forEach { (_, copied) ->
                    copied.references.asReversed().forEach { ref ->
                        try { videos?.discardUnreferenced(copied.owner, ref) }
                        catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                    }
                }
                if (failure is IllegalArgumentException) throw failure
                throw BranchRolledBack(failure)
            }
            throw BranchOutcomeUnknown(locator, failure)
        } finally {
            // No SQL/reader/file lock is retained here. A confirmed commit ignores late cancel.
            snapshot.generation?.let { generation!!.settle(it, settlement) }
        }
    }
}
