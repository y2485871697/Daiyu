package app.daiyu.android.storage

/** Optional exact comparison of serialized bytes, never a proof of SQL ownership.
 * Unknown native results return to the original page comparison, not to a hit. */
internal object HistoryRange {
    private val loaded by lazy {
        try { System.loadLibrary("daiyu_history"); true } catch (_: UnsatisfiedLinkError) { false }
    }
    private external fun identical(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Int

    private external fun mapCopy(fd: Int, length: Int): java.nio.ByteBuffer?
    private external fun unmapCopy(buffer: java.nio.ByteBuffer)

    // The native mapping never escapes this scope. Even a retained decoder
    // can only access the copied slab after the callback returns.
    fun <T> withCopy(fd: Int, length: Int, read: ((ByteArray, Int, Int) -> Int) -> T): T? {
        if (!loaded) return null
        val buffer = try { mapCopy(fd, length) } catch (_: UnsatisfiedLinkError) { null } ?: return null
        val owner = Thread.currentThread()
        var open = true
        try {
            return read { slab, offset, count ->
                check(Thread.currentThread() === owner && open)
                buffer.position(offset)
                buffer.get(slab, 0, count)
                count
            }
        } finally {
            open = false
            unmapCopy(buffer)
        }
    }

    private external fun project(buffer: ByteArray, offset: Int, n: Int, state: Int): Long

    // Only a private decoder buffer can be compacted, never the SQL slab,
    // comparison witness or checkpoint. Consume the original stream to EOF.
    fun displayInput(source: java.io.InputStream): java.io.InputStream {
        if (!loaded) return source
        return object : java.io.FilterInputStream(source) {
            private var state = 0
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (true) {
                    val n = super.read(b, off, minOf(len, 65536))
                    if (n <= 0 || state < 0) return n
                    val result = try { project(b, off, n, state) } catch (_: UnsatisfiedLinkError) { -1L }
                    if (result == -2L) throw java.io.IOException("Invalid JSON string in history projection")
                    state = (result ushr 32).toInt()
                    if (result < 0) return n // unchanged; pass through the remainder
                    if (result.toInt() != 0) return result.toInt()
                }
            }
        }
    }

    fun compare(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Boolean? {
        if (length <= 0 || length > 4 * 1024 * 1024 || x < 0 || y < 0 ||
            x > a.size - length || y > b.size - length || !loaded) return null
        val result = try { identical(a, x, b, y, length) } catch (_: UnsatisfiedLinkError) { return null }
        return when (result) { 0 -> false; 1 -> true; else -> null }
    }
}
