package app.daiyu.android.timeline

internal fun workflowBoundaries(timeline: List<ChatTimelineEntry>): Set<String> =
    timeline.filterNot { it is ChatTimelineEntry.Stopped ||
        it is ChatTimelineEntry.Reconnect && it.position != null ||
        it is ChatTimelineEntry.Compression && it.failure != null }
        .mapTo(hashSetOf()) { it.anchor.listKey }

internal fun compressionActivitiesByAnchor(
    activities: List<CompressionActivity>,
    timeline: List<ChatTimelineEntry>,
): Map<String?, List<CompressionActivity>> {
    val completed = timeline.filterIsInstance<ChatTimelineEntry.Compression>().mapTo(hashSetOf()) { it.id }
    return activities.filter { it.running && it.id !in completed }.distinctBy { it.id }
        .groupBy { it.anchor?.listKey }
}
