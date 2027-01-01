package app.daiyu.android.storage

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import java.lang.ref.WeakReference

/** A frozen range holds only its own bytes. One incompressible range need
 * not invalidate savings on all the others. ASCII is decided independently
 * per range, including on either side of a split UTF-16 surrogate pair. */
internal class DmrHistoryPage private constructor(
    val size: Int, val ascii: Boolean, private val packed: PackedSqlBytes?, private val raw: ByteArray?,
) {
    val charge = 64L + (packed?.charge ?: (size + 24))
    private val units = if (ascii) size else size / 2

    fun restoreAt(target: ByteArray, offset: Int) {
        if (packed != null) packed.restoreAt(target, offset)
        else checkNotNull(raw).copyInto(target, offset)
    }

    private fun matches(value: String, from: Int, count: Int, slab: ByteArray): Boolean {
        if (count != units || size > slab.size) return false
        restoreAt(slab, 0)
        for (i in 0 until count) {
            val code = if (ascii) slab[i].toInt() and 255 else
                (slab[2 * i].toInt() and 255) or ((slab[2 * i + 1].toInt() and 255) shl 8)
            if (value[from + i].code != code) return false
        }
        return true
    }

    /** Traversal-local nominations only. No column, owner, message, verdict,
     * or strong reference to a previous row. Discard scratch on every exit. */
    internal class Pool(private val checkActive: () -> Unit) {
        val owner = Dmr.owner()
        private val slots = arrayOfNulls<WeakReference<DmrHistoryPage>>(64)
        private var loan: DmrLease? = null
        private var current: ByteArray? = null
        private var spare: WeakReference<ByteArray>? = null

        private fun slab(): ByteArray {
            current?.let { return it }
            val wanted = Dmr.chunkBytes(MAX_BYTES).coerceAtLeast(2)
            val recycled = spare?.get()?.takeIf { it.size == wanted }
            spare = null
            loan = Dmr.track(DmrArea.CONTEXT, wanted.toLong(), owner)
            return (recycled ?: ByteArray(wanted)).also { current = it }
        }

        fun release() {
            val bytes = current
            current = null
            try {
                if (bytes != null) {
                    bytes.fill(0)
                    spare = WeakReference(bytes)
                }
            } finally {
                loan?.close()
                loan = null
            }
        }

        fun pages(value: String, encoder: PackedSqlBytes.Encoder): List<DmrHistoryPage>? {
            checkActive()
            val buffer = slab()
            val width = buffer.size / 2
            val result = ArrayList<DmrHistoryPage>((value.length - 1) / width + 1)
            val unique = java.util.IdentityHashMap<DmrHistoryPage, Boolean>()
            var from = 0
            var charge = 160L
            var ascii = true
            while (from < value.length) {
                checkActive()
                val count = minOf(width, value.length - from)
                val page = freeze(value, from, count, buffer, encoder)
                if (!page.ascii) ascii = false
                if (unique.put(page, true) == null) charge += page.charge
                charge += 8L
                result.add(page)
                from += count
                // Do not accumulate an entire second high-entropy field in
                // speculative pages. A miss keeps the original immutable String.
                if (charge > 4L * buffer.size && charge >= from.toLong() * (if (ascii) 1 else 2)) return null
            }
            if (charge >= value.length.toLong() * (if (ascii) 1 else 2)) return null
            // The immutable list has no close boundary. Observe the logical
            // spelling, not an extra held copy for each alias to these pages.
            Dmr.observe(DmrArea.CONTEXT, charge, owner)
            return result
        }

        private fun freeze(value: String, from: Int, count: Int, buffer: ByteArray,
            encoder: PackedSqlBytes.Encoder): DmrHistoryPage {
            // A few units only choose a slot. Even a collision on all sampled
            // units must pass the full, restored UTF-16 comparison below.
            val slot = (value[from].code * 31 + value[from + count / 2].code * 17 +
                value[from + count - 1].code) and (slots.size - 1)
            val candidate = slots[slot]?.get()
            if (candidate != null && candidate.matches(value, from, count, buffer)) return candidate
            var ascii = true
            for (i in 0 until count) {
                val c = value[from + i].code
                if (c >= 128) { ascii = false; break }
                buffer[i] = c.toByte()
            }
            if (!ascii) for (i in 0 until count) {
                val c = value[from + i].code
                buffer[2 * i] = c.toByte()
                buffer[2 * i + 1] = (c ushr 8).toByte()
            }
            val size = if (ascii) count else 2 * count
            // Encoder has an 8 KiB minimum output workspace. Do not retain
            // a deflate stream when its actual charge exceeds the plain range.
            val packed = if (size < 256) null else encoder.packColdPrefix(buffer, size,
                maxOf(8192, size * 7 / 8))?.takeIf { it.charge < size }
            val page = DmrHistoryPage(size, ascii, packed, if (packed == null) buffer.copyOf(size) else null)
            check(page.matches(value, from, count, buffer)) { "历史文本压缩回读不一致" }
            slots[slot] = WeakReference(page)
            return page
        }
    }

    companion object { const val MAX_BYTES = 64 * 1024 }
}
