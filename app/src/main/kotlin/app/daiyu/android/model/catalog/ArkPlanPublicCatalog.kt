package app.daiyu.android.model.catalog

import app.daiyu.android.domain.ArkAgentPlanEndpoint
import app.daiyu.android.model.ProviderProtocol
import java.net.URI
import org.json.JSONException
import org.json.JSONObject

/** Ark publishes protocol-specific client configurations in its public Markdown documentation. */
internal object ArkPlanPublicCatalog {
    const val SOURCE = "https://ark.volcengine.com/region:cn-beijing/docs/agent-plan-personal-zcode.md"
    private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val fences = Regex("^```(?:json|jsonc)[ \\t]*\\r?\\n(.*?)^```[ \\t]*\\r?$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

    fun parse(markdown: String, protocol: ProviderProtocol): List<RemoteModel> {
        val (kind, base) = when (protocol) {
            ProviderProtocol.MESSAGES -> "anthropic" to ArkAgentPlanEndpoint.MESSAGES_BASE_PATH
            ProviderProtocol.CHAT_COMPLETIONS -> "openai-compatible" to ArkAgentPlanEndpoint.OPENAI_BASE_PATH
            ProviderProtocol.RESPONSES -> "openai" to ArkAgentPlanEndpoint.OPENAI_BASE_PATH
            else -> throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
        }
        val examples = fences.findAll(markdown).mapNotNull { fence ->
            // The docs put standalone `...` placeholders around the example provider.
            val json = fence.groupValues[1].lineSequence().filterNot { it.trim() == "..." }.joinToString("\n")
            val provider = try { JSONObject(json).optJSONObject("provider")?.optJSONObject("volcengine-agent-plan") }
            catch (_: JSONException) { null }
            if (provider == null || provider.opt("kind") != kind) return@mapNotNull null
            val address = provider.optJSONObject("options")?.opt("baseURL") as? String ?: return@mapNotNull null
            val uri = try { URI(address) } catch (_: java.net.URISyntaxException) { return@mapNotNull null }
            if (ArkAgentPlanEndpoint.matches(uri, base)) provider.optJSONObject("models") else null
        }.take(2).toList()
        val models = examples.singleOrNull() ?: throw RemoteModelException(RemoteModelFailure.PROTOCOL)
        if (models.length() !in 1..256) throw RemoteModelException(RemoteModelFailure.PROTOCOL)
        return models.keys().asSequence().map { id ->
            if (!modelId.matches(id) || models.optJSONObject(id) == null) throw RemoteModelException(RemoteModelFailure.PROTOCOL)
            RemoteModel(id, id)
        }.toList()
    }
}
