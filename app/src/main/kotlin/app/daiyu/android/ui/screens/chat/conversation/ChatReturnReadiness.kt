package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus

/** Two independent limits: the list padding and the actually occluded region.
 * A partially consumed seek or growing content must not acknowledge either early. */
internal fun returnEndPlaced(offset: Int, size: Int, end: Int, padding: Int, occlusion: Int, clearance: Int): Boolean {
    val bottom = offset.toLong() + size
    return bottom + padding <= end && bottom + occlusion + clearance <= end
}

/** Read receipts only. A measured prefix is enough to position a streaming workflow,
 * not enough to announce a completed draw. Never keep a row or a playback controller. */
internal abstract class ChatReturnReadiness {
    protected abstract val waiting: Boolean
    protected abstract val workflowOwner: String?
    protected abstract val physicalTail: String?
    protected abstract val pending: Boolean
    protected abstract val playbackActive: Boolean
    protected abstract fun placed(turn: ChatTurnUi.Assistant): Boolean
    protected abstract fun projectionReady(turn: ChatTurnUi.Assistant): Boolean
    protected abstract fun reopened(turn: ChatTurnUi.Assistant): FollowLayout?

    fun resumeSectionsLaidOut(turn: ChatTurnUi.Assistant): Boolean {
        if (!placed(turn)) return false
        return reopened(turn)?.placementPending != true
    }

    // A live workflow can be between tool calls with no open text stream.
    fun resumePlacementReady(tail: ChatTurnUi.Assistant): Boolean {
        if (waiting) return false
        val runningWorkflow = tail.status == RunStatus.RUNNING && !tail.stopRequested &&
            !tail.workflowPrefixSealed && tail.listKey == workflowOwner && tail.workProcess?.running != false
        return if (tail.isStreaming || runningWorkflow) resumeSectionsLaidOut(tail) else projectionReady(tail)
    }

    fun ownsReceivedLayout(visit: FollowVisit, tail: ChatTurnUi.Assistant?): Boolean {
        val received = visit.receivedLayout ?: return false
        return pending && tail != null && tail.listKey == physicalTail &&
            tail.status == RunStatus.RUNNING && !tail.stopRequested && !tail.reasoningStopped &&
            playbackActive && reopened(tail) === received
    }
}
