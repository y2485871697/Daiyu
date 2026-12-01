package app.daiyu.android.model

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Select a wire adapter, not a promise about a model's remote entitlement. Opt-in stays per model. */
internal object NativeSearchPolicy {
    enum class Family { OPENAI, XAI, GOOGLE, ANTHROPIC, QWEN, GLM, ARK, DEEPSEEK, PERPLEXITY, MINIMAX, HUNYUAN, TOKENHUB, BAIDU, MISTRAL, MOONSHOT, STEPFUN, COMPATIBLE }

    fun family(endpoint: String?): Family {
        val host = endpoint?.let { URI(it).host }?.lowercase(Locale.ROOT) ?: return Family.COMPATIBLE
        return when {
            host == "api.openai.com" -> Family.OPENAI
            host == "api.x.ai" -> Family.XAI
            host == "generativelanguage.googleapis.com" -> Family.GOOGLE
            host == "api.anthropic.com" -> Family.ANTHROPIC
            host in setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com", "cn-hongkong.dashscope.aliyuncs.com") ||
                host.matches(Regex("[a-z0-9-]+\\.(cn-beijing|ap-southeast-1|us-east-1|cn-hongkong|eu-central-1|ap-northeast-1)\\.maas\\.aliyuncs\\.com")) -> Family.QWEN
            host in setOf("open.bigmodel.cn", "api.z.ai") -> Family.GLM
            host == "ark.cn-beijing.volces.com" -> Family.ARK
            host == "api.deepseek.com" -> Family.DEEPSEEK
            host == "api.perplexity.ai" -> Family.PERPLEXITY
            host in setOf("api.minimax.io", "api.minimax.cn", "api.minimaxi.com") -> Family.MINIMAX
            host == "api.hunyuan.cloud.tencent.com" -> Family.HUNYUAN
            host in setOf("tokenhub.tencentmaas.com", "tokenhub-intl.tencentmaas.com") -> Family.TOKENHUB
            host == "qianfan.baidubce.com" -> Family.BAIDU
            host == "api.mistral.ai" -> Family.MISTRAL
            host in setOf("api.moonshot.cn", "api.moonshot.ai") -> Family.MOONSHOT
            host == "api.stepfun.com" -> Family.STEPFUN
            else -> Family.COMPATIBLE
        }
    }

    fun apply(body: JSONObject, protocol: ProviderProtocol, model: String, endpoint: String?,
              enabled: Boolean, localTools: List<app.daiyu.android.domain.ToolDefinition>): JSONObject {
        if (!enabled) return body
        require(ModelNativeSearchSupport.supports(protocol, model, endpoint)) {
            "当前协议不支持原生搜索，请使用搜索工具或切换 Responses 格式"
        }
        fun append(tool: JSONObject) {
            val tools = body.optJSONArray("tools") ?: JSONArray().also { body.put("tools", it) }
            tools.put(tool)
        }
        when (protocol) {
            ProviderProtocol.RESPONSES -> append(JSONObject().put("type", "web_search"))
            ProviderProtocol.GEMINI -> append(JSONObject().put("googleSearch", JSONObject()))
            ProviderProtocol.MESSAGES -> {
                require(localTools.none { it.name == "web_search" }) { "自定义工具名称与原生搜索冲突：web_search" }
                append(JSONObject().put("type", "web_search_20250305").put("name", "web_search"))
            }
            else -> throw IllegalArgumentException("当前协议未接入原生搜索")
        }
        return body
    }
}
