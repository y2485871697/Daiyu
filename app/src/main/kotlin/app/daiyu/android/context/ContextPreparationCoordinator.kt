package app.daiyu.android.context

import app.daiyu.android.storage.ColdHistoryList
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.domain.context.CompressionPolicy
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Host adapter keeps legacy reference settings separate from production token-tail policy. */
fun interface CompressionPolicyResolver {
    fun resolve(settings: CompressionSettings): CompressionPolicy
}

/** Resolve exactly this saved identity to a frozen, configured, tool-free-capable transport.
 * Null means unavailable, never "use the main chat model". Resolution must not open network I/O. */
fun interface SummaryModelResolver {
    fun resolve(binding: SummaryModelBinding): BoundSummaryModel?
    /** 需要绑定持久化用量或指定协议的解析器须重写此重载；默认实现只接受两者均为空的调用。 */
    fun resolve(binding: SummaryModelBinding, usage: BoundSummaryUsagePort?,
        protocol: app.daiyu.android.model.ProviderProtocol? = null): BoundSummaryModel? {
        check(protocol == null) { "summary_resolver_has_no_protocol_preference" }
        check(usage == null) { "summary_resolver_has_no_durable_usage_binding" }
        return resolve(binding)
    }
}

/** Parent-owned one-way cancellation, including active summary I/O (not merely a polling flag). */
class ContextPreparationCancellation {
    private val cancelled = AtomicBoolean(false)
    private val callbacks = linkedSetOf<() -> Unit>()
    val isCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        val pending = synchronized(callbacks) {
            if (!cancelled.compareAndSet(false, true)) return
            callbacks.toList().also { callbacks.clear() }
        }
        RuntimeDiagnostics.event(Stage.SUMMARY_REQUEST, Code.CANCEL_REQUESTED)
        pending.forEach { runCatching(it) }
    }

    internal fun register(callback: () -> Unit): AutoCloseable {
        val immediate = synchronized(callbacks) {
            if (cancelled.get()) true else { callbacks.add(callback); false }
        }
        if (immediate) runCatching(callback)
        return AutoCloseable { synchronized(callbacks) { callbacks.remove(callback) } }
    }

    internal fun check() {
        if (isCancelled || Thread.currentThread().isInterrupted)
            throw CancellationException("上下文准备已取消")
    }
}

/** Single-use snapshot. The parent retains its preparation reservation until send acceptance. */
class FrozenContextPreparation internal constructor(
    internal val issuer: Any,
    val conversationId: ConversationId,
    val settings: CompressionSettings,
    val policy: CompressionPolicy,
    pending: List<Message>,
    internal val summarizer: ContextSummarizer?,
    val cancellation: ContextPreparationCancellation,
    internal val runtimeModel: ((BoundSummaryUsagePort) -> BoundSummaryModel)? = null,
    internal val summaryIdentity: app.daiyu.android.timeline.SummaryModelIdentity? = null,
    internal val runtimeSnapshot: (() -> RuntimeCompressionConfiguration)? = null,
) {
    val pendingMessages: List<Message> = freezeContextMessages(pending)
    internal val consumed = AtomicBoolean(false)
}

/** messages is the COMPLETE runner input: the frozen pending input has already been appended. */
class PreparedSendContext internal constructor(
    val frozen: FrozenContextPreparation,
    history: PreparedContext,
    /** Compare against authoritative raw history under the host's send transaction/owner lock. */
    val expectedHistoryRevision: String,
    internal val physicalHistory: List<Message>? = null,
) {
    val history: PreparedContext = history.copy(messages = freezeContextMessages(history.messages))
    // Both inputs already own deeply frozen rows. Only join their references.
    val messages: List<Message> = if (frozen.pendingMessages.isEmpty()) this.history.messages else
        Collections.unmodifiableList(this.history.messages + frozen.pendingMessages)
    val archiveId: String? get() = history.archiveId
}

/**
 * 冻结待发送输入和压缩配置，准备发送给 Runner 的完整上下文。
 * 调用方须在 freeze 前取得发送、编辑、删除、分支选择和压缩共用的准备预约，保留到提交或拒绝。
 * 模型 I/O 在工作线程执行，期间不得持有 JVM monitor；关闭、停止或所有者失效时取消预约。
 * database.send 前原子复查令牌、所有者、草稿和 expectedHistoryRevision；随后用 result.messages
 * 启动 Runner，其中已包含待发送用户输入，无须再次追加。
 * ContextService 的档案发布使用独立事务，可能先于发送提交。
 */
