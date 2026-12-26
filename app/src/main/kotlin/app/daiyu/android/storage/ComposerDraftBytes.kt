package app.daiyu.android.storage

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** SQLite substr uses one-based byte offsets. A page may end inside a UTF-8 sequence. */
internal fun decodeComposerDraft(length: Long, page: (Long) -> ByteArray): String {
    check(length in 0..Int.MAX_VALUE.toLong())
    if (length == 0L) return ""
    val size = length.toInt()
    val first = page(1L)
    check(first.size in 1..size)
    val bytes = if (first.size == size) first else {
        val joined = ByteArray(size)
        first.copyInto(joined)
        var offset = first.size
        while (offset < size) {
            val part = page(offset + 1L)
            check(part.size in 1..(size - offset))
            part.copyInto(joined, offset)
            offset += part.size
        }
        joined
    }
    return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
}
