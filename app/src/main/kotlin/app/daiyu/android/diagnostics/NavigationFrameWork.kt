package app.daiyu.android.diagnostics

/** Opt-in replay only. Inclusive UI wall intervals; these slices do not measure
 * the animation clock, RenderThread or compositor delivery. No route keys or pixels. */
internal object NavigationFrameWork {
    enum class Phase(val label: String) {
        ROUTE_CHANGE("nav_route_change"), TRANSITION_SETUP("nav_transition_setup"),
        CHAT_LAYER_RECORD("nav_chat_layer_record"), ENTRY_PREVIEW_DRAW("nav_entry_preview_draw"),
        RETURN_PREVIEW_DRAW("nav_return_preview_draw"),
        CHAT_FIRST_VISIBLE("nav_chat_presenting_first_record"),
        CHAT_REPEAT_VISIBLE("nav_chat_presenting_repeat_record"),
        CHAT_WAITING("nav_chat_requested_not_presenting"),
        CHAT_RETAINED("nav_chat_retained_record"),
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

    // One of these labels partitions CHAT_LAYER_RECORD, not an additional cost.
    // recorded describes the layer (even if it was hidden), not a presentation.
    fun layerKind(requested: Boolean, presenting: Boolean, recorded: Boolean): Phase = when {
        !requested -> Phase.CHAT_RETAINED
        !presenting -> Phase.CHAT_WAITING
        recorded -> Phase.CHAT_REPEAT_VISIBLE
        else -> Phase.CHAT_FIRST_VISIBLE
    }

    inline fun <T> timed(phase: Phase, detail: Phase? = null, work: () -> T): T {
        val owner = capture ?: return work()
        val start = System.nanoTime()
        return try { work() } finally {
            if (capture === owner) {
                val end = System.nanoTime()
                if (end > start) {
                    owner.record(phase, start, end)
                    if (detail != null && capture === owner) owner.record(detail, start, end)
                }
            }
        }
    }
}
