package app.daiyu.android.ui.screens.chat.conversation

import kotlin.math.abs

/** Non-snapshot bookkeeping for the original finger; never consumes pointer events. */
internal class ChatHandoffPointer {
    var epoch = -1L
        private set
    var sequence = 0
        private set
    var deltaY = 0f
        private set
    var totalY = 0f
        private set
    var uptimeMs = 0L
        private set
    var pressed = false
        private set
    private var tracking = false
    private var armed = false
    private var handoffY = 0f

    fun begin(gesture: Long, uptime: Long) {
        epoch = gesture
        sequence = 0
        deltaY = 0f
        totalY = 0f
        uptimeMs = uptime
        pressed = true
        tracking = true
        armed = false
    }

    fun observe(delta: Float, uptime: Long, isPressed: Boolean) {
        if (!tracking) return
        sequence++
        deltaY = delta
        totalY += delta
        uptimeMs = uptime
        pressed = isPressed
        if (!isPressed) armed = false
    }

    fun end(gesture: Long) {
        if (epoch != gesture) return
        tracking = false
        pressed = false
        armed = false
    }

    fun arm(gesture: Long) {
        if (epoch != gesture || !pressed) return
        armed = true
        handoffY = totalY
    }

    /** The parent's first drag delta can include motion since down, already applied by the
     * inner scroller. Keep the fresh travel (including moves coalesced before this dispatch).
     * Subsequent deltas and fling are still handled normally by LazyColumn. */
    fun takeReplay(gesture: Long, requestedY: Float): Float {
        if (!armed || epoch != gesture || !pressed || requestedY == 0f) return 0f
        armed = false
        val freshY = totalY - handoffY
        val allowed = if (requestedY > 0f) freshY.coerceIn(0f, requestedY) else freshY.coerceIn(requestedY, 0f)
        val replay = requestedY - allowed
        return if (abs(replay) > .5f) replay else 0f
    }
}
