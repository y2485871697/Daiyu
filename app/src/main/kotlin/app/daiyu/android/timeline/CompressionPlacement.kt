package app.daiyu.android.timeline

internal fun workflowBoundaries(timeline: List<ChatTimelineEntry>): Set<String> =
    timeline.filterNot { it is ChatTimelineEntry.Stopped ||
        it is ChatTimelineEntry.Reconnect && it.position != null ||
        it is ChatTimelineEntry.Compression && it.failure != null }
        .mapTo(hashSetOf()) { it.anchor.listKey }

/** Freeze only the visible placement of an active notice, not the actual compression boundary. */
internal fun CompressionActivity.withRetainedProgressPlacement(previous: CompressionActivity?): CompressionActivity {
    if (!running || previous == null || !previous.running || previous.id != id ||
        previous.conversationId != conversationId || previous.runId != runId || previous.taskId != taskId) return this
    // A null anchor is also a placement (the list's tail). Resolving it mid-flight would remount the row.
    return if (anchor == previous.anchor) this else copy(anchor = previous.anchor)
}

internal fun compressionActivitiesByAnchor(
    activities: List<CompressionActivity>,
    timeline: List<ChatTimelineEntry>,
): Map<String?, List<CompressionActivity>> {
    val completed = timeline.filterIsInstance<ChatTimelineEntry.Compression>().mapTo(hashSetOf()) { it.id }
    return activities.filter { it.running && it.id !in completed }.distinctBy { it.id }
        .groupBy { it.anchor?.listKey }
}

/** UI only: the controller retires progress on commit, before the async timeline read returns. */
internal fun compressionNoticesForDisplay(
    active: List<CompressionActivity>, previous: List<CompressionActivity>,
    conversationId: String?, completedId: String?, awaitingTimeline: Boolean,
    timeline: List<ChatTimelineEntry>,
): List<CompressionActivity> {
    if (!awaitingTimeline || completedId == null || conversationId == null ||
        active.any { it.taskId == null } ||
        timeline.any { it is ChatTimelineEntry.Compression && it.id == completedId }) return active
    val retained = previous.firstOrNull {
        it.running && it.taskId == null && it.conversationId == conversationId && it.id == completedId
    } ?: return active
    // Keep the same list key and placement relative to concurrent child notices.
    return active.toMutableList().apply { add(previous.indexOf(retained).coerceAtMost(size), retained) }
}