class ContextPreparationCoordinator(
    private val service: ContextService,
    private val settingsSnapshot: () -> CompressionSettings,
    private val policies: CompressionPolicyResolver,
    private val models: SummaryModelResolver,
    private val liveSettingsSnapshot: (() -> CompressionSettings)? = null,
    private val chatModel: ((ProviderSnapshot, Long, BoundSummaryUsagePort?, app.daiyu.android.model.ProviderProtocol?) -> BoundSummaryModel)? = null,
) {
    constructor(service: ContextService, settings: CompressionSettingsStore,
        policies: CompressionPolicyResolver, models: SummaryModelResolver) :
        this(service, settings::snapshot, policies, models)

    fun freeze(conversationId: ConversationId, pendingMessages: List<Message>,
        cancellation: ContextPreparationCancellation = ContextPreparationCancellation(),
        summaryUsage: BoundSummaryUsagePort? = null, contextWindowOverride: Int? = null,
        chatProvider: ProviderSnapshot? = null,
        nextSummaryUsage: (() -> BoundSummaryUsagePort)? = null,
        followChatModelWindow: Boolean = false): FrozenContextPreparation {
        cancellation.check()
        val pending = freezeContextMessages(pendingMessages)
        require(pending.all { it.conversationId == conversationId }) { "待发送消息不属于当前会话" }
        require(pending.map { it.id }.distinct().size == pending.size) { "待发送消息重复" }
        require(contextWindowOverride == null || contextWindowOverride > 0) { "上下文窗口必须为正整数" }
        val savedSettings = settingsSnapshot()
        val settings = if (followChatModelWindow) savedSettings.copy(
            contextWindowTokens = contextWindowOverride?.toLong(),
            reserveTokens = contextWindowOverride?.toLong()?.let { minOf(savedSettings.reserveTokens, it / 8) }
                ?: savedSettings.reserveTokens)
        else if (contextWindowOverride == null) savedSettings else
            savedSettings.copy(contextWindowTokens = contextWindowOverride.toLong())
        val resolvedPolicy = policies.resolve(settings)
        val policy = if (resolvedPolicy.tokenTail && chatProvider != null) resolvedPolicy.copy(
            routedOutputTokens = HarnessRequestPolicy.outputReservation(chatProvider)) else resolvedPolicy
        // A resolver cannot enable unknown capacity or substitute the main model's window.
        require(policy.enabled == settings.automaticWithKnownWindow)
        require(policy.contextTokens == settings.contextWindowTokens && policy.reserveTokens == settings.reserveTokens)
        fun resolve(current: CompressionSettings, usage: BoundSummaryUsagePort?): BoundSummaryModel? {
            val binding = current.summaryModel ?: return checkNotNull(chatModel) { "当前聊天摘要解析器不可用" }.invoke(
                checkNotNull(chatProvider) { "需要本次冻结的聊天模型" }, checkNotNull(policy.contextTokens), usage, null)
            if (current.priorities.isEmpty()) return models.resolve(binding, usage, current.summaryProtocol)?.also {
                require(it.binding == binding) { "摘要模型配置已变化" }
            }
            return resolveSummaryQueue(current.priorities, usage, cancellation::check) { item, port ->
                val model = requireNotNull(models.resolve(item.binding, port, item.endpoint)) { "压缩模型不可用" }
                require(model.binding == item.binding) { "摘要模型配置已变化" }
                model.startingAt(item.reasoning)
            }
        }
        val bound = when {
            !policy.enabled -> null
            policy.tokenTail && liveSettingsSnapshot != null -> null // Resolve only on actual pressure.
            else -> resolve(settings, summaryUsage)
        }
        cancellation.check()
        val runtimeSnapshot = liveSettingsSnapshot?.let { readSettings ->
            {
                val current = readSettings()
                RuntimeCompressionConfiguration(current.automatic && policy.contextTokens != null) { usage ->
                    requireNotNull(resolve(current, usage)) { "压缩模型不可用" }
                }
            }
        }
        val runtimeModel: ((BoundSummaryUsagePort) -> BoundSummaryModel)? = if (policy.enabled && runtimeSnapshot != null)
            { usage -> runtimeSnapshot().resolve(usage) } else bound?.rebind
        return FrozenContextPreparation(this, conversationId, settings, policy, pending,
            bound?.let { first -> OrderedSummary(first, cancellation::check, nextSummaryUsage, automatic = true) { model, next ->
                ModelContextSummarizer(model, cancellation, nextModel = next)
            } }, cancellation, runtimeModel, bound?.displayIdentity, runtimeSnapshot)
    }

    fun prepare(frozen: FrozenContextPreparation): PreparedSendContext =
        RuntimeDiagnostics.measure(Stage.CONTEXT_PREPARE) { prepareInternal(frozen) }

    private fun prepareInternal(frozen: FrozenContextPreparation): PreparedSendContext {
        require(frozen.issuer === this) { "准备快照不属于当前协调器" }
        check(frozen.consumed.compareAndSet(false, true)) { "此次准备已失效，请重新准备" }
        frozen.cancellation.check()
        // Read the revision and effective history from the same originals, then CAS on acceptance.
        var physical: List<Message>? = null
        val (history, revision) = service.prepareSendWithRevision(frozen.conversationId, frozen.policy, frozen.summarizer,
            pendingMessages = frozen.pendingMessages, cancelled = { frozen.cancellation.isCancelled },
            captureOriginals = {
                HistoryShape.record(it, Code.HISTORY_PHYSICAL_UNITS)
                physical = freezeContextMessages(it)
            })
        HistoryShape.record(history.messages, Code.HISTORY_EFFECTIVE_UNITS)
        // Do not add a fallible post-publication phase: cancellation/commit fencing belongs to
        // the parent. Service has already checked cancellation in its publication transaction.
        return PreparedSendContext(frozen, history, revision, physical)
    }
}

