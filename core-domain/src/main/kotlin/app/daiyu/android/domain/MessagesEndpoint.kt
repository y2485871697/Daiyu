package app.daiyu.android.domain

import java.net.URI

fun messagesEndpoint(address: String, approvedHttpBase: String? = null): String {
    responsesEndpoint(address, approvedHttpBase = approvedHttpBase)
    val uri = URI(address)
    val path = uri.path.orEmpty().trimEnd('/')
    require(!path.endsWith("/responses")) { "Messages 协议不能使用 Responses 地址" }
    val base = address.trimEnd('/')
    if (ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.MESSAGES_BASE_PATH)) return "$base/v1/messages"
    if (ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.MESSAGES_PREFIX)) return "$base/messages"
    return when (path) {
        "" -> "$base/v1/messages"
        "/v1" -> "$base/messages"
        else -> base
    }
}
