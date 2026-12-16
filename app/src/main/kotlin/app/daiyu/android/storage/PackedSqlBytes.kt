package app.daiyu.android.storage

/** Immutable in-memory spelling only. SQL still sees and compares every byte, including
 * padding. Fold repeated pages (large embedded data, fills); otherwise accept deflate
 * only when the complete representation fits the caller's hard bound. */
internal class PackedSqlBytes private constructor(
    val size: Int, val charge: Int, private val pages: List<ByteArray>?, private val compressed: ByteArray?,
) {
    fun restore(out: ByteArray) {
        require(out.size == size)
        if (pages != null) {
            var at = 0
            for (part in pages) { part.copyInto(out, at); at += part.size }
            check(at == size)
        } else {
            val inflater = java.util.zip.Inflater()
            try {
                inflater.setInput(checkNotNull(compressed))
                var at = 0
                while (at < size) {
                    val n = inflater.inflate(out, at, size - at)
                    check(n > 0)
                    at += n
                }
                check(inflater.finished() && inflater.remaining == 0)
            } finally { inflater.end() }
        }
    }

    internal class Encoder {
        private val page = ByteArray(PAGE)
        private var temp = ByteArray(0)
        fun pack(raw: ByteArray, limit: Int): PackedSqlBytes? {
            require(limit in PAGE..(512 * 1024))
            if (raw.size < 4 * PAGE) return null
            val count = (raw.size - 1) / PAGE + 1
            var cost = 64 + count * 16
            val parts = ArrayList<ByteArray>(count)
            var last: ByteArray? = null
            var offset = 0
            while (offset < raw.size) {
                val len = minOf(PAGE, raw.size - offset)
                raw.copyInto(page, 0, offset, offset + len)
                val previous = last
                if (len == PAGE && previous != null && previous.contentEquals(page)) parts.add(previous)
                else {
                    cost += len + 24
                    if (cost > limit || (parts.size == 3 && cost >= 4 * PAGE)) break
                    val copy = page.copyOf(len)
                    parts.add(copy)
                    last = copy
                }
                offset += len
            }
            if (offset == raw.size) return PackedSqlBytes(raw.size, cost, parts, null)
            if (temp.size < limit) temp = ByteArray(limit)
            val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
            return try {
                deflater.setInput(raw)
                deflater.finish()
                val n = deflater.deflate(temp, 0, limit - 64)
                if (n <= 0 || !deflater.finished()) null
                else PackedSqlBytes(raw.size, n + 64, null, temp.copyOf(n))
            } finally { deflater.end() }
        }
    }
    private companion object { const val PAGE = 8192 }
}
