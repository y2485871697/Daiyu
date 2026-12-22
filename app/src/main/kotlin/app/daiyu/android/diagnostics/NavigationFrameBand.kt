package app.daiyu.android.diagnostics

/** Classify actual intervals, not callback times. A frame ending on UP belongs
 * to the action, never also to the drag. For entry, dragStart == actionStart. */
internal enum class NavigationFrameBand {
    OUTSIDE, DRAG, ACTION;

    companion object {
        fun of(vsync: Long, duration: Long, dragStart: Long, actionStart: Long, end: Long): NavigationFrameBand {
            if (vsync < 0L || duration < 0L || vsync >= end) return OUTSIDE
            // No one-period lookback: a delayed frame can start even before DOWN.
            if (vsync >= actionStart || duration >= actionStart - vsync) return ACTION
            return if (vsync >= dragStart) DRAG else OUTSIDE
        }
    }
}
