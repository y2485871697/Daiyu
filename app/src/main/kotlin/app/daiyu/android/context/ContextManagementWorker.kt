package app.daiyu.android.context

import android.content.Context
import android.os.Looper
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ProviderRepository

/** Exact host selection identity, not a title, parent branch, or the last visible message. */
internal data class ContextManagementOwner(val conversationId: ConversationId, val generation: Long) {
    init { require(generation >= 0 && conversationId.value.isNotBlank() && conversationId.value.length <= 200) }
}

/** Null binding is explicit current-model intent for one manual operation, never an error fallback. */
internal data class ContextManagementSelection(
    val binding: SummaryModelBinding?,
    val protocol: ProviderProtocol,
    val priorities: List<SummaryPriority> = emptyList(),
)

internal data class ManualSummaryCandidate(val descriptor: SummaryProfileDescriptor, val endpoint: ProviderProtocol?)

internal data class ContextManagementSnapshot(
    val conversationId: ConversationId,
    val historyRevision: String,
    val originals: List<Message>,
    val effective: PreparedContext,
    val configuration: CompressionSettings?,
    val summaryTarget: SummaryProfileDescriptor?,
    val savedConfiguration: CompressionSettings? = configuration,
    val selectedProtocol: ProviderProtocol? = null,
    val summaryCandidates: List<ManualSummaryCandidate> = emptyList(),
) {
    val canCompress: Boolean get() = originals.isNotEmpty() && configuration?.let {
        it.contextWindowTokens != null && it.summaryModel != null &&
            summaryTarget != null && (summaryTarget.binding == it.summaryModel ||
                (summaryCandidates.firstOrNull()?.descriptor == summaryTarget &&
                    it.priorities.any { item -> item.binding == summaryTarget.binding }))
    } == true
}

/** Worker-only port: describe reads metadata, never credentials. freeze MUST compare the entire
 * descriptor (including non-reusable revision) and capture one candidate atomically with save.
 * No network until that retained candidate is consumed by the existing coordinator/service. */
internal interface ContextManagementSummaryProfiles {
    fun describe(binding: SummaryModelBinding): SummaryProfileDescriptor?
    fun describeSelection(selection: ContextManagementSelection): SummaryProfileDescriptor =
        throw UnsupportedOperationException("当前摘要配置不支持一次性选择；请刷新")
    fun freeze(expected: SummaryProfileDescriptor, usagePort: BoundSummaryUsagePort): BoundSummaryModel?
    fun freeze(expected: SummaryProfileDescriptor, usagePort: BoundSummaryUsagePort,
        protocol: ProviderProtocol?): BoundSummaryModel? = freeze(expected, usagePort)
}

internal data class ContextManagementArchive(
    val archiveId: String,
    val offset: Int,
    val page: ArchivePage,
)

internal data class ContextCompressionReceipt(val archiveId: String?, val expectedHistoryRevision: String)

/** A lease MUST be the parent's existing Preparation reservation, not a separate mutex.
 * checkCurrent checks selection generation, parent token identity and revocation, without I/O.
 * The backend checks persisted owner existence in its read transaction.
 * cancellation is that SAME Preparation.cancellation; nonthrowing finish releases after worker drain.
 * Implementations must not hold a controller monitor while doing I/O or cancelling transports. */
internal interface ContextManagementLease {
    val owner: ContextManagementOwner
    val cancellation: ContextPreparationCancellation
    fun checkCurrent()
    fun finish()
    val compressionActivityId: String? get() = null
    fun compressionStarted() = Unit
}

internal interface ContextManagementBackend {
    fun snapshot(lease: ContextManagementLease): ContextManagementSnapshot
    fun snapshotForCompression(lease: ContextManagementLease): ContextManagementSnapshot = snapshot(lease)
    fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
        selection: ContextManagementSelection): ContextManagementSnapshot =
        throw UnsupportedOperationException("当前上下文后端不支持一次性选择；请刷新")
    fun archive(lease: ContextManagementLease, snapshot: ContextManagementSnapshot,
        offset: Int): ContextManagementArchive
    fun compress(lease: ContextManagementLease,
        expected: ContextManagementSnapshot): ContextCompressionReceipt
    fun runCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
        selection: ContextManagementSelection?, parent: Message,
        windowTokens: Long, sendBudgetTokens: Long,
        currentProvider: app.daiyu.android.model.ProviderSnapshot? = null,
        systemPrompt: String = "",
        progress: (app.daiyu.android.timeline.CompressionActivity) -> Unit): app.daiyu.android.domain.runtime.RunContextRuntime =
        throw UnsupportedOperationException("运行中压缩不可用")
}

