package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownSourceCoordinates
import app.daiyu.android.MarkdownSourceWindow

private const val OPEN = '\uE200'
private const val CLOSE = '\uE201'
private const val REFERENCE = "\uE202turn"
private const val PREFIX = "\uE200cite"

// Accept only the provider's framed cite + one or more turn<number><kind><number> IDs.
// A stream may stop at any UTF-16 boundary. Never skip arbitrary prose up to a later CLOSE.
private fun String.citationEnd(start: Int, streaming: Boolean): Int {
    val partial = if (streaming) length else -1
    var i = start
    for (c in PREFIX) {
        if (i == length) return partial
        if (this[i++] != c) return -1
    }
    while (true) {
        for (c in REFERENCE) {
            if (i == length) return partial
            if (this[i++] != c) return -1
        }
        val turn = i
        while (i < length && this[i] in '0'..'9') i++
        if (i == length) return partial
        if (turn == i) return -1
        val kind = i
        while (i < length && this[i] in 'a'..'z') i++
        if (i == length) return partial
        if (kind == i) return -1
        val index = i
        while (i < length && this[i] in '0'..'9') i++
        if (i == length) return partial
        if (index == i) return -1
        if (this[i] == CLOSE) return i + 1
    }
}

/** Display only. Raw replay, user input and validated source links are not rewritten. */
internal fun MessageContentUi.Text.withoutCitationMarkers(streaming: Boolean, reconnect: Boolean = false): MessageContentUi.Text {
    val source = markdownWindow?.source ?: text
    var start = source.indexOf(OPEN)
    if (start < 0) return this
    val hidden = mutableListOf<IntRange>()
    while (start >= 0) {
        val end = source.citationEnd(start, streaming)
        if (end > start) hidden += start until end
        start = source.indexOf(OPEN, maxOf(start + 1, end))
    }
    if (hidden.isEmpty()) return this
    val visible = buildString {
        var from = 0
        for (range in hidden) {
            append(source, from, range.first)
            from = range.last + 1
        }
        append(source, from, source.length)
    }
    if (!reconnect && markdownWindow == null) return copy(text = visible)
    // Only reconnect cuts need a raw-to-visible map. Compose with any old search projection.
    val original = markdownWindow ?: MarkdownSourceWindow(source, 0, source.length)
    val coordinates = MarkdownSourceCoordinates.removing(original, hidden)
    return copy(text = visible, markdownWindow = original.copy(source = visible, coordinates = coordinates))
}
