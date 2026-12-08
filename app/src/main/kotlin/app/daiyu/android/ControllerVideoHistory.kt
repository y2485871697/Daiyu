package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.VideoAssetStore
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.reconnect.FrozenResponsesBackground
import app.daiyu.android.model.reconnect.guardModelSession
import app.daiyu.android.model.videos.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.storage.MessageVideoInputCodec
import app.daiyu.android.storage.SQLiteMessageVideoStore
import java.util.Collections

/** Physical rows, not display/context projections. Canonical sidecars participate in the CAS even
 * when no videos existed at capture time. No distinctBy/associateBy may hide duplicate ownership.
 */
internal class ControllerVideoHistorySnapshot internal constructor(
    val conversation: ConversationId,
    val exists: Boolean,
    rows: List<Message>,
    sidecars: List<List<MessageVideoInput>>,
) {
    val rows: List<Message> = physicalVideoHistoryCopy(rows)
    private val sidecars = sidecars.map { inputs -> inputs.map { MessageVideoInput(it.owner, it.references) } }
    private val canonical = this.rows.zip(sidecars).map { (row, inputs) ->
        MessageVideoInputCodec.encode(row, inputs)
    }
    val inputs: List<MessageVideoInput> = Collections.unmodifiableList(sidecars.flatten().map {
        MessageVideoInput(it.owner, it.references)
    })
    init {
        require(rows.size == sidecars.size)
        require(rows.all { it.conversationId == conversation })
        validateVideoHistory(this.rows, inputs)
    }
    internal fun retaining(retained: List<Message>): ControllerVideoHistorySnapshot =
        ControllerVideoHistorySnapshot(conversation, exists, retained, retained.map { row ->
            val owners = MessageHistory.expand(listOf(row)).filter { it.role == Message.USER_ROLE }
                .map { MessageVideoOwner(it.conversationId.value, it.id.value) }.toSet()
            inputs.filter { it.owner in owners }
        })

    internal fun appended(user: Message?, assistant: Message, inputs: List<MessageVideoInput>) =
        ControllerVideoHistorySnapshot(conversation, true, rows + listOfNotNull(user, assistant),
            sidecars + if (user == null) listOf(emptyList()) else listOf(inputs, emptyList()))

    internal fun matchesSidecar(index: Int, row: Message, inputs: List<MessageVideoInput>): Boolean =
        canonical[index] == MessageVideoInputCodec.encode(row, inputs)

    internal fun same(other: ControllerVideoHistorySnapshot): Boolean =
        conversation == other.conversation && exists == other.exists && rows == other.rows && canonical == other.canonical
}

internal fun physicalVideoHistoryCopy(rows: List<Message>): List<Message> = Collections.unmodifiableList(rows.map { row ->
    row.copy(blocks = Collections.unmodifiableList(row.blocks.toList()),
        protocolItems = Collections.unmodifiableList(row.protocolItems.toList()),
        historySegments = Collections.unmodifiableList(row.historySegments.map { segment ->
            segment.copy(blocks = Collections.unmodifiableList(segment.blocks.toList()),
                protocolItems = Collections.unmodifiableList(segment.protocolItems.toList()))
        }))
})

internal fun validateVideoHistory(rows: List<Message>, inputs: List<MessageVideoInput>) {
    require(rows.map { it.conversationId to it.id }.toSet().size == rows.size) { "video_duplicate_physical_row" }
    MessageHistory.validate(rows)
    val expanded = MessageHistory.expand(rows)
    val users = expanded.filter { it.role == Message.USER_ROLE }
    require(users.map { it.conversationId to it.id }.toSet().size == users.size) { "video_duplicate_expanded_user" }
    require(inputs.map { it.owner }.toSet().size == inputs.size) { "video_duplicate_sidecar_owner" }
    inputs.forEach { input ->
        val matches = expanded.filter {
            it.conversationId.value == input.owner.conversationId && it.id.value == input.owner.messageId
        }
        require(matches.size == 1 && matches.single().role == Message.USER_ROLE &&
            matches.single().protocolItems.isEmpty()) { "video_sidecar_owner_missing_or_ambiguous" }
        require(input.references.isNotEmpty() && input.references.all { it.owner == input.owner })
        require(input.references.map { it.id }.toSet().size == input.references.size)
    }
}

