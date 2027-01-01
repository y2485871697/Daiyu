package app.daiyu.android

import android.graphics.Bitmap
import android.util.LruCache
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi

/** Controller-owned, verified display results. Eviction drops references, never recycles a UI-borrowed bitmap. */
internal class ToolScreenshotPreviewCache {
    data class Key(val owner: WorkStepOwnerUi, val callId: String, val dataRevision: Long, val screenshotRevision: Long)
    data class Preview(val image: Bitmap?, val cleared: Boolean) {
        private var lease: DmrLease? = null
        internal fun admit(bytes: Long, owner: Long): Boolean {
            lease = Dmr.cache(DmrArea.IMAGE, bytes, owner)
            return lease != null
        }

        // A trim may race with composition between lookup and apply. Either share
        // the live allocation, or let the mounted reader track its own reference.
        @Synchronized fun borrow(): DmrLease? = lease?.share()
        @Synchronized fun release() {
            lease?.close()
            lease = null
        }
    }

    private val owner = Dmr.owner()
    private var dataRevision = -1L
    private var screenshotRevision = -1L
    private val entries = object : LruCache<Key, Preview>(8 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Preview): Int = maxOf(512 * 1024, value.image?.allocationByteCount ?: 0)
        override fun entryRemoved(evicted: Boolean, key: Key, oldValue: Preview, newValue: Preview?) {
            oldValue.release()
        }
    }

    operator fun get(key: Key): Preview? = entries.get(key)
    fun put(key: Key, image: Bitmap?, cleared: Boolean) {
        if (image != null || cleared) {
            // The 512 KiB LRU floor bounds key count, not the cost of a cleared marker.
            // Revisions are controller-wide. Only a verified current result is
            // allowed to retire an old generation, never a lookup with a stale key.
            if (key.dataRevision != dataRevision || key.screenshotRevision != screenshotRevision) {
                clear()
                dataRevision = key.dataRevision
                screenshotRevision = key.screenshotRevision
            } else entries.remove(key)
            val pixels = image?.allocationByteCount ?: 0
            if (pixels > entries.maxSize()) return
            val preview = Preview(image, cleared)
            if (!preview.admit(256L + pixels, owner)) {
                if (Dmr.pressure() != 0) clear()
                return
            }
            entries.put(key, preview)
        }
    }
    fun clear() = entries.evictAll()
}
