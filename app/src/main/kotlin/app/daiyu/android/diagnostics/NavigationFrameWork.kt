package app.daiyu.android.diagnostics

/** Opt-in replay only. Inclusive UI wall intervals; these slices do not measure
 * the animation clock, RenderThread or compositor delivery. No route keys or pixels. */
internal object NavigationFrameWork {
    enum class Phase(val label: String) {
        ROUTE_CHANGE("nav_route_change"), TRANSITION_SETUP("nav_transition_setup"),
        CHAT_LAYER_RECORD("nav_chat_layer_record"), ENTRY_PREVIEW_DRAW("nav_entry_preview_draw"),
        RETURN_PREVIEW_DRAW("nav_return_preview_draw"),
    }

    fun interface Capture { fun record(phase: Phase, start: Long, end: Long) }
    @Volatile var capture: Capture? = null
        private set

    // One explicitly installed fixture at a time. Never rebind work to a later owner.
    @Synchronized fun attach(owner: Capture) {
        check(capture == null)
        capture = owner
    }

    @Synchronized fun detach(owner: Capture) {
        if (capture === owner) capture = null
    }

    inline fun <T> timed(phase: Phase, work: () -> T): T {
        val owner = capture ?: return work()
        val start = System.nanoTime()
        return try { work() } finally {
            if (capture === owner) {
                val end = System.nanoTime()
                if (end > start) owner.record(phase, start, end)
            }
        }
    }
}
