package app.daiyu.android.model

import app.daiyu.android.domain.ToolDefinition

/** Mirrors RikkaHub's provider/protocol switch, not a remote model-capability claim. */
internal object ModelNativeSearchSupport {
    @Suppress("UNUSED_PARAMETER")
    fun supports(protocol: ProviderProtocol, model: String, endpoint: String?): Boolean =
        protocol in setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.GEMINI)

    @Suppress("UNUSED_PARAMETER")
    fun canMixTools(protocol: ProviderProtocol, model: String, endpoint: String?, tools: List<ToolDefinition>): Boolean =
        protocol != ProviderProtocol.MESSAGES || tools.none { it.name == "web_search" }
}
