package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.AuthorizedBranchSource
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.media.MessageImageAssetStore
import app.daiyu.android.media.MessageImageOwner as MediaOwner
import app.daiyu.android.media.MessageImageReference as MediaReference

/** Physical owner and displayed identity are BOTH required (03 supplements may be virtual).
 * The revision covers all authoritative rows, never only the visible page. */
internal data class MessageActionTarget(val conversationId: ConversationId, val messageId: MessageId,
    val ownerId: MessageId, val runId: RunId, val role: String, val revision: String,
    val assistantId: String?, val toolCallId: ToolCallId? = null, val segmentIndex: Int = 0,
    val branchPrefixSize: Int? = null)
internal data class MessageActionSnapshot(val conversationId: ConversationId, val revision: String,
    val targets: Map<String, MessageActionTarget>, val steps: Map<String, MessageActionTarget> = emptyMap(),
    val rowRevisions: Map<String, String> = emptyMap(),
    val renderedTargets: Map<String, MessageActionTarget> = emptyMap(),
    val editBaseline: MessageEditBaseline? = null) {
    // Eagerly project once on the snapshot worker. A rendered alias wins even when
    // ineligible. This is appearance only; clicks still resolve the actual target.
    val regenerationTargetKeys: Set<String> = buildSet {
        fun eligible(target: MessageActionTarget) =
            target.role == Message.ASSISTANT_ROLE && target.branchPrefixSize == null
        for ((key, target) in targets) {
            if (key !in renderedTargets && eligible(target)) add(key)
        }
        for ((key, target) in renderedTargets) if (eligible(target)) add(key)
    }

    fun refreshedEditTarget(key: String, original: MessageActionTarget,
        previous: MessageActionSnapshot): MessageActionTarget? {
        val current = renderedTargets[key] ?: targets[key] ?: return null
        if (editBaseline?.settled != true || previous.editBaseline?.settled != true) return null
        if (previous.conversationId != conversationId || original.conversationId != conversationId ||
            original != (previous.renderedTargets[key] ?: previous.targets[key]) ||
            original.role != Message.USER_ROLE || original.branchPrefixSize != null ||
            current != original.copy(revision = revision)) return null
        if (current == original) return current
        return current.takeIf { previous.editBaseline?.canRefresh(editBaseline, original) == true }
    }

    fun matchesRendered(rows: List<Message>): Boolean = rows.all {
        it.conversationId == conversationId && rowRevisions[it.id.value] == ContextRevision.digest(listOf(it))
    }
}

/** 消息操作的本地持久化入口，调用方须与控制器请求准入串行化，最终历史和绑定由 SQLite 做 CAS。
 * 资产复制回滚后可能留下未引用副本；提交结果不明时保留原件，分支使用独立图片目录。
 */
