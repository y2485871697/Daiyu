package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


/** Main-thread only. One pending callback regardless of network or frame rate. */
internal class ReplyCharacterTicks(private val now: () -> Long,
    private val post: (Runnable, Long) -> Unit, private val remove: (Runnable) -> Unit,
    private val inMainDraw: () -> Boolean = { false },
    private val tick: () -> Unit) : Runnable {
    companion object { const val BURST = 3; const val PERIOD = 50L }
    private var due = 0L
    private var offered = 0L
    private var scheduled = false
    private var closed = false

    // Coalesce one drawn frame; never schedule another pulse without a new glyph.
    fun offer(count: Int) {
        if (closed || count <= 0) return
        val time = now()
        if (time < due) return
        HapticTrace.mark(HC.TICK_OFFER, count)
        offered = time
        if (!scheduled) {
            scheduled = true
            // The leaf already drew. Posting from a main-thread draw can put
            // the pulse behind a slow traversal, beyond its freshness window.
            // Use the same delivery and post-callback spacing on both routes.
            if (inMainDraw()) run() else post(this, time)
        }
    }
    override fun run() {
        scheduled = false
        if (closed) return
        if (now() - offered >= PERIOD) { HapticTrace.mark(HC.TICK_EXPIRED, 1); return }
        HapticTrace.mark(HC.TICK_FIRE)
        tick()
        due = now() + PERIOD
    }
    fun close() {
        if (scheduled) HapticTrace.mark(HC.TICK_DISPOSED, 1)
        closed = true
        remove(this)
    }
}
