package app.daiyu.android.ui.screens.chat.conversation

import java.net.URI

/** Presentation only: use the already-scrubbed documents, never the stored raw receipt. */
internal sealed interface BrowserToolReceipt {
    data class Navigation(val title: String?, val site: String, val details: ToolDisclosureUi) : BrowserToolReceipt
    data class Body(val document: ToolDisclosureUi, val moreAvailable: Boolean) : BrowserToolReceipt
}

private const val PAGE_REQUEST = "页面 · 已去除认证和查询参数"
private const val PAGE_RESULT = "返回页面 · 已去除认证和查询参数"
private val browserTextTitles = setOf("网页正文", "页面文本", "页面内容", "已记录返回")
private val bodyTrailer = Regex("\\n\\[body offset=([0-9]{1,10}) returned=([0-9]{1,10}) total=([0-9]{1,10}) next_offset=(none|[0-9]{1,10}); UTF-16 chars\\]\\z")

internal fun browserToolReceipt(layout: ToolBodyLayout, rich: ToolRichDetailsUi): ToolBodyLayout {
    val action = rich.fields.firstOrNull { it.label == "动作" }?.value
    return when (action) {
        "navigate" -> browserNavigation(layout, rich)
        "get_readable", "get_text" -> {
            val doc = layout.documents.firstOrNull { it.title in browserTextTitles } ?: return layout
            val trailer = bodyTrailer.find(doc.text)
            val next = trailer?.let(::validatedBodyContinuation)
            val text = if (trailer != null && next != null) doc.text.substring(0, trailer.range.first) else doc.text
            val body = BrowserToolReceipt.Body(ToolDisclosureUi("网页正文", text), next == true)
            layout.copy(documents = layout.documents - doc, browser = body)
        }
        else -> layout
    }
}

private fun validatedBodyContinuation(match: MatchResult): Boolean? {
    val (_, rawOffset, rawReturned, rawTotal, rawNext) = match.groupValues
    val offset = rawOffset.toIntOrNull() ?: return null
    val returned = rawReturned.toIntOrNull() ?: return null
    val total = rawTotal.toIntOrNull() ?: return null
    val end = offset.toLong() + returned
    if (returned > (total - offset).coerceAtLeast(0)) return null
    return if (end < total) true.takeIf { returned > 0 && rawNext == end.toString() }
    else false.takeIf { rawNext == "none" }
}

private fun browserNavigation(layout: ToolBodyLayout, rich: ToolRichDetailsUi): ToolBodyLayout {
    val request = layout.inputs.firstOrNull { it.title == PAGE_REQUEST }
    val result = layout.documents.firstOrNull { it.title == PAGE_RESULT }
    val doc = layout.documents.firstOrNull { it.title in browserTextTitles && it.text.startsWith("Navigated to ") }
    val lines = doc?.text?.lineSequence()?.iterator()
    val url = result?.text ?: lines?.next()?.removePrefix("Navigated to ")?.trim()?.takeIf { it.isNotEmpty() }
        ?: return layout // A requested URL is not proof of where the browser landed.
    val site = runCatching { URI(url).host }.getOrNull() ?: return layout
    // Always advance past the receipt's URL, even when a structured URL was returned too.
    if (result != null) lines?.next()
    val rest = lines?.asSequence()?.toList().orEmpty()
    val firstTitle = rest.firstOrNull()?.trimStart()?.takeIf { it.startsWith("Title: ") }
    val title = rich.fields.firstOrNull { it.label == "页面标题" }?.value
        ?: firstTitle?.removePrefix("Title: ")?.trim()?.takeIf { it.isNotEmpty() }
    val details = buildList {
        add("页面地址：$url")
        request?.text?.takeIf { it != url }?.let { add("请求地址：$it") }
        if (!title.isNullOrBlank()) add(0, title)
        addAll(if (firstTitle != null) rest.drop(1) else rest)
    }.joinToString("\n")
    return layout.copy(inputs = layout.inputs.filterNot { it === request },
        documents = layout.documents.filterNot { it === result || it === doc },
        prose = layout.prose?.takeUnless { it.text == "已收到回执" },
        browser = BrowserToolReceipt.Navigation(title, site, ToolDisclosureUi("页面信息", details)))
}