internal class MessageActionStore(private val database: ConversationDatabase,
    private val context: ContextService, private val images: MessageImageAssetStore,
    private val videos: app.daiyu.android.media.video.VideoAssetStore? = null,
    private val staticGeneration: app.daiyu.android.backup.StaticGenerationBranch? = null,
    private val cancelled: () -> Boolean = { false },
    private val draftImages: app.daiyu.android.media.ImageAttachmentStore? = null,
    private val actionRowBudget: () -> Long = { HistoryMemoryBudget.current().actionRowBytes },
    private val regenerationPrefixBudget: () -> Long = { HistoryMemoryBudget.current().mutationBytes }) {
    private val transactions = DatabaseTransactions { database.writableDatabase }

    fun snapshot(id: ConversationId, branchOnly: Boolean = false,
        obsolete: () -> Boolean = { false }): MessageActionSnapshot = transactions.displaySnapshot { db ->
        if (obsolete()) throw java.util.concurrent.CancellationException()
        app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.ACTION)
        val binding = binding(db, id)
        val projection = readActionProjection(db, id, branchOnly, obsolete = obsolete)
        if (obsolete()) throw java.util.concurrent.CancellationException()
        val history = projection.rows
        val revision = projection.revision
        val targets = linkedMapOf<String, MessageActionTarget>()
        history.forEach { owner ->
            if (obsolete()) throw java.util.concurrent.CancellationException()
            fun add(id: MessageId, role: String) {
                val target = MessageActionTarget(owner.conversationId, id, owner.id, owner.runId, role, revision, binding,
                    branchPrefixSize = history.size.takeIf { branchOnly })
                val previous = targets[id.value]
                require(previous == null || previous.runId == target.runId && previous.role == target.role) {
                    "消息身份不唯一；未开放操作"
                }
                // A standalone supplement is resolved to its authoritative segment owner.
                if (previous == null || owner.historySegments.isNotEmpty()) targets[id.value] = target
            }
            add(owner.id, owner.role)
            owner.historySegments.filter { it.role == Message.USER_ROLE }.forEach { add(it.messageId, it.role) }
        }
        val renderedTargets = linkedMapOf<String, MessageActionTarget>()
        val counts = mutableMapOf<MessageId, Int>()
        MessageHistory.expandWithSources(history).forEach { entry ->
            val row = entry.message
            val segment = counts[row.id] ?: 0
            counts[row.id] = segment + 1
            val owner = history[entry.sourcePhysicalIndex]
            val target = MessageActionTarget(row.conversationId, row.id, owner.id, row.runId, row.role,
                revision, binding, segmentIndex = segment, branchPrefixSize = history.size.takeIf { branchOnly })
            val key = app.daiyu.android.timeline.TimelineAnchor(row.conversationId.value, row.runId.value,
                row.id.value, segment).listKey
            renderedTargets[key] = target
        }
        val steps = linkedMapOf<String, MessageActionTarget>()
        val ambiguousSteps = mutableSetOf<String>()
        projection.calls.forEach { (owner, calls) ->
            calls.forEach { call ->
                val key = call.value
                if (key in steps) { steps.remove(key); ambiguousSteps.add(key) }
                else if (key !in ambiguousSteps) steps[key] = targets.getValue(owner.value).copy(toolCallId = call)
            }
        }
        MessageActionSnapshot(id, revision, targets.toMap(), steps.toMap(), projection.rowRevisions,
            renderedTargets.toMap(), projection.baseline)
    }

    private data class ActionProjection(val rows: List<Message>, val revision: String,
        val rowRevisions: Map<String, String>, val calls: Map<MessageId, List<ToolCallId>>,
        val baseline: MessageEditBaseline?, val metadataRevision: String?)

    // Decode one physical owner at a time. Keep only identities, segment topology and digests.
    private fun readActionProjection(db: SQLiteDatabase, id: ConversationId, branchOnly: Boolean,
        branchPrefixSize: Int? = null, branchAuthorization: Boolean = false, mutation: Boolean = false,
        obsolete: () -> Boolean = { false }): ActionProjection {
        check(db.inTransaction())
        val rowBudget = if (mutation) mutationRowBudget() else actionRowBudget()
        var projectionEntries = 0L
        val sizes = linkedMapOf<String, Long>()
        val ids = db.rawQuery("SELECT id,status,${ChatHistoryPayload.RAW_BYTES_SQL} FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (obsolete()) throw java.util.concurrent.CancellationException()
                    if (branchOnly && c.getString(1) == RunStatus.RUNNING.name) break
                    if (branchPrefixSize != null && size == branchPrefixSize) break
                    if (mutation) require(size < 50_000) { "历史索引超过安全核对上限" }
                    val key = c.getString(0)
                    sizes[key] = c.getLong(2)
                    add(key)
                }
            }
        }
        val rows = ArrayList<Message>(ids.size)
        val rowRevisions = linkedMapOf<String, String>()
        val metadata = if (branchAuthorization) java.security.MessageDigest.getInstance("SHA-256") else null
        val calls = linkedMapOf<MessageId, List<ToolCallId>>()
        val baseline = ArrayList<MessageEditBaseline.Row>(ids.size)
        fun read(key: String, occupied: Long = 0): Message {
            if (obsolete()) throw java.util.concurrent.CancellationException()
            val bytes = sizes.getValue(key)
            require(bytes <= rowBudget - occupied) { "单条消息超出安全核对上限" }
            return database.storedActionMessage(db, id, key, bytes, compactRead = mutation)
        }
        val revision = ContextRevision.digest(ids.asSequence().map { key ->
            if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
            val row = read(key)
            if (obsolete()) throw java.util.concurrent.CancellationException()
            if (mutation) {
                projectionEntries += 1L + row.historySegments.size + row.blocks.size +
                    row.historySegments.sumOf { it.blocks.size.toLong() }
                require(projectionEntries <= 100_000) { "历史索引超过安全核对上限" }
            }
            if (metadata != null) {
                // Keep the existing archive revision format, but also bind scalar fields it omits.
                fun scalar(value: Long?) { metadata.update("$value;".toByteArray(Charsets.UTF_8)) }
                scalar(row.createdAt)
                row.historySegments.forEach { segment ->
                    scalar(segment.createdAt)
                    segment.reportedReasoning.forEach { reasoning ->
                        scalar(reasoning.elapsedMillis); scalar(reasoning.blockOffset?.toLong())
                    }
                }
            }
            if (!branchAuthorization) rowRevisions[key] = if (mutation) mutationWitness(row) else ContextRevision.digest(listOf(row))
            if (!branchOnly && !branchAuthorization && !mutation) baseline.add(MessageEditBaseline.captureRow(row, rowRevisions.getValue(key)))
            if (!branchAuthorization && !mutation && row.role == Message.ASSISTANT_ROLE) {
                calls[row.id] = buildList {
                    fun collect(blocks: List<MessageBlock>) {
                        for (block in blocks) if (block is MessageBlock.Tool) add(block.invocation.id)
                    }
                    if (row.historySegments.isEmpty()) collect(row.blocks)
                    else for (segment in row.historySegments) {
                        if (segment.role == Message.ASSISTANT_ROLE) collect(segment.blocks)
                    }
                }
            }
            // Verify standalone supplements against their actual payload before discarding text.
            row.historySegments.filter { it.role == Message.USER_ROLE && it.messageId.value in sizes }.forEach { segment ->
                val standalone = read(segment.messageId.value, sizes.getValue(key))
                if (standalone.runId == row.runId) {
                    require(standalone.role == Message.USER_ROLE && standalone.historySegments.isEmpty() &&
                        standalone.status == RunStatus.COMPLETED && standalone.error == null &&
                        standalone.blocks == segment.blocks && standalone.protocolItems == segment.protocolItems &&
                        (standalone.createdAt == null || segment.createdAt == null || standalone.createdAt == segment.createdAt)) {
                        "补充消息与历史片段不一致"
                    }
                }
            }
            fun project(blocks: List<MessageBlock>): List<MessageBlock> = if (!branchAuthorization && !mutation) emptyList() else
                blocks.mapNotNull { block -> when (block) {
                    is MessageBlock.Text -> null
                    is MessageBlock.Image, is MessageBlock.Video -> block.takeIf { !mutation }
                    is MessageBlock.Tool -> block.copy(invocation = block.invocation.copy(arguments = ""), result = block.result?.let { "" })
                } }
            rows.add(row.copy(blocks = project(row.blocks), protocolItems = emptyList(), reportedReasoning = emptyList(),
                error = row.error?.let { "error" }, historySegments = row.historySegments.map {
                    it.copy(blocks = project(it.blocks), protocolItems = emptyList(), reportedReasoning = emptyList())
                }))
            row
        })
        MessageHistory.validate(rows)
        return ActionProjection(rows, revision, rowRevisions, calls,
            if (branchOnly || branchAuthorization || mutation) null else MessageEditBaseline.fromRows(baseline, rows.none { it.status == RunStatus.RUNNING }),
            metadata?.digest()?.toHexString())
    }

    private fun authorizeProjection(db: SQLiteDatabase, target: MessageActionTarget): List<Message> {
        validateTargetBinding(db, target)
        val projection = readActionProjection(db, target.conversationId, false)
        require(projection.revision == target.revision) { "消息或历史版本已变化；请刷新后重试" }
        validateIdentity(target, projection.rows)
        return projection.rows
    }

    fun validate(target: MessageActionTarget) { transactions.run { authorizeProjection(it, target) } }

    data class UserEdit(val text: String, val videos: List<app.daiyu.android.media.video.MessageVideoReference>)

    fun originalUserText(target: MessageActionTarget): String = originalUserEdit(target).text

    fun originalUserEdit(target: MessageActionTarget): UserEdit = transactions.run { db ->
        val history = authorizeProjection(db, target)
        val selectedIdentity = displayed(history, target)
        val owner = database.storedMessage(db, target.conversationId, target.ownerId.value, strictBlocks = true)
        val selected = MessageHistory.expand(listOf(owner)).single {
            it.id == selectedIdentity.id && it.role == Message.USER_ROLE
        }
        require(selected.role == Message.USER_ROLE) { "只能回填原用户文本" }
        val videos = selected.blocks.videoAssets()
        UserEdit(selected.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }, videos)
    }

    fun branch(target: MessageActionTarget): Conversation {
        // Do not wrap the two-phase ContextService entry in transactions.run: safe live readers
        // reject an outer transaction, and acquiring their fence there reverses the lock order.
        val locator = context.branchWithStatic(target.conversationId, null, videos, staticGeneration,
            authorize = {}, cancelled = cancelled, copyAssets = ::copyImages,
            selectPrefix = { history -> MessageHistoryCut.prefix(history, MessageHistoryCut.index(history, target) + 1) },
            stablePrefixOnly = target.branchPrefixSize != null,
            loadAuthorizedSource = { db -> authorizeBranch(db, target) })
        // Post-COMMIT presentation must not lose the already allocated UNKNOWN locator.
        return try { transactions.run { conversation(it, locator.conversationId) } }
        catch (failure: Exception) { throw app.daiyu.android.context.BranchOutcomeUnknown(locator, failure) }
    }

    /** Delete the selected displayed segment and its tail, never the preceding user question. */
    fun deleteTurn(target: MessageActionTarget) = transactions.run { db ->
        if (supportsStreamedCut(db, target.conversationId)) deleteTurnStreamed(db, target)
        else {
            // Legacy blob archives and generated originals still require the guarded full verifier.
            val history = authorize(db, target)
            val retained = MessageHistoryCut.prefix(history, MessageHistoryCut.index(history, target))
            context.validateActionArchives(db, target.conversationId, history)
            commitPrefix(db, target.conversationId, history, retained)
        }
    }

    private fun supportsStreamedCut(db: SQLiteDatabase, id: ConversationId): Boolean {
        fun exists(sql: String, vararg args: String) =
            db.rawQuery(sql, arrayOf(*args)).use { it.moveToFirst() }
        if (exists("SELECT 1 FROM context_archives WHERE conversation_id=? AND " +
                "blob_hash NOT IN (?,?) LIMIT 1", id.value,
                app.daiyu.android.context.SummaryReference.PHYSICAL.locator,
                app.daiyu.android.context.SummaryReference.LOGICAL.locator)) return false
        for (table in listOf("generation_attempts", "generation_outputs")) {
            if (!app.daiyu.android.backup.BackupHistoryRows.exists(db, table)) return false
        }
        return !exists("SELECT 1 FROM generation_attempts WHERE conversation_id=? LIMIT 1", id.value) &&
            !exists("SELECT 1 FROM generation_outputs WHERE conversation_id=? LIMIT 1", id.value) &&
            (!app.daiyu.android.backup.BackupHistoryRows.exists(db, "neutral_backup_history") ||
                !exists("SELECT 1 FROM neutral_backup_history WHERE kind IN ('generation_output','generation_static_output') " +
                    "AND owner_message_id IN (SELECT id FROM messages WHERE conversation_id=?) LIMIT 1", id.value))
    }

    private fun mutationRowBudget(): Long = minOf(actionRowBudget(), HistoryMemoryBudget.current().mutationBytes)

    private fun mutationWitness(row: Message): String {
        // The archive digest format omits presentation scalars; the commit witness must not.
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        fun scalar(value: Long?) { hash.update("$value;".toByteArray(Charsets.UTF_8)) }
        hash.update(ContextRevision.digest(listOf(row)).toByteArray(Charsets.UTF_8))
        scalar(row.createdAt)
        row.historySegments.forEach { segment ->
            scalar(segment.createdAt)
            segment.reportedReasoning.forEach { reason ->
                scalar(reason.elapsedMillis); scalar(reason.blockOffset?.toLong())
            }
        }
        return hash.digest().toHexString()
    }

    private fun deleteTurnStreamed(db: SQLiteDatabase, target: MessageActionTarget) {
        check(db.inTransaction())
        val id = target.conversationId
        validateTargetBinding(db, target)
        val projection = readActionProjection(db, id, branchOnly = false, mutation = true)
        require(projection.revision == target.revision) { "消息或历史版本已变化；请刷新后重试" }
        val history = projection.rows
        validateIdentity(target, history)
        val retained = MessageHistoryCut.prefix(history, MessageHistoryCut.index(history, target))
        commitStreamedCut(db, target, StreamedMessageCut(history, retained, projection.rowRevisions))
    }

    private fun readMutationRow(db: SQLiteDatabase, id: ConversationId, key: String, budget: Long,
        admit: (Long) -> Unit = {}): Message {
        if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        val bytes = db.rawQuery("SELECT ${ChatHistoryPayload.RAW_BYTES_SQL} FROM messages WHERE conversation_id=? AND id=?",
            arrayOf(id.value, key)).use { check(it.moveToFirst()) { "消息读回缺失" }; it.getLong(0) }
        require(bytes <= budget) { "单条消息超出安全核对上限" }
        admit(bytes)
        return database.storedActionMessage(db, id, key, bytes, compactRead = true)
    }

    private fun commitStreamedCut(db: SQLiteDatabase, target: MessageActionTarget, cut: StreamedMessageCut,
        preparedPrefix: List<Message>? = null) {
        val id = target.conversationId
        val retained = cut.retained
        val byId = retained.associateBy { it.id }
        val expected = cut.witnesses.toMutableMap()
        val rowBudget = mutationRowBudget()
        fun read(key: String) = readMutationRow(db, id, key, rowBudget)
        if (preparedPrefix != null) {
            require(db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { c ->
                cut.original.all { row -> c.moveToNext() && c.getString(0) == row.id.value &&
                    mutationWitness(read(row.id.value)) == expected.getValue(row.id.value) } && !c.moveToNext()
            }) { "消息或历史版本已变化；请刷新后重试" }
        }
        for (before in cut.original) {
            val after = byId[before.id]
            if (after == before) continue
            val source = read(before.id.value)
            check(mutationWitness(source) == expected.getValue(before.id.value)) { "截断前消息版本已变化" }
            if (after == null) {
                UsageStatisticsStore.retireMessages(db, listOf(source))
                deletePhysicalRow(db, source)
                expected.remove(before.id.value)
            } else {
                val trimmed = MessageHistoryCut.retainSegments(source, after.historySegments.size)
                check(db.update("messages", ContextService.messageValues(trimmed), "id=? AND conversation_id=?",
                    arrayOf(trimmed.id.value, id.value)) == 1) { "截断回执未确认" }
                expected[before.id.value] = mutationWitness(trimmed)
            }
        }
        context.retainStreamedActionArchives(db, id, retained) { read(it.id.value) }
        finishPrefix(db, id)
        check(supportsStreamedCut(db, id)) { "截断期间出现新原件或存档" }
        check(binding(db, id) == target.assistantId) { "截断期间助手所有者已变化" }
        check(db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { c ->
            retained.withIndex().all { (index, row) ->
                c.moveToNext() && c.getString(0) == row.id.value &&
                    (if (preparedPrefix == null) mutationWitness(read(row.id.value)) == expected.getValue(row.id.value)
                     else read(row.id.value) == preparedPrefix[index])
            } && !c.moveToNext()
        }) { "修订后历史回执不一致" }
    }

    private fun prepareStreamedRegeneration(db: SQLiteDatabase, target: MessageActionTarget): MessageRevision {
        require(target.role == Message.ASSISTANT_ROLE) { "请从助手答复重新生成" }
        validateTargetBinding(db, target)
        val id = target.conversationId
        val rowBudget = mutationRowBudget()
        var remaining = regenerationPrefixBudget()
        val projection = readActionProjection(db, id, branchOnly = false, mutation = true)
        require(projection.revision == target.revision) { "消息或历史版本已变化；请刷新后重试" }
        val original = projection.rows
        validateIdentity(target, original)
        val index = MessageHistoryCut.index(original, target)
        val retained = MessageHistoryCut.prefix(original, index)
        val cut = StreamedMessageCut(original, retained, projection.rowRevisions)
        // Only the prefix passed to send preparation has an aggregate payload budget.
        val retainedRows = retained.map { projected ->
            val source = readMutationRow(db, id, projected.id.value, rowBudget) { bytes ->
                remaining -= bytes
                require(remaining >= 0) { "重新生成需保留的上下文超出安全读取预算；原消息未变更" }
            }
            MessageHistoryCut.retainSegments(source, projected.historySegments.size)
        }
        val logical = MessageHistory.expand(retainedRows)
        val userIndex = logical.indexOfLast { it.role == Message.USER_ROLE }
        val selected = logical.getOrNull(userIndex) ?: error("原用户消息不存在")
        require(selected.blocks.any { (it is MessageBlock.Text && it.text.isNotBlank()) ||
            it is MessageBlock.Image || it is MessageBlock.Video }) { "消息内容不能为空" }
        ModelHistory.requireResolvedTools(MessageHistoryCut.prefix(retainedRows, userIndex))
        return MessageRevision(target, emptyList(), emptyList(), selected, selected, selected.inlineVideoInputs(),
            regenerationRetained = retainedRows, streamedCut = cut)
    }

    fun prepareRegeneration(target: MessageActionTarget, replacementText: String? = null,
        addedImages: List<app.daiyu.android.media.ImageAttachment> = emptyList(),
        retainedImages: List<MessageImageReference>? = null,
        retainedVideos: List<app.daiyu.android.media.video.MessageVideoReference>? = null): MessageRevision = transactions.run { db ->
        require(replacementText != null || addedImages.isEmpty() && retainedImages == null && retainedVideos == null) { "只能为编辑消息选择附件" }
        if (replacementText == null && supportsStreamedCut(db, target.conversationId)) {
            return@run prepareStreamedRegeneration(db, target)
        }
        val history = if (replacementText == null) authorize(db, target) else {
            validateTargetBinding(db, target)
            app.daiyu.android.context.ContextHistoryRows(db, target.conversationId,
                sendBudget = SendHistoryBudget(cancelled)).all().also { validateTarget(target, it) }
        }
        val logical = MessageHistory.expand(history)
        val index = MessageHistoryCut.index(history, target)
        val userIndex = if (replacementText != null) {
            require(target.role == Message.USER_ROLE) { "只能编辑用户消息" }; index
        } else {
            require(target.role == Message.ASSISTANT_ROLE) { "请从助手答复重新生成" }
            (index - 1 downTo 0).firstOrNull { logical[it].role == Message.USER_ROLE }
                ?: error("原用户消息不存在")
        }
        val selected = logical[userIndex]
        val text = replacementText ?: selected.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
        // A selection is not an asset capability. Validate against THIS authorized displayed
        // segment, including every metadata field, then retain the original blocks themselves.
        // null is the legacy keep-all contract; emptyList explicitly removes every original.
        val originals = selected.blocks.filterIsInstance<MessageBlock.Image>()
        val retained = retainedImages?.let { requested ->
            require(requested.map { it.owner to it.id }.distinct().size == requested.size) { "原图片选择重复" }
            var previous = -1
            requested.map { reference ->
                val position = originals.indexOfFirst { it.reference == reference }
                require(position > previous) { "原图片身份、元数据或顺序已变化" }
                previous = position
                originals[position]
            }.toSet()
        }
        val originalVideos = selected.blocks.videoAssets()
        require(retainedVideos == null || originalVideos.filter { it in retainedVideos } == retainedVideos) {
            "原视频选择已变化"
        }
        val selectedBlocks = selected.blocks.filter { block -> when (block) {
            is MessageBlock.Image -> retained == null || block in retained
            is MessageBlock.Video -> retainedVideos == null || MessageVideoBlockCodec.toAsset(block) in retainedVideos
            else -> true
        } }
        val selectedVideos = selectedBlocks.videoAssets()
        require(text.isNotBlank() || selectedBlocks.any { it is MessageBlock.Image } || addedImages.isNotEmpty() || selectedVideos.isNotEmpty()) { "消息内容不能为空" }
        val blocks = if (replacementText == null) selectedBlocks else buildList {
            if (text.isNotBlank()) add(MessageBlock.Text("edited-user", text))
            addAll(selectedBlocks.filterNot { it is MessageBlock.Text })
        }
        val prefix = MessageHistoryCut.prefix(history, userIndex)
        // Historical tool results stay data. No prior tool session, approval or attempt is resumed.
        ModelHistory.requireResolvedTools(prefix)
        context.validateActionArchives(db, target.conversationId, history)
        val edited = selected.copy(blocks = blocks, protocolItems = emptyList(),
            historySegments = emptyList(), status = RunStatus.COMPLETED, error = null)
        val user = if (addedImages.isEmpty()) edited else appendEditImages(edited, addedImages)
        val candidate = if (replacementText == null) selected else user
        MessageRevision(target, history, prefix, candidate, selected, candidate.inlineVideoInputs(),
            regenerationRetained = if (replacementText == null) MessageHistoryCut.prefix(history, index) else null)
    }

    private fun appendEditImages(user: Message, added: List<app.daiyu.android.media.ImageAttachment>): Message {
        val source = requireNotNull(draftImages) { "编辑图片存储不可用" }
        val draftOwner = added.first().owner
        require(draftOwner.conversationId == user.conversationId.value && added.all { it.owner == draftOwner })
        val original = user.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference }
        val limits = app.daiyu.android.media.ImageAttachmentLimits()
        limits.maxImages?.let { require(original.size.toLong() + added.size <= it) { "图片数量超限" } }
        require(original.sumOf { it.bytes.toLong() } + added.sumOf { it.bytes.toLong() } <= limits.maxDraftBytes) {
            "图片总大小超过限制"
        }
        val frozen = source.freeze(draftOwner, added, imageInputSupported = true, isCancelled = cancelled)
        // Publish a new immutable batch, never append into or overwrite the historical owner.
        val id = MessageId(java.util.UUID.randomUUID().toString())
        val owner = MediaOwner(user.conversationId.value, id.value)
        val oldMedia = original.map { ref -> MediaReference(MediaOwner(ref.owner.conversationId, ref.owner.messageId),
            ref.id, ref.mime, ref.bytes, ref.sha256, ref.width, ref.height) }
        val refs = oldMedia.map { it.copy(owner = owner) } + added.map { image ->
            MediaReference(owner, image.id, image.mime, image.bytes, image.sha256, image.width, image.height)
        }
        require(refs.map { it.id }.distinct().size == refs.size)
        val contents = oldMedia.map { images.resolver.read(it.owner, it) } + frozen.map { it.bytes() }
        check(!cancelled())
        images.restore(owner, refs, contents)
        val domainOwner = MessageImageOwner(owner.conversationId, owner.messageId)
        val newBlocks = user.blocks.map { block -> if (block is MessageBlock.Image)
            MessageBlock.Image(block.reference.copy(owner = domainOwner)) else block } + added.map { image ->
            MessageBlock.Image(MessageImageReference(domainOwner, image.id, image.mime, image.bytes,
                image.sha256, image.width, image.height))
        }
        val edited = user.copy(id = id, blocks = newBlocks)
        val rebound = user.inlineVideoInputs().map { input ->
            val assets = app.daiyu.android.backup.MessageVideoBackupAssets(
                requireNotNull(videos) { "视频原件复制能力未接入" })
            val newOwner = input.owner.copy(messageId = id.value)
            val refs = input.references.map { it.copy(owner = newOwner) }
            assets.restore(newOwner, refs, input.references.map { assets.read(input.owner, it) })
            app.daiyu.android.model.videos.MessageVideoInput(newOwner, refs)
        }
        return edited.rebindVideoBlocks(rebound).also(MessageImages::validate)
    }

    /** Explicit regeneration cuts old history before sending the new request. */
    fun commitRegenerationCut(revision: MessageRevision) = transactions.run { db ->
        val retained = checkNotNull(revision.regenerationRetained)
        revision.streamedCut?.let { cut ->
            val target = revision.target
            validateTargetBinding(db, target)
            check(supportsStreamedCut(db, target.conversationId)) { "存档或生成原件已变化；请刷新后重试" }
            return@run commitStreamedCut(db, target, cut, retained)
        }
        val history = authorizeRevision(db, revision)
        context.validateActionArchives(db, revision.target.conversationId, history)
        commitPrefix(db, revision.target.conversationId, history, retained)
    }

    fun commitRevision(db: SQLiteDatabase, revision: MessageRevision) {
        check(db.inTransaction() && revision.regenerationRetained == null)
        val history = authorizeRevision(db, revision)
        commitPrefix(db, revision.target.conversationId, history, revision.prefix, revision.user.id)
    }

    private fun authorizeRevision(db: SQLiteDatabase, revision: MessageRevision): List<Message> {
        val target = revision.target
        val original = revision.original
        validateTargetBinding(db, target)
        validateTarget(target, original)
        require(database.matchesStoredHistory(db, target.conversationId, original, strictBlocks = true)) {
            "消息或历史版本已变化；请刷新后重试"
        }
        return original
    }

    private fun commitPrefix(db: SQLiteDatabase, id: ConversationId, history: List<Message>, retained: List<Message>,
        preservedUser: MessageId? = null) {
        val byId = retained.associateBy { it.id }
        val removed = history.filter { it.id !in byId }
        app.daiyu.android.backup.MessageGenerationCut.retain(db, id, history, retained)
        UsageStatisticsStore.retireMessages(db, removed.filter { it.id != preservedUser })
        removed.forEach { deletePhysicalRow(db, it) }
        retained.forEach { row ->
            val before = history.single { it.id == row.id }
            if (row != before) {
                check(db.update("messages", ContextService.messageValues(row), "id=? AND conversation_id=?",
                    arrayOf(row.id.value, id.value)) == 1)
            }
        }
        context.retainActionArchives(db, id, retained)
        MessageHistory.validate(retained)
        check(database.matchesStoredHistory(db, id, retained, strictBlocks = true)) { "修订后历史回执不一致" }
        app.daiyu.android.backup.MessageGenerationCut.verify(db, id, retained)
        finishPrefix(db, id)
    }

    private fun deletePhysicalRow(db: SQLiteDatabase, row: Message) {
        db.delete("neutral_assets", "message_id=?", arrayOf(row.id.value))
        check(!db.rawQuery("SELECT 1 FROM neutral_assets WHERE message_id=? LIMIT 1", arrayOf(row.id.value)).use { it.moveToFirst() }) {
            "附件引用删除回执未确认"
        }
        check(db.delete("messages", "id=? AND conversation_id=? AND run_id=?",
            arrayOf(row.id.value, row.conversationId.value, row.runId.value)) == 1) { "删除回执未确认" }
    }

    private fun finishPrefix(db: SQLiteDatabase, id: ConversationId) {
        check(db.update("conversations", android.content.ContentValues().apply { put("updated", System.currentTimeMillis()) },
            "id=?", arrayOf(id.value)) == 1)
        CloudContextUsageStore.invalidate(db, id)
    }

    fun rejectRetry(target: MessageActionTarget): Nothing = transactions.run { db ->
        authorizeProjection(db, target)
        val call = requireNotNull(target.toolCallId) { "工具步骤身份缺失" }
        val owner = database.storedMessage(db, target.conversationId, target.ownerId.value, strictBlocks = true)
        val blocks = if (owner.historySegments.isEmpty()) owner.blocks else
            owner.historySegments.filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.blocks }
        require(blocks.filterIsInstance<MessageBlock.Tool>().count { it.invocation.id == call } == 1) { "工具步骤所有者不匹配" }
        throw IllegalArgumentException("此步骤不支持重试，请核实结果后新建请求")
    }

    // Hash source rows one at a time; keep only identities, tool names and media references.
    private fun authorizeBranch(db: SQLiteDatabase, target: MessageActionTarget): AuthorizedBranchSource {
        val count = target.branchPrefixSize
        require(binding(db, target.conversationId) == target.assistantId) { "助手所有者已变化；请刷新" }
        val projection = readActionProjection(db, target.conversationId, count != null, count, branchAuthorization = true)
        require((count == null || projection.rows.size == count) && projection.revision == target.revision) {
            "分支来源消息已变化；请刷新后重试"
        }
        validateIdentity(target, projection.rows)
        return AuthorizedBranchSource(projection.rows, checkNotNull(projection.metadataRevision))
    }

    private fun authorize(db: SQLiteDatabase, target: MessageActionTarget): List<Message> {
        validateTargetBinding(db, target)
        ChatHistoryPayload.requireMutationFits(db, target.conversationId)
        val history = ContextService.read(db, target.conversationId)
        validateTarget(target, history)
        return history
    }

    private fun validateTargetBinding(db: SQLiteDatabase, target: MessageActionTarget) {
        require(target.branchPrefixSize == null) { "分支快照不能修改消息" }
        require(binding(db, target.conversationId) == target.assistantId) { "助手所有者已变化；请刷新" }
    }

    private fun validateTarget(target: MessageActionTarget, history: List<Message>) {
        require(ContextRevision.digest(history) == target.revision) { "消息或历史版本已变化；请刷新后重试" }
        validateIdentity(target, history)
    }

    private fun validateIdentity(target: MessageActionTarget, history: List<Message>) {
        require(history.none { it.status == RunStatus.RUNNING }) { "运行中不能操作历史" }
        val owner = history.singleOrNull { it.id == target.ownerId && it.runId == target.runId && it.conversationId == target.conversationId }
        require(owner != null) { "消息所有者不匹配" }
        val entry = MessageHistory.expandWithSources(history)[MessageHistoryCut.index(history, target)]
        require(entry.message.role == target.role && history[entry.sourcePhysicalIndex].id == owner.id) { "消息角色或所有者已变化" }
    }

    private fun displayed(history: List<Message>, target: MessageActionTarget): Message =
        MessageHistory.expand(history)[MessageHistoryCut.index(history, target)]

    private fun copyImages(original: List<Message>, mapped: List<Message>): List<Message> {
        val ids = mutableMapOf<String, String>()
        original.zip(mapped).forEach { (old, new) ->
            ids[old.id.value] = new.id.value
            old.historySegments.zip(new.historySegments).forEach { (a, b) -> ids[a.messageId.value] = b.messageId.value }
        }
        val destination = mapped.first().conversationId.value
        val refs = original.flatMap { it.blocks + it.historySegments.flatMap { s -> s.blocks } }
            .filterIsInstance<MessageBlock.Image>().map { it.reference }.distinct()
        val replacements = refs.associateWith { ref ->
            ref.copy(owner = MessageImageOwner(destination, checkNotNull(ids[ref.owner.messageId])))
        }
        refs.groupBy { it.owner }.forEach { (owner, group) ->
            fun media(ref: MessageImageReference) = MediaReference(MediaOwner(ref.owner.conversationId, ref.owner.messageId),
                ref.id, ref.mime, ref.bytes, ref.sha256, ref.width, ref.height)
            val newRefs = group.map { media(replacements.getValue(it)) }
            val bytes = group.map { ref -> images.resolver.read(MediaOwner(owner.conversationId, owner.messageId), media(ref)) }
            images.restore(newRefs.first().owner, newRefs, bytes)
        }
        fun blocks(values: List<MessageBlock>) = values.map { if (it is MessageBlock.Image)
            MessageBlock.Image(replacements.getValue(it.reference)) else it }
        return mapped.map { it.copy(blocks = blocks(it.blocks), historySegments = it.historySegments.map { s -> s.copy(blocks = blocks(s.blocks)) }) }
    }

    private fun binding(db: SQLiteDatabase, id: ConversationId): String? = db.rawQuery(
        "SELECT assistant_id FROM conversations WHERE id=?", arrayOf(id.value)).use {
        require(it.moveToFirst()) { "会话已不存在" }; if (it.isNull(0)) null else it.getString(0)
    }
    private fun conversation(db: SQLiteDatabase, id: ConversationId): Conversation = db.rawQuery(
        "SELECT title,draft,updated,folder,pinned,assistant_id,workspace_binding,sidebar_date FROM conversations WHERE id=?", arrayOf(id.value)).use {
        check(it.moveToFirst()); Conversation(id, it.getString(0), it.getString(1), it.getLong(2), it.getString(3), it.getInt(4) != 0,
            if (it.isNull(5)) null else it.getString(5), if (it.isNull(6)) null else it.getString(6), it.getLong(7))
    }
}
