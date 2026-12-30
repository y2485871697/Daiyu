package app.daiyu.android.diagnostics

/** One single-lane fixture owns this probe. No retained state, coordinates, compiler names or
 * content. A timestamp is passed only to the in-process sink; all reduction happens after drain. */
internal object ReplayFrameProbe {
    enum class Area {
        LIST_MEASURE, LIST_PLACE, LIST_DRAW, TAIL_MEASURE, TAIL_PLACE, TAIL_DRAW,
        REFRESH, PUBLISH, RESTORE, LIFECYCLE, BACK, STREAM, RESUME, PAGE_MEASURE,
        ROW_INITIAL, ROW_CONTINUED, ROW_RETURNED, ROW_PLACE, ROW_BUILD, ROW_DRAW,
        RETAINED_DRAW, WORKFLOW_MEASURE, TABLE_PASS, ROW_COMPOSE, ROW_MEASURE,
    }
    enum class Event { MOUNT, DISPOSE, REGISTER, UNREGISTER, HIT, MISS, RETURN_WARM, HELD, FLUSH }
    interface Sink {
        fun region(area: Area, start: Long, end: Long)
        fun event(kind: Event)
        fun composeStart()
        fun composeEnd()
    }
    @Volatile var sink: Sink? = null
        private set
    @Synchronized fun attach(owner: Sink) { check(sink == null); sink = owner }
    @Synchronized fun detach(owner: Sink) { if (sink === owner) sink = null }

    inline fun <T> timed(area: Area, block: () -> T): T {
        val tap = sink ?: return block()
        val from = System.nanoTime()
        return try { block() } finally { if (tap === sink) tap.region(area, from, System.nanoTime()) }
    }
    fun named(tap: Sink, name: String, start: Long, end: Long) {
        if (tap !== sink) return
        val area = when (name) {
            "daiyu.chat.list.measure" -> Area.LIST_MEASURE
            "daiyu.chat.list.place" -> Area.LIST_PLACE
            "daiyu.chat.list.draw" -> Area.LIST_DRAW
            "daiyu.chat.tail.measure" -> Area.TAIL_MEASURE
            "daiyu.chat.tail.place" -> Area.TAIL_PLACE
            "daiyu.chat.tail.draw" -> Area.TAIL_DRAW
            "daiyu.chat.refresh" -> Area.REFRESH
            "daiyu.chat.publish" -> Area.PUBLISH
            "daiyu.chat.restore-lifecycle", "daiyu.chat.restore-clearance", "daiyu.chat.position-seed",
            "daiyu.chat.retained-compose-entry" -> Area.RESTORE
            "daiyu.retained.lifecycle-set", "daiyu.retained.lifecycle-close" -> Area.LIFECYCLE
            "daiyu.back.business-handler", "daiyu.back.callback-commit", "daiyu.back.prepare",
            "daiyu.back.layers.transition", "daiyu.back.reset", "daiyu.back.custom-up-dispatch" -> Area.BACK
            else -> return
        }
        tap.region(area, start, end)
    }
}