/** 在工作线程读取上下文快照、分页档案并准备或执行压缩，复用已有压缩策略和模型解析器。
 * 界面通过控制器适配器访问；发送、分支和修订各有独立入口。 */
internal class ContextManagementWorker(
    private val service: ContextService,
    private val settings: () -> CompressionSettings,
    private val policies: CompressionPolicyResolver,
    private val profiles: ContextManagementSummaryProfiles,
    private val chatModel: (app.daiyu.android.model.ProviderSnapshot, Long, BoundSummaryUsagePort) -> BoundSummaryModel = { snapshot, window, usage ->
        val configuration = CatalogSummaryExecutionPolicy.chatConfiguration(snapshot, window)
        requireNotNull(ProviderSummaryModelResolver { configuration }.resolve(configuration.binding, usage))
    },
    private val replayProtocol: () -> ProviderProtocol? = { null },
) : ContextManagementBackend {
    override fun snapshot(lease: ContextManagementLease): ContextManagementSnapshot {
        checkLease(lease)
        // Broken settings must not make intact local history inaccessible. No credentials read here.
        val configuration = try { settings() } catch (_: Exception) { null }
        val candidates = try {
            if (configuration?.summaryModel == null) emptyList()
            else if (configuration.priorities.isNotEmpty()) describeQueue(lease, configuration.priorities)
            else listOfNotNull(profiles.describe(configuration.summaryModel)?.let {
                ManualSummaryCandidate(it, configuration.summaryProtocol)
            })
        } catch (failure: Exception) {
            failure.checkSummaryFailure()
            emptyList()
        }
        return readSnapshot(lease, configuration, candidates.firstOrNull()?.descriptor).copy(summaryCandidates = candidates)
    }

    // Pin metadata (not credentials) for every available choice before the manual operation starts.
    private fun describeQueue(lease: ContextManagementLease, priorities: List<SummaryPriority>): List<ManualSummaryCandidate> =
        priorities.mapNotNull { item ->
            checkLease(lease)
            try {
                profiles.describe(item.binding)?.let { descriptor ->
                    require(descriptor.binding == item.binding)
                    ManualSummaryCandidate(descriptor, item.endpoint)
                }
            } catch (failure: Exception) {
                failure.checkSummaryFailure()
                null
            }
        }

    private fun describeSelection(lease: ContextManagementLease, selection: ContextManagementSelection): List<ManualSummaryCandidate> {
        if (selection.binding != null && selection.priorities.isNotEmpty()) {
            require(selection.binding == selection.priorities.first().binding)
            return describeQueue(lease, selection.priorities).also { require(it.isNotEmpty()) { "压缩模型不可用" } }
        }
        return listOf(ManualSummaryCandidate(profiles.describeSelection(selection), selection.protocol.takeIf { selection.binding != null }))
    }

    private fun ContextManagementSnapshot.candidates(): List<ManualSummaryCandidate> {
        val target = requireNotNull(summaryTarget)
        if (summaryCandidates.isEmpty()) return listOf(ManualSummaryCandidate(target, selectedProtocol))
        require(summaryCandidates.first().descriptor == target) { "摘要目标不匹配；请刷新后重新确认" }
        return summaryCandidates
    }

    private fun freezeCandidates(lease: ContextManagementLease, saved: CompressionSettings,
        candidates: List<ManualSummaryCandidate>, usage: BoundSummaryUsagePort): BoundSummaryModel =
        resolveSummaryQueue(candidates, usage, checkCurrent = {
            checkLease(lease)
            require(settings() == saved) { "压缩设置已改变；请刷新后重新确认" }
        }) { candidate, port ->
            val model = requireNotNull(profiles.freeze(candidate.descriptor, checkNotNull(port), candidate.endpoint)) {
                "所选摘要模型不可用，请重新选择"
            }
            require(model.binding == candidate.descriptor.binding) { "摘要目标不匹配；请刷新后重新确认" }
            model
        }

    override fun snapshotForCompression(lease: ContextManagementLease): ContextManagementSnapshot {
        checkLease(lease)
        return readSnapshot(lease, settings(), target = null)
    }

    private fun readSnapshot(lease: ContextManagementLease, configuration: CompressionSettings?,
        target: SummaryProfileDescriptor?): ContextManagementSnapshot {
        checkLease(lease)
        val id = lease.owner.conversationId
        val (read, prepared) = service.managementHistory(id, revisionOnly = true)
        lease.cancellation.check()
        val originals = freezeContextMessages(read)
        val messages = if (prepared.messages === read) originals else freezeContextMessages(prepared.messages)
        val effective = prepared.copy(messages = messages,
            estimatedTokens = app.daiyu.android.domain.context.estimateTokens(messages) + prepared.videoTokens.values.sum())
        return ContextManagementSnapshot(id, ContextRevision.digest(originals), originals, effective, configuration, target)
    }

    override fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
        selection: ContextManagementSelection): ContextManagementSnapshot {
        checkLease(lease)
        service.readQuery { validateSnapshot(lease, expected) }
        val saved = requireNotNull(expected.savedConfiguration) { "压缩配置不可用；请重新保存设置后刷新" }
        require(settings() == saved) { "压缩设置已改变；请刷新后重新选择" }
        require(saved.contextWindowTokens != null) { "请先在模型目录设置上下文窗口" }
        val candidates = describeSelection(lease, selection)
        val target = candidates.first().descriptor
        val selected = expected.copy(configuration = saved.copy(summaryModel = target.binding),
            summaryTarget = target, savedConfiguration = saved, selectedProtocol = selection.protocol,
            summaryCandidates = candidates)
        require(selected.canCompress) { "需要完整历史、明确窗口和可用摘要模型" }
        checkLease(lease)
        require(settings() == saved) { "压缩设置已改变；请刷新后重新选择" }
        service.readQuery { validateSnapshot(lease, expected) }
        checkLease(lease)
        return selected
    }

    override fun archive(lease: ContextManagementLease, snapshot: ContextManagementSnapshot,
        offset: Int): ContextManagementArchive {
        checkLease(lease)
        return service.readQuery {
            validateSnapshot(lease, snapshot)
            val archive = requireNotNull(snapshot.effective.archiveId) { "当前快照没有有效档案" }
            require(service.archiveOwner(archive) == lease.owner.conversationId) { "档案不属于当前会话" }
            val page = service.archivePage(archive, offset, PAGE_SIZE, expectedOwner = lease.owner.conversationId)
            ContextManagementArchive(archive, offset, page.copy(messages = freezeContextMessages(page.messages)))
        }
    }

    override fun runCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
        selection: ContextManagementSelection?, parent: Message,
        windowTokens: Long, sendBudgetTokens: Long,
        currentProvider: app.daiyu.android.model.ProviderSnapshot?,
        systemPrompt: String,
        progress: (app.daiyu.android.timeline.CompressionActivity) -> Unit): app.daiyu.android.domain.runtime.RunContextRuntime {
        checkLease(lease)
        require(parent.conversationId == lease.owner.conversationId)
        val saved = requireNotNull(expected.savedConfiguration) { "压缩配置不可用，请重新保存设置" }
        require(settings() == saved) { "压缩设置已改变，请重新选择" }
        val useCurrent = if (selection == null) expected.configuration?.summaryModel == null else selection.binding == null
        val frozenCurrent = if (useCurrent) requireNotNull(currentProvider) { "当前运行模型不可用" } else null
        val candidates = if (useCurrent) emptyList() else if (selection == null) expected.candidates()
            else describeSelection(lease, selection)
        require(sendBudgetTokens > 0 && sendBudgetTokens <= windowTokens)
        val policy = policies.resolve(saved.copy(automatic = true, summaryModel = candidates.firstOrNull()?.descriptor?.binding,
            contextWindowTokens = windowTokens, reserveTokens = windowTokens - sendBudgetTokens))
        return ProductionRunContext(policy, parent, resolve = { usage ->
            checkLease(lease)
            require(settings() == saved) { "压缩设置已改变，请重新选择" }
            if (frozenCurrent != null) chatModel(frozenCurrent, windowTokens, usage)
            else freezeCandidates(lease, saved, candidates, usage)
        }, automatic = false, systemPrompt = systemPrompt, replayProtocol = currentProvider?.protocol,
            requestHeader = currentProvider?.let { HarnessRequestPolicy.header(it, systemPrompt) }.orEmpty(),
            archiveToolResult = service::archiveToolResult, videoInputs = service.videoInputs(parent.conversationId),
            progress = progress, activityState = CompressionActivityState(lease.compressionActivityId?.let { id ->
                app.daiyu.android.timeline.CompressionActivity(id, parent.conversationId.value, 0, null,
                    runId = parent.runId.value, waiting = true)
            }))
    }

    override fun compress(lease: ContextManagementLease,
        expected: ContextManagementSnapshot): ContextCompressionReceipt {
        checkLease(lease)
        service.readQuery { validateSnapshot(lease, expected) }
        require(expected.canCompress) { "需要明确窗口和可用摘要模型" }
        val saved = requireNotNull(expected.savedConfiguration)
        val selected = requireNotNull(expected.configuration)
        require(selected.copy(summaryModel = saved.summaryModel) == saved) { "本次压缩配置不匹配；请刷新后重新确认" }
        require(settings() == saved) { "压缩设置已改变；请刷新后重新确认" }
        // Explicit manual consent enables this SINGLE frozen preparation, not the saved auto switch.
        // Existing coordinator still freezes/validates the exact independent candidate and cancellation.
        val candidates = expected.candidates()
        val operations = mutableListOf<ManualSummaryUsageOperation>()
        fun nextUsage(): BoundSummaryUsagePort {
            checkLease(lease)
            val operation = service.manualSummaryUsage(lease)
            synchronized(operations) { operations += operation }
            return operation.port
        }
        var success = false
        var failure: Throwable? = null
        try {
            val policy = policies.resolve(selected.copy(automatic = true))
            val bound = freezeCandidates(lease, saved, candidates, nextUsage())
            val archiveTool = if (bound.fallback == null) service::archiveToolResult
                else summaryArchiveOnce(service::archiveToolResult)
            val summarizer = OrderedSummary(bound, { checkLease(lease) }, ::nextUsage, onFailedAttempt = {
                // All shard workers have drained. Close failed requests before admitting another model.
                operations.forEach { it.finish(false) }
                operations.clear()
            }) { model, next ->
                if (policy.tokenTail) HarnessContextSummarizer(model, lease.cancellation, nextModel = next,
                    archiveToolResult = archiveTool)
                else ModelContextSummarizer(model, lease.cancellation, nextModel = next)
            }
            checkLease(lease)
            require(settings() == saved) { "压缩设置已改变；请刷新后重新确认" }
            val archive = service.compressChecked(expected.conversationId, policy, summarizer, frozen = expected.originals,
                pendingMessages = emptyList(), cancelled = { lease.cancellation.isCancelled },
                // Explicit manual compression uses the same protected token tail as the runner.
                // Legacy preconfigured callers retain their original idle-archive semantics.
                onStarted = lease::compressionStarted, retainTail = expected.selectedProtocol != null,
                replayProtocol = replayProtocol(),
                activityId = lease.compressionActivityId)
            // No post-publication history check or second request. Usage close remains in finally;
            // A close failure affects accounting, not the completed paid request.
            success = true
            return ContextCompressionReceipt(archive, expected.historyRevision)
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            // No Runner follows manual compression; its own worker must close every admitted attempt.
            var closeError: Throwable? = failure
            operations.forEach { current ->
                try { current.finish(success) } catch (caught: Throwable) {
                    if (closeError == null) closeError = caught else closeError?.addSuppressed(caught)
                }
            }
            if (failure == null) closeError?.let { throw it }
        }
    }

    private fun validateSnapshot(lease: ContextManagementLease, expected: ContextManagementSnapshot) {
        // Already inside SQLite: revocation propagates through the same atomic cancellation token.
        lease.cancellation.check()
        val id = lease.owner.conversationId
        require(id == expected.conversationId && service.isUsageOwner(id.value)) { "会话已变化或已删除" }
        val (originals, effective) = service.managementHistory(id, revisionOnly = true, frozen = expected.originals)
        require(ContextRevision.digest(originals) == expected.historyRevision) { "完整历史已变化；请刷新" }
        require(effective.archiveId == expected.effective.archiveId) { "活动档案已变化；请刷新" }
    }

    private fun checkLease(lease: ContextManagementLease) {
        requireWorker()
        lease.cancellation.check()
        lease.checkCurrent()
    }

    companion object {
        const val PAGE_SIZE = 50

        private fun requireWorker() {
            check(Looper.myLooper() != Looper.getMainLooper()) { "上下文读取与摘要准备必须在父工作线程执行" }
        }

        /** Uses independent manual settings with the production policy and provider candidate resolver.
         * Parent must obtain its lazy shared service and construct this on its worker AFTER admission:
         * first ContextService/archive-store initialization may mkdir; never evaluate it on the UI.
         * All reads are local; only explicit compress may open summary I/O. */
        fun production(context: Context, service: ContextService,
            conversationModel: (() -> app.daiyu.android.storage.ConversationModelBinding)? = null,
        ): ContextManagementWorker {
            val app = context.applicationContext ?: context
            return ContextManagementWorker(service, settings = {
                requireWorker()
                val repository = ProviderRepository(app)
                val binding = conversationModel?.invoke() ?: repository.selectedConversationModel()
                val window = binding?.let { repository.conversationContextUsage(it).windowTokens }
                CompressionSettings(contextWindowTokens = window, tokenTail = true)
            }, policies = ProductionCompressionPolicyResolver,
                replayProtocol = {
                    val repository = ProviderRepository(app)
                    val binding = conversationModel?.invoke() ?: repository.selectedConversationModel()
                    binding?.let { repository.conversationEditing(it).second.settings.protocol }
                },
                profiles = object : ContextManagementSummaryProfiles {
                    override fun describeSelection(selection: ContextManagementSelection): SummaryProfileDescriptor {
                        requireWorker()
                        val binding = selection.binding
                        if (binding != null && CatalogSummaryBindings.decode(binding) == null)
                            return SummaryProfileStore(app).descriptor(binding)
                        val repository = ProviderRepository(app)
                        val current = if (binding == null) conversationModel?.invoke() ?: repository.selectedConversationModel() else null
                        return ManualSummaryTargets.describe(repository, selection, current)
                    }
                    override fun describe(binding: SummaryModelBinding): SummaryProfileDescriptor {
                        requireWorker()
                        return when {
                            ManualSummaryTargets.isManual(binding) -> ManualSummaryTargets.descriptor(ProviderRepository(app), binding)
                            CatalogSummaryBindings.decode(binding) != null -> catalogSummaryDescriptor(app, binding)
                            else -> SummaryProfileStore(app).descriptor(binding)
                        }
                    }
                    override fun freeze(expected: SummaryProfileDescriptor, usagePort: BoundSummaryUsagePort) =
                        freeze(expected, usagePort, protocol = null)

                    override fun freeze(expected: SummaryProfileDescriptor, usagePort: BoundSummaryUsagePort,
                        protocol: ProviderProtocol?): BoundSummaryModel? {
                        requireWorker()
                        val configuration = when {
                            ManualSummaryTargets.isManual(expected.binding) -> ManualSummaryTargets.configuration(ProviderRepository(app), expected)
                            CatalogSummaryBindings.decode(expected.binding) != null -> catalogSummaryConfiguration(app, expected).withSummaryProtocol(protocol)
                            else -> SummaryProfileStore(app).configuration(expected).withSummaryProtocol(protocol)
                        }
                        return ProviderSummaryModelResolver(lookup = { binding ->
                            require(binding == expected.binding)
                            configuration // Retain the exact descriptor revision; do not resolve again.
                        }, usagePort = usagePort).resolve(expected.binding)
                    }
                })
        }
    }
}
