package app.daiyu.android.model.catalog

import app.daiyu.android.domain.ArkAgentPlanEndpoint
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ModelSettingsStore
import java.io.IOException
import java.net.URI
import java.util.concurrent.CancellationException

/** Blocking worker-side facade. Saved and draft credentials never share a request. */
class ModelCatalogService(
    private val loadSaved: () -> ModelSettings,
    private val fetcher: RemoteModelFetcher = RemoteModelFetcher(),
    private val speechTransport: app.daiyu.android.voice.providers.VoiceHttpTransport? = null,
    private val loadSavedForRun: () -> ModelSettings = loadSaved,
) {
    constructor(store: ModelSettingsStore, fetcher: RemoteModelFetcher = RemoteModelFetcher()) :
        this(store::load, fetcher, loadSavedForRun = { store.loadForRun() })

    /** 在工作线程为本次审批实时请求能力信息。
     * 每次编辑、改回原值或重置凭据都推进配置修订号，snapshot 与后续运行保留的对象须一致。
     */
    fun fetchSavedVideoEvidence(
        snapshot: ProviderSnapshot,
        configurationRevision: Long,
        currentConfigurationRevision: () -> Long,
        isCancelled: () -> Boolean = { false },
    ): OpenRouterVideoEvidence {
        fun checkSaved() {
            if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
            require(configurationRevision >= 0 && currentConfigurationRevision() == configurationRevision) {
                "Saved video configuration changed"
            }
            require(sameVideoRunConfiguration(loadSavedForRun(), snapshot)) { "Video snapshot is not the saved configuration" }
            require(currentConfigurationRevision() == configurationRevision) { "Saved video configuration changed" }
        }
        checkSaved()
        val evidence = OpenRouterVideoEvidence.fetchFresh(snapshot, configurationRevision, isCancelled,
            loadSavedForRun, currentConfigurationRevision)
        checkSaved()
        return evidence
    }

    fun fetchSaved(isCancelled: () -> Boolean = { false }): List<RemoteModel> {
        if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
        val settings = try { loadSaved() }
        catch (cancelled: InterruptedException) { throw cancelled }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
            throw RemoteModelException(RemoteModelFailure.AUTHENTICATION)
        }
        return fetchDraft(settings, isCancelled)
    }

    internal fun testDraft(settings: ModelSettings, isCancelled: () -> Boolean): ModelConnectionResult = try {
        if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(settings.endpoint))
            app.daiyu.android.voice.providers.DoubaoSpeechConnection(speechTransport
                ?: app.daiyu.android.voice.network.OkHttpVoiceTransport()).test(settings, isCancelled)
        else {
            val planEndpoint = arkPlanConnectionEndpoint(settings)
            if (planEndpoint == null) ModelConnectionResult.Connected(fetchDraft(settings, isCancelled).size)
            else {
                val probe = fetcher.testArkPlan(catalogRequest(settings), planEndpoint, isCancelled)
                if (probe != ModelConnectionResult.ArkPlanAuthenticated) probe
                else try {
                    // Count the same protocol-specific public catalog as remote import, not account entitlements.
                    val models = fetcher.fetchArkPlanCatalog(settings.protocol, isCancelled, timeoutMillis = 4_000)
                    ModelConnectionResult.Connected(models.size)
                } catch (failure: IOException) {
                    if (failure is RemoteModelException && failure.failure == RemoteModelFailure.CANCELLED) throw failure
                    if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
                    probe // Catalog availability is independent of successful authentication.
                }
            }
        }
    } catch (_: InterruptedException) {
        ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED)
    } catch (_: CancellationException) {
        ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED)
    } catch (failure: RemoteModelException) {
        if (isCancelled() || Thread.currentThread().isInterrupted) ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED)
        else ModelConnectionResult.Failed(failure.failure, failure.statusCode)
    } catch (_: Exception) {
        ModelConnectionResult.Failed(if (isCancelled() || Thread.currentThread().isInterrupted)
            RemoteModelFailure.CANCELLED else RemoteModelFailure.REQUEST)
    }

    fun fetchDraft(settings: ModelSettings, isCancelled: () -> Boolean = { false }): List<RemoteModel> {
        if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
        if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(settings.endpoint)) {
            settings.validateConnection()
            return app.daiyu.android.voice.providers.DoubaoSpeech.catalogModels.map { (id, label) -> RemoteModel(id, label) }
        }
        val models = if (arkPlanConnectionEndpoint(settings) != null) fetcher.fetchArkPlanCatalog(settings.protocol, isCancelled)
            else fetcher.fetch(catalogRequest(settings), isCancelled)
        if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
        return models
    }
}

