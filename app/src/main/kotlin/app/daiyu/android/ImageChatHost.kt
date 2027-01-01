package app.daiyu.android

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentKind
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentPhase
import android.net.Uri
import android.os.CancellationSignal
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.media.DraftThumbnailCache
import app.daiyu.android.ui.media.ThumbnailCache
import app.daiyu.android.ui.media.ThumbnailPins
import app.daiyu.android.ui.screens.chat.conversation.MessageImageUi
import app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi
import androidx.compose.ui.graphics.asImageBitmap
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.media.AndroidMessageImagePreviews
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.media.ImageAttachmentException
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.ui.screens.chat.attachments.*
import app.daiyu.android.ui.screens.chat.conversation.CHAT_INLINE_IMAGE_EDGE
import app.daiyu.android.ui.screens.chat.conversation.CHAT_INLINE_VIDEO_EDGE
import app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Activity-owned capabilities. No URI, credential or bitmap is persisted in saved instance state.
 * Cleanup has its own IO lifetime: destroying the Activity must not cancel receipt cleanup halfway.
 * Published message assets are NEVER deleted here; only exact draft references are removed.
 */
internal class ImageChatHost private constructor(controller: ChatController) {
    // Retain settlement with the Controller, not a destroyed Activity. The weak reference avoids
    // keeping closed test/application controllers alive through the registry's value.
    private val controllerRef = java.lang.ref.WeakReference(controller)
    private val controller: ChatController get() = checkNotNull(controllerRef.get())
    private var changed: () -> Unit = {}
    private var notice: (String) -> Unit = {}
    private var settled: (ImageSendResult.Accepted, String) -> (() -> Unit)? = { _, _ -> null }
    private val store = ImageHostDraftStore(controller.preferences)
    internal class Session(conversation: String?, restored: ImageHostDraftStore.Draft? = null) {
        var generation = restored?.generation ?: 0L
        var retired = false
        var owner = restored?.owner ?: ImageAttachmentOwner(conversation ?: UUID.randomUUID().toString(), UUID.randomUUID().toString())
            private set
        val attachments = ImageAttachmentsState(ImageAttachmentDraft(owner, restored?.revision ?: 0), restored?.images.orEmpty())
        init { if (restored?.retired == true) replaceRetiredOwner() }

        // The counter is durable; the nonce also keeps unrelated/new-chat owners disjoint.
        // No new picker/import can run while the old receipt holds the global write gate.
        fun replaceRetiredOwner() {
            check(attachments.state.value.ready.isEmpty())
            owner = ImageAttachmentOwner(owner.conversationId, "${generation}:${UUID.randomUUID()}")
            attachments.activate(ImageAttachmentDraft(owner, attachments.state.value.draft.revision))
            retired = false
        }
        val imports = mutableMapOf<ImageAttachmentItemKey, CancellationSignal>()
        var attempt: Attempt? = null
        var submissionVisualKey: String? = null
        var frozen: FrozenImageSend? = restored?.frozen
        var editorReplaced = restored?.editorReplaced == true
        var abandoned = false
        var uncertain by mutableStateOf(restored?.fenced == true)
        var mixedAcceptedKey = restored?.mixedAcceptedKey
    }
    internal class Attempt(val submission: ImageAttachmentSubmission, val text: String) {
        var handle: ImageSendHandle? = null
        var cancelled = false
        fun cancel(source: ImageSendCancellationSource): Boolean {
            if (handle?.cancel(source) == false) return false
            cancelled = true
            return true
        }
    }

    // These jobs terminate individually. We deliberately do not cancel receipt/file cleanup on close.
    private val imageImportDispatcher = Dispatchers.IO.limitedParallelism(2)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var storageFailed by mutableStateOf(false)
    private val sessions = mutableMapOf<String?, Session>()
    init {
        try { store.read().forEach { sessions[it.conversation] = Session(it.conversation, it) } }
        catch (_: Exception) { storageFailed = true } // Corrupt state is not permission for a new owner/retry.
    }
    var session by mutableStateOf(sessions.getOrPut(null) { Session(null) }); private set
    private var visible = true
    private var thumbnailsVisible = true
    private var visit = 0L
    private var closed = false
    // Cancellation can lose the Controller's commit gate. Until that old receipt settles,
    // freeze writes even to a newly selected editor (including an identical-text new chat).
    private var outstanding by mutableStateOf(0)
    private var picker: Pair<Session, ImageAttachmentSelection>? = null
    private var lease = PreviewLease(controller, null, session.attachments)
    var historyLoader by mutableStateOf<MessageImageLoader?>(null); private set
    var mediaPreviews by mutableStateOf<PreviewLease?>(null); private set
    var draftLoader by mutableStateOf<ImageAttachmentPreviewLoader>(lease.draftLoader); private set
    fun cachedDraftThumbnail(image: ImageAttachment) = lease.cachedDraftThumbnail(image)

    // Only the exact durable row can transfer draft pixels into the message cache.
    internal class QueuedThumbnails(
        val images: Map<app.daiyu.android.domain.MessageImageReference, androidx.compose.ui.graphics.ImageBitmap>,
        val videos: Map<app.daiyu.android.media.video.MessageVideoReference, androidx.compose.ui.graphics.ImageBitmap>,
    )

    internal fun prepareQueuedThumbnails(conversation: String, messageId: String, images: List<ImageAttachment>,
        videoCovers: Map<app.daiyu.android.media.video.VideoAttachment, androidx.compose.ui.graphics.ImageBitmap>,
    ): QueuedThumbnails {
        val imageOwner = app.daiyu.android.domain.MessageImageOwner(conversation, messageId)
        val videoOwner = app.daiyu.android.media.video.MessageVideoOwner(conversation, messageId)
        return QueuedThumbnails(images.mapNotNull { image ->
            if (image.owner.conversationId != conversation) null else lease.cachedDraftThumbnail(image)?.let { bitmap ->
                app.daiyu.android.domain.MessageImageReference(imageOwner, image.id, image.mime, image.bytes,
                    image.sha256, image.width, image.height) to bitmap
            }
        }.toMap(), videoCovers.filterKeys { it.owner.conversationId == conversation }.mapKeys { (video, _) ->
            app.daiyu.android.media.video.MessageVideoReference(videoOwner, video.id, video.mime, video.bytes,
                video.sha256, video.durationMs, video.width, video.height)
        })
    }

