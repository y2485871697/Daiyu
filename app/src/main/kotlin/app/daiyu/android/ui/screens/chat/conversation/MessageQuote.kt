package app.daiyu.android.ui.screens.chat.conversation

internal typealias MessageQuote = app.daiyu.android.references.MessageQuote

internal fun ChatTurnUi.locatedMessageQuote(): MessageQuote? {
    val quote = messageQuote() ?: return null
    return quote.copy(source = messageQuoteLocator())
}

internal fun ChatTurnUi.messageQuoteLocator(): String {
    val keys = (this as? ChatTurnUi.Assistant)?.sourceListKeys.orEmpty()
    return MessageQuote.locator(keys.firstOrNull() ?: listKey, keys.size.coerceAtLeast(1))
}

internal fun ChatTurnUi.firstQuotedImage(): MessageImageUi? =
    (when (this) { is ChatTurnUi.User -> content; is ChatTurnUi.Assistant -> content })
        .filterIsInstance<MessageContentUi.Image>().firstOrNull()?.image

internal fun ChatTurnUi.messageQuote(): MessageQuote? = when (this) {
    is ChatTurnUi.Assistant -> {
        val extras = MessageQuote.extraKinds(buildList {
            if (content.any { it is MessageContentUi.Image }) add('i')
            if (content.any { it is MessageContentUi.Video }) add('v')
            if (content.any { it is MessageContentUi.Tool } || workProcess?.segments?.any { it.steps.isNotEmpty() } == true) add('t')
            if (reportedReasoning.any { it.text.isNotBlank() } || content.any { it is MessageContentUi.Reasoning && it.reported.text.isNotBlank() } ||
                workProcess?.segments?.any { !it.reasoning?.text.isNullOrBlank() } == true) add('r')
        })
        val body = messageActionText().orEmpty()
        if (body.isBlank() && extras.isEmpty()) null else MessageQuote("助手", body, extras = extras)
    }
    is ChatTurnUi.User -> if (pending) null else ComposerReferences(text).let { parsed ->
        val extras = MessageQuote.extraKinds(buildList {
            if (content.any { it is MessageContentUi.Image }) add('i')
            if (content.any { it is MessageContentUi.Video }) add('v')
            parsed.references.forEach { add(when (it.kind) {
                "消息" -> 'q'; "会话" -> 'c'; "文件" -> 'f'; "目录" -> 'd'; else -> 'p'
            }) }
        })
        if (parsed.text.isBlank() && extras.isEmpty()) null else
            MessageQuote("用户", parsed.text.takeUnless(String::isBlank).orEmpty(), extras = extras)
    }
}
