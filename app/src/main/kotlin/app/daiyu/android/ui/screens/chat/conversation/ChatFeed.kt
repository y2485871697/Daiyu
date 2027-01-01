package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.CompressionActivity

/** One immutable view of the rows. An unconfirmed empty publication can keep a
 * previously applied list on screen, but is never a source of admission evidence.
 * It has no input actions, navigation state, scroll offsets or layout callbacks. */
internal class ChatFeed(
    val incoming: List<ChatTurnUi>,
    val turns: List<ChatTurnUi>,
    val joined: Boolean,
) {
    val retaining get() = incoming !== turns
    val snapshot = TurnSnapshotKey(turns)
}

@Composable
internal fun rememberChatFeed(
    publication: TurnSnapshotKey, history: IndexedChatHistory?, prefix: Int, unconfirmed: Boolean,
): ChatFeed {
    val incomingTurns = remember(publication, history, prefix) {
        history?.recentTurns(prefix, publication.turns) ?: publication.turns
    }
    val joined = incomingTurns !== publication.turns
    var retainedTurns by remember { mutableStateOf(incomingTurns, referentialEqualityPolicy()) }
    val retainingRows = unconfirmed && !joined && incomingTurns.isEmpty() && retainedTurns.isNotEmpty()
    val turns = if (retainingRows) retainedTurns else incomingTurns
    if (incomingTurns.isNotEmpty() || !unconfirmed) SideEffect { retainedTurns = incomingTurns }
    return remember(TurnSnapshotKey(incomingTurns), TurnSnapshotKey(turns), joined) {
        ChatFeed(incomingTurns, turns, joined)
    }
}

/** Only content changes affect this projection. Lookups own the earlier partition,
 * not the whole stream. No viewport state is read while dividing the timeline. */
internal class ChatFeedTimeline(
    val reconnects: List<ChatTimelineEntry.Reconnect>,
    val parts: TimelinePlacement.Lookup<ReconnectParts>,
    val after: TimelinePlacement.Lookup<List<ChatTimelineEntry>>,
    val notices: List<CompressionActivity>,
    val compressionAfter: Map<String?, List<CompressionActivity>>,
)

// Only the run can shadow an earlier match while the history stamp is unchanged.
// A missing match is significant: the notice must fall back to the earlier row or
// the current running reply. Keep keys only, never the historical rows or a tail.
private data class LiveNoticePlacement(
    val history: StreamingTurns.Stamp, val matches: List<String?>, val runningTail: String?,
)

private fun liveNoticePlacement(stream: StreamingTurns, notices: List<CompressionActivity>) =
    LiveNoticePlacement(stream.stamp, notices.map { notice ->
        notice.anchor?.listKey?.let { key -> stream.runRows.lastOrNull { it.matchesKey(key) }?.listKey }
    }, presentationReply(stream)?.takeIf { it.status == RunStatus.RUNNING }?.listKey)

@Composable
internal fun rememberChatFeedTimeline(
    turnSnapshot: TurnSnapshotKey, timeline: List<ChatTimelineEntry>,
    compressionActivity: CompressionActivity?, compressionActivities: List<CompressionActivity>,
): ChatFeedTimeline {
    val turns = turnSnapshot.turns
    val reconnects = remember(timeline) {
        timeline.filterIsInstance<ChatTimelineEntry.Reconnect>()
    }
    // A durable stop, compression receipt or reconnect elsewhere in the chat
    // must not rebuild the entire historical placement index on every live token.
    // The fixed result never retains the stream list or its previous live reply.
    val stream = turns as? StreamingTurns
    val timelineSplit = if (stream == null || timeline.isEmpty()) null else remember(stream.stamp, timeline) {
        TimelinePlacement.split(stream, timeline)
    }
    val runReconnects = timelineSplit?.reconnects ?: reconnects
    val reconnectProjection = if (runReconnects.isEmpty()) null else remember { ReconnectProjection() }
    val placement = when {
        timeline.isEmpty() || timelineSplit?.current?.isEmpty() == true -> TimelinePlacement.Empty
        timelineSplit != null && runReconnects.isEmpty() -> {
            val run = checkNotNull(stream).runRows
            val keys = remember(turnSnapshot) { TimelinePlacement.footerKeys(run) }
            remember(timelineSplit, keys) {
                TimelinePlacement.project(run, timelineSplit.current, emptyList())
            }
        }
        else -> remember(turnSnapshot, timeline, timelineSplit) {
            val rows = if (timelineSplit == null) turns else checkNotNull(stream).runRows
            TimelinePlacement.project(rows, timelineSplit?.current ?: timeline, runReconnects, reconnectProjection)
        }
    }
    // A page rebind alone does not replace the lookups captured by the lazy rows.
    // Both keys have reference identity; never compare or flatten their maps.
    val reconnectPartsByKey = remember(timelineSplit, placement) {
        TimelinePlacement.Lookup(timelineSplit?.earlier?.parts, placement.parts)
    }
    val fallbackAfter = remember(timelineSplit, placement) {
        TimelinePlacement.Lookup(timelineSplit?.earlier?.after, placement.after)
    }
    val allCompressions = remember(compressionActivities, compressionActivity) {
        if (compressionActivity == null) compressionActivities else compressionActivities + compressionActivity
    }
    val compressionAfter = if (allCompressions.isEmpty()) emptyMap() else {
        val placementKey: Any = if (stream == null) turnSnapshot else remember(turnSnapshot, allCompressions) {
            liveNoticePlacement(stream, allCompressions)
        }
        remember(placementKey, allCompressions, timeline) {
            compressionNoticesForTurns(turns, allCompressions, timeline)
        }
    }
    return remember(reconnects, reconnectPartsByKey, fallbackAfter, allCompressions, compressionAfter) {
        ChatFeedTimeline(reconnects, reconnectPartsByKey, fallbackAfter, allCompressions, compressionAfter)
    }
}
