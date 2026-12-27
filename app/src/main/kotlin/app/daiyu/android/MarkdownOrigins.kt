package app.daiyu.android

/** Exact UTF-16 ownership of a rendered node. Each run stores (output index,
 * source position); its following positions advance by one. Gaps, entities and
 * surrogate pairs start new runs. Never approximate an irregular mapping. */
internal class MarkdownOrigins private constructor(
    private val data: IntArray, val size: Int, private val ordered: Boolean,
) {
    internal val storedInts get() = data.size
    private val packed get() = data.size < size

    companion object {
        fun linear(start: Int, length: Int): MarkdownOrigins {
            require(length > 2)
            return MarkdownOrigins(intArrayOf(0, start), length, true)
        }

        /** The parser gives up write access. Only pack when the result saves at least half. */
        fun take(values: IntArray): MarkdownOrigins {
            var runs = 1
            for (i in 1 until values.size) {
                if (values[i] < values[i - 1]) return MarkdownOrigins(values, values.size, false)
                if (values[i] != values[i - 1] + 1) runs++
            }
            if (values.size < 32 || runs > values.size / 4) return MarkdownOrigins(values, values.size, true)
            val pairs = IntArray(runs * 2)
            pairs[1] = values[0]
            var next = 2
            for (i in 1 until values.size) if (values[i] != values[i - 1] + 1) {
                pairs[next++] = i
                pairs[next++] = values[i]
            }
            return MarkdownOrigins(pairs, values.size, true)
        }
    }

    fun lastOrNull(): Int? = if (packed) data.last() + (size - data[data.lastIndex - 1] - 1) else data.lastOrNull()

    // Find the first run whose last unit reaches this boundary. Equal origins
    // can straddle two runs; searching just for the nearest start is ambiguous.
    private fun lowerBound(boundary: Int): Int {
        var low = 0
        var high = if (packed) data.size / 2 else size
        while (low < high) {
            val mid = (low + high) ushr 1
            val last = if (!packed) data[mid] else {
                val slot = mid * 2
                val end = data.getOrElse(slot + 2) { size }
                data[slot + 1] + (end - data[slot] - 1)
            }
            if (last < boundary) low = mid + 1 else high = mid
        }
        if (!packed) return low
        val slot = low * 2
        return if (slot == data.size) size else data[slot] + (boundary - data[slot + 1]).coerceAtLeast(0)
    }

    fun overlaps(from: Int, until: Int): Boolean {
        if (from >= until) return false
        if (!ordered) return data.any { it >= from && it < until }
        return lowerBound(from) < lowerBound(until)
    }

    fun slice(text: String, from: Int, until: Int): String {
        check(text.length == size)
        if (from >= until) return ""
        if (ordered) return text.substring(lowerBound(from), lowerBound(until))
        val first = data.indexOfFirst { it >= from && it < until }
        if (first < 0) return ""
        return text.substring(first, data.indexOfLast { it >= from && it < until } + 1)
    }
}

/** Scratch for inline transformations, not retained by the document. */
internal class InlineOriginBuffer {
    private var values = IntArray(32)
    private var size = 0
    operator fun plusAssign(position: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = position
    }
    fun removeLast() { check(size > 0); size-- }
    fun drain(): IntArray = values.copyOf(size).also { size = 0 }
}
