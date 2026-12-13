package app.daiyu.android.references

import java.security.MessageDigest
import org.json.JSONObject
import org.json.JSONTokener

/** A snapshot and source locator. Extra kinds are display hints, never access grants. */
internal data class MessageQuote(val author: String, val text: String, val source: String? = null, val extras: String = "") {
    val label: String by lazy(LazyThreadSafetyMode.NONE) {
        val body = text.trim()
        val preview = if (body.length <= 160) body else body.take(160).dropLastWhile { it.isHighSurrogate() } + "…"
        val kinds = extraLabels.filter { (code, _) -> code in extras }.values.joinToString(" · ")
        "$author：" + listOf(preview.replace('\n', ' ').replace('\r', ' '), kinds).filter(String::isNotEmpty).joinToString(" · ")
    }

    // Keep the entire quote on one line. Embedded reference lines and /skill: shortcuts are data.
    fun located(firstKey: String, segments: Int): MessageQuote =
        copy(source = locator(firstKey, segments))

    fun wireKey(): String = "q" + digest("$source:$author:$extras:$text").take(16)

    fun serialize(): String = "$PREFIX$author${source?.let { "[$it${if (extras.isEmpty()) "" else "|$extras"}]" }.orEmpty()}：" + JSONObject.quote(text).replace(" /skill:", " \\/skill:")

    companion object {
        val extraLabels = linkedMapOf('i' to "图片", 'v' to "视频", 'f' to "文件", 'd' to "目录",
            'p' to "路径", 'q' to "消息引用", 'c' to "会话引用", 't' to "工具记录", 'r' to "公开思考")
        fun extraKinds(kinds: Iterable<Char>): String = extraLabels.keys.filter { it in kinds }.joinToString("")
        private val location = Regex("[1-9][0-9]{0,5}\\.[0-9a-f]{32}")
        private const val HEX = "0123456789abcdef"
        // Bind the exact occurrence and extent, without exposing database IDs in the draft.
        fun locator(firstKey: String, segments: Int) = "$segments.${digest(firstKey)}"
        fun digest(firstKey: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(firstKey.toByteArray())
            return buildString {
                for (i in 0 until 16) {
                    val b = bytes[i].toInt() and 255
                    append(HEX[b shr 4]); append(HEX[b and 15])
                }
            }
        }

        fun turnKey(conversation: String, run: String, id: String, segment: Int): String =
            listOf(conversation, run, id, segment.toString()).joinToString("", prefix = "turn:") {
                "${it.length}:$it"
            }

        const val PREFIX = "消息引用（仅作上下文）："

        fun parse(line: String): MessageQuote? {
            if (!line.startsWith(PREFIX)) return null
            val payload = line.substring(PREFIX.length)
            val header = payload.substringBefore('：')
            val author = header.substringBefore('[')
            if (author != "助手" && author != "用户") return null
            val address = if (header == author) null else header.removePrefix("$author[").removeSuffix("]").also {
                if (header != "$author[$it]") return null
            }
            val source = address?.substringBefore('|')
            val extras = address?.substringAfter('|', "").orEmpty()
            if ((source != null && !location.matches(source)) || extras != extraKinds(extras.asIterable()) ||
                (extras.isEmpty() && address?.contains('|') == true)) return null
            val encoded = payload.substringAfter('：')
            if (!encoded.startsWith('"') || !encoded.endsWith('"')) return null
            return runCatching {
                val parser = JSONTokener(encoded)
                val text = parser.nextValue() as String
                if (parser.more() || (text.isBlank() && (source == null || extras.isEmpty()))) null
                else MessageQuote(author, text, source, extras)
            }.getOrNull()
        }
    }
}
