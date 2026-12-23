package app.daiyu.android.domain

/** Buffer only the ambiguous beginning of the first item. Once decided, overlap is fixed;
 * repetitions later in the answer are ordinary body content. */
internal class ContinuationText(prefix: String, bound: Int = 2048) {
    // The transport already owns the delivered prefix. Overlap only ever uses
    // the last bound UTF-16 units; a batch fork can share this immutable tail.
    private val tail = prefix.takeLast(bound)
    private var firstItem: String? = null
    private var acceptedOverlap: Int? = null
    private var pending: String = ""
    private var ended = false
    fun fork(): ContinuationText = ContinuationText(tail, tail.length).also {
        it.firstItem = firstItem; it.acceptedOverlap = acceptedOverlap
        it.pending = pending; it.ended = ended
    }
    fun pendingBefore(itemId: String? = null): Pair<String, String>? =
        firstItem?.takeIf { !ended && acceptedOverlap == null && it != itemId }?.let { it to pending }

    fun suffix(itemId: String, cumulative: String, final: Boolean = false): String {
        if (tail.isEmpty()) return cumulative
        if (firstItem == null && cumulative.isNotEmpty()) firstItem = itemId
        if (itemId != firstItem) return cumulative
        if (acceptedOverlap == null) {
            val stillAmbiguous = !final && cumulative.length < tail.length &&
                (0 until tail.length - cumulative.length).any { start -> tail.startsWith(cumulative, start) }
            if (stillAmbiguous) {
                pending = cumulative
                return ""
            }
            pending = ""
            acceptedOverlap = (minOf(tail.length, cumulative.length) downTo 1)
                .firstOrNull { cumulative.regionMatches(0, tail, tail.length - it, it) } ?: 0
        }
        if (final) ended = true
        val overlap = checkNotNull(acceptedOverlap)
        return if (overlap == 0) cumulative else cumulative.drop(overlap)
    }
}
