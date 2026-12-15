package app.daiyu.android

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentItem
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentsUiState

/** Freeze the order and identity of selected slots, not their asynchronous import state. */
internal class ComposerMediaSlots(images: ImageAttachmentsUiState, videos: VideoChatHost.Snapshot) {
    private val imageKeys = images.items.map { it.key }
    private val videoKeys = videos.items.map { it.key }
    private val imageDraft = images.draft
    private val videoOwner = videos.owner
    private val videoVisit = videos.visit

    val hasImages = imageKeys.isNotEmpty()
    val hasVideos = videoKeys.isNotEmpty()

    enum class State { WAITING, READY, INVALID }

    fun state(images: ImageAttachmentsUiState, videos: VideoChatHost.Snapshot): State = when {
        images.draft != imageDraft || images.items.map { it.key } != imageKeys ||
            videos.owner != videoOwner || videos.visit != videoVisit || videos.items.map { it.key } != videoKeys ||
            images.selection != null || images.submission != null ||
            (hasVideos && (!videos.visible || videos.fenced || videos.recovering || videos.storageFailed)) ||
            images.items.any { it is ImageAttachmentItem.Failed } || videos.items.any { it is VideoChatHost.Item.Failed } -> State.INVALID
        images.isImporting || videos.items.any { it is VideoChatHost.Item.Importing } -> State.WAITING
        else -> State.READY
    }
}

// Route reattachment publishes a new visit, picker and button callbacks. Without
// a draft only the blocked flag is visible to the page; never reuse a send ticket.
internal fun retainedComposerVideoState(read: () -> VideoChatHost.Snapshot) =
    derivedStateOf(structuralEqualityPolicy()) { read().takeIf { it.items.isNotEmpty() } }
