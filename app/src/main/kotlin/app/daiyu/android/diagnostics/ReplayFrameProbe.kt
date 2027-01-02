package app.daiyu.android.diagnostics

/** One single-lane fixture owns this probe. No retained state, coordinates, compiler names or
 * content. A timestamp is passed only to the in-process sink; all reduction happens after drain. */
internal object ReplayFrameProbe {
    enum class Area {
        LIST_MEASURE, LIST_PLACE, LIST_DRAW, TAIL_MEASURE, TAIL_PLACE, TAIL_DRAW,
        REFRESH, PUBLISH, RESTORE, LIFECYCLE, BACK, STREAM, RESUME, PAGE_MEASURE,
        ROW_INITIAL, ROW_CONTINUED, ROW_RETURNED, ROW_PLACE, ROW_BUILD, ROW_DRAW,
        RETAINED_DRAW, WORKFLOW_MEASURE, TABLE_PASS, ROW_COMPOSE, ROW_MEASURE,
        PAGE_PLACE, BODY_PLACE, ADMISSION, TEXT_POSITION, ROW_POSITION,
        SELECT_BIND, SELECT_UNBIND, SELECT_POSITION, WORKFLOW_PLACE, WORKFLOW_DRAW,
        COMPOSE_ROUTE, COMPOSE_PAGE, COMPOSE_LIST, COMPOSE_FLOW, COMPOSE_TEXT,
        COMPOSE_TABLE, COMPOSE_EDITOR, COMPOSE_OTHER, COMPOSE_SELECTION,
        TABLE_KEEP, BODY_POSITION, ROW_ADMISSION,
        RETURN_HANDLER, RETURN_IDLE, RETURN_ADMIT, GATE_COMMIT, LAYER_SUBMIT, PAGE_CHILD,
        PAGE_WRAPPER, PREVIEW_RECORD, ROW_PUBLISH, COMPOSITION, ROUTE_MODEL, ROUTE_MEDIA,
        COMPOSE_ACTIVITY, COMPOSE_CELL,
    }
    enum class Event { MOUNT, DISPOSE, REGISTER, UNREGISTER, HIT, MISS, RETURN_WARM, HELD, FLUSH,
        ROW_NEW, ROW_SAME, ROW_REPLACED, ROW_PREFIX, BODY_NEW, BODY_SAME, BODY_CHANGED,
        AST_SAME, AST_REPLACED, BODY_FALLBACK, PROJECTION_SEALED, PROJECTION_ARCHIVE,
        PROJECTION_CACHE, PROJECTION_PENDING, SLOT_NEW, SLOT_REUSED, SLOT_MASK, SLOT_EXECUTED,
        WINDOW_REUSED, WINDOW_CHANGED, SLOT_KEPT, FONT_STALE, POOL_UNBOUND, TABLE_BODY,
        LAYER_FIRST, LAYER_REPEAT, LAYER_WAITING, LAYER_RETAINED,
        PROJECTION_CURRENT, PROJECTION_PREFIX, PROJECTION_WAIT, CELL_CARRIED,
        EARLIER_UNKNOWN, EARLIER_SAME, EARLIER_CHANGED,
    }
    // Subtypes of already timed work, or standalone observations. Never use
    // the inclusive detail times as additional contributions to a frame.
    enum class Work {
        WINDOW_SAME, WINDOW_TRIM, WINDOW_FRESH, WINDOW_REENTER, WINDOW_REBIND, WINDOW_MIXED,
        TABLE_ABOVE, TABLE_BELOW, TABLE_ROWS, TABLE_OTHER,
        BODY_FIRST, BODY_MOVE, BODY_REPEAT, ANCHOR_FIRST, ANCHOR_REPLACE, ANCHOR_AGAIN,
        BIND, VOICE, ACTIONS, KEY_TURNS, KEY_OTHER, KEY_SAME, NEW_CONTENT, HOST, VISIT, SCREEN,
        BAND, HEADER_SLOT, MESSAGE_SLOT, EDITOR_SLOT, PARSED_BODY,
        LAYER_HOST, LAYER_MEASURE, BODY_TABLE_WIDTH, LOCAL_TABLE_WIDTH,
        ROW_PLAN_CREATED, ROW_SEATS_CREATED, ROW_FACTORY_CREATED, ROW_SLOTS_CREATED,
        COLUMNS_CLIPPED, COLUMNS_VISIBLE_ALL, COLUMNS_NO_ROUTE, COLUMNS_NO_PREFIX,
        COLUMNS_NO_LIST, COLUMNS_OTHER, COLUMNS_GROWN, COLUMNS_SHIFTED,
        LANDING_DRAWN, PAGE_PENDING, PAGE_FROZEN, PAGE_LANDED, PAGE_STREAM, PAGE_CELL_CREATED,
        LANDING_NEW, CELL_SNAPSHOT, CELL_STREAM, VISIT_RETAINED, VISIT_OTHER,
        CONTENT_KEPT, CONTENT_REBOUND, VISIT_LIVE, VISIT_FROZEN,
        BAND_KEPT, BAND_EDITED, BAND_ADDED, BAND_UNSEEN,
        SLOT_PLAIN, SLOT_SPENT, SLOT_STANDARD,
        MAPPING_KEPT, MAPPING_SUFFIX, MAPPING_INELIGIBLE, MAPPING_TOOLS, MAPPING_FULL,
        COLUMN_EMPTY,
        // Exactly four remaining positive signed-byte details (124..127).
        COLUMN_UNLINKED, COLUMN_TRANSFORM, COLUMN_UNPROVEN, COLUMN_RECHECK,
    }
    enum class Source { UNKNOWN, DIRECT, ROUTE, RETURN, CHAT, ROW, STREAM, VIEWPORT, DRAG,
        INK, INK_PAINT, SELECTION, TABLE, LIFECYCLE, PAGE, GESTURE, MOTION, DERIVED, MUTABLE,
        PAGE_PUBLICATION, VISIT_CONTENT, TAIL_SCROLL }

