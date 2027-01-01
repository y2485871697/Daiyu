package app.daiyu.android.ui.media

import androidx.compose.ui.graphics.ImageBitmap
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget

/** Accounting only: the caller already has its pixels. This cannot resolve media,
 * authorize reading, keep a loader alive or return a bitmap to another owner. */
internal interface ThumbnailPins {
    fun acceptsArchive(owner: String): Boolean
    fun borrow(media: Any, image: ImageBitmap): DmrLease?
}

/** Page-local, access ordered. The existing count/byte ceiling is independent of
 * the cross-page pixel budget. Only insertion can miss that budget; the decoder's
 * result is still returned to its caller. No eviction ever recycles pixels. */
internal abstract class ThumbnailCache<K : Any, V : Any>(
    private val maxBytes: Int,
    private val maxEntries: Int = Int.MAX_VALUE,
    private val reserve: (Long, Long) -> DmrLease? = { bytes, owner -> Dmr.cache(DmrArea.IMAGE, bytes, owner) },
) : ChatTrimTarget {
    private class Entry<V>(var value: V, val bytes: Int, val lease: DmrLease)
    private val owner = Dmr.owner()
    private val entries = LinkedHashMap<K, Entry<V>>(16, .75f, true)
    private var used = 0
    private var watching = false

    protected abstract fun pixels(value: V): ImageBitmap
    protected open fun sizeOf(key: K, value: V): Int = pixels(value).previewBytes().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    @Synchronized fun get(key: K): V? = entries[key]?.value

    @Synchronized fun borrow(key: K, image: ImageBitmap): DmrLease? {
        val entry = entries[key] ?: return null
        return if (pixels(entry.value) === image) entry.lease.share() else null
    }

    @Synchronized fun put(key: K, value: V) {
        val old = entries[key]
        // Refreshing the verified stamp does not allocate another image or
        // require overlapping credit with the tile currently displaying it.
        if (old != null && pixels(old.value) === pixels(value)) {
            old.value = value
            return
        }
        if (old != null) remove(key)
        val bytes = sizeOf(key, value)
        if (bytes !in 1..maxBytes || maxEntries <= 0) return
        while (entries.size >= maxEntries || used > maxBytes - bytes) remove(entries.keys.first())
        val lease = reserve(bytes.toLong() + 128L, owner)
        if (lease == null) {
            if (Dmr.pressure() != 0) evictAll()
            return
        }
        try {
            if (!watching) {
                ChatCacheTrims.watch(this)
                watching = true
            }
            entries[key] = Entry(value, bytes, lease)
            used += bytes
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    @Synchronized fun remove(key: K): V? {
        val entry = entries.remove(key) ?: return null
        used -= entry.bytes
        entry.lease.close()
        return entry.value
    }

    @Synchronized fun evictAll() {
        for (entry in entries.values) entry.lease.close()
        entries.clear()
        used = 0
        if (watching) {
            ChatCacheTrims.forget(this)
            watching = false
        }
    }

    override fun trimOptional() = evictAll()
}

internal class DraftThumbnailCache<K : Any>(count: Int) : ThumbnailCache<K, ImageBitmap>(Int.MAX_VALUE, count) {
    override fun pixels(value: ImageBitmap) = value
}
