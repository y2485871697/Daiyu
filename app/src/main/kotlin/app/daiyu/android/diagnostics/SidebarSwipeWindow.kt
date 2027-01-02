package app.daiyu.android.diagnostics

/** Two adjacent authorized draws, never a message, key, layout node or input event. */
internal data class SidebarSwipeDraw(
    val ns: Long, val prefix: Int, val preview: Boolean?, val total: Int,
    val first: Int, val offset: Int, val tailIndex: Int?, val tailOffset: Int?, val height: Int?,
    val owner: Long, val bounded: Boolean, val innerMoving: Boolean, val outerMoving: Boolean,
    val innerPx: Float, val viewportPx: Int, val paintY: Float?, val pointerY: Float,
    val pressed: Boolean, val following: Boolean, val restorePx: Float, val followPx: Float,
    val nestedTotal: Float?, val nestedCalls: Int?,
)

/** Per selection. Keep the predecessor even when no detail row was admitted for that draw.
 * A time gap is only a sampling trigger, not proof of dropped frames or content movement. */
internal class SidebarSwipeWindow {
    private var last: SidebarSwipeDraw? = null
    private var transitions = 0
    private var gaps = 0
    private var remaining = 0
    private var draws = 0
    val open get() = draws < 360 && (transitions < 6 || remaining > 0)

    fun accept(now: SidebarSwipeDraw, emit: (String, SidebarSwipeDraw, SidebarSwipeDraw) -> Unit) {
        if (!open) return
        draws++
        val prior = last
        last = now
        if (prior == null) return
        val phase = when {
            transitions < 6 && (prior.prefix != now.prefix || prior.preview != now.preview ||
                prior.total != now.total) -> "history"
            transitions < 6 && (prior.owner != now.owner || prior.bounded != now.bounded ||
                prior.innerMoving && !now.innerMoving && now.outerMoving) -> "handoff"
            remaining > 0 -> "after"
            gaps < 2 && now.ns - prior.ns >= 32_000_000L &&
                (prior.innerMoving || prior.outerMoving || now.innerMoving || now.outerMoving) -> "gap"
            else -> return
        }
        when (phase) {
            "after" -> remaining--
            "gap" -> { gaps++; remaining = 2 }
            else -> { transitions++; remaining = 3 }
        }
        emit(phase, prior, now)
    }
}
