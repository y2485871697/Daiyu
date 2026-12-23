package app.daiyu.android

import app.daiyu.android.diagnostics.RuntimeDiagnostics.DeleteStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.messageDelete
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.MessageActionSnapshot
import app.daiyu.android.storage.MessageActionTarget

internal fun regenerationTrace(code: Code) = RuntimeDiagnostics.regenerationEvent(code)

internal enum class MessageAction { EDIT_USER, SAVE_EDIT, BRANCH, DELETE_TURN, REGENERATE, RETRY_STEP }
/** Receipt for THIS preparation, not inferred from a later history refresh or another send. */
internal enum class RegenerationSendOutcome { NOT_SENT, ACCEPTED, UNKNOWN }
internal sealed interface MessageActionResult {
    data class EditDraft(val text: String, val target: MessageActionTarget? = null,
        val videos: List<app.daiyu.android.media.video.MessageVideoReference> = emptyList()) : MessageActionResult
    data class Branch(val conversation: Conversation) : MessageActionResult
    data object Deleted : MessageActionResult
    data class Regenerated(val conversation: Conversation, val outcome: RegenerationSendOutcome, val tailCut: Boolean = false) : MessageActionResult
    data class Rejected(val reason: String) : MessageActionResult
    /** Refresh persisted history to resolve an uncertain commit. */
    data class Unknown(val reason: String, val locator: app.daiyu.android.context.BranchLocator? = null) : MessageActionResult
}

/** Activity-local owner lease. Keep one host per Activity and invalidate it on conversation /
 * editor generation / draft revision / lifecycle changes. Each returned callback closes over its
 * rendered snapshot, not a mutable selected-message lookup. A late callback cannot write a new
 * editor or navigate a replacement Activity. Backend commits still refresh via dataRevision. */
internal class ControllerMessageActionHost(private val controller: ChatController) {
    private class Binding(val snapshot: MessageActionSnapshot?, val owner: ConversationId?)
    private var lease: Binding? = null
    private var ownerEpoch: Any = Any()
    fun invalidate() { lease = null; ownerEpoch = Any() }

    private fun replaceBinding(snapshot: MessageActionSnapshot?, owner: ConversationId?) =
        Binding(snapshot, owner).also { lease = it }

    // Fence gestures just as bind would, including on a same-snapshot pause.
    // Do not revoke admitted results or change the exact confirmation identity.
    fun bindCovered(snapshot: MessageActionSnapshot?, owner: ConversationId?) {
        replaceBinding(snapshot, owner)
    }