private fun arkPlanConnectionEndpoint(settings: ModelSettings): String? {
    val messages = ArkAgentPlanEndpoint.MESSAGES_PREFIX
    val openAi = ArkAgentPlanEndpoint.OPENAI_BASE_PATH
    val uri = try { URI(settings.endpoint) } catch (_: java.net.URISyntaxException) { return null }
    if (!ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.MESSAGES_BASE_PATH,
            messages, "$messages/messages", openAi, "$openAi/responses", "$openAi/chat/completions")) return null
    val endpoint = try {
        when (settings.protocol) {
            ProviderProtocol.MESSAGES -> app.daiyu.android.domain.messagesEndpoint(settings.endpoint) to "$messages/messages"
            ProviderProtocol.RESPONSES -> app.daiyu.android.domain.responsesEndpoint(settings.endpoint, settings.responsesPath) to "$openAi/responses"
            ProviderProtocol.CHAT_COMPLETIONS -> app.daiyu.android.model.NativeCompletionRequest.endpoint(settings) to "$openAi/chat/completions"
            else -> throw IllegalArgumentException()
        }
    } catch (_: IllegalArgumentException) { throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT) }
    if (!ArkAgentPlanEndpoint.matches(URI(endpoint.first), endpoint.second)) {
        throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
    }
    return endpoint.first.trimEnd('/')
}

internal fun catalogRequest(settings: ModelSettings): RemoteModelRequest {
    val protocol = when (settings.protocol) {
        ProviderProtocol.RESPONSES -> RemoteModelProtocol.OPENAI
        ProviderProtocol.MESSAGES -> RemoteModelProtocol.ANTHROPIC
        ProviderProtocol.CHAT_COMPLETIONS -> RemoteModelProtocol.OPENAI
        ProviderProtocol.GEMINI -> RemoteModelProtocol.GEMINI
        ProviderProtocol.UNKNOWN -> throw RemoteModelException(RemoteModelFailure.REQUEST)
    }
    if (settings.apiKey.length > 8192 ||
        settings.apiKey.any { it == '\r' || it == '\n' }) {
        throw RemoteModelException(RemoteModelFailure.AUTHENTICATION)
    }
    val base = try {
        val uri = URI(settings.endpoint)
        // Validate the configured authority before deriving exactly one same-origin resource.
        remoteModelsEndpoint(settings.endpoint, protocol, approvedHttpBase = settings.approvedHttpBase)
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val basePath = when (settings.protocol) {
            ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES -> {
                val suffix = if (settings.protocol == ProviderProtocol.RESPONSES) "/v1/responses" else "/v1/messages"
                val inferenceSuffix = if (settings.protocol == ProviderProtocol.RESPONSES) "/responses" else "/messages"
                val looksLikeInference = path.endsWith("/responses") || path.endsWith("/messages")
                when {
                    settings.protocol == ProviderProtocol.MESSAGES &&
                        ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.MESSAGES_BASE_PATH) ->
                        ArkAgentPlanEndpoint.MESSAGES_PREFIX
                    settings.protocol == ProviderProtocol.RESPONSES &&
                        ArkAgentPlanEndpoint.matches(uri, "${ArkAgentPlanEndpoint.OPENAI_BASE_PATH}/responses") ->
                        ArkAgentPlanEndpoint.OPENAI_BASE_PATH
                    else -> {
                        require(!looksLikeInference || path.endsWith(suffix))
                        if (path.endsWith(suffix)) path.removeSuffix(inferenceSuffix) else path
                    }
                }
            }
            ProviderProtocol.CHAT_COMPLETIONS -> {
                require(!path.endsWith("/responses") && !path.endsWith("/messages"))
                path.removeSuffix("/chat/completions")
            }
            ProviderProtocol.GEMINI -> {
                require(!path.endsWith("/responses") && !path.endsWith("/messages") && !path.endsWith("/chat/completions"))
                if (path.contains("/models/")) {
                    require(path.endsWith(":streamGenerateContent"))
                    path.substringBeforeLast("/models/")
                } else path
            }
            ProviderProtocol.UNKNOWN -> throw IllegalArgumentException("Unknown protocol")
        }
        "${uri.scheme}://${uri.rawAuthority}$basePath"
    } catch (_: Exception) { throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT) }
    // The inference-only model, body policy and responsesPath do not select a catalogue URL.
    return RemoteModelRequest(base, settings.apiKey, protocol, anthropicVersion = settings.requestOptions.anthropicVersion, customHeaders = settings.customHeaders, oauth = settings.oauth,
        // The original Base URL was approved and checked above, before stripping inference suffixes.
        approvedHttpBase = base.takeIf { it.startsWith("http://", true) && settings.approvedHttpBase == settings.endpoint })
}