    internal fun installQueuedThumbnails(row: app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.User,
        thumbnails: QueuedThumbnails): Boolean {
        val images = row.content.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image>()
            .map { it.image }.filter { it.expectedOwner.messageId == row.id && it.expectedOwner == it.reference.owner }
        lease.installAcceptedThumbnails(thumbnails.images.filterKeys { ref -> images.any { it.reference == ref } })
        val videos = row.content.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Video>()
            .map { it.video }.filter { it.expectedOwner.messageId == row.id && it.expectedOwner == it.reference.owner }
        videos.forEach { video -> thumbnails.videos[video.reference]?.let { lease.installAcceptedVideoCover(video.reference, it) } }
        return thumbnails.videos.keys.all { ref -> videos.any { it.reference == ref } }
    }

    val submissionVisualKey: String? get() = session.submissionVisualKey.takeIf {
        visible && !closed && !session.abandoned && !session.editorReplaced
    }

    val hasAttachments: Boolean get() = session.attachments.state.value.items.isNotEmpty()
    val selecting: Boolean get() = picker != null
    private val mixedFenced: Boolean get() = controller.videoHost.mixedFenced(
        sessions.entries.first { it.value === session }.key)
    val busy: Boolean get() = sending || fenced
    val fenced: Boolean get() = session.uncertain || storageFailed || mixedFenced

    // Only a visit may reuse the last successful journal. Compare the exact durable
    // projection: hiding the drawer's editor may already have cancelled an import.
    private var committedDrafts: List<ImageHostDraftStore.Draft>? = null
    internal var journalWrites = 0L
        private set
    private fun persist(visitOnly: Boolean = false): Boolean {
        if (storageFailed) return false // Never overwrite unreadable state with fresh identities.
        val drafts = sessions.map { (conversation, target) ->
            val state = target.attachments.state.value
            ImageHostDraftStore.Draft(conversation, target.owner, state.draft.revision,
                state.ready.map { it.attachment }, target.uncertain || target.attempt != null,
                target.frozen, target.editorReplaced, target.generation, target.retired, target.mixedAcceptedKey)
        }
        if (visitOnly && drafts == committedDrafts) return true
        journalWrites++
        val saved = store.write(drafts)
        if (saved) committedDrafts = drafts else storageFailed = true
        return saved
    }
    val sending: Boolean get() = outstanding > 0

    fun enter(conversation: String?, prepared: QueuedThumbnails? = null) {
        visit++
        abandon(session, ImageSendCancellationSource.EDITOR_ENTER)
        session = sessions.getOrPut(conversation) { Session(conversation) }
        session.abandoned = false
        // Commit departure and arrival together, before exposing any new previews.
        persist(visitOnly = true)
        renewPreviews(conversation, prepared)
    }

    fun setVisible(value: Boolean, conversation: String?, keepThumbnails: Boolean = false) {
        val showThumbnails = value || keepThumbnails
        if (closed || visible == value && thumbnailsVisible == showThumbnails) return
        val interactionEnded = visible && !value
        val thumbnailsChanged = thumbnailsVisible != showThumbnails
        visible = value
        thumbnailsVisible = showThumbnails
        if (interactionEnded) {
            visit++
            // A covering page ends picker/preview access, not an already submitted send.
            // Stop, editor replacement and host close still cancel the exact attempt.
            cancelTransient(session)
        }
        // Only navigation coverage is a handoff. Owner replacement and host
        // disposal still revoke without making an ordinary miss resumable.
        if (thumbnailsChanged && !showThumbnails) lease.thumbnailCover.markCovered()
        if (thumbnailsChanged && showThumbnails) {
            renewPreviews(conversation)
        } else {
            if (!showThumbnails) { lease.close(); historyLoader = null }
            renewMediaPreviews(conversation)
        }
    }

    private fun renewPreviews(conversation: String?, prepared: QueuedThumbnails? = null) {
        lease.close()
        lease = PreviewLease(controller, conversation, session.attachments)
        if (!thumbnailsVisible || closed) lease.close()
        else if (prepared != null) lease.installPreparedThumbnails(prepared)
        draftLoader = lease.draftLoader
        historyLoader = if (thumbnailsVisible && !closed && conversation != null) lease.historyLoader else null
        renewMediaPreviews(conversation)
    }

    private fun renewMediaPreviews(conversation: String?) {
        // A drawer retains visible thumbnails, not full-screen decoding or original streams.
        mediaPreviews?.close()
        mediaPreviews = if (visible && !closed) PreviewLease(controller, conversation) else null
    }

    fun syncConversation(conversation: String?) {
        // Accepted can move the provisional session out of the null slot without navigating
        // the editor. Reconcile by slot identity, including null, not just the owner's ID.
        if (sessions[conversation] !== session) {
            enter(conversation)
        } else if (lease.conversation != conversation) renewPreviews(conversation)
    }

    fun requestSelection(expected: ImageAttachmentDraft, launch: () -> Unit) {
        val target = session
        if (closed || !visible || busy || target.abandoned || picker != null) return
        val request = target.attachments.requestSelection(expected) ?: return
        picker = target to request
        try { launch() } catch (_: Exception) {
            picker = null; target.attachments.cancelSelection(request)
            notice("无法打开图片选择器")
        }
    }

