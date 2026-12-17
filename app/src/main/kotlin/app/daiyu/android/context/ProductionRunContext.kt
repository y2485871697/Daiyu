package app.daiyu.android.context

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.domain.context.CodexContextPolicy
import app.daiyu.android.domain.runtime.*
import java.util.UUID

internal data class RuntimeCompressionConfiguration(
    val automatic: Boolean,
    val resolve: (BoundSummaryUsagePort) -> BoundSummaryModel,
)

internal class CompressionActivityState(initial: app.daiyu.android.timeline.CompressionActivity? = null) {
    @Volatile var lastActivity: app.daiyu.android.timeline.CompressionActivity? = initial
    @Volatile var boundary: app.daiyu.android.timeline.TimelineAnchor? = null
}

/** A narrow live-run projection. Original rows and the tool journal are never replaced. */
internal class ProductionRunContext(
    private val policy: app.daiyu.android.domain.context.CompressionPolicy,
    private val parent: Message,
    private val resolve: ((BoundSummaryUsagePort) -> BoundSummaryModel)?,
    override val automatic: Boolean,
    private val agentLabel: String = "主代理",
    private val taskId: String? = null,
    override val canCompact: Boolean = true,
    override val systemPrompt: String = "",
    private val requestHeader: String = "",
    override val initialMeter: ContextMeterCheckpoint? = null,
    private val replayProtocol: app.daiyu.android.model.ProviderProtocol? = null,
    private val archiveToolResult: ((Message, ContextPreparationCancellation) -> String)? = null,
    private val runtimeSnapshot: (() -> RuntimeCompressionConfiguration)? = null,
    private val videoInputs: List<app.daiyu.android.model.videos.MessageVideoInput> = emptyList(),
    private val progress: (app.daiyu.android.timeline.CompressionActivity) -> Unit = {},
    private val activityState: CompressionActivityState = CompressionActivityState(),
) : RunContextRuntime {
    constructor(frozen: FrozenContextPreparation, parent: Message,
        systemPrompt: String = "", requestHeader: String = "", initialMeter: ContextMeterCheckpoint? = null,
        replayProtocol: app.daiyu.android.model.ProviderProtocol? = null,
        archiveToolResult: ((Message, ContextPreparationCancellation) -> String)? = null,
        videoInputs: List<app.daiyu.android.model.videos.MessageVideoInput> = emptyList(),
        progress: (app.daiyu.android.timeline.CompressionActivity) -> Unit = {}) :
        this(frozen.policy, parent, frozen.runtimeModel, frozen.policy.enabled && frozen.runtimeModel != null,
            systemPrompt = systemPrompt, requestHeader = requestHeader, initialMeter = initialMeter,
            runtimeSnapshot = frozen.runtimeSnapshot, replayProtocol = replayProtocol,
            archiveToolResult = archiveToolResult, progress = progress, videoInputs = videoInputs)
    override fun compressionSnapshot(): RunContextRuntime {
        val current = runtimeSnapshot?.invoke() ?: return this
        return ProductionRunContext(policy, parent, current.resolve, current.automatic,
            agentLabel = agentLabel, taskId = taskId, canCompact = canCompact, systemPrompt = systemPrompt,
            requestHeader = requestHeader, initialMeter = initialMeter, replayProtocol = replayProtocol,
            archiveToolResult = archiveToolResult, progress = progress, videoInputs = videoInputs,
            activityState = activityState).also { it.definitions = definitions.toList() }
    }
    override val windowTokens = checkNotNull(policy.contextTokens)
    override val sendBudgetTokens = checkNotNull(policy.sendBudgetTokens).coerceAtLeast(0)
    override val pressureThresholdTokens get() = CodexContextPolicy.autoCompactLimit(windowTokens, policy.triggerPercent)
    override fun automaticCompactionDecision(input: Long, threshold: Long, attempted: Boolean) {
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_PRESSURE,
            if (attempted) RuntimeDiagnostics.Code.BEGIN else RuntimeDiagnostics.Code.THROTTLED,
            size = threshold, count = input)
    }
    private val videoTokens = DaiyuCompaction.videoTokens(videoInputs)
    private fun summaryProjection(history: List<Message>): List<Message> = MessageHistory.expand(history).map { row ->
        if (row.role == Message.USER_ROLE && videoTokens[row.id.value] != null)
            row.copy(blocks = row.blocks + MessageBlock.Text("summary-video-media",
                "[embedded video; original retained, content not interpreted]")) else row
    }
    private var definitions = emptyList<ToolDefinition>()
    override fun headerIdentity(tools: List<ToolDefinition>): String {
        definitions = tools.toList()
        val value = requestHeader + "\n" + tools.joinToString("\n") { "${it.name}\n${it.description}\n${it.parameters}" }
        return java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    override fun fixedSurfaceTokens(history: List<Message>): Long =
        DaiyuCompaction.request(MessageHistory.expand(history), emptyList(), systemPrompt, videoTokens = videoTokens)
    @Volatile private var cancellation: ContextPreparationCancellation? = null
    override fun waitingForCompaction(boundary: Message) {
        if (activityState.lastActivity != null) return
        val logical = MessageHistory.expand(listOf(boundary))
        val activity = app.daiyu.android.timeline.CompressionActivity(UUID.randomUUID().toString(),
            parent.conversationId.value, 0, null, agentLabel = agentLabel, runId = parent.runId.value,
            taskId = taskId, waiting = true,
            anchor = app.daiyu.android.timeline.TimelineAnchor.at(logical, logical.lastIndex))
        activityState.lastActivity = activity
        progress(activity)
    }
    override fun clearCompactionWaiting() {
        if (activityState.lastActivity?.waiting == true) finishedCompaction()
    }
    override fun beginCompaction(boundary: Message) {
        val logical = MessageHistory.expand(listOf(boundary))
        activityState.boundary = app.daiyu.android.timeline.TimelineAnchor.at(logical, logical.lastIndex)
    }
    override fun compactionApplied() {
        activityState.lastActivity = activityState.lastActivity?.copy(succeeded = true)
    }
    override fun finishedCompaction() {
        activityState.lastActivity?.takeIf { it.failure == null }?.let { progress(it.copy(running = false, waiting = false)) }
        activityState.lastActivity = null
    }
    override fun cancel() { cancellation?.cancel() }
    override fun localTokens(history: List<Message>, tools: List<ToolDefinition>): Long {
        definitions = tools.toList()
        return DaiyuCompaction.request(MessageHistory.expand(history), tools, systemPrompt, videoTokens = videoTokens)
    }

    override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
        request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
        admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
        var created = false
        return compactRequests(history, billedTokens, localTokens, object : RunSummaryRequests {
            override fun create(): RequestCheckpoint {
                check(!created) { "摘要需要独立分块用量准入" }; created = true
                return request
            }
            override fun admit(request: RequestCheckpoint) = admit()
            override fun observe(request: RequestCheckpoint, usage: ModelEvent.Usage) = observe(usage)
        }, cancelled)
    }

    override fun failed(reason: String) {
        val failed = activityState.lastActivity?.copy(running = false, waiting = false, failure = reason, succeeded = false) ?: app.daiyu.android.timeline.CompressionActivity(UUID.randomUUID().toString(),
            parent.conversationId.value, 0, null, running = false, agentLabel = agentLabel,
            runId = parent.runId.value, taskId = taskId, failure = reason, anchor = activityState.boundary)
        activityState.lastActivity = failed
        progress(failed)
    }

    override fun compactRequests(history: List<Message>, billedTokens: Long?, localTokens: Long,
        requests: RunSummaryRequests, cancelled: () -> Boolean): List<Message>? {
        return compactRegion(history, billedTokens, localTokens, requests, cancelled, overflow = false)
    }

    override fun compactOverflowRequests(history: List<Message>, billedTokens: Long?, localTokens: Long,
        requests: RunSummaryRequests, cancelled: () -> Boolean): List<Message>? =
        compactRegion(history, billedTokens, localTokens, requests, cancelled, overflow = true)

    private fun compactRegion(history: List<Message>, billedTokens: Long?, localTokens: Long,
        requests: RunSummaryRequests, cancelled: () -> Boolean, overflow: Boolean): List<Message>? {
        val logical = MessageHistory.expand(history)
        val cut = DaiyuCompaction.cut(logical, windowTokens, billedTokens, localTokens, overflow = overflow,
            protocol = replayProtocol, videoTokens = videoTokens)
        if (cut <= 0 || cancelled()) return null
        val requestLock = Any()
        fun usage(): BoundSummaryUsagePort {
            val request = synchronized(requestLock) { requests.create() }
            return BoundSummaryUsagePort(ParentSummaryUsage(parent.conversationId.value,
                parent.runId.value, parent.id.value, request), beforeClaim = { synchronized(requestLock) { requests.admit(request) } },
                sink = SummaryUsagePort { _, value -> synchronized(requestLock) { requests.observe(request, value.snapshot) } })
        }
        val cancellation = ContextPreparationCancellation()
        this.cancellation = cancellation
        try {
            if (cancelled()) return null
            val model = checkNotNull(resolve)(usage())
            val systemCount = logical.takeWhile { it.role == "system" }.size
            val prefix = logical.subList(systemCount, cut)
            val activity = app.daiyu.android.timeline.CompressionActivity(
                activityState.lastActivity?.takeIf { it.waiting }?.id ?: UUID.randomUUID().toString(),
                parent.conversationId.value, SummaryCheckpoint.newlyCompressedMessages(prefix), model.displayIdentity,
                agentLabel = agentLabel, runId = parent.runId.value, taskId = taskId,
                anchor = activityState.boundary ?: app.daiyu.android.timeline.TimelineAnchor.at(logical, logical.lastIndex))
            activityState.lastActivity = activity
            progress(activity)
            val prefixTokens = DaiyuCompaction.history(prefix, includeScreen = false, videoTokens = videoTokens)
            val input = CompressionInput(summaryProjection(logical.take(cut)), ContextRevision.digest(prefix),
                checkpointTargetTokens = compactionCheckpointTarget(prefixTokens))
            fun checkCurrent() {
                if (cancelled()) cancellation.cancel()
                cancellation.check()
            }
            val archive = if (model.fallback == null) archiveToolResult else summaryArchiveOnce(archiveToolResult)
            val text = OrderedSummary(model, ::checkCurrent, ::usage, onModel = { selected ->
                val updated = activity.copy(model = selected.displayIdentity)
                activityState.lastActivity = updated
                progress(updated)
            }) { selected, next ->
                HarnessContextSummarizer(selected, cancellation, definitions, systemPrompt,
                    nextModel = next, archiveToolResult = archive)
            }.summarize(input).trim()
            if (cancelled()) return null
            require(text.isNotEmpty()) { "摘要为空" }
            val id = "summary-${activity.id}"
            val replay = SummaryCheckpoint.forReplay(text, activity.id.takeIf { taskId == null })
            val summary = Message(MessageId(id), parent.conversationId, RunId(id), Message.USER_ROLE,
                listOf(MessageBlock.Text("summary", SummaryCheckpoint.frame(replay))), RunStatus.COMPLETED)
            val result = logical.take(systemCount) + summary + logical.drop(cut)
            val candidateTokens = DaiyuCompaction.history(listOf(summary), includeScreen = false, videoTokens = videoTokens)
            val reduced = DaiyuCompaction.reduced(logical.drop(systemCount), result.drop(systemCount),
                logical.size - cut, windowTokens, replayProtocol, videoTokens)
            input.recordReduction(prefixTokens, candidateTokens, reduced)
            require(reduced) { "压缩后上下文没有变短" }
            return result
        } finally { this.cancellation = null }
    }
}
