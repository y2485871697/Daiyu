package app.daiyu.android.storage

/** Admission estimates for disposable caches, NOT a heap cap or a send gate.
 * Required/pinned data is never evicted from under a reader. The writer and
 * display owners release their own buffers at safe boundaries, never via callbacks. */
internal object ChatCacheBudget {
    private const val MIB = 1024 * 1024
    const val CHECKPOINT_BYTES = 16 * MIB
    const val THUMBNAIL_BYTES = 12 * MIB
    const val RECEIPT_BYTES = MIB
    const val TAIL_BYTES = MIB / 4L
    const val MARKDOWN_CHARS = MIB / 4
    const val SPARE_BYTES = 4L * MIB

    fun constrained(): Boolean {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory() >= stopAt(rt.maxMemory())
    }
    fun stopAt(heap: Long) = heap - heap / 3
}