    fun picked(uris: List<Uri>) {
        val (target, request) = picker ?: return
        picker = null
        if (closed || !visible || target !== session || target.abandoned) {
            target.attachments.cancelSelection(request); return
        }
        if (request.remaining != null && uris.size > request.remaining) {
            target.attachments.cancelSelection(request)
            notice("图片数量超出剩余名额，请重新选择"); return
        }
        val keys = target.attachments.beginImport(request, uris.size)
        keys.zip(uris).forEach { (key, uri) ->
            val signal = CancellationSignal()
            target.imports[key] = signal
            val previewLease = lease
            io.launch(imageImportDispatcher) {
                var imported: ImageAttachment? = null
                var failure = ImageAttachmentFailure.SOURCE_UNAVAILABLE
                try { imported = controller.imageAttachments.import(target.owner, uri, signal) }
                catch (error: ImageAttachmentException) { failure = error.failure }
                catch (_: Exception) { /* Never surface source URIs or local file paths. */ }
                withContext(Dispatchers.Main) {
                    target.imports.remove(key)
                    val image = imported
                    if (image == null) target.attachments.importFailed(key, failure)
                    else if (!target.attachments.importSucceeded(key, image)) delete(listOf(image))
                    persist()
                    changed()
                }
                imported?.let { image ->
                    if (!signal.isCanceled) try { previewLease.draftLoader(image, 384) }
                    catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive() }
                    catch (_: Exception) { /* Thumbnail work never gates original readiness. */ }
                }
            }
        }
    }

    fun remove(key: ImageAttachmentItemKey) {
        val target = session
        val before = target.attachments.state.value.items.map { it.key.toString() }
        RuntimeDiagnostics.composerAttachments(AttachmentKind.IMAGE, AttachmentPhase.REMOVE_REQUEST,
            target.owner.toString(), target.attachments.state.value.draft.revision, key.toString(), before, before)
        val removed = if (closed || !visible || fenced || sending) null
            else target.attachments.remove(key)
        if (removed == null) {
            RuntimeDiagnostics.composerAttachments(AttachmentKind.IMAGE, AttachmentPhase.REMOVE_REJECTED,
                target.owner.toString(), target.attachments.state.value.draft.revision, key.toString(), before, before,
                accepted = false)
            return
        }
        target.imports.remove(key)?.let { signal -> io.launch { signal.cancel() } }
        val saved = persist()
        RuntimeDiagnostics.composerAttachments(AttachmentKind.IMAGE, AttachmentPhase.REMOVE_APPLIED,
            target.owner.toString(), target.attachments.state.value.draft.revision, key.toString(), before,
            target.attachments.state.value.items.map { it.key.toString() }, accepted = true, persisted = saved,
            visible = visible && target === session)
        if (saved && removed is ImageAttachmentItem.Ready) delete(listOf(removed.attachment))
        changed()
    }

    fun actions(launch: () -> Unit): ImageAttachmentsActions {
        val target = session
        val generation = visit
        val previewLease = mediaPreviews
        fun current() = !closed && visible && session === target && visit == generation
        return ImageAttachmentsActions(
            onSelect = { if (current()) requestSelection(it, launch) },
            onPreview = { if (current()) target.attachments.openPreview(it) },
            onRemove = { if (current()) remove(it) },
            onDismissPreview = { if (current()) target.attachments.closePreview(it) },
            openOriginal = { image ->
                if (current() && image.owner == target.owner &&
                    target.attachments.state.value.ready.any { it.attachment == image })
                    previewLease?.openDraftOriginal(target.owner, image) else null
            },
        )
    }

    fun send(conversation: Conversation?, revision: Long, text: String, stillCurrent: () -> Boolean) =
        send(conversation, revision, text, pauseControl = null, stillCurrent = stillCurrent)

    fun send(conversation: Conversation?, revision: Long, text: String,
        pauseControl: ChatController.ComposerSendPause?, stillCurrent: () -> Boolean) {
        val target = session
        if (closed || !visible || busy || !target.attachments.state.value.canSubmit) return
        // Text is displayed before the ordered attachment strip, and sent in exactly that order.
        val ready = target.attachments.state.value.ready.map { it.attachment }
        target.attachments.activate(ImageAttachmentDraft(target.owner, revision), ready)
        val submission = target.attachments.beginSubmission() ?: return
        val attempt = Attempt(submission, text)
        val frozen = FrozenImageSend(target.owner, revision, text, buildList {
            if (text.isNotEmpty()) add(ImageSendPart.Text(text))
            submission.attachments.forEach { add(ImageSendPart.Image(it)) }
        }, ImageSendIdentity.create())
        target.frozen = frozen
        target.attempt = attempt
        target.submissionVisualKey = frozen.identity.assistantId.value
        outstanding++
        // Durably fence this exact owner/revision before any Controller enqueue. A restart
        // cannot reinterpret a process-lost attempt as a fresh draft with a new journal key.
        if (!persist()) {
            finish(target, attempt, ImageSendResult.Unknown(target.owner, revision, null, null))
            return
        }
        changed()
        io.launch {
            val request = try {
                RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.IMAGE_SEND_ROUTE,
                    revision = revision, size = submission.attachments.size.toLong()) {
                    val configuration = controller.freezeConversationProvider(conversation?.id)
                    val saved = configuration.settings
                    val main = ProviderSnapshot.capture(saved, saved.protocol)
                    Triple(configuration, main, controller.captureImageRoute(main))
                }
            } catch (_: Exception) { null }
            withContext(Dispatchers.Main) {
                val provider = request?.second
                val route = request?.third
                if (attempt.cancelled || target.abandoned || closed || session !== target ||
                    target.attempt !== attempt || !stillCurrent() || provider == null || route?.actual?.imageInputSupported != true) {
                    finish(target, attempt, ImageSendResult.Rejected(target.owner, revision,
                        if (attempt.cancelled) "图片准备已取消"
                        else "图片配置或能力未确认，或编辑器已变化"))
                    return@withContext
                }
                attempt.handle = controller.sendImages(conversation, target.owner, revision, frozen.parts,
                    provider, text, checkNotNull(route), frozen.identity, checkNotNull(request).first, pauseControl) {
                    finish(target, attempt, it)
                }
                if (attempt.handle == null) finish(target, attempt,
                    ImageSendResult.Rejected(target.owner, revision, "当前无法排队发送"))
            }
        }
    }

    fun captureMixed(conversation: String?): MixedVideoImages? {
        if (closed || !visible || busy || selecting || sessions[conversation] !== session) return null
        val state = session.attachments.state.value
        if (!state.canSubmit || !persist()) return null
        return MixedVideoImages(conversation, session.owner, state.draft.revision, state.ready.map { it.attachment })
    }

    // Called before the video fence is removed. The durable marker makes recovery idempotent if
    // the process dies after saving the image draft but before saving the video draft.
    private fun acceptMixed(conversation: String?, key: String): Boolean {
        if (storageFailed) return false
        val target = sessions[conversation] ?: return false
        if (target.mixedAcceptedKey == key) return true
        if (target.attempt != null || target.uncertain) return false
        val state = target.attachments.state.value
        if (!state.canSubmit || MixedVideoImages(conversation, target.owner, state.draft.revision,
                state.ready.map { it.attachment }).key != key) return false
        val ticket = target.attachments.beginSubmission() ?: return false
        check(target.attachments.finishSubmission(ticket, ImageAttachmentAcceptance.Accepted))
        target.mixedAcceptedKey = key
        if (!persist()) return false
        delete(ticket.attachments)
        return true
    }

    /** Replace only the empty captured draft, or undo this exact import before yielding the UI thread. */
    fun replaceQueuedImages(expected: List<ImageAttachment>, next: List<ImageAttachment>): Boolean {
        val state = session.attachments.state.value
        if (closed || !visible || busy || selecting || state.items.size != expected.size ||
            state.ready.map { it.attachment } != expected || session.frozen != null) return false
        session.attachments.activate(state.draft.copy(revision = state.draft.revision + 1), next)
        if (persist()) {
            expected.forEach { if (it !in next) lease.forgetDraftThumbnail(it) }
            return true
        }
        session.attachments.activate(state.draft, expected)
        return false
    }

    fun beginSupplement(): ImageAttachmentSubmission? {
        if (closed || !visible || busy) return null
        val ticket = session.attachments.beginSubmission() ?: return null
        outstanding++
        changed()
        return ticket
    }

    /** Called only after the queue has durably saved independent message-owned copies. */
    fun finishSupplement(ticket: ImageAttachmentSubmission, queued: Boolean) {
        val target = sessions.values.firstOrNull { it.attachments.state.value.submission == ticket } ?: return
        target.attachments.finishSubmission(ticket, if (queued) ImageAttachmentAcceptance.Accepted else ImageAttachmentAcceptance.Rejected)
        val saved = persist()
        if (queued && saved) delete(ticket.attachments)
        outstanding--
        changed()
    }

    /** Persist before admitting a newer text edit. Activity counters can repeat after process
     * death; equal text/revision numbers alone never prove this is the submitted editor.
     */
    fun beforeTextEdit(): Boolean {
        val target = session
        if (target.frozen == null) return true
        if (target.editorReplaced) return !storageFailed
        target.editorReplaced = true
        return persist()
    }

    val canRecover: Boolean get() = session.uncertain && session.frozen != null &&
        session.attempt == null && !storageFailed && !sending

    /** Reachable while fenced: receipt lookup only. Never clear a fence or route through send(). */
    fun recover(expected: Session = session) {
        if (closed || !visible || session !== expected || !canRecover) return
        val frozen = expected.frozen ?: return
        val submission = expected.attachments.beginSubmission() ?: return
        val attempt = Attempt(submission, frozen.text)
        expected.attempt = attempt
        expected.submissionVisualKey = frozen.identity.assistantId.value
        outstanding++
        changed()
        io.launch {
            val result = controller.readImageReceipt(frozen)
            withContext(Dispatchers.Main) { finish(expected, attempt, result) }
        }
    }

    /** Captured by the current page; stale callbacks cannot cancel a later attempt or run.
     * A false return means the commit gate already won: wait for the actual receipt.
     */
    fun cancelPreparation(expected: Session, attempt: Attempt): Boolean? {
        if (closed || !visible || session !== expected || expected.attempt !== attempt || expected.uncertain) return null
        return attempt.cancel(ImageSendCancellationSource.STOP_BUTTON).also { won ->
            notice(if (won) "已请求取消准备" else "已进入提交")
            changed()
        }
    }

    private fun finish(target: Session, attempt: Attempt, result: ImageSendResult) {
        if (target.attempt !== attempt) return
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.IMAGE_SEND_UI,
            RuntimeDiagnostics.Code.IMAGE_SEND_RECEIPT_DELIVERED, count = result.revision)
        // A malformed/mismatched receipt grants no deletion authority, and is never retried.
        val frozen = target.frozen
        val exact = imageReceiptMatches(attempt.submission, result) &&
            (result !is ImageSendResult.Accepted || frozen != null &&
                result.userId == frozen.identity.userId && result.assistantId == frozen.identity.assistantId &&
                result.runId == frozen.identity.runId && controller.confirmImageReceipt(frozen, result))
        val acceptance = when {
            !exact -> ImageAttachmentAcceptance.Unknown
            result is ImageSendResult.Accepted -> ImageAttachmentAcceptance.Accepted
            result is ImageSendResult.Rejected -> ImageAttachmentAcceptance.Rejected
            else -> ImageAttachmentAcceptance.Unknown
        }
        val editorUnchanged = !target.editorReplaced
        target.uncertain = acceptance == ImageAttachmentAcceptance.Unknown
        if (!target.uncertain) { target.frozen = null; target.editorReplaced = false }
        target.attachments.finishSubmission(attempt.submission, acceptance)
        target.attempt = null
        var afterPublish: (() -> Unit)? = null
        if (exact && result is ImageSendResult.Accepted) {
            if (!closed && target === session && !target.abandoned && thumbnailsVisible) {
                val thumbnails = lease.acceptedThumbnails(result)
                if (lease.conversation != result.conversation.id.value) renewPreviews(result.conversation.id.value)
                lease.installAcceptedThumbnails(thumbnails)
            }
            // Transfer the provisional new-chat identity to the durable conversation without
            // creating another send identity. Other selected conversations remain untouched.
            if (sessions[null] === target) {
                sessions.remove(null)
                sessions[result.conversation.id.value] = target
            }
            // Retire the consumed journal owner durably BEFORE any Activity callback. Main's
            // editor revision can repeat after death, and its text check may decline settlement.
            // A crash between these two saves restores a retired owner, never the old send lane.
            if (target.generation == Long.MAX_VALUE) storageFailed = true // never wrap identities
            else {
                target.generation++
                target.retired = true
            }
            val retiredSaved = persist()
            delete(result.images)
            // Keep the original owner/revision just for Main's existing exact receipt check.
            // Regardless of whether it clears text/navigates, open a fresh owned generation.
            try {
                if (retiredSaved && !closed && editorUnchanged) afterPublish = settled(result, attempt.text)
            } finally {
                if (retiredSaved) {
                    target.replaceRetiredOwner()
                    persist()
                }
            }
        } else {
            persist()
            val scope = sessions.entries.firstOrNull { it.value === target }?.let { it.key?.let(::ConversationId) }
            val dividerOwnsReceipt = exact && controller.localSendFailure(scope)?.id == imageSendFailureKey(result.owner, result.revision)
            if (!closed && target === session && !target.abandoned && !dividerOwnsReceipt) {
                notice(if (result is ImageSendResult.Rejected && exact) result.reason else "发送结果未确认")
            }
        }
        outstanding--
        target.submissionVisualKey = null
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.IMAGE_SEND_UI, RuntimeDiagnostics.Code.IMAGE_SEND_FENCE_RELEASED,
            count = result.revision, size = if (afterPublish != null) 1L else 0L)
        if (!closed) {
            // The accepted editor and run are published with the send fence already released.
            changed()
            afterPublish?.invoke()
        }
    }

    private fun cancelTransient(target: Session) {
        picker?.takeIf { it.first === target }?.let { target.attachments.cancelSelection(it.second) }
        // Keep the outstanding launcher tombstone until its result returns. It must not be
        // mistaken for a newer picker's result after navigation.
        target.imports.forEach { (key, signal) ->
            target.attachments.remove(key)
            io.launch { signal.cancel() }
        }
        target.imports.clear()
        target.attachments.state.value.preview?.let(target.attachments::closePreview)
    }

    private fun abandon(target: Session, source: ImageSendCancellationSource) {
        target.abandoned = true
        cancelTransient(target)
        target.attempt?.cancel(source)
        // Ready references (especially UNKNOWN) belong to this stable draft, not this visit.
        // EDITOR_ENTER persists both sessions together. Close has no arrival.
        if (source == ImageSendCancellationSource.HOST_CLOSED) persist()
    }

    private fun delete(images: List<ImageAttachment>) {
        if (images.isEmpty()) return
        images.forEach { lease.forgetDraftThumbnail(it) }
        io.launch { images.forEach { image ->
            try { controller.imageAttachments.store.remove(image.owner, image) } catch (_: Exception) { /* Retain on cleanup failure. */ }
        } }
    }

    fun close() {
        if (closed) return
        closed = true; visible = false; thumbnailsVisible = false; visit++
        abandon(session, ImageSendCancellationSource.HOST_CLOSED)
        lease.close(); mediaPreviews?.close(); historyLoader = null; mediaPreviews = null
        controller.revokeImageProvider()
        changed = {}; notice = {}; settled = { _, _ -> null }
    }

    private fun attach(changed: () -> Unit, notice: (String) -> Unit,
        settled: (ImageSendResult.Accepted, String) -> (() -> Unit)?): ImageChatHost {
        this.changed = changed; this.notice = notice; this.settled = settled
        closed = false; visible = true; thumbnailsVisible = true; visit++
        session.abandoned = false
        renewPreviews(null)
        return this
    }

    companion object {
        private val retained = java.util.WeakHashMap<ChatController, ImageChatHost>()
        fun acceptMixed(controller: ChatController, conversation: String?, key: String): Boolean =
            retained.getOrPut(controller) { ImageChatHost(controller) }.acceptMixed(conversation, key)

        fun obtain(controller: ChatController, changed: () -> Unit, notice: (String) -> Unit,
            settled: (ImageSendResult.Accepted, String) -> (() -> Unit)?): ImageChatHost =
            retained.getOrPut(controller) { ImageChatHost(controller) }.attach(changed, notice, settled)
    }
}

