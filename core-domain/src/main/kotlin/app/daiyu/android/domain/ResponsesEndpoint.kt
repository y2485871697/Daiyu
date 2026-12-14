// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from RikkaHub ProviderSetting.OpenAI and ResponseAPI endpoint construction.
// See THIRD_PARTY/rikkahub/NOTICE.md for the fixed source revision and changes.
package app.daiyu.android.domain

import java.net.URI

/** Keep the provider scheme exactly as configured, including HTTP on custom ports. */
fun providerBaseUri(address: String): URI {
    val uri = try { URI(address) } catch (_: java.net.URISyntaxException) {
        throw IllegalArgumentException("请输入有效的服务地址")
    }
    val http = uri.scheme.equals("http", true)
    require(uri.scheme.equals("https", true) || http) {
        "请输入有效的 HTTP 或 HTTPS 服务地址"
    }
    require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null &&
        uri.rawQuery == null && (uri.port == -1 || uri.port in 1..65535)) { "请输入无查询参数的服务地址" }
    if (http) require(!uri.rawAuthority.endsWith(':') && uri.path.orEmpty().split('/').none { it == "." || it == ".." }) {
        "HTTP 地址的端口或路径无效"
    }
    return uri
}

fun responsesEndpoint(address: String, responsesPath: String = ""): String {
    fun parse(value:String):URI = try {URI(value)} catch (_:java.net.URISyntaxException) {
        throw IllegalArgumentException("请输入有效的服务地址和 Responses 路径")
    }
    val uri = providerBaseUri(address)
    val path = uri.path.orEmpty().trimEnd('/')
    require(!path.endsWith("/chat/completions")) { "当前使用 Responses 协议，不能填写 Chat Completions 地址" }
    require(responsesPath.isEmpty() || (responsesPath.startsWith('/') && !responsesPath.startsWith("//") &&
        parse(responsesPath).let { it.scheme == null && it.rawAuthority == null && it.query == null && it.fragment == null })) {
        "Responses 路径须以单个 / 开始，且不含查询参数"
    }
    val baseUrl = address.trimEnd('/')
    val endpoint = when {
        responsesPath.isNotEmpty() -> "$baseUrl$responsesPath"
        ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.OPENAI_BASE_PATH) -> "$baseUrl/responses"
        else -> when (path) {
            "" -> "$baseUrl/v1/responses"
            "/v1" -> "$baseUrl/responses"
            else -> address
        }
    }
    require(!parse(endpoint).path.trimEnd('/').endsWith("/chat/completions")) {
        "当前使用 Responses 协议，不能填写 Chat Completions 地址"
    }
    return endpoint
}
