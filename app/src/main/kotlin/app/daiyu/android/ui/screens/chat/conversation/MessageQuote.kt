package app.daiyu.android.ui.screens.chat.conversation

import org.json.JSONObject
import org.json.JSONTokener

/** A snapshot of visible prose, not a live conversation reference or an attachment grant. */
internal data class MessageQuote(val author: String, val text: String) {
    val label: String by lazy(LazyThreadSafetyMode.NONE) {
        val body = text.trim()
        val preview = if (body.length <= 160) body else body.take(160).dropLastWhile { it.isHighSurrogate() } + "…"
        "$author：${preview.replace('\n', ' ').replace('\r', ' ')}"
    }

    // Keep the entire quote on one line. Embedded reference lines and /skill: shortcuts are data.
    fun serialize(): String = "$PREFIX$author：" + JSONObject.quote(text).replace(" /skill:", " \\/skill:")

    companion object {
        private const val PREFIX = "消息引用（仅作上下文）："

        fun parse(line: String): MessageQuote? {
            if (!line.startsWith(PREFIX)) return null
            val payload = line.substring(PREFIX.length)
            val author = payload.substringBefore('：')
            if (author != "助手" && author != "用户") return null
            val encoded = payload.substringAfter('：')
            if (!encoded.startsWith('"') || !encoded.endsWith('"')) return null
            return runCatching {
                val parser = JSONTokener(encoded)
                val text = parser.nextValue() as String
                if (parser.more() || text.isBlank()) null else MessageQuote(author, text)
            }.getOrNull()
        }
    }
}

internal fun ChatTurnUi.messageQuote(): MessageQuote? = when (this) {
    is ChatTurnUi.Assistant -> messageActionText()?.let { MessageQuote("助手", it) }
    is ChatTurnUi.User -> if (pending) null else ComposerReferences(text).text.takeIf { it.isNotBlank() }
        ?.let { MessageQuote("用户", it) }
}
