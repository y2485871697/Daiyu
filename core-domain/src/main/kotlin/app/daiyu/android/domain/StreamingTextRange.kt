package app.daiyu.android.domain

/** Mirror String.commonPrefixWith's UTF-16 boundary without creating either a
 * prefix or a suffix. A correction can diverge between a high and low surrogate. */
internal fun String.streamPrefixLength(other: String): Int {
    if (this === other) return length
    val end = minOf(length, other.length)
    var i = 0
    while (i < end && this[i] == other[i]) i++
    if (i > 0 && this[i - 1].isHighSurrogate() &&
        ((i < length && this[i].isLowSurrogate()) || (i < other.length && other[i].isLowSurrogate()))) i--
    return i
}

internal fun String.streamProgressSince(other: String): Boolean {
    for (i in streamPrefixLength(other) until length) if (!this[i].isWhitespace()) return true
    return false
}
