package app.daiyu.android.references

import org.json.JSONObject

/** Literal user references contain locators only, never copied conversation or skill bodies. */
internal object PromptReferences {
    const val PREFIX = "会话引用（按需读取）："
    data class Conversation(val id: String, val title: String)
    private val skills = Regex("(?<!\\S)/skill:((?:(?:builtin|user):)?[a-z0-9]+(?:-[a-z0-9]+)*)(?=\\s|$)")

    const val ATTACHMENT_INFO = "附件信息（按需读取）："
    data class Attachment(val kind: String, val value: String, val details: String?) {
        val code: Char get() = when (kind) { "文件" -> 'f'; "目录" -> 'd'; else -> 'p' }
    }
    fun attachment(line: String, nextLine: String?): Attachment? {
        val kind = listOf("文件", "目录", "路径").firstOrNull { line.startsWith("${it}引用（未读取）：") } ?: return null
        val value = line.substringAfter('：')
        if (value.isBlank() || value.any { it.isISOControl() }) return null
        return Attachment(kind, value, nextLine?.takeIf { it.startsWith(ATTACHMENT_INFO) }?.removePrefix(ATTACHMENT_INFO))
    }

    fun conversation(line: String): Conversation? {
        if (!line.startsWith(PREFIX)) return null
        return runCatching {
            val json = JSONObject(line.removePrefix(PREFIX))
            val id = json.getString("id")
            require(id.isNotBlank() && id.length <= 200 && id.none { it.isISOControl() })
            Conversation(id, json.getString("title").filterNot { it.isISOControl() }.take(200))
        }.getOrNull()
    }
    fun encode(id: String, title: String): String = PREFIX + JSONObject().put("id", id)
        .put("title", title.filterNot { it.isISOControl() }.take(200)).toString()
    fun conversations(texts: List<String>): List<Conversation> = texts.asSequence().flatMap { it.lineSequence() }
        .mapNotNull(::conversation).distinctBy { it.id }.take(16).toList()
    fun skillIds(text: String): Set<String> = skills.findAll(text).map { it.groupValues[1] }.toSet()
}
