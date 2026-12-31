package app.daiyu.android.model

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelSession
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolDefinition
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.usage.UsageRecorder
import app.daiyu.android.storage.ModelSettings

/** Prepare under the selected catalog ticket. Only next() starts the provider request. */
internal fun openFingerprintSession(settings: ModelSettings, effort: ReasoningEffort, prompt: String): ModelSession {
    // Keep the resolved connection and protocol, never the chat body, search or session gateway.
    val isolated = settings.copy(
        batteryEnabled = false,
        deviceStatusEnabled = false,
        contextWindowOverride = null,
        generationOutput = CatalogOutput.OTHER,
        requestOptions = ProviderRequestOptions(
            speedMode = settings.requestOptions.speedMode,
            codex = settings.requestOptions.codex,
            anthropicVersion = settings.requestOptions.anthropicVersion,
            promptCacheRetention = DaiyuPromptCacheRetention.NONE,
        ),
    )
    val snapshot = ReasoningRequestPolicy.freeze(ProviderSnapshot.capture(isolated), effort)
    val port = when (snapshot.protocol) {
        // The regular Responses session can POST again inside next() on max_output_tokens.
        // Use its single-request terminal policy without supplying any summary instructions.
        ProviderProtocol.RESPONSES -> ResponsesModel(snapshot.asModelSettings(), connect = null,
            imageInputSupported = null, summaryRequest = true)
        ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI -> ModelFactory.create(snapshot)
        ProviderProtocol.UNKNOWN -> throw ModelRequestException(ModelFailure.CONFIGURATION)
    }
    val input = Message(MessageId("fingerprint"), ConversationId("fingerprint"), RunId("fingerprint"),
        Message.USER_ROLE, listOf(MessageBlock.Text("input", prompt)), RunStatus.COMPLETED)
    return UsageRecorder.wrap(port, snapshot, inferConversation = false)
        .open(listOf(input), emptyList<ToolDefinition>())
}
