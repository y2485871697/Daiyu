package app.daiyu.android.model.reconnect

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestDiagnostic

internal fun reconnectErrorDetails(reason: ModelFailure, diagnostic: ModelRequestDiagnostic? = null): String =
    app.daiyu.android.domain.modelFailureDetails(reason, diagnostic?.copy(transport = null))

private val storedTransportDiagnostic = Regex(
    "\n\n(?:诊断：(POST|RESUME) · [A-Z_]+ · [A-Z_]+\n请求 |" +
        "传输诊断：(发送请求|恢复原请求) · (准备请求|发送中|等待响应头|读取流式回复|解析回复)\n网络原因：)")

internal fun reconnectErrorDetailsForDisplay(details: String): String {
    var displayed = details
    while (true) {
        val match = storedTransportDiagnostic.find(displayed) ?: return compactLegacyModelError(displayed)
        val end = displayed.indexOf("\n\n", match.range.last + 1).takeIf { it >= 0 } ?: displayed.length
        displayed = displayed.removeRange(match.range.first, end)
    }
}

private fun compactLegacyModelError(details: String): String {
    val lines = details.lines()
    val local = lines.firstOrNull { it.startsWith("本地错误码：") }?.substringAfter("：")
    val reason = ModelFailure.entries.firstOrNull { it.name == local } ?: return details
    val paragraphs = details.split("\n\n")
    val body = paragraphs.lastOrNull { it.contains("\n错误分类：") } ?: return details
    val field = body.lineSequence().first().substringAfter("，涉及字段：", "").takeIf { it.isNotBlank() }
    val explanation = lines.firstOrNull { it.startsWith("中文解释：") }?.substringAfter("：")
        ?: body.substringBefore("\n错误分类：").substringBefore("，涉及字段：")
    val header = paragraphs.getOrNull(paragraphs.indexOf(body) - 1)?.takeUnless { it.contains('\n') }
        ?: reason.name
    return buildString {
        append(header).append("\n\n").append(explanation)
        field?.let { append("（").append(it).append("）") }
        lines.firstOrNull { it.startsWith("服务商原文：") }?.takeUnless {
            it.substringAfter("：") == explanation
        }?.let { append("\n\n").append(it) }
        lines.firstOrNull { it.startsWith("服务商类型码：") }?.substringAfter("：")
            ?.takeUnless { it == header.substringBefore(" · ") }
            ?.let { append("\n服务商类型：").append(it) }
        lines.firstOrNull { it.startsWith("请求 ID：") }?.let { append("\n").append(it) }
    }
}