internal fun imageReceiptMatches(submission: ImageAttachmentSubmission, result: ImageSendResult): Boolean =
    result.owner == submission.draft.owner && result.revision == submission.draft.revision &&
        (result !is ImageSendResult.Accepted || result.conversation.id.value == result.owner.conversationId &&
            result.images == submission.attachments)

/** No cache survives the route. Returned bitmaps are owned by Compose until it releases them;
 * never recycle a bitmap which might still be displayed. Late decodes are recycled before return.
 */
internal class PreviewLease(private val controller: ChatController, val conversation: String?,
    private val draft: ImageAttachmentsState? = null) {
    private val open = AtomicBoolean(true)
    private val originals = MessageMediaOriginals()
    fun isOpen(): Boolean = open.get()
    @Synchronized fun close() {
        open.set(false); originals.close()
        draftThumbnails.evictAll(); messageThumbnails.evictAll(); videoThumbnails.evictAll()
    }
    private val draftThumbnails = DraftThumbnailCache<ImageAttachment>(8)
    private fun current(revision: Long) = open.get() && controller.ready && !controller.dataBusy &&
        controller.dataRevision == revision
    private data class ImageThumbnail(val bitmap: ImageBitmap, val requestedEdge: Int,
        val revision: Long, val verified: Boolean = true)
    private val messageThumbnails = object : ThumbnailCache<app.daiyu.android.domain.MessageImageReference,
        ImageThumbnail>(24 * 1024 * 1024) {
        override fun pixels(value: ImageThumbnail) = value.bitmap
        override fun sizeOf(key: app.daiyu.android.domain.MessageImageReference,
            value: ImageThumbnail) = value.bitmap.asAndroidBitmap().allocationByteCount
    }
    // Prefetch and a newly composed row can request the same reference at once.
    private val messageThumbnailLocks = Array(16) { Mutex() }

    private data class VideoThumbnail(val bitmap: ImageBitmap, val requestedEdge: Int,
        val revision: Long, val acceptedDraftCover: Boolean = false, val verified: Boolean = true)
    private val videoThumbnails = object : ThumbnailCache<app.daiyu.android.media.video.MessageVideoReference,
        VideoThumbnail>(16 * 1024 * 1024) {
        override fun pixels(value: VideoThumbnail) = value.bitmap
        override fun sizeOf(key: app.daiyu.android.media.video.MessageVideoReference,
            value: VideoThumbnail) = value.bitmap.asAndroidBitmap().allocationByteCount
    }
    private val videoThumbnailLocks = Array(16) { Mutex() }

    @Synchronized fun acceptedThumbnails(receipt: ImageSendResult.Accepted):
        Map<app.daiyu.android.domain.MessageImageReference, androidx.compose.ui.graphics.ImageBitmap> {
        if (!open.get()) return emptyMap()
        val owner = app.daiyu.android.domain.MessageImageOwner(receipt.conversation.id.value, receipt.userId.value)
        return buildMap {
            receipt.images.forEach { image ->
                draftThumbnails.remove(image)?.let { bitmap ->
                    put(app.daiyu.android.domain.MessageImageReference(owner, image.id, image.mime,
                        image.bytes, image.sha256, image.width, image.height), bitmap)
                }
            }
        }
    }

    @Synchronized fun installAcceptedThumbnails(thumbnails:
        Map<app.daiyu.android.domain.MessageImageReference, androidx.compose.ui.graphics.ImageBitmap>) {
        if (!open.get()) return
        thumbnails.forEach { (reference, bitmap) ->
            if (reference.owner.conversationId == conversation) messageThumbnails.put(reference, ImageThumbnail(bitmap, 0, controller.dataRevision, verified = false))
        }
    }

    @Synchronized fun installPreparedThumbnails(prepared: ImageChatHost.QueuedThumbnails) {
        if (!open.get()) return
        val revision = controller.dataRevision
        prepared.images.forEach { (reference, bitmap) ->
            if (reference.owner.conversationId == conversation)
                messageThumbnails.put(reference, ImageThumbnail(bitmap, CHAT_INLINE_IMAGE_EDGE, revision))
        }
        prepared.videos.forEach { (reference, bitmap) ->
            if (reference.owner.conversationId == conversation)
                videoThumbnails.put(reference, VideoThumbnail(bitmap, CHAT_INLINE_VIDEO_EDGE, revision))
        }
    }

    @Synchronized fun installAcceptedVideoCover(reference: app.daiyu.android.media.video.MessageVideoReference,
        bitmap: androidx.compose.ui.graphics.ImageBitmap) {
        val revision = controller.dataRevision
        if (open.get() && reference.owner.conversationId == conversation && videoThumbnails.get(reference)?.revision != revision)
            videoThumbnails.put(reference, VideoThumbnail(bitmap, 256, revision, acceptedDraftCover = true, verified = false))
    }

    private fun imageAuthority(image: app.daiyu.android.ui.screens.chat.conversation.MessageImageUi):
        Pair<app.daiyu.android.media.MessageImageOwner, app.daiyu.android.media.MessageImageReference> {
        check(open.get() && conversation != null && image.expectedOwner.conversationId == conversation &&
            image.reference.owner == image.expectedOwner) { "media_image_owner_mismatch" }
        val owner = app.daiyu.android.media.MessageImageOwner(image.expectedOwner.conversationId, image.expectedOwner.messageId)
        val ref = image.reference
        return owner to app.daiyu.android.media.MessageImageReference(owner, ref.id, ref.mime,
            ref.bytes, ref.sha256, ref.width, ref.height)
    }

    suspend fun loadDisplay(image: app.daiyu.android.ui.screens.chat.conversation.MessageImageUi,
        edge: Int): androidx.compose.ui.graphics.ImageBitmap {
        val context = currentCoroutineContext()
        context.ensureActive()
        val (owner, reference) = imageAuthority(image)
        // Retain the result before dispatcher delivery so prompt cancellation cannot orphan it.
        var decoded: android.graphics.Bitmap? = null
        val bitmap = try {
            withContext(Dispatchers.IO) {
                decodeMessageMediaDisplay(controller.messageImageResolver(ConversationId(checkNotNull(conversation))),
                    owner, reference, edge).also { decoded = it }
            }
        } catch (failure: Throwable) {
            decoded?.recycle()
            throw failure
        }
        if (!open.get() || !context.isActive) {
            bitmap.recycle(); throw CancellationException("Media page left")
        }
        return bitmap.asImageBitmap()
    }

    private suspend fun original(mime: String, name: String,
        read: (kotlin.coroutines.CoroutineContext) -> java.io.InputStream): app.daiyu.android.ui.media.ChatMediaPreviewOriginal {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(open.get()) { "Media page left" }
        var opened: java.io.InputStream? = null
        try {
            val stream = withContext(Dispatchers.IO) { read(context).also { opened = it } }
            context.ensureActive()
            check(open.get()) { "Media page left" }
            return app.daiyu.android.ui.media.ChatMediaPreviewOriginal(originals.retain(stream), mime, name)
        } catch (failure: Throwable) {
            opened?.close()
            throw failure
        }
    }

    suspend fun openDraftOriginal(owner: ImageAttachmentOwner, image: ImageAttachment):
        app.daiyu.android.ui.media.ChatMediaPreviewOriginal {
        check(owner == image.owner && (conversation == null || owner.conversationId == conversation)) { "media_image_owner_mismatch" }
        return original(image.mime, messageMediaDisplayName("image", image.mime)) {
            controller.imageAttachments.store.read(owner, image).inputStream()
        }
    }

    suspend fun openDraftVideoOriginal(video: app.daiyu.android.media.video.VideoAttachment):
        app.daiyu.android.ui.media.ChatMediaPreviewOriginal {
        check(conversation == null || video.owner.conversationId == conversation) { "media_video_owner_mismatch" }
        return original(video.mime, messageMediaDisplayName("video", video.mime)) { context ->
            controller.videoAttachments.store.openOriginal(video.owner, video) { !open.get() || !context.isActive }
        }
    }

    suspend fun openImageOriginal(image: app.daiyu.android.ui.screens.chat.conversation.MessageImageUi):
        app.daiyu.android.ui.media.ChatMediaPreviewOriginal {
        val (owner, reference) = imageAuthority(image)
        return original(reference.mime, messageMediaDisplayName("image", reference.mime)) {
            controller.messageImageResolver(ConversationId(checkNotNull(conversation))).read(owner, reference).inputStream()
        }
    }

    suspend fun openVideoOriginal(binding: MessageMediaVideoBinding): app.daiyu.android.ui.media.ChatMediaPreviewOriginal {
        val video = binding.video
        return original(video.reference.mime, messageMediaDisplayName("video", video.reference.mime)) { context ->
            controller.openMessageVideoOriginal(ConversationId(checkNotNull(conversation)), binding) {
                !open.get() || !context.isActive
            }
        }
    }
    private suspend fun decode(work: () -> android.graphics.Bitmap): androidx.compose.ui.graphics.ImageBitmap {
        currentCoroutineContext().ensureActive()
        if (!open.get()) throw CancellationException("Image page left")
        val bitmap = work()
        if (!open.get() || !currentCoroutineContext().isActive) {
            bitmap.recycle(); throw CancellationException("Image page left")
        }
        return bitmap.asImageBitmap()
    }
    @Synchronized fun cachedDraftThumbnail(image: ImageAttachment): androidx.compose.ui.graphics.ImageBitmap? =
        if (open.get()) draftThumbnails.get(image) else null

    @Synchronized fun forgetDraftThumbnail(image: ImageAttachment) {
        draftThumbnails.remove(image)
    }

    // Import prefetch can finish after removal. Check membership under the same lock as eviction.
    @Synchronized private fun rememberDraftThumbnail(image: ImageAttachment, bitmap: androidx.compose.ui.graphics.ImageBitmap) {
        if (!open.get()) return
        if (draft != null && draft.state.value.items.none { it is ImageAttachmentItem.Ready && it.attachment == image }) return
        if ((draftThumbnails.get(image)?.let { maxOf(it.width, it.height) } ?: 0) < maxOf(bitmap.width, bitmap.height))
            draftThumbnails.put(image, bitmap)
    }

    val draftLoader: ImageAttachmentPreviewLoader = DraftImageLoader(draftThumbnails) { image, edge ->
        // The inline draft and the pending bubble share an already decoded, owner-keyed bitmap.
        // Larger original-preview requests still take the full read path.
        val cached = cachedDraftThumbnail(image)?.takeIf { edge <= 384 && it.width <= edge && it.height <= edge &&
            maxOf(it.width, it.height) >= minOf(edge, maxOf(image.width, image.height)) }
        cached ?: decode {
            if (edge <= 2048) controller.imageAttachments.decodePreview(image.owner, image, edge)
            else controller.imageAttachments.decodeDisplay(image.owner, image, edge)
        }.also { bitmap ->
            if (edge <= 384) rememberDraftThumbnail(image, bitmap)
        }
    }
    val thumbnailCover = MessageImageLoader.ThumbnailCover()
    private val openedRevision = controller.dataRevision
    val historyLoader: MessageImageLoader = object : MessageImageLoader, ThumbnailPins {
        override fun acceptsArchive(owner: String) = conversation == owner && current(openedRevision)

        override fun borrow(media: Any, image: ImageBitmap): DmrLease? = synchronized(this@PreviewLease) {
            // A covered frame can outlive its loader or have been replaced while
            // Compose applied the effect. Acquiring a pin must never start a load.
            if (!open.get() || !controller.ready || controller.dataBusy || conversation == null) return@synchronized null
            when (media) {
                is MessageImageUi -> if (media.expectedOwner == media.reference.owner &&
                    media.expectedOwner.conversationId == conversation &&
                    messageThumbnails.get(media.reference)?.revision == controller.dataRevision)
                    messageThumbnails.borrow(media.reference, image) else null
                is MessageVideoUi -> if (media.expectedOwner == media.reference.owner &&
                    media.expectedOwner.conversationId == conversation &&
                    videoThumbnails.get(media.reference)?.revision == controller.dataRevision)
                    videoThumbnails.borrow(media.reference, image) else null
                else -> null
            }
        }

        override val thumbnailCover = this@PreviewLease.thumbnailCover
        override fun verifiedInlineImage(expectedOwner: app.daiyu.android.domain.MessageImageOwner,
            reference: app.daiyu.android.domain.MessageImageReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? =
            synchronized(this@PreviewLease) {
                if (!open.get() || controller.dataBusy || !controller.ready || conversation == null ||
                    expectedOwner != reference.owner || expectedOwner.conversationId != conversation) null
                else messageThumbnails.get(reference)?.takeIf {
                    it.requestedEdge == maxEdge && it.verified && it.revision == controller.dataRevision &&
                        it.bitmap.width <= maxEdge && it.bitmap.height <= maxEdge
                }?.bitmap
            }

        override fun verifiedInlineVideo(expectedOwner: app.daiyu.android.media.video.MessageVideoOwner,
            reference: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? =
            synchronized(this@PreviewLease) {
                if (!open.get() || controller.dataBusy || !controller.ready || conversation == null ||
                    expectedOwner != reference.owner || expectedOwner.conversationId != conversation) null
                else videoThumbnails.get(reference)?.takeIf {
                    (it.requestedEdge >= maxEdge || it.acceptedDraftCover && maxEdge == CHAT_INLINE_VIDEO_EDGE) &&
                        it.verified && it.revision == controller.dataRevision &&
                        it.bitmap.width <= maxEdge && it.bitmap.height <= maxEdge
                }?.bitmap
            }

        override fun cachedVideo(owner: app.daiyu.android.media.video.MessageVideoOwner,
            ref: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? =
            synchronized(this@PreviewLease) {
                if (!open.get() || maxEdge <= 0 || conversation == null || owner.conversationId != conversation || owner != ref.owner)
                    null else videoThumbnails.get(ref)?.takeIf { current(it.revision) }?.bitmap?.takeIf {
                        it.width <= maxEdge && it.height <= maxEdge
                    }
            }

        override suspend fun loadVideo(owner: app.daiyu.android.media.video.MessageVideoOwner,
            ref: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? {
            if (maxEdge <= 0 || conversation == null || owner.conversationId != conversation || owner != ref.owner) return null
            val lock = videoThumbnailLocks[ref.hashCode() and (videoThumbnailLocks.size - 1)]
            return lock.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                if (!open.get()) throw CancellationException("Media page left")
                val dataRevision = controller.dataRevision
                try {
                    val retained = synchronized(this@PreviewLease) {
                        videoThumbnails.get(ref)?.takeIf {
                            it.revision == dataRevision && current(dataRevision) &&
                                it.bitmap.width <= maxEdge && it.bitmap.height <= maxEdge &&
                                (it.requestedEdge >= maxEdge || it.acceptedDraftCover && maxEdge == CHAT_INLINE_VIDEO_EDGE)
                        }
                    }
                    if (retained != null) {
                        context.ensureActive()
                        if (!open.get()) throw CancellationException("Media page left")
                        synchronized(this@PreviewLease) {
                            if (!current(dataRevision)) return@withLock null
                            if (!retained.verified && videoThumbnails.get(ref) === retained)
                                videoThumbnails.put(ref, retained.copy(verified = true))
                        }
                        retained.bitmap
                    } else decode { controller.messageVideoThumbnail(ConversationId(conversation),
                        app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi(owner, ref), maxEdge) {
                        !open.get() || !context.isActive
                    } }.also { bitmap -> synchronized(this@PreviewLease) {
                        if (!current(dataRevision)) return@withLock null
                        val prior = videoThumbnails.get(ref)?.takeIf { it.revision == dataRevision }
                        if ((prior?.requestedEdge ?: 0) <= maxEdge)
                            videoThumbnails.put(ref, VideoThumbnail(bitmap, maxEdge, dataRevision))
                    } }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    synchronized(this@PreviewLease) { videoThumbnails.remove(ref) }
                    throw failure
                }
            }
        }

        override fun cached(owner: app.daiyu.android.domain.MessageImageOwner,
            ref: app.daiyu.android.domain.MessageImageReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? =
            synchronized(this@PreviewLease) {
                if (!open.get() || maxEdge <= 0 || conversation == null || owner.conversationId != conversation ||
                    owner != ref.owner) null else messageThumbnails.get(ref)?.takeIf { current(it.revision) }?.bitmap?.takeIf {
                    it.width <= maxEdge && it.height <= maxEdge
                }
            }

        override suspend fun load(owner: app.daiyu.android.domain.MessageImageOwner,
            ref: app.daiyu.android.domain.MessageImageReference, maxEdge: Int): androidx.compose.ui.graphics.ImageBitmap? {
            if (maxEdge <= 0 || conversation == null || owner.conversationId != conversation || owner != ref.owner) return null
            val lock = messageThumbnailLocks[ref.hashCode() and (messageThumbnailLocks.size - 1)]
            return lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!open.get()) throw CancellationException("Image page left")
                val dataRevision = controller.dataRevision
                // The synchronous handoff is display-only; refinement still revalidates the persisted asset.
                try {
                    val resolver = controller.messageImageResolver(ConversationId(conversation))
                    val mediaOwner = app.daiyu.android.media.MessageImageOwner(owner.conversationId, owner.messageId)
                    val reference = app.daiyu.android.media.MessageImageReference(mediaOwner, ref.id, ref.mime,
                        ref.bytes, ref.sha256, ref.width, ref.height)
                    val retained = synchronized(this@PreviewLease) {
                        messageThumbnails.get(ref)?.takeIf {
                            it.revision == dataRevision && current(dataRevision) && it.requestedEdge == maxEdge &&
                                it.bitmap.width <= maxEdge && it.bitmap.height <= maxEdge
                        }
                    }
                    if (retained != null) {
                        if (!retained.verified) resolver.read(mediaOwner, reference)
                        currentCoroutineContext().ensureActive()
                        if (!open.get()) throw CancellationException("Image page left")
                        synchronized(this@PreviewLease) {
                            if (!current(dataRevision)) return@withLock null
                            if (!retained.verified && messageThumbnails.get(ref) === retained)
                                messageThumbnails.put(ref, retained.copy(verified = true))
                        }
                        retained.bitmap
                    } else {
                        val context = currentCoroutineContext()
                        decode {
                            if (maxEdge <= 1024) controller.messageImageThumbnail(ConversationId(conversation), mediaOwner,
                                reference, maxEdge) { !open.get() || !context.isActive }
                            else AndroidMessageImagePreviews(resolver).decodePreview(mediaOwner, reference, maxEdge)
                        }
                    }
                        .also { bitmap -> synchronized(this@PreviewLease) {
                            if (!current(dataRevision)) return@withLock null
                            val prior = messageThumbnails.get(ref)?.takeIf { it.revision == dataRevision }
                            if ((prior?.requestedEdge ?: 0) <= maxEdge)
                                messageThumbnails.put(ref, ImageThumbnail(bitmap, maxEdge, dataRevision))
                        } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    synchronized(this@PreviewLease) { messageThumbnails.remove(ref) }
                    throw failure
                }
            }
        }
    }
}
