package app.daiyu.android.context

import app.daiyu.android.domain.ModelEvent

/** Codex has no wire output cap. UTF-8 bytes conservatively bound accepted visible text;
 * reported output tokens (including hidden reasoning) are checked when supplied, not estimated.
 * These limits cancel local I/O, not already-running remote generation or its bill. */
internal class SummaryOutputBudget(outputTokens: Int, private val textLimit: Int = outputTokens * 8) {
    private val totalLimit = outputTokens.toLong()
    private val text = ItemBytes()
    private val reasoning = ItemBytes()
    init { require(textLimit > 0) }

    // Keep counts only. A delta can complete a surrogate pair on the same item.
    private class ItemBytes {
        private class Item(var bytes: Long = 0, var endsWithHigh: Boolean = false)
        private val items = mutableMapOf<String, Item>()
        var total = 0L
            private set

        fun update(id: String, value: String, replace: Boolean) {
            if (!replace && value.isEmpty()) return
            val item = items.getOrPut(id) { Item() }
            var bytes = Utf8Payload.byteCount(value, Long.MAX_VALUE)
            if (!replace) {
                bytes += item.bytes
                // Two one-byte replacements become one four-byte UTF-8 character.
                if (item.endsWithHigh && value.first().isLowSurrogate()) bytes += 2
            }
            total += bytes - item.bytes
            item.bytes = bytes
            item.endsWithHigh = value.lastOrNull()?.isHighSurrogate() == true
        }
    }

    fun observe(event: ModelEvent) {
        when (event) {
            is ModelEvent.TextDelta -> text.update(event.itemId, event.text, replace = false)
            is ModelEvent.TextFinal -> text.update(event.itemId, event.text, replace = true)
            is ModelEvent.ReasoningDelta -> reasoning.update(event.itemId, event.text, replace = event.cumulative)
            is ModelEvent.ReasoningFinal -> reasoning.update(event.itemId, event.text, replace = true)
            is ModelEvent.Usage -> {
                val outputTokens = event.outputTokens
                require(outputTokens == null || outputTokens <= totalLimit) { "摘要输出超过本地预算" }
            }
            else -> Unit
        }
        checkBytes(text.total)
    }

    fun validateTerminal(texts: List<String>) {
        val bytes = texts.sumOf { Utf8Payload.byteCount(it, Long.MAX_VALUE) } + (texts.size - 1).coerceAtLeast(0)
        checkBytes(bytes)
    }

    private fun checkBytes(bytes: Long) {
        require(bytes <= textLimit && reasoning.total <= textLimit.toLong() - bytes) { "摘要输出超过本地预算" }
    }
}
