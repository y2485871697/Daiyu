package app.daiyu.android.context

import android.content.Context
import android.os.Looper

/** Wiring only: constructing this on the UI thread never opens preferences, keystore or network.
 * The parent calls freeze/prepare on its reserved preparation worker, then retains its existing
 * revision/owner/send transaction checks. */
internal object ProductionContextPreparation {
    fun create(context: Context, service: ContextService): ContextPreparationCoordinator {
        val app = context.applicationContext ?: context
        val readSettings = {
            requireWorker()
            ProductionCompressionSettingsStore(app).snapshot().coordinatorSettings()
        }
        return ContextPreparationCoordinator(
            service = service,
            settingsSnapshot = readSettings,
            liveSettingsSnapshot = readSettings,
            policies = ProductionCompressionPolicyResolver,
            chatModel = { snapshot, window, usage, protocol ->
                requireWorker()
                check(usage != null) { "production_summary_requires_runtime_preparation" }
                val configuration = CatalogSummaryExecutionPolicy.chatConfiguration(snapshot, window, protocol)
                requireNotNull(ProviderSummaryModelResolver { configuration }.resolve(configuration.binding, usage))
            },
            models = object : SummaryModelResolver {
                private val provider = ProviderSummaryModelResolver { binding ->
                    requireWorker()
                    if (CatalogSummaryBindings.decode(binding) == null) SummaryProfileStore(app).configuration(binding)
                    else catalogSummaryConfiguration(app, binding)
                }
                override fun resolve(binding: SummaryModelBinding): BoundSummaryModel? = resolve(binding, null)
                override fun resolve(binding: SummaryModelBinding, usage: BoundSummaryUsagePort?,
                    protocol: app.daiyu.android.model.ProviderProtocol?): BoundSummaryModel? {
                    val bound = provider.resolve(binding, usage, protocol) ?: return null
                    check(usage != null) { "production_summary_requires_runtime_preparation" }
                    return bound
                }
            },
        )
    }

    fun childRuntime(context: Context, parent: app.daiyu.android.domain.Message,
        snapshot: app.daiyu.android.model.ProviderSnapshot, agentLabel: String,
        systemPrompt: String = "",
        progress: (app.daiyu.android.timeline.CompressionActivity) -> Unit): ProductionRunContext? {
        requireWorker()
        val app = context.applicationContext ?: context
        val settings = ProductionCompressionSettingsStore(app).snapshot().childSettings(snapshot)
        val policy = ProductionCompressionPolicyResolver.resolve(settings).copy(
            routedOutputTokens = HarnessRequestPolicy.outputReservation(snapshot))
        if (policy.contextTokens == null) return null
        fun resolve(current: CompressionSettings, usage: BoundSummaryUsagePort): BoundSummaryModel {
            fun candidate(binding: SummaryModelBinding?, protocol: app.daiyu.android.model.ProviderProtocol?,
                port: BoundSummaryUsagePort): BoundSummaryModel {
                val configuration = CatalogSummaryExecutionPolicy.childConfiguration(snapshot,
                    checkNotNull(policy.contextTokens), binding, protocol) { selected ->
                    if (CatalogSummaryBindings.decode(selected) == null) SummaryProfileStore(app).configuration(selected)
                    else catalogSummaryConfiguration(app, selected)
                }
                return requireNotNull(ProviderSummaryModelResolver { configuration }.resolve(configuration.binding, port))
            }
            if (current.summaryModel == null) return candidate(null, null, usage)
            if (current.priorities.isEmpty()) return candidate(current.summaryModel, current.summaryProtocol, usage)
            return resolveSummaryQueue(current.priorities, usage, ::requireWorker) { item, port ->
                candidate(item.binding, item.endpoint, checkNotNull(port)).startingAt(item.reasoning)
            }
        }
        val archiveService by lazy { ContextService(app) }
        return ProductionRunContext(policy, parent, { usage ->
            resolve(settings, usage)
        }, automatic = true, agentLabel = agentLabel, taskId = parent.runId.value,
            systemPrompt = systemPrompt, requestHeader = HarnessRequestPolicy.header(snapshot, systemPrompt),
            replayProtocol = snapshot.protocol,
            archiveToolResult = { message, cancellation -> archiveService.archiveToolResult(message, cancellation) },
            runtimeSnapshot = {
                requireWorker()
                val current = ProductionCompressionSettingsStore(app).snapshot().childSettings(snapshot)
                RuntimeCompressionConfiguration(automatic = true) { usage -> resolve(current, usage) }
            }, progress = progress)
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "压缩配置和摘要密钥必须在准备工作线程读取" }
    }
}
