package app.daiyu.android.title

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.UsageModelIdentity
import app.daiyu.android.storage.ModelSettings
import java.net.URI
import java.security.MessageDigest
import org.json.JSONArray

/** Directory references only. The v1 encrypted profile has a separate opaque binding;
 * its former picker key, when available, is for display/deduplication only. */
data class TitleModelEntry internal constructor(
    val key: String,
    val provider: String,
    val name: String,
    val endpoint: ProviderProtocol?,
    internal val binding: TitleModelBinding,
    internal val identity: String,
    internal val legacy: Boolean = false,
) {
    init {
        require(key.isNotBlank() && name.isNotBlank() && provider.isNotBlank())
        require(legacy || key == "${binding.providerId}/${binding.modelId}")
        require(endpoint == null || endpoint.isOpenAi())
        require(identity.matches(Regex("[0-9a-f]{64}")))
    }
}

private fun ProviderProtocol.isOpenAi() = this == ProviderProtocol.RESPONSES || this == ProviderProtocol.CHAT_COMPLETIONS

internal fun ModelSettings.titleEndpoint(): ProviderProtocol? {
    if (!protocol.isOpenAi() || oauth != null || requestOptions.codex) return null
    val host = URI(endpoint).host?.trimEnd('.') ?: return null
    if (host.equals("chatgpt.com", true) || host.endsWith(".chatgpt.com", true)) return null
    return protocol
}

internal fun titleDigest(raw: String): String = MessageDigest.getInstance("SHA-256")
    .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/** Never silently retarget a saved selection to a changed service or upstream model. */
internal fun ModelSettings.titleIdentity(catalog: String): String = titleDigest(JSONArray()
    .put(catalog).put(endpoint).put(responsesPath).put(model).put(protocol.wireName)
    .put(oauth != null).put(requestOptions.codex).toString())

/** A protocol override belongs to this title slot only, not to the connection or chat.
 * Handle providers saved with a complete OpenAI URL as well as base URLs. */
internal fun ModelSettings.forTitle(entry: TitleModelEntry): ModelSettings {
    require((entry.endpoint == null) == (titleEndpoint() == null))
    val target = entry.endpoint ?: protocol
    val address = endpoint.trimEnd('/')
    val switched = when {
        target == protocol -> endpoint
        target == ProviderProtocol.CHAT_COMPLETIONS && address.endsWith("/responses") ->
            address.removeSuffix("/responses") + "/chat/completions"
        target == ProviderProtocol.RESPONSES -> {
            // Mirror the exact Chat Completions prefix, including non-standard /vN bases.
            requestEndpoint().removeSuffix("/chat/completions") + "/responses"
        }
        else -> endpoint
    }
    return copy(
        protocol = target, endpoint = switched,
        responsesPath = if (target == protocol) responsesPath else "",
        batteryEnabled = false, deviceStatusEnabled = false,
        requestOptions = ProviderRequestOptions(codex = requestOptions.codex,
            anthropicVersion = requestOptions.anthropicVersion, promptCacheRetention = requestOptions.promptCacheRetention),
        usageIdentity = UsageModelIdentity(entry.binding.providerId, if (entry.legacy) "标题模型" else entry.provider),
    ).also { it.validate() }
}
