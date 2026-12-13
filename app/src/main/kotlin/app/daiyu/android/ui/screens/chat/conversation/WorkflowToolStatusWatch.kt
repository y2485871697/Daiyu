package app.daiyu.android.ui.screens.chat.conversation

/** Tracks committed row projections, not tool execution and not pixels on screen. */
internal class WorkflowToolStatusWatch {
    data class Status(val state: WorkStepState, val activity: ToolActivityUi) {
        val successfulLabel: Boolean get() = activity == ToolActivityUi.SUCCESS || activity == ToolActivityUi.OUTPUT_READ
    }

    data class Change(val row: Long, val before: Status, val after: Status, val remounted: Boolean)
    private data class Entry(val row: Long, val status: Status, val mount: Any)
    private val recent = LinkedHashMap<String, Entry>(16, .75f, true)
    private var epoch = Long.MIN_VALUE
    private var nextRow = 0L

    fun observe(epoch: Long, key: String, mount: Any, state: WorkStepState, activity: ToolActivityUi): Change? {
        if (this.epoch != epoch) {
            recent.clear()
            this.epoch = epoch
        }
        val previous = recent[key]
        if (previous == null && state != WorkStepState.OK && activity != ToolActivityUi.SUCCESS &&
            activity != ToolActivityUi.OUTPUT_READ) return null
        if (previous != null && previous.mount === mount && previous.status.state == state &&
            previous.status.activity == activity) return null
        val status = Status(state, activity)
        val row = previous?.row ?: ++nextRow
        recent[key] = Entry(row, status, mount)
        if (recent.size > 256) recent.remove(recent.keys.first())
        if (previous == null) return null
        if ((previous.status.state == WorkStepState.OK) == (state == WorkStepState.OK) &&
            previous.status.successfulLabel == status.successfulLabel) return null
        return Change(row, previous.status, status, previous.mount !== mount)
    }
}
