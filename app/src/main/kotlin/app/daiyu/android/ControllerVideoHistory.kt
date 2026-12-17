package app.daiyu.android

import app.daiyu.android.storage.inlineVideoInputs
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.VideoAssetStore
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.reconnect.FrozenResponsesBackground
import app.daiyu.android.model.reconnect.guardModelSession
import app.daiyu.android.model.videos.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.CommitMessageDecodeReuse
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.storage.withVideoInputs
import java.util.Collections

internal class ControllerVideoHistorySnapshot internal constructor(
    val conversation: ConversationId,
    val exists: Boolean,
    rows: List<Message>,
) {
    val rows = physicalVideoHistoryCopy(rows)
    val inputs by lazy { MessageHistory.expand(this.rows).flatMap { it.inlineVideoInputs() } }

    fun retaining(retained: List<Message>) = ControllerVideoHistorySnapshot(conversation, exists, retained)

    fun appended(user: Message?, assistant: Message, inputs: List<MessageVideoInput>) =
        ControllerVideoHistorySnapshot(conversation, true, rows + listOfNotNull(user?.withVideoInputs(inputs), assistant))

    fun same(other: ControllerVideoHistorySnapshot) =
        conversation == other.conversation && exists == other.exists && rows == other.rows
}

// A running message-reference reader holds this snapshot for the whole run, even for text
// sends. Copying a compact receipt with toList() eagerly pins the full escaped wire string.
// Only these two final, immutable views are safe to retain. Every other list is caller-owned.
private fun frozenBlocks(blocks: List<MessageBlock>): List<MessageBlock> =
    if (blocks is SharedReceiptProtocol.ToolList) blocks else Collections.unmodifiableList(blocks.toList())

private fun frozenProtocol(items: List<String>): List<String> =
    if (items is SharedReceiptProtocol) items else Collections.unmodifiableList(items.toList())

internal fun physicalVideoHistoryCopy(rows: List<Message>): List<Message> = Collections.unmodifiableList(rows.map { row ->
    row.copy(blocks = frozenBlocks(row.blocks),
        protocolItems = frozenProtocol(row.protocolItems),
        historySegments = Collections.unmodifiableList(row.historySegments.map { segment ->
            segment.copy(blocks = frozenBlocks(segment.blocks),
                protocolItems = frozenProtocol(segment.protocolItems))
        }))
})

/** Read synchronously on the parent's existing worker. Use assertCurrent IN the acceptance
 * transaction, immediately before database.send, not in a preceding read-only transaction.
 */
internal class ControllerVideoHistory(private val database: ConversationDatabase) {
    fun capture(conversation: ConversationId): ControllerVideoHistorySnapshot =
        DatabaseTransactions { database.readableDatabase }.run { capture(it, conversation) }

    internal fun capture(db: SQLiteDatabase, conversation: ConversationId): ControllerVideoHistorySnapshot {
        check(db.inTransaction())
        val exists = db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(conversation.value)).use { it.moveToFirst() }
        val ids = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq", arrayOf(conversation.value)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        val rows = ids.map { database.storedMessage(db, conversation, it) }
        return ControllerVideoHistorySnapshot(conversation, exists, rows)
    }

    fun assertCurrent(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot, strictBlocks: Boolean = false) {
        check(matches(db, expected, strictBlocks)) { "video_history_changed" }
    }

    fun assertAppended(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot,
        user: Message?, assistant: Message, inputs: List<MessageVideoInput>, decodeReuse: CommitMessageDecodeReuse? = null) {
        check(matches(db, expected.appended(user, assistant, inputs), decodeReuse = decodeReuse)) { "video_history_append_unconfirmed" }
    }

    // Keep the exact comparison inside the transaction, but do not materialize a second
    // decoded history alongside the frozen snapshot. Only one fresh row is live at a time.
    private fun matches(db: SQLiteDatabase, expected: ControllerVideoHistorySnapshot, strictBlocks: Boolean = false,
        decodeReuse: CommitMessageDecodeReuse? = null): Boolean {
        check(db.inTransaction())
        val id = expected.conversation
        val args = arrayOf(id.value)
        val exists = db.rawQuery("SELECT 1 FROM conversations WHERE id=?", args).use { it.moveToFirst() }
        return exists == expected.exists && database.matchesStoredHistory(db, id, expected.rows, strictBlocks, decodeReuse)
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

        return freeze(rows, snapshot.inputs, provider, capability, pendingUser, cancelled)
    }

    fun preflightRevision(snapshot: ControllerVideoHistorySnapshot, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, user: Message, inputs: List<MessageVideoInput>,
        editedUser: EditedUserPreflight? = null, cancelled: () -> Boolean): ControllerVideoModelPlan {
        val rows = snapshot.rows + user
        val videos = snapshot.inputs + inputs

        return freeze(rows, videos, provider, capability, user, cancelled, editedUser)
    }

    private fun freeze(rows: List<Message>, inputs: List<MessageVideoInput>, provider: ProviderSnapshot,
        capability: OpenRouterVideoCapability?, candidate: Message?, cancelled: () -> Boolean,
        editedUser: EditedUserPreflight? = null): ControllerVideoModelPlan {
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
        val imagePlan = images.freeze(frozenRows, provider, candidate, editedUser, cancelled)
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
            val inputs = MessageHistory.expand(rows).flatMap { it.inlineVideoInputs() }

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