// captureOriginals runs before the physical snapshot. ArrayList(view) here would
// pin the escaped protocol (and any inflated body) for the whole run. Only final,
// read-only history views own their data; never borrow other caller lists.
private fun frozenBlocks(blocks: List<MessageBlock>): List<MessageBlock> =
    if (blocks is SharedReceiptProtocol.ToolList) blocks else immutable(blocks)

private fun frozenProtocol(items: List<String>): List<String> =
    if (items is SharedReceiptProtocol) items else immutable(items)

// Only this final, privately constructed view can attest that BOTH the outer
// collection and every nested list were frozen. An arbitrary read-only List,
// even one wrapped with unmodifiableList, may still have a mutable backing.
private class FrozenRows(source: List<Message>) : AbstractList<Message>(), java.util.RandomAccess {
    private val rows = source.map(::freezeRow)
    // Only the privately owned, deep-frozen snapshot can carry its own revision.
    // Never attach it to a conversation, a SQL row or a mutable caller list.
    val sendRevision: String by lazy { ContextRevision.digest(this) }
    override val size get() = rows.size
    override fun get(index: Int) = rows[index]
}

// This compares two in-memory inputs only. The authoritative SQL comparison
// is still mandatory, on both sides of the INSERT, including trigger effects.
internal fun physicalSendRevision(rows: List<Message>): String =
    if (rows is FrozenRows) rows.sendRevision else ContextRevision.digest(rows)

internal fun freezeContextMessages(messages: List<Message>): List<Message> =
    if (messages is FrozenRows) messages else FrozenRows(messages)

private fun freezeRow(message: Message): Message =
    message.copy(blocks = frozenBlocks(message.blocks), protocolItems = frozenProtocol(message.protocolItems),
        reportedReasoning = immutable(message.reportedReasoning),
        historySegments = if (message.historySegments.isEmpty()) emptyList() else Collections.unmodifiableList(message.historySegments.map { segment ->
            segment.copy(blocks = frozenBlocks(segment.blocks), protocolItems = frozenProtocol(segment.protocolItems),
                reportedReasoning = immutable(segment.reportedReasoning))
        }))

private fun <T> immutable(values: List<T>): List<T> =
    when {
        values is ColdHistoryList<*> -> values
        values.isEmpty() -> emptyList()
        values.size == 1 -> Collections.singletonList(values[0])
        else -> Collections.unmodifiableList(ArrayList(values))
    }