/** Read synchronously on the parent's existing worker. Use assertCurrent IN the acceptance
 * transaction, immediately before database.send, not in a preceding read-only transaction.
 */
internal class ControllerVideoHistory(private val database: ConversationDatabase) {
    fun capture(conversation: ConversationId): ControllerVideoHistorySnapshot =
        DatabaseTransactions { database.readableDatabase }.run { capture(it, conversation) }

    internal fun capture(db: SQLiteDatabase, conversation: ConversationId): ControllerVideoHistorySnapshot {
        check(db.inTransaction())
        SQLiteMessageVideoStore.assertNoOrphans(db)
        val exists = db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(conversation.value)).use { it.moveToFirst() }
        val ids = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(conversation.value)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        val rows = ids.map { database.storedMessage(db, conversation, it) }
        val sidecars = rows.map { row ->
            SQLiteMessageVideoStore.read(db, row).also { inputs ->
                // This independent durable expectation predates this run's first capture.
                // Missing metadata/witness is never repaired into a text-only history here.
                ControllerVideoManifestWitness.verify(db, row, inputs)
            }
        }
        return ControllerVideoHistorySnapshot(conversation, exists, rows, sidecars)
    }

    fun assertCurrent(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot) {
        check(matches(db, expected)) { "video_history_changed" }
    }

    fun assertAppended(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot,
        user: Message?, assistant: Message, inputs: List<MessageVideoInput>) {
        check(matches(db, expected.appended(user, assistant, inputs))) { "video_history_append_unconfirmed" }
    }

    // Keep the exact comparison inside the transaction, but do not materialize a second
    // decoded history alongside the frozen snapshot. Only one fresh row is live at a time.
    private fun matches(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot): Boolean {
        check(db.inTransaction())
        SQLiteMessageVideoStore.assertNoOrphans(db)
        val id = expected.conversation
        val args = arrayOf(id.value)
        val exists = db.rawQuery("SELECT 1 FROM conversations WHERE id=?", args).use { it.moveToFirst() }
        if (exists != expected.exists) return false
        return db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", args).use { cursor ->
            for ((index, row) in expected.rows.withIndex()) {
                if (!cursor.moveToNext() || cursor.getString(0) != row.id.value) return false
                val actual = database.storedMessage(db, id, row.id.value)
                if (actual != row || !expected.matchesSidecar(index, actual, SQLiteMessageVideoStore.read(db, actual))) return false
            }
            !cursor.moveToNext()
        }
    }
}

/** 运行被取消时，取消底层视频模型会话并中断当前操作。 */
internal fun guardControllerVideoModelSession(session: ModelSession, runtimeCancelled: () -> Boolean): ModelSession =
    guardModelSession(session) {
        if (runtimeCancelled()) {
            session.cancel()
            throw InterruptedException("video_model_cancelled")
        }
    }

internal class ControllerVideoModelPlan internal constructor(
    val history: List<Message>,
    val videos: FrozenMessageVideoPlan?,
    val images: FrozenMessageImagePlan,
    inputs: List<MessageVideoInput>,
    internal val files: List<ControllerVideoFile> = emptyList(),
) {
    internal val inputs = Collections.unmodifiableList(inputs.map { MessageVideoInput(it.owner, it.references) })

    internal fun modelHistory(): List<Message> =
        if (files.isEmpty()) history else videoFileModelHistory(history, files)
}

/** Mandatory for ALL sends on a video-bearing conversation, including ordinary text continuation.
 * Capability must be explicitly supplied by the parent from trusted evidence + upload permission.
 * This adapter never grants it, never falls back to another provider and never opens transport in
 * preflight. The runtime cancellation predicate must outlive finishPreparation (not its token).
 */
