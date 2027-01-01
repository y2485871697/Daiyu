package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import java.io.Closeable

/** One optional reservation for a bounded, frequently changing working set. Called under
 * the owning cache's existing confinement, never on a hit. Reuse paid capacity when an
 * append or a scroll replaces entries; no ledger lock per token, cell or frame. */
internal class ChatCacheWindow(
    private val area: DmrArea,
    private val admit: (DmrArea, Long, Long) -> Closeable? = Dmr::cache,
    private val pressure: () -> Int = Dmr::pressure,
) {
    private val owner = Dmr.owner()
    private val parts = ArrayList<Closeable>()
    private var capacity = 0L
    private var nextCheck = Long.MIN_VALUE
    private var paused = false

    fun blocked(): Boolean {
        val now = System.nanoTime()
        if (now >= nextCheck) {
            nextCheck = now + 200_000_000L
            paused = pressure() != 0
        }
        return paused
    }

    // The caller drops the optional references on false, never the reader's own copy.
    fun cover(bytes: Long): Boolean {
        if (bytes == 0L) {
            clear()
            return true
        }
        if (blocked()) {
            clear()
            return false
        }
        // Geometric growth for small caches; cap both the step and unused headroom
        // for larger pools. A little hysteresis avoids churn around a band boundary.
        while (capacity < bytes) {
            val step = capacity.coerceIn(MIN_STEP, MAX_STEP)
            val lease = admit(area, step, owner)
            if (lease == null) {
                paused = true
                clear()
                return false
            }
            parts.add(lease)
            capacity += step
        }
        while (capacity > MIN_STEP) {
            val step = minOf(capacity / 2, MAX_STEP)
            if (capacity - step < bytes + step / 8) break
            parts.removeAt(parts.lastIndex).close()
            capacity -= step
        }
        return true
    }

    fun clear() {
        if (parts.isEmpty()) return
        for (lease in parts) lease.close()
        parts.clear()
        capacity = 0L
    }

    private companion object {
        const val MIN_STEP = 16L * 1024
        const val MAX_STEP = 256L * 1024
    }
}