    // An admitted mutation changes history revision, not the originating editor owner.
    fun bind(snapshot: MessageActionSnapshot?, isCurrent: () -> Boolean,
        isResultCurrent: () -> Boolean = isCurrent, owner: ConversationId? = snapshot?.conversationId,
        result: (MessageActionResult) -> Unit): Callbacks {
        val token = replaceBinding(snapshot, owner)
        val admittedOwner = ownerEpoch
        fun invoke(action: MessageAction, id: String, text: String? = null,
            images: List<app.daiyu.android.media.ImageAttachment> = emptyList(),
            retainedImages: List<app.daiyu.android.domain.MessageImageReference>? = null,
            retainedVideos: List<app.daiyu.android.media.video.MessageVideoReference>? = null,
            confirmedRegeneration: Boolean = false) {
            val deletion = action == MessageAction.DELETE_TURN
            val regeneration = action == MessageAction.REGENERATE
            // A consumed dialog may outlive a recomposition, never its owner or exact snapshot.
            // Other callbacks are gestures and still require their original binding.
            val binding = lease
            val sameConfirmation = confirmedRegeneration && regeneration && ownerEpoch === admittedOwner &&
                snapshot != null && binding != null && binding.snapshot === snapshot && binding.owner == owner
            if ((binding !== token && !sameConfirmation) || !isCurrent()) {
                if (deletion) messageDelete(when {
                    ownerEpoch !== admittedOwner -> DeleteStep.OWNER_INVALIDATED
                    binding === token -> DeleteStep.CURRENT_CHECK_FAILED
                    snapshot != null && binding?.snapshot === snapshot && binding?.owner == owner -> DeleteStep.BINDING_SAME_SNAPSHOT
                    else -> DeleteStep.BINDING_CHANGED
                })
                if (regeneration) {
                    regenerationTrace(Code.REGEN_STALE)
                    regenerationTrace(when {
                        ownerEpoch !== admittedOwner -> Code.REGEN_OWNER_INVALIDATED
                        binding !== token && !sameConfirmation -> Code.REGEN_BINDING_REPLACED
                        else -> Code.REGEN_CURRENT_CHECK_FAILED
                    })
                }
                return
            }
            if (action != MessageAction.BRANCH && !controller.messageMutationsAvailable(owner)) {
                if (deletion) messageDelete(DeleteStep.HOST_BUSY)
                if (regeneration) {
                    regenerationTrace(Code.REGEN_BUSY)
                    result(MessageActionResult.Rejected("请等待运行、恢复或数据操作结束后再重新生成"))
                }
                return
            }
            val target: MessageActionTarget? = if (action == MessageAction.RETRY_STEP) snapshot?.steps?.get(id)
                else (snapshot?.renderedTargets?.get(id) ?: snapshot?.targets?.get(id))
            if (target == null || target.conversationId != owner) {
                if (deletion) messageDelete(DeleteStep.NO_TARGET)
                if (regeneration) regenerationTrace(Code.REGEN_NO_TARGET)
                result(MessageActionResult.Rejected("消息操作快照不可用；请刷新后重试")); return
            }
            val admitted = controller.messageAction(action, target, replacementText = text, editImages = images,
                retainedImages = retainedImages, retainedVideos = retainedVideos) {
                // Busy/stream notifications may legitimately re-render the SAME editor while
                // work is in flight. Rebinding fences old gestures, not an admitted receipt.
                // Branch UNKNOWN is already retained by the controller, outside this UI lease;
                // do NOT relax the fence to deliver navigation/editor effects to an old host.
                val current = ownerEpoch === admittedOwner && isResultCurrent()
                if (regeneration) regenerationTrace(when {
                    !current -> Code.REGEN_RECEIPT_STALE
                    it is MessageActionResult.Regenerated && it.outcome == RegenerationSendOutcome.ACCEPTED -> Code.REGEN_ACCEPTED
                    it is MessageActionResult.Unknown || it is MessageActionResult.Regenerated && it.outcome == RegenerationSendOutcome.UNKNOWN -> Code.REGEN_UNKNOWN
                    else -> Code.REGEN_REJECTED
                })
                if (deletion) messageDelete(if (current) DeleteStep.RECEIPT_CURRENT else DeleteStep.RECEIPT_STALE)
                if (current) result(it)
            }
            if (deletion) messageDelete(if (admitted) DeleteStep.ADMITTED else DeleteStep.NOT_ADMITTED)
            if (regeneration) regenerationTrace(if (admitted) Code.REGEN_ADMITTED else Code.REGEN_REJECTED)
            if (!admitted) result(MessageActionResult.Rejected("请等待运行、恢复或数据操作结束后再操作消息"))
        }
        return Callbacks(
            onRegenerate = { invoke(MessageAction.REGENERATE, it) },
            onConfirmRegenerate = { invoke(MessageAction.REGENERATE, it, confirmedRegeneration = true) },
            onBranch = { invoke(MessageAction.BRANCH, it) },
            onEditUser = { invoke(MessageAction.EDIT_USER, it) },
            onSaveEdit = { id, text -> invoke(MessageAction.SAVE_EDIT, id, text) },
            onSaveEditImages = { id, text, images, retained ->
                invoke(MessageAction.SAVE_EDIT, id, text, images.toList(), retained?.toList()) },
            onSaveEditMedia = { id, text, images, retained, videos ->
                invoke(MessageAction.SAVE_EDIT, id, text, images.toList(), retained.toList(), videos.toList()) },
            onDeleteTurn = { invoke(MessageAction.DELETE_TURN, it) },
            onRetryStep = { invoke(MessageAction.RETRY_STEP, it) })
    }
    data class Callbacks(val onRegenerate: (String) -> Unit,
        val onConfirmRegenerate: (String) -> Unit,
        val onBranch: (String) -> Unit,
        val onEditUser: (String) -> Unit, val onSaveEdit: (String, String) -> Unit, val onDeleteTurn: (String) -> Unit, val onRetryStep: (String) -> Unit,
        val onSaveEditImages: (String, String, List<app.daiyu.android.media.ImageAttachment>,
            List<app.daiyu.android.domain.MessageImageReference>?) -> Unit,
        val onSaveEditMedia: (String, String, List<app.daiyu.android.media.ImageAttachment>,
            List<app.daiyu.android.domain.MessageImageReference>, List<app.daiyu.android.media.video.MessageVideoReference>) -> Unit)
}
