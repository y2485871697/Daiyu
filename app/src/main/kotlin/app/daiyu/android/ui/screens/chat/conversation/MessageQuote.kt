package app.daiyu.android.ui.screens.chat.conversation

internal typealias MessageQuote = app.daiyu.android.references.MessageQuote

internal fun ChatTurnUi.locatedMessageQuote(): MessageQuote? {
    val quote = messageQuote() ?: return null
    val keys = (this as? ChatTurnUi.Assistant)?.sourceListKeys.orEmpty()
    return quote.located(keys.firstOrNull() ?: listKey, keys.size.coerceAtLeast(1))
}

internal fun ChatTurnUi.messageQuote(): MessageQuote? = when (this) {
    is ChatTurnUi.Assistant -> messageActionText()?.let { MessageQuote("助手", it) }
    is ChatTurnUi.User -> if (pending) null else ComposerReferences(text).text.takeIf { it.isNotBlank() }
        ?.let { MessageQuote("用户", it) }
}
