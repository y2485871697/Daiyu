package app.daiyu.android.storage

/** Optional exact comparison of serialized bytes, never a proof of SQL ownership.
 * Unknown native results return to the original page comparison, not to a hit. */
internal object HistoryRange {
    private val loaded by lazy {
        try { System.loadLibrary("daiyu_history"); true } catch (_: UnsatisfiedLinkError) { false }
    }
    private external fun identical(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Int

    fun compare(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Boolean? {
        if (length <= 0 || length > 4 * 1024 * 1024 || x < 0 || y < 0 ||
            x > a.size - length || y > b.size - length || !loaded) return null
        val result = try { identical(a, x, b, y, length) } catch (_: UnsatisfiedLinkError) { return null }
        return when (result) { 0 -> false; 1 -> true; else -> null }
    }
}
