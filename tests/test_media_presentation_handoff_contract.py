import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class MediaPresentationHandoffContract(unittest.TestCase):
    def test_image_identity_is_bound_before_asynchronous_history_admission(self):
        source = (SRC / 'MainActivity.kt').read_text()
        send = source.split('    private fun sendImageDraft(', 1)[1].split('    private fun settleImageReceipt', 1)[0]
        self.assertIn('owner.attempt !== attemptBefore', send)
        self.assertIn('pending.imageUserId = frozen.identity.userId.value', send)
        self.assertIn('settledUserId = frozen.identity.userId.value', send)
        history = source.split('    private fun loadAcceptedHistory(', 1)[1].split('    private fun readAcceptedWindow', 1)[0]
        self.assertIn('userMessageEntrance?.messageId != user.id.value', history)
        self.assertIn('shown.none { it.second.id == user.id }', history)
        self.assertIn('shown.none { it.second.id == receipt.userId }', source)

    def test_media_timing_separates_prepare_from_accepted_history(self):
        controller = (SRC / 'ChatController.kt').read_text()
        for stage in ('VIDEO_SEND_PREPARE', 'MIXED_SEND_PREPARE'):
            self.assertIn('RuntimeDiagnostics.Stage.' + stage, controller)
        self.assertIn('RuntimeDiagnostics.Stage.IMAGE_SEND_ROUTE', (SRC / 'ImageChatHost.kt').read_text())
        self.assertIn('RuntimeDiagnostics.measureImageSendPreparation(', controller)
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('mediaRevision = receipt.revision', main)
        self.assertIn('mediaRevision = request.revision', main)
        history = main.split('    private fun loadAcceptedHistory(', 1)[1].split('    private fun readAcceptedWindow', 1)[0]
        self.assertIn('Stage.MEDIA_SEND_HISTORY_READ, revision = mediaRevision', history)
        self.assertIn('Stage.MEDIA_SEND_HISTORY_APPLY', history)
        self.assertIn('mediaRevision = request.revision, positionedAtSend = liveSubmission', main)
        self.assertIn('mediaRevision = receipt.revision, positionedAtSend = media != null', main)
        self.assertIn('loadAcceptedHistory(saved, positionedAtSend = pending.positionsOnQueue)', main)
        self.assertIn('if (!positionedAtSend) jumpToBottom()', main)
        self.assertEqual(history.count('loadAcceptedHistory(conversation, animateUserMessage, mediaRevision, positionedAtSend)'), 2)

    def test_accepted_history_prepares_tool_cards_off_main_and_only_adopts_current_rows(self):
        main = (SRC / 'MainActivity.kt').read_text()
        history = main.split('    private fun loadAcceptedHistory(', 1)[1].split('    private fun readAcceptedWindow', 1)[0]
        worker, admission = history.split('            if (!activityUsable()', 1)
        self.assertLess(worker.index('toolPresentations.copyForHistoryPage('), worker.index('withContext(Dispatchers.IO)'))
        self.assertLess(worker.index('withContext(Dispatchers.IO)'), worker.index('prepareHistoryPresentations('))
        self.assertIn('presentations = presentationSeed, checkActive = { context.ensureActive() }', worker)
        self.assertNotIn('toolPresentations.adoptPrepared(', worker)
        self.assertLess(admission.index('capturedDisplay !== displayWindow'), admission.index('val presentations = prepared?.second'))
        apply = main.split('    private fun applyAcceptedHistory(', 1)[1].split('    @Composable private fun PromptSurface', 1)[0]
        self.assertLess(apply.index('chatState.contentRevision != content'), apply.index('toolPresentations.adoptPrepared('))
        self.assertLess(apply.index('toolPresentations.adoptPrepared('), apply.index('publishChat()'))
        self.assertNotIn('prepareHistoryPresentations(', apply)

    def test_image_preparation_times_history_verification_and_commit_separately(self):
        controller = (SRC / 'ChatController.kt').read_text()
        send = controller.split('    private fun sendPrepared(', 1)[1].split('    private fun enqueueSlice(', 1)[0]
        boundaries = (
            'ImageSendMilestone.ACCEPTANCE_START',
            'ImageSendMilestone.HISTORY_VERIFY_START',
            'ControllerVideoHistory(database).assertCurrent(db, physicalVideoHistory, strictBlocks = true)',
            'ImageSendMilestone.HISTORY_VERIFY_END',
            'database.send(user,assistant',
            'ImageSendMilestone.COMMITTED',
            'imageAttempt?.accepted(saved)',
            'ImageSendMilestone.RECEIPT_READY',
            'ImageSendMilestone.RUN_INSTALL_END',
        )
        offsets = [send.index(boundary) for boundary in boundaries]
        self.assertEqual(offsets, sorted(offsets))

    def test_video_owner_is_posted_before_any_new_user_can_commit(self):
        source = (SRC / 'ChatController.kt').read_text()
        send = source.split('    internal fun sendVideos(', 1)[1].split('    internal var screenScreenshotRevision', 1)[0]
        self.assertLess(send.index('onPreparedUser(it.userId)'), send.index('executor.execute'))
        self.assertLess(send.index('attempt.reserve(database)'), send.index('sendPrepared(token, conversation, request.text'))
        self.assertNotIn('FutureTask', send)
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('onPreparedUser = { userId ->', activity)
        self.assertIn('userEntranceVideoRequest === request && videoUi.editor() == original', activity)

    def test_media_submission_projects_a_normal_bubble_without_waiting_for_gallery(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('UserMessageEntrance(previewKey, waitForIme = true)', activity)
        self.assertIn('val hideVideoSubmission = videoReceiptRequest?.let', activity)
        self.assertIn('mediaSubmissionKey = pendingMedia?.preview?.key ?: queuedMediaDraftKey ?: imageHost.submissionVisualKey', activity)
        self.assertIn('PendingDraftMedia(turn.text, turn.draftMedia)', (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text())
        self.assertIn('pendingMedia?.takeIf { it.appendTo == null }?.preview ?: sendPreview', activity)
        self.assertNotIn('val imagePreview', activity)
        self.assertNotIn('admitPreparedMessageMedia', activity)
        listing = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertNotIn('附件发送中…', listing)
        self.assertNotIn('mediaCanAppear', listing)
        self.assertIn('MessageContent(turn.content, imageLoader', listing)
        entrance = (SRC / 'ui/screens/chat/conversation/UserMessageEntrance.kt').read_text()
        self.assertNotIn('mediaReady', entrance)

    def test_image_readiness_does_not_wait_for_thumbnail_and_cached_pixels_still_transfer(self):
        host = (SRC / 'ImageChatHost.kt').read_text()
        picked = host.split('    fun picked(', 1)[1].split('    fun remove(', 1)[0]
        self.assertLess(picked.index('importSucceeded(key, image)'), picked.index('previewLease.draftLoader(image, 384)'))
        finish = host.split('    private fun finish(', 1)[1].split('    private fun cancelTransient', 1)[0]
        self.assertLess(finish.index('controller.confirmImageReceipt(frozen, result)'), finish.index('lease.installAcceptedThumbnails(thumbnails)'))
        self.assertLess(finish.index('lease.installAcceptedThumbnails(thumbnails)'), finish.index('settled(result, attempt.text)'))

    def test_video_cover_transfers_only_through_exact_accepted_message_binding(self):
        draft = (SRC / 'VideoChatHost.kt').read_text()
        self.assertIn('selected.revision != request.revision || videos(selected) != request.videos', draft)
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('submittedVideoCovers?.takeIf { it.first === request }', activity)
        publish = activity.split(').also { projected ->', 1)[1].split('submissionPreview = submissionPreview', 1)[0]
        self.assertIn('it.id == id && !it.pending', publish)
        self.assertIn('imageHost.installQueuedThumbnails(row, ImageChatHost.QueuedThumbnails(emptyMap(), covers))', publish)
        host = (SRC / 'ImageChatHost.kt').read_text()
        self.assertIn('thumbnails.videos[video.reference]?.let { lease.installAcceptedVideoCover(video.reference, it) }', host)
        loader = host.split('override suspend fun loadVideo', 1)[1].split('override fun cached(owner:', 1)[0]
        self.assertIn('it.acceptedDraftCover && maxEdge == CHAT_INLINE_VIDEO_EDGE', loader)
        self.assertNotIn('controller.validateMessageVideo(', loader)

    def test_queued_media_never_projects_a_preview_or_falls_back_to_a_main_send(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertNotIn('queuedMediaPreviews', activity)
        start = activity.split('private fun startComposerMedia(', 1)[1].split('private fun discardComposerMedia(', 1)[0]
        self.assertIn('if (appendTo == null) {\n            userMessageEntrance = UserMessageEntrance(key)', start)
        self.assertIn('if (appendTo != null) {\n                if (!submitSupplement(appendTo, text, pending))', start)
        self.assertIn('pendingMedia?.takeIf { it.appendTo == null }?.preview', activity)
        self.assertIn('queuedSupplementEntrances.add(ticket.messageId.value)', activity)
        screen = (SRC / 'ui/screens/chat/conversation/ChatScreen.kt').read_text()
        self.assertIn('state.acceptedMediaPreviews.fold(state.turns, ::submissionTurns)', screen)

    def test_queued_media_installs_only_exact_durable_thumbnails_before_entrance(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        submit = activity.split('private fun submitSupplement(', 1)[1].split('private fun currentControlOwner', 1)[0]
        self.assertLess(submit.index('prepareQueuedThumbnails('), submit.index('controller.queueSupplement('))
        publish = activity.split(').also { projected ->', 1)[1]
        self.assertLess(publish.index('imageHost.installQueuedThumbnails(row, thumbnails)'),
                        publish.index('userMessageEntrance = UserMessageEntrance(it.id)'))
        self.assertLess(publish.index('userMessageEntrance = UserMessageEntrance(it.id)'),
                        publish.index('userMessageEntrance = userMessageEntrance'))
        self.assertIn('row is ChatTurnUi.User && !row.pending', publish)
        host = (SRC / 'ImageChatHost.kt').read_text()
        install = host.split('internal fun installQueuedThumbnails(', 1)[1].split('val submissionVisualKey', 1)[0]
        self.assertEqual(2, install.count('it.expectedOwner.messageId == row.id && it.expectedOwner == it.reference.owner'))
        self.assertIn('images.any { it.reference == ref }', install)
        self.assertIn('thumbnails.videos[video.reference]', install)

    def test_exit_retains_only_drawn_pixels_and_uses_the_height_clock(self):
        source = (SRC / 'ui/screens/chat/conversation/ComposerAttachmentExit.kt').read_text()
        self.assertIn('frame.bitmap = ImageBitmap(width, height)', source)
        self.assertIn('draw(this, layoutDirection, checkNotNull(frame.canvas), size)', source)
        self.assertIn('this@drawWithContent.drawContent()', source)
        raster = source.rsplit('.drawWithContent {', 1)[1]
        self.assertNotIn('drawImage(checkNotNull(frame.bitmap))', raster)
        self.assertEqual(2, raster.count('drawContent()'))
        self.assertLess(raster.index('drawContent()'), raster.index('draw(this, layoutDirection'))
        self.assertIn('drawImage(pixels, topLeft = Offset(0f, size.height - pixels.height)', source)
        self.assertIn('size.height / frame.exitStartHeight', source)
        self.assertIn('frame.targetHeight = child.height', source)
        self.assertIn('var targetHeight by mutableIntStateOf(0)', source)
        self.assertIn('if (frame.targetHeight > 0 && width > 0 && height > 0)', raster)
        self.assertIn('frame.visualRevision', source)
        for forbidden in ('delay(', 'finishSubmission', 'delete(', 'clearDraft', 'LaunchedEffect', 'rememberGraphicsLayer', 'toImageBitmap', 'launch('):
            self.assertNotIn(forbidden, source)
        composer = (SRC / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        self.assertLess(composer.index('ComposerAttachmentExit {'), composer.index('attachmentContent()'))
        self.assertLess(composer.index('attachmentContent()'), composer.index('key(fieldGeneration, fieldEditingKey) {'))

    def test_send_and_append_share_a_draw_only_draft_exit(self):
        chat = SRC / 'ui/screens/chat/conversation'
        composer = (chat / 'ChatComposer.kt').read_text()
        click = composer.split('ChatIconButton(primaryIcon, primaryLabel, {', 1)[1].split('}, Modifier.size(32.dp)', 1)[0]
        capture = click.index('if (!editing) textExit.submit(state, references)')
        self.assertLess(click.index('else if (!textAction) controlActions.onPrimaryTap()'), capture)
        for dispatch in ('actions.onSend(state.text)', 'actions.onSupplement(state.text)'):
            self.assertLess(capture, click.index(dispatch))
        self.assertLess(composer.index('textExit.outgoing('), composer.index('key(fieldGeneration, fieldEditingKey)'))
        self.assertIn('val hideHeld = exitEditor != null && state.text.isEmpty()', composer)
        self.assertIn('.then(outgoingText?.draw ?: Modifier)', composer)
        text = (chat / 'ComposerTextExit.kt').read_text()
        self.assertIn('state.draftOwnerKey == frame.owner', text)
        self.assertLess(text.index('if (!current || state.text.isNotEmpty())'), text.index('LaunchedEffect(frame)'))
        self.assertIn('drawText(layout,', text)
        self.assertIn('alpha = 1f - fraction', text)
        for source in (text, (chat / 'ComposerAttachmentExit.kt').read_text()):
            self.assertIn('tween(180, easing = FastOutSlowInEasing)', source)
            self.assertIn('ComposerExitLift.toPx()', source)
            for forbidden in ('BasicTextField(', 'onTextChange(', 'delay('):
                self.assertNotIn(forbidden, source)

    def test_software_attachment_raster_uses_shader_free_fallbacks(self):
        source = (SRC / 'ui/screens/chat/conversation/ComposerAttachmentExit.kt').read_text()
        subtree = source.rsplit('CompositionLocalProvider(', 1)[1]
        self.assertIn('LocalComposerAttachmentVisualChange provides changed', subtree)
        self.assertIn('LocalSquircleEnabled provides false', subtree)
        self.assertIn('content = content', subtree)

    def test_ready_images_use_asset_identity_without_weakening_operation_keys(self):
        source = (SRC / 'ui/screens/chat/attachments/ImageAttachments.kt').read_text()
        strip = source.split('testTag("image_attachments_strip")', 1)[1].split('if (trailingChips != null)', 1)[0]
        self.assertIn('items(state.items.size, key = { index -> (state.items[index] as? ImageAttachmentItem.Ready)?.attachment?.id ?: state.items[index].key.id })', strip)
        self.assertIn('state.canRemove(item.key)', strip)
        self.assertIn('PreviewResult.Loading, item.attachment, maxEdge, attempt', source)
        self.assertIn('actions.onRemove(item.key)', source)

    def test_media_decode_refreshes_exit_raster_and_gallery_remains_separate(self):
        for name in ('ImageAttachments.kt', 'VideoAttachments.kt'):
            source = (SRC / 'ui/screens/chat/attachments' / name).read_text()
            self.assertIn('ObserveComposerAttachmentVisual(result)', source)
        activity = (SRC / 'MainActivity.kt').read_text()
        prepare = activity.split('private fun prepareMessageMedia()', 1)[1].split('private var toolPresentations', 1)[0]
        self.assertIn('imageHost.historyLoader !== loader', prepare)
        self.assertIn('if (snapshot != null) messageMediaSnapshot = snapshot', prepare)
        self.assertNotIn('userMessageEntrance', prepare)
        self.assertNotIn('prepareMessageThumbnails', prepare)

    def test_history_indexes_image_bindings_without_opening_originals(self):
        source = (SRC / 'ControllerMessageMedia.kt').read_text()
        capture = source.split('    fun capture(', 1)[1].split('    fun openOriginal(', 1)[0]
        self.assertIn('if (owner == block.reference.owner)', capture)
        self.assertNotIn('resolver.read(', capture)
        self.assertNotIn('MessageImageResolver', source)
        controller = (SRC / 'ChatController.kt').read_text()
        projection = controller.split('internal fun messageMediaProjection(', 1)[1].split('internal fun openMessageVideoOriginal(', 1)[0]
        self.assertIn('val media = ControllerMessageMedia(database, videoAttachments.store)', projection)
        self.assertIn('if (probe == null) media.capture(conversation, owners, cancelled)', projection)
        self.assertIn('media.capture(conversation, owners, cancelled)', projection.split('VisitProbe.Work.GALLERY)', 1)[1])
        viewer = (SRC / 'ChatMediaPreviewBridge.kt').read_text()
        image_entry = viewer.split('is MessageContentUi.Image -> {', 1)[1].split('is MessageContentUi.Video', 1)[0]
        self.assertNotIn('snapshot', image_entry)
        self.assertIn('image.expectedOwner != image.reference.owner', image_entry)
        self.assertIn('image.expectedOwner.conversationId != lease.conversation', image_entry)
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('val publishedTurns = chatState.turns', activity)
        self.assertIn('val archived = archive?.mediaTurns(prefix).orEmpty()', activity)
        self.assertIn('val galleryKey = rememberGalleryCandidates(publishedTurns, galleryOpen)', activity)
        self.assertIn('messageMediaSequence(archived)', activity)
        self.assertIn('bindChatMediaGallery(galleryKey, mediaLease, bindings, pageImageLoader, archivedMedia)', activity)
        self.assertIn('val current = messageMediaSequence(turns)', viewer)
        self.assertIn('bindChatMediaGallery(current, lease, snapshot, displayLoader, messageMediaSequence(archived))', viewer)
        self.assertIn('val visible = if (archived.isEmpty()) current else archived + current', viewer)
        self.assertIn('if (lease == null || !lease.isOpen()', viewer.split('internal fun bindChatMediaGallery(', 1)[1])
        self.assertIn('snapshot?.takeIf { it.conversation.value == lease.conversation }?.binding(video)', viewer)
        self.assertIn('}.distinctBy { it.key }', viewer)
        self.assertIn('tailMedia?.withBindings(indexedBindings)', activity)
        self.assertIn('lease.loadDisplay(image, edge.coerceIn(1, 4096))', viewer)
        self.assertIn('lease.openImageOriginal(image)', viewer)
        host = (SRC / 'ImageChatHost.kt').read_text()
        self.assertIn('decodeMessageMediaDisplay(controller.messageImageResolver(', host)
        self.assertIn('messageImageResolver(ConversationId(checkNotNull(conversation))).read(owner, reference)', host)


class MediaSubmissionHandoffContract(unittest.TestCase):
    def test_display_submission_does_not_grant_send_cancel_or_runtime_authority(self):
        root = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
        composer = (root / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        model = (root / 'ui/screens/chat/conversation/ChatScreenModels.kt').read_text()
        host = (root / 'ImageChatHost.kt').read_text()
        main = (root / 'MainActivity.kt').read_text()
        self.assertIn('val mediaSubmitting = state.mediaSubmissionKey != null', composer)
        self.assertIn('val primaryEnabled = !needsParameters && (pendingSendControl || !mediaSubmitting &&', composer)
        self.assertIn('mediaSubmitting -> "发送"', composer)
        self.assertNotIn('mediaSubmitting -> "正在发送"', composer)
        self.assertNotIn('media-send-pending', composer)
        self.assertIn('if (mediaSubmitting) return@ChatIconButton', composer)
        self.assertIn('mediaSubmissionKey == null', model)
        self.assertIn('target.submissionVisualKey = frozen.identity.assistantId.value', host)
        finish = host.split('private fun finish(', 1)[1].split('private fun cancelTransient', 1)[0]
        self.assertLess(finish.index('outstanding--'), finish.index('target.submissionVisualKey = null'))
        self.assertLess(finish.index('settled(result, attempt.text)'), finish.index('target.submissionVisualKey = null'))
        image = main.split('private fun settleImageReceipt(', 1)[1].split('private val streamingHistoryRefresh', 1)[0]
        self.assertLess(image.index('controlOwner = controller.activeFor('), image.index('return { loadAcceptedHistory'))
        self.assertNotIn('publishChat()', image)
        published = finish.index('changed()')
        self.assertLess(finish.index('target.submissionVisualKey = null'), published)
        self.assertLess(published, finish.index('afterPublish?.invoke()'))
        video = main.split('private fun settleRetainedVideoReceipt()', 1)[1].split('// A mount', 1)[0]
        self.assertLess(video.index('controlOwner = controller.activeFor('), video.index('publishChat(); loadAcceptedHistory'))


    def test_background_preview_uses_route_ownership_and_video_cover_keeps_validation(self):
        host = (ROOT / "app/src/main/kotlin/app/daiyu/android/ui/media/ChatMediaPreviewHost.kt").read_text()
        self.assertIn("LocalPageInputOwned.current", host)
        self.assertIn("remember(previewOwner)", host)
        self.assertNotIn("LaunchedEffect(pageActive) { if (!pageActive)", host)
        self.assertNotIn("selection?.takeIf { pageActive }", host)
        controller = (ROOT / "app/src/main/kotlin/app/daiyu/android/ChatController.kt").read_text()
        section = controller[controller.index("internal fun messageVideoThumbnail"):controller.index("private fun <T> imageRead")]
        self.assertLess(section.index("require(video.expectedOwner.conversationId == conversation.value && video.expectedOwner == video.reference.owner)"),
                        section.index("messageVideoCovers.load("))
        self.assertLess(section.index("messageVideoCovers.load("), section.index(".openOriginal("))
        self.assertIn("openMessageVideoOriginal", controller)
        cache = (ROOT / "app/src/main/kotlin/app/daiyu/android/media/video/VideoThumbnailCache.kt").read_text()
        self.assertIn("32L * 1024 * 1024", cache)
        self.assertIn("videoDigest(it) != digest", cache)

    def test_inline_prefetch_matches_list_resolution_and_keeps_window_intersections(self):
        conversation = SRC / 'ui/screens/chat/conversation'
        listing = (conversation / 'ChatMessageList.kt').read_text()
        self.assertIn('loadMessageVideo(block.video, loader, CHAT_INLINE_VIDEO_EDGE)', listing)
        self.assertIn('loadMessageImage(block.image, loader, CHAT_INLINE_IMAGE_EDGE)', listing)
        content = (conversation / 'MessageContent.kt').read_text()
        self.assertIn('loadMessageImage(image, loader, CHAT_INLINE_IMAGE_EDGE)', content)
        self.assertIn('loadMessageVideo(video, loader, CHAT_INLINE_VIDEO_EDGE)', content)
        self.assertIn('for (distance in 1..MEDIA_LOOKAHEAD_ROWS)', listing)
        self.assertIn('mediaAt(at(distance, !newer))', listing)
        self.assertIn('this is MessageContentUi.Image || this is MessageContentUi.Video', content)
        self.assertIn('prefetch.update(missing, visible)', listing)
        scheduler = (conversation / 'MessageVideoThumbnailPrefetch.kt').read_text()
        self.assertIn('item in visible && !job.isCompleted', scheduler)
        self.assertIn('distinct().take(MAX_PENDING).toSet()', scheduler)
        self.assertIn('jobs.keys.filter { it !in wanted }', scheduler)
        self.assertIn('jobs.getOrPut(item)', scheduler)

    def test_inline_video_shares_warm_pixels_and_keeps_explicit_cover_failure(self):
        host = (SRC / 'ImageChatHost.kt').read_text()
        cache = host.split('private val videoThumbnails =', 1)[1].split('private val videoThumbnailLocks', 1)[0]
        self.assertIn('VideoThumbnail>(16 * 1024 * 1024)', cache)
        self.assertIn('value.bitmap.asAndroidBitmap().allocationByteCount', cache)
        load = host.split('override suspend fun loadVideo(', 1)[1].split('override fun cached(owner:', 1)[0]
        self.assertLess(load.index('lock.withLock'), load.index('videoThumbnails.get(ref)'))
        self.assertLess(load.index('retained.bitmap'), load.index('controller.messageVideoThumbnail('))
        self.assertIn('videoThumbnails.remove(ref)', load)
        content = (SRC / 'ui/screens/chat/conversation/MessageContent.kt').read_text()
        video = content.split('internal fun MessageVideo(', 1)[1].split('internal fun rememberWorkflowItem', 1)[0]
        self.assertNotIn('视频加载中', video)
        self.assertIn('result === MessageImageLoadResult.Unavailable', video)
        self.assertIn('视频封面不可用', video)
        self.assertIn('openPreview(messageVideoPreviewKey(video))', video)

if __name__ == '__main__':
    unittest.main()
