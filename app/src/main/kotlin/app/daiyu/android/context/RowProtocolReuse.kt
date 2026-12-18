package app.daiyu.android.context

/** Row-local immutable leaves, never a proof of the SQL value. Supplemental
 * segments may shift item ordinals. The owner parser must still decode every
 * item in its own order, including duplicates and noncanonical JSON escapes.
 * Only allocate the bounded lookup on a long, misaligned item. */
internal class RowProtocolReuse(private val segments: List<String>) {
    private var index: Array<String?>? = null

    fun select(ordinal: Int, decoded: String): String {
        val aligned = segments.getOrNull(ordinal)
        if (aligned != null && aligned == decoded) return aligned
        if (decoded.length < MIN || segments.isEmpty()) return decoded
        val slots = index ?: buildIndex().also { index = it }
        val slot = decoded.hashCode() and slots.lastIndex
        for (offset in 0 until PROBES) {
            val leaf = slots[(slot + offset) and slots.lastIndex] ?: break
            if (leaf == decoded) return leaf
        }
        return decoded
    }

    private fun buildIndex(): Array<String?> {
        // Even adversarial hash collisions cannot introduce an unbounded search.
        var size = 16
        while (size < 1024 && size / 2 < segments.size) size *= 2
        val slots = arrayOfNulls<String>(size)
        for (item in segments) {
            if (item.length < MIN) continue
            val slot = item.hashCode() and slots.lastIndex
            for (offset in 0 until PROBES) {
                val pos = (slot + offset) and slots.lastIndex
                if (slots[pos] == null) { slots[pos] = item; break }
            }
        }
        return slots
    }

    private companion object {
        const val MIN = 4096
        const val PROBES = 4
    }
}
