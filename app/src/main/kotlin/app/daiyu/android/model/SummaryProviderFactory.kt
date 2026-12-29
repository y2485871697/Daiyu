package app.daiyu.android.model

import app.daiyu.android.domain.ModelPort
import app.daiyu.android.domain.providerBaseUri
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** 摘要使用独立请求策略，保持供应商设置不变。
 * 自定义请求只接受已知字段，防止覆盖模型、输出与推理预算、指令或工具配置。
 */
internal object SummaryProviderFactory {
    /** Use the same address policy for the consent descriptor and the frozen summary request.
     * Do not resolve arbitrary host names in order to grant the cleartext exception. */
    fun validateEndpoint(endpoint: String) {
        val url = providerBaseUri(endpoint)
        require(url.scheme.equals("https", true) || url.host == "127.0.0.1" ||
            url.host == "[::1]" || url.host == "::1" || url.host.equals("localhost", true)) {
            "远程压缩模型必须使用 HTTPS；HTTP 仅限本机回环地址（如 127.0.0.1）"
        }
    }

    /** 配置保存、加载、冻结和创建传输时共用的纯校验。 */
    fun validate(snapshot: ProviderSnapshot) {
        validatedCustomBody(snapshot)
    }

    private fun validatedCustomBody(snapshot: ProviderSnapshot): JSONObject {
        val settings = snapshot.asModelSettings()
        settings.validate()
        validateEndpoint(settings.requestEndpoint())
        require(snapshot.protocol in setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS)) {
            "摘要模型尚不支持 ${snapshot.protocol.wireName}；仅支持 Responses/Messages/Chat Completions"
        }
        val options = snapshot.requestOptions
        options.validate(snapshot.protocol)
        val body = if (options.customBody.isEmpty()) JSONObject()
            else MessagesRequest.jsonObject(options.customBody)
        require(body.keys().asSequence().all { it in setOf("temperature", "top_p", "service_tier") }) {
            "摘要自定义请求体不能覆盖模型、预算、指令或工具；未知字段不受支持"
        }
        for (field in listOf("temperature", "top_p")) if (body.has(field)) {
            val value = (body.opt(field) as? Number)?.toDouble()
            val ceiling = if (field == "temperature" && snapshot.protocol == ProviderProtocol.RESPONSES) 2.0 else 1.0
            require(value != null && value.isFinite() && value >= 0.0 && value <= ceiling) {
                "摘要采样选项必须为有效数值"
            }
        }
        return body
    }

    fun reasoningLevels(snapshot: ProviderSnapshot, maxOutputTokens: Int): List<SummaryReasoningLevel> {
        val bodies = mutableSetOf<String>()
        return SummaryReasoningLevel.entries.filter { level ->
            val body = validatedCustomBody(snapshot)
            if (snapshot.oauth == null) body.put(if (snapshot.protocol == ProviderProtocol.RESPONSES)
                "max_output_tokens" else "max_tokens", maxOutputTokens)
            try {
                val provider = ProviderSnapshot.capture(snapshot.asModelSettings().copy(
                    requestOptions = snapshot.requestOptions.copy(customBody = body.toString())))
                val frozen = ReasoningRequestPolicy.freeze(provider,
                    app.daiyu.android.delegation.ReasoningEffort.valueOf(level.name), summary = true)
                bodies.add(frozen.requestOptions.customBody)
            } catch (invalid: IllegalArgumentException) {
                if (level == SummaryReasoningLevel.OFF) throw invalid
                false
            }
        }
    }

    fun create(snapshot: ProviderSnapshot, maxOutputTokens: Int, instructions: String,
        oauthHeaders: (app.daiyu.android.model.oauth.CodexAuth) -> Map<String, String> = app.daiyu.android.model.oauth.CodexOAuthRuntime::headers,
        reasoning: SummaryReasoningLevel = SummaryReasoningLevel.OFF,
        connect: ((URL) -> HttpsURLConnection)?,
        beforeConnect: () -> Unit = {},
        replay: Boolean = false,
    ): ModelPort {
        require(maxOutputTokens > 0 && (replay || instructions.isNotBlank()))
        val body = validatedCustomBody(snapshot)
        val options = snapshot.requestOptions
        // Codex rejects the wire cap; its summary adapter enforces local output and deadline limits.
        if (snapshot.oauth == null) body.put(if (snapshot.protocol == ProviderProtocol.RESPONSES) "max_output_tokens" else "max_tokens",
            maxOutputTokens)
        val base = snapshot.asModelSettings().copy(batteryEnabled = false, deviceStatusEnabled = false,
            requestOptions = options.copy(customBody = body.toString(), openAiWebSearchEnabled = false))
        val settings = ReasoningRequestPolicy.freeze(ProviderSnapshot.capture(base),
            app.daiyu.android.delegation.ReasoningEffort.valueOf(reasoning.name), summary = true).asModelSettings()
        settings.validate()
        return when (snapshot.protocol) {
            ProviderProtocol.RESPONSES -> ResponsesModel(settings, connect, null, instructions, oauthHeaders = oauthHeaders, summaryRequest = true, beforeConnect = beforeConnect)
            ProviderProtocol.MESSAGES -> MessagesModel(settings, maxOutputTokens, connect, null, instructions, summaryRequest = true, beforeConnect = beforeConnect)
            ProviderProtocol.CHAT_COMPLETIONS -> NativeCompletionModel(settings, connect, instructions, null, summaryRequest = true, beforeConnect = beforeConnect)
            ProviderProtocol.GEMINI -> throw IllegalArgumentException("摘要模型尚不支持 ${snapshot.protocol.wireName}")
            ProviderProtocol.UNKNOWN -> throw UnsupportedProviderException(snapshot.protocol.wireName)
        }
    }
}
