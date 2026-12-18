package app.daiyu.android.ui.screens.chat.conversation

import java.net.URLDecoder
import app.daiyu.android.references.PromptReferences

private val fileReferenceSizeSuffix = Regex("（(?:[0-9]+ 字节|大小未知)）$")

/** Presentation of the existing literal-reference draft format. Does not resolve or read a URI. */
internal class ComposerReferences(val source: String, composing: IntRange? = null) {
    data class Reference(val line: Int, val kind: String, val value: String, val serialized: String,
        val details: String? = null, val quote: MessageQuote? = null) {
        val label: String get() {
            if (quote != null) return quote.label
            if (kind == "会话") return PromptReferences.conversation(serialized)?.title?.ifBlank { "会话" } ?: "会话"
            details?.substringBefore('；')?.takeIf { it.isNotBlank() && it != "名称及大小未知" }
                ?.let { label ->
                    if (kind != "文件") return label.take(200)
                    val name = label.replace(fileReferenceSizeSuffix, "")
                    // Hide only the generated prefix, never a literal part of the filename.
                    if (name.startsWith("已导入 · ") && value.contains("/导入文件/") &&
                        name.removePrefix("已导入 · ") == value.substringAfterLast('/')) {
                        return value.substringAfterLast('/').take(200)
                    }
                    return name.take(200)
                }
            val tail = value.trimEnd('/').substringAfterLast('/').substringAfterLast('\\')
            val decoded = runCatching { URLDecoder.decode(tail.replace("+", "%2B"), "UTF-8") }.getOrDefault(tail)
            return decoded.substringAfterLast(':').filterNot { it.isISOControl() }.take(120).ifBlank { kind }
        }
    }

    private val lines = source.split('\n')
    private var parsedOffset = 0
    val references = lines.mapIndexedNotNull { index, line ->
        val start = parsedOffset
        parsedOffset += line.length + 1
        if (composing != null && !composing.isEmpty() && composing.first < start + line.length && composing.last >= start)
            return@mapIndexedNotNull null
        MessageQuote.parse(line)?.let { quote ->
            return@mapIndexedNotNull Reference(index, "消息", quote.text, line, quote = quote)
        }
        val conversation = PromptReferences.conversation(line)
        if (conversation != null) return@mapIndexedNotNull Reference(index, "会话", conversation.id, line)
        val next = lines.getOrNull(index + 1)
        PromptReferences.attachment(line, next)?.let { attachment ->
            Reference(index, attachment.kind, attachment.value, if (attachment.details == null) line else "$line\n$next",
                attachment.details)
        }
    }
    private val referenceLines = references.flatMap { if (it.details == null) listOf(it.line) else listOf(it.line, it.line + 1) }.toSet()
    private val offsets: IntArray
    val text: String

    init {
        val body = StringBuilder()
        val positions = ArrayList<Int>()
        var raw = 0
        var previousEnd: Int? = null
        lines.forEachIndexed { index, line ->
            if (index !in referenceLines) {
                previousEnd?.let { body.append('\n'); positions.add(it) }
                line.forEachIndexed { column, char -> body.append(char); positions.add(raw + column) }
                previousEnd = raw + line.length
            }
            raw += line.length + 1
        }
        text = body.toString()
        offsets = (positions + (previousEnd ?: 0)).toIntArray()
    }

    fun toSource(offset: Int): Int = offsets[offset.coerceIn(0, text.length)]
    fun toVisible(offset: Int): Int {
        val target = offset.coerceIn(0, source.length)
        var low = 0
        var high = text.length
        while (low < high) {
            val middle = (low + high) / 2
            if (offsets[middle] < target) low = middle + 1 else high = middle
        }
        return low
    }

    // On a real body edit keep the exact reference payloads, in their original order, after the body.
    // Merely opening/recomposing a draft never rewrites its persisted text.
    fun edit(body: String): String = if (body == text) source else
        if (references.isEmpty()) body else
            (if (body.isEmpty()) "" else "$body\n") + references.joinToString("\n") { it.serialized }

    fun withQuote(quote: MessageQuote): String {
        if (references.any { it.quote == quote || (quote.source != null && it.quote?.source == quote.source &&
                it.quote?.author == quote.author) }) return source
        return (if (source.isEmpty()) "" else "$source\n") + quote.serialize()
    }

    fun remove(reference: Reference): String = if (reference !in references) source else
        lines.filterIndexed { index, _ -> index != reference.line && !(reference.details != null && index == reference.line + 1) }.joinToString("\n")
}
