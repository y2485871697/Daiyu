package app.daiyu.android.model.catalog

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ReasoningRequestPolicy
import app.daiyu.android.storage.ModelSettings

private val stEndpoint = Regex("""(?i:https://(?:api|v1)\.123336\.xyz)(?:/v1)?/?""")

internal fun isStModelEndpoint(endpoint: String?): Boolean = endpoint != null && stEndpoint.matches(endpoint)

// The catalog has no upstream mapping. Match only explicit API model families, never group or display names.
private val claudeId = Regex("""(?:anthropic/)?claude(?:[-._][^/\s]+)?""", RegexOption.IGNORE_CASE)
private val geminiId = Regex("""(?:models/)?gemini(?:[-._][^/\s]+)?""", RegexOption.IGNORE_CASE)

/** Run-only projection. The saved connection remains the default for every other model. */
internal fun ModelSettings.withStModelProtocol(upstreamProtocol: ProviderProtocol?): ModelSettings {
    if (!isStModelEndpoint(endpoint) || protocol == ProviderProtocol.UNKNOWN) return this
    val effective = upstreamProtocol ?: run {
        val id = ReasoningRequestPolicy.requestModel(model, requestOptions)
        when {
            claudeId.matches(id) -> ProviderProtocol.MESSAGES
            geminiId.matches(id) -> ProviderProtocol.GEMINI
            else -> protocol
        }
    }
    return if (effective == protocol) this else copy(protocol = effective)
}
