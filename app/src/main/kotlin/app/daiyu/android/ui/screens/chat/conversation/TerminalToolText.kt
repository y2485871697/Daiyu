package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.MessageBlock

// CSI, OSC, other ST-terminated strings, SS3, and ordinary ESC sequences (including charset selection).
private val terminalEscapes = Regex(
    "(?:\u001b\\[|\u009b)[0-?]*[ -/]*[@-~]" +
        "|(?:\u001b\\]|\u009d)[^\u001b\u009c\u0007\r\n]*+(?:\u0007|\u001b\\\\|\u009c)" +
        "|(?:\u001b[P^_X]|[\u0090\u0098\u009e\u009f])[^\u001b\u009c\r\n]*+(?:\u001b\\\\|\u009c)" +
        "|(?:\u001bO|\u008f)[@-~]" +
        "|\u001b(?![\\[\\]P^_XO])[ -/]*[0-~]"
)

/** Flatten a terminal snapshot, without interpreting cursor moves or rewriting literal escape spellings. */
internal fun plainToolTerminalText(text: String): String = terminalEscapes.replace(text, "")
    .replace("\r\n", "\n").replace('\r', '\n')

/** The normal message copy uses the same redacted output as the card, never the transport envelope. */
internal fun copyableTerminalToolText(block: MessageBlock.Tool): String? {
    val name = block.invocation.name
    val category = ToolCardPresentations.terminalCategory(name) ?: return null
    val result = block.result ?: return "$name: 未完成"
    val details = ToolCategoryDetails.project(category, block.invocation.arguments, result, name, includeTechnical = false)
    val body = toolBodyLayout(category, details)
    val output = body.documents.firstOrNull { it.title == "终端输出" }?.text
    return if (output.isNullOrEmpty()) body.prose?.text ?: output.orEmpty() else output
}