internal class ControllerMessageVideos(
    private val database: ConversationDatabase,
    private val assets: VideoAssetStore,
    private val images: ControllerMessageImages,
) {
    val history = ControllerVideoHistory(database)

    fun preflight(snapshot: ControllerVideoHistorySnapshot, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, pending: PreparedControllerVideoSend? = null,
        cancelled: () -> Boolean): ControllerVideoModelPlan {
        require(pending == null || pending.user.conversationId == snapshot.conversation)
        val rows = snapshot.rows + listOfNotNull(pending?.user)
        val inputs = snapshot.inputs + pending?.inputs.orEmpty()
        validateVideoHistory(rows, inputs)
        return freeze(rows, inputs, provider, capability, pending?.user, cancelled)
    }

    /** Ordinary text sends must use this before DB acceptance too; a text-only draft does not
     * waive capability/asset validation for any retained historical original video. */
    fun preflightText(snapshot: ControllerVideoHistorySnapshot, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, pendingUser: Message,
        cancelled: () -> Boolean): ControllerVideoModelPlan {
        require(pendingUser.conversationId == snapshot.conversation && pendingUser.role == Message.USER_ROLE &&
            pendingUser.status == RunStatus.COMPLETED && pendingUser.historySegments.isEmpty() &&
            pendingUser.protocolItems.isEmpty() && pendingUser.blocks.all { it is MessageBlock.Text })
        val rows = snapshot.rows + pendingUser
        validateVideoHistory(rows, snapshot.inputs)
        return freeze(rows, snapshot.inputs, provider, capability, pendingUser, cancelled)
    }

    fun preflightRevision(snapshot: ControllerVideoHistorySnapshot, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, user: Message, inputs: List<MessageVideoInput>,
        cancelled: () -> Boolean): ControllerVideoModelPlan {
        val rows = snapshot.rows + user
        val videos = snapshot.inputs + inputs
        validateVideoHistory(rows, videos)
        return freeze(rows, videos, provider, capability, user, cancelled)
    }

    private fun freeze(rows: List<Message>, inputs: List<MessageVideoInput>, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, candidate: Message?, cancelled: () -> Boolean): ControllerVideoModelPlan {
        if (cancelled()) throw InterruptedException("video_model_cancelled")
        val frozenRows = physicalVideoHistoryCopy(rows)
        val videoPlan = if (inputs.isEmpty()) null else {
            val permission = requireNotNull(capability) { "video_capability_required" }
            FrozenMessageVideoPlan.freeze(frozenRows, provider, permission, inputs, assets, { row ->
                val owner = MessageVideoOwner(row.conversationId.value, row.id.value)
                check(inputs.count { it.owner == owner } == 1)
                owner
            }, cancelled)
        }
        val imagePlan = images.freeze(frozenRows, provider, candidate, cancelled)
        if (cancelled()) throw InterruptedException("video_model_cancelled")
        return ControllerVideoModelPlan(frozenRows, videoPlan, imagePlan, inputs)
    }

    /** The initial empty active assistant is not model input. On later Runner opens its sealed
     * segments may be supplied as COMPLETED while SQLite still owns RUNNING. Historical UNKNOWN
     * rows may use the same deterministic model view. Every physical row and video user remains required.
     * modelFactory is a test seam; production constructs ResponsesModel with the SAME permission
     * and frozen assistant instructions. No caller-supplied generic ModelPort can drop videos.
     * postApproval is run-local and mandatory for videos: each actual freeze is registered before
     * modelFactory receives that SAME per-POST provider. The preflight plan is only a DB witness.
     * onFrozenPlan publishes the DB-checked actual-open witness to the parent. Tool POSTs retain
     * that input even while the active SQLite assistant advances; never derive it from a request.
     */
    fun wrap(provider: ProviderSnapshot, capability: OpenRouterVideoCapability?, conversation: ConversationId,
        activeAssistant: MessageId, baseline: ControllerVideoModelPlan,
        assistantInstructions: String?, runtimeCancelled: () -> Boolean,
        postApproval: ControllerVideoPostApproval? = null,
        onFrozenPlan: (ControllerVideoModelPlan) -> Unit = {},
        backgroundResume: FrozenResponsesBackground? = null,
        modelFactory: (ProviderSnapshot, String?, OpenRouterVideoCapability?, VideoPostApprovalProvider?) -> ResponsesModel = { p, i, c, a ->
            ResponsesModel(p, i, c, a,
                sessionContext = app.daiyu.android.model.sessiongateway.SessionGatewayContext(conversation))
        }): ModelPort = object : ModelPort {
        private fun openPlan(source: List<Message>, definitions: List<ToolDefinition>, supplied: ModelImagePlan? = null): ModelSession {
            val snapshot = history.capture(conversation)
            check(snapshot.exists) { "video_conversation_missing" }
            require(baseline.history.all { it.conversationId == conversation })
            validateVideoHistory(baseline.history, baseline.inputs)
            // Keep the pre-accept manifest as a read-only witness. Re-reading SQLite alone
            // must not silently erase a video if its sidecar disappears during this run.
            val baselineUsers = MessageHistory.expand(baseline.history).filter { it.role == Message.USER_ROLE }
                .map { MessageVideoOwner(it.conversationId.value, it.id.value) }.toSet()
            fun signature(inputs: List<MessageVideoInput>) = inputs.associate { it.owner to it.references }
            check(signature(baseline.inputs) == signature(snapshot.inputs.filter { it.owner in baselineUsers })) {
                "video_baseline_sidecar_changed"
            }
            fun normalized(values: List<Message>): List<Message> = MessageHistory.expand(ModelHistory.project(values)).map { row ->
                if (row.id == activeAssistant && row.role == Message.ASSISTANT_ROLE)
                    row.copy(status = RunStatus.COMPLETED, error = null) else row
            }
            val active = snapshot.rows.singleOrNull { it.id == activeAssistant && it.role == Message.ASSISTANT_ROLE }
            val expected = if (active != null && active.blocks.isEmpty() && active.protocolItems.isEmpty() && active.historySegments.isEmpty())
                snapshot.rows.filterNot { it.id == activeAssistant } else snapshot.rows
            val full = normalized(source) == normalized(expected)
            val authorized = full || DatabaseTransactions { database.readableDatabase }.run { db ->
                val parent = snapshot.rows.single { it.id == activeAssistant }
                matchesCompactedRunHistory(db, parent, source)
            }
            check(authorized) { "video_model_requires_full_physical_history" }
            val rows = if (full) physicalVideoHistoryCopy(ModelHistory.project(expected).map { row ->
                if (row.id == activeAssistant && row.role == Message.ASSISTANT_ROLE)
                    row.copy(status = RunStatus.COMPLETED, error = null) else row
            }) else retainedVideoModelRows(source)
            val retainedUsers = MessageHistory.expand(rows).filter { it.role == Message.USER_ROLE }
                .map { MessageVideoOwner(it.conversationId.value, it.id.value) }.toSet()
            val inputs = snapshot.inputs.filter { it.owner in retainedUsers }
            validateVideoHistory(rows, inputs)
            val plan = freeze(rows, inputs, provider, capability, null, runtimeCancelled)
            // An explicit image overload must not discard or silently accept an unrelated plan.
            if (supplied != null) {
                require(supplied is FrozenMessageImagePlan) { "video_unknown_image_plan" }
                supplied.validate(provider.asModelSettings(), provider.protocol, provider.imageInputSupported, source)
            }
            history.assertUnchanged(snapshot)
            if (runtimeCancelled()) throw InterruptedException("video_model_cancelled")
            // Register THIS actual freeze, not the pre-accept baseline. Every Runner open and
            // overload comes through here; a same-valued new plan still has a new identity.
            onFrozenPlan(plan) // Parent witness for this open, including tool continuation POSTs.
            val approval = if (plan.videos != null) requireNotNull(postApproval) {
                "video_post_approval_required"
            }.also { it.registerFrozenPlan(plan) } else null
            val original = modelFactory(provider, assistantInstructions, capability, approval)
            // Configure the SAME assembled model context; never open a second session or bypass
            // the actual frozen plan and its per-POST approval. A null token grants no capability.
            val delegate = backgroundResume?.let(original::withBackgroundResume) ?: original
            val session = if (plan.videos != null) delegate.open(plan.history, definitions, plan.videos, plan.images)
                else delegate.open(plan.history, definitions, plan.images)
            return guardControllerVideoModelSession(session, runtimeCancelled)
        }
        override fun open(history: List<Message>): ModelSession = open(history, provider.asModelSettings().enabledTools())
        override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession = openPlan(history, tools.map {
            ToolDefinition(it.toolName, it.description,
                "{\"type\":\"object\",\"properties\":{},\"required\":[],\"additionalProperties\":false}")
        })
        override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession = openPlan(history, definitions)
        override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession =
            openPlan(history, definitions, images)
    }

    private fun ControllerVideoHistory.assertUnchanged(snapshot: ControllerVideoHistorySnapshot) {
        DatabaseTransactions { database.readableDatabase }.run { assertCurrent(it, snapshot) }
    }
}