    // Tag only state containers, never their values. Weak bootstrap tags cover the activity
    // and gesture states created before a private visit; never keep a page alive for a probe.
    private class Tag(val key: java.lang.ref.WeakReference<Any>, val source: Source)
    private val boot by lazy { ArrayList<Tag>() }
    private var bootLost = 0
    fun <T : Any> tag(source: Source, state: T): T {
        if (app.daiyu.android.BuildConfig.APPLICATION_ID != "app.daiyu.android.synthetic") return state
        val tap = sink
        if (tap != null) tap.source(source, state)
        else if (source == Source.ROUTE || source == Source.RETURN || source == Source.CHAT ||
            source == Source.GESTURE || source == Source.MOTION || source == Source.PAGE) synchronized(boot) {
            if (boot.size < 1024) boot.add(Tag(java.lang.ref.WeakReference<Any>(state), source)) else bootLost++
        }
        return state
    }
    fun bootstrap(tap: Sink): Int = synchronized(boot) {
        for (tag in boot) tag.key.get()?.let { tap.source(tag.source, it) }
        bootLost
    }
    interface Sink {
        val rebinds: ReplayRebindTrail
        fun region(area: Area, start: Long, end: Long, work: Work? = null)
        fun sample(work: Work, start: Long, end: Long)
        fun event(kind: Event)
        fun source(kind: Source, state: Any)
        // At most one classified descendant of each outer compiler span. No compiler
        // string, source location or runtime identity is passed to the sink.
        val needsGroup: Boolean
        fun composeStart(group: Area?)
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
    inline fun <T> classified(area: Area, work: Work, block: () -> T): T {
        val tap = sink ?: return block()
        val start = System.nanoTime()
        return try { block() } finally { if (tap === sink) tap.region(area, start, System.nanoTime(), work) }
    }
    // Classify only the inputs already chosen by the host. Never compare content values.
    fun binding(retained: Boolean, sameContent: Boolean) = when {
        !retained -> Work.VISIT_OTHER
        sameContent -> Work.CONTENT_KEPT
        else -> Work.CONTENT_REBOUND
    }
    fun band(unchanged: Boolean, previous: Boolean) = when {
        unchanged -> Work.BAND_KEPT
        previous -> Work.BAND_EDITED
        else -> Work.BAND_ADDED
    }
    fun point(work: Work) {
        val tap = sink ?: return
        val now = System.nanoTime()
        tap.sample(work, now, now)
    }
    fun beginSample() = if (sink == null) 0L else System.nanoTime()
    fun finishSample(work: Work, start: Long) {
        if (start != 0L) sink?.sample(work, start, System.nanoTime())
    }
    private const val CHAT = "app.daiyu.android.ui.screens.chat.conversation."
    fun composition(tap: Sink, info: String) {
        if (!tap.needsGroup) { tap.composeStart(null); return }
        val group = when {
            info.startsWith(CHAT) -> when {
                info.contains("MovingCellAnchor") -> Area.COMPOSE_CELL
                info.contains("Table") -> Area.COMPOSE_TABLE
                info.contains("RichAnchor") || info.contains("Selection") -> Area.COMPOSE_SELECTION
                info.contains("Markdown") || info.contains("ClearanceText") -> Area.COMPOSE_TEXT
                info.contains("Workflow") || info.contains("WorkProcess") || info.contains("Reasoning") -> Area.COMPOSE_FLOW
                info.contains("ChatComposer") -> Area.COMPOSE_EDITOR
                info.contains("ChatMessageList") || info.contains("StreamingTail") -> Area.COMPOSE_LIST
                info.contains("ChatPageHost") || info.contains("ChatScreen") -> Area.COMPOSE_PAGE
                else -> Area.COMPOSE_OTHER
            }
            info.startsWith("app.daiyu.android.ui.navigation.") -> Area.COMPOSE_ROUTE
            info.startsWith("app.daiyu.android.MainActivity") -> Area.COMPOSE_ACTIVITY
            else -> null
        }
        tap.composeStart(group)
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
            "daiyu.chat.page-measure" -> Area.PAGE_CHILD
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
