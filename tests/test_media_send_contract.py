"""Source wiring guards for quiet single-click media submission."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


class MediaSendContract(unittest.TestCase):
    def test_return_cleanup_checks_pending_owners_without_nested_session_scans(self):
        host = (SRC / 'VideoChatHost.kt').read_text()
        retry = host.split('fun retryCleanup()', 1)[1].split('private fun reconcile(', 1)[0]
        self.assertIn('recoveringOwners.toList().forEach(::reconcile)', retry)
        self.assertIn('if (it.pendingDeletes.isEmpty()) null else it.owner', retry)
        lookup = retry.split('private fun session(owner:', 1)[1]
        self.assertNotIn('sessions.values', lookup)
        for slot in ('owner.conversationId', 'null'):
            self.assertIn('sessions[' + slot + ']?.takeIf { it.owner == owner }', lookup)

    def test_empty_video_visit_does_not_rebuild_the_page_but_pending_media_keeps_live_snapshot(self):
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('val draftVideos by retainedComposerVideoState { videoHost.state }', host)
        self.assertIn('derivedStateOf(structuralEqualityPolicy()) { videoComposerControls?.blocked == true }', host)
        page = host.split('val images by imageHost.session.attachments.state.collectAsStateWithLifecycle()', 1)[1]
        self.assertIn('if (images.items.isNotEmpty() || chatState.submissionPreview != null ||', page)
        self.assertIn('chatState.acceptedMediaPreviews.isNotEmpty()) videoHost.state else draftVideos', page)
        self.assertIn('val canSendMedia = videos != null && mediaCanSend(images, videos)', page)
        self.assertIn('if (hasVideos) !canSendMedia else emptyVideoBlocked', page)
        self.assertIn('images, videos, mediaLease)', page)
        self.assertIn('videoComposerControls?.blocked != true && !imageHost.busy && !videoSending', host)

    def test_video_picker_receiver_outlives_paused_composer_but_not_route_owner(self):
        activity = (SRC / "MainActivity.kt").read_text()
        route = activity.split('if (retainedPage == "chat" && !sidebarVisible) {', 1)[1].split('androidx.activity.compose.BackHandler', 1)[0]
        self.assertIn('DisposableEffect(videoHost, this@MainActivity, selected?.id, editorGeneration)', route)
        self.assertIn('VideoPickerBinding(videoHost, activityResultRegistry)', route)
        self.assertIn('picker.close()', route)
        self.assertIn('pickerBinding = picker', activity)
        self.assertIn('composerAttachments = { if (routeActive && !sidebarVisible)', activity)
        ui = (SRC / "ui/screens/chat/attachments/VideoAttachments.kt").read_text()
        self.assertIn('pickerBinding: VideoPickerBinding? = null', ui)
        self.assertIn('if (pickerBinding == null) picker.close()', ui)
        test = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/TextSendActivityTest.kt").read_text()
        success = test.split('fun testSuccessfulVideoPickerResultsSurvivePausedComposerDisposal()', 1)[1].split('fun testFirstTextAcceptance', 1)[0]
        for needle in ('awaitHomeWindowSettled', 'mainClock.advanceTimeBy', 'dispatchResult(requestCode, Activity.RESULT_OK, result)',
                       'else clipData =', 'data = uri', 'VideoHostDraftStore', 'openOriginal', 'fixture.opens.get()'):
            self.assertIn(needle, success)
        self.assertNotIn('host.picked(', success)

    def test_picture_send_diagnostics_separate_receipt_from_projection(self):
        activity = (SRC / "MainActivity.kt").read_text()
        host = (SRC / "ImageChatHost.kt").read_text()
        entrance = (SRC / "ui/screens/chat/conversation/UserMessageEntrance.kt").read_text()
        send = activity.split('private fun sendImageDraft', 1)[1].split('private fun settleImageReceipt', 1)[0]
        self.assertLess(send.index('Code.IMAGE_SEND_TAP'), send.index('imageHost.send('))
        finish = host.split('private fun finish(target:', 1)[1].split('private fun cancelTransient', 1)[0]
        self.assertLess(finish.index('Code.IMAGE_SEND_RECEIPT_DELIVERED'), finish.index('controller.confirmImageReceipt'))
        self.assertLess(finish.index('target.submissionVisualKey = null'), finish.index('Code.IMAGE_SEND_FENCE_RELEASED'))
        self.assertIn('trackImageSend(receipt.revision, receipt.assistantId.value)', activity)
        self.assertIn('it is ChatTurnUi.User && it.id == entry.messageId', activity)
        self.assertIn('visibleControlOwner == imageAssistantKey && !imageControlReported', entrance)
        self.assertIn('Code.IMAGE_SEND_ROW_PROJECTED, count = revision', entrance)
        self.assertIn('Code.IMAGE_SEND_RUN_CONTROL_PROJECTED, count = revision', entrance)

    def test_normal_picture_send_has_no_preparation_controls_or_status(self):
        activity = (SRC / "MainActivity.kt").read_text()
        self.assertNotIn('"取消图片准备"', activity)
        self.assertNotIn('"正在核实图片发送结果"', activity)
        attachments = (SRC / "ui/screens/chat/attachments/ImageAttachments.kt").read_text()
        self.assertNotIn('"image_attachments_submitting"', attachments)
        self.assertIn('"image-host-unknown"', activity)
        self.assertIn("imageHost.canRecover", activity)

    def test_video_single_click_keeps_unknown_and_duplicate_send_gates(self):
        ui = (SRC / "ui/screens/chat/attachments/VideoAttachments.kt").read_text()
        self.assertNotIn("VideoConfirmation", ui)
        self.assertNotIn('"video_attachments_confirmation"', ui)
        self.assertIn("host.submit(text.text, state)", ui)
        self.assertIn("state.fenced && !state.submitting && !state.recovering", ui)
        host = (SRC / "VideoChatHost.kt").read_text()
        self.assertIn("target.submitting = true", host)
        unknown = host.split("if (receipt.outcome == VideoDraftOutcome.UNKNOWN)", 1)[1].split("return true", 1)[0]
        self.assertIn("target.submitting = false", unknown)
        self.assertIn("videoReceiptMatches(request, receipt)", host)

    def test_thumbnail_handoff_is_bounded_and_failed_validation_revokes_cache(self):
        host = (SRC / "ImageChatHost.kt").read_text()
        self.assertIn("controller.confirmImageReceipt(frozen, result)", host)
        self.assertIn("lease.acceptedThumbnails(result)", host)
        self.assertIn("lease.installAcceptedThumbnails(thumbnails)", host)
        image_cache = host.split("private val messageThumbnails =", 1)[1].split("private val messageThumbnailLocks", 1)[0]
        self.assertIn("ImageThumbnail>(24 * 1024 * 1024)", image_cache)
        self.assertIn("value.bitmap.asAndroidBitmap().allocationByteCount", image_cache)
        self.assertIn("it.width <= maxEdge && it.height <= maxEdge", host)
        self.assertIn("messageThumbnails.remove(ref)", host)
        self.assertIn("draftThumbnails.evictAll(); messageThumbnails.evictAll()", host)
        conversation = SRC / "ui/screens/chat/conversation"
        loader = (conversation / "MessageImageLoader.kt").read_text()
        self.assertIn("const val CHAT_INLINE_IMAGE_EDGE = 384", loader)
        ui = (conversation / "MessageContent.kt").read_text()
        self.assertIn("loader.cached(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)", ui)
        self.assertIn("loadMessageImage(image, loader, CHAT_INLINE_IMAGE_EDGE)", ui)

    def test_display_window_retires_old_gallery_and_equal_key_cannot_clear_new_request(self):
        source = (SRC / "MainActivity.kt").read_text()
        retire = source.split("private fun retireMessageMedia()", 1)[1].split("private fun prepareMessageMedia()", 1)[0]
        for field in ("messageMediaRead", "messageMediaRequested", "messageMediaRequestedLoader",
                      "messageMediaKey", "messageMediaPreparedLoader", "messageMediaSnapshot"):
            self.assertLess(retire.index(field + " = null"), retire.index("previous?.cancel()"))
        prepare = source.split("private fun prepareMessageMedia()", 1)[1].split("private var toolPresentations", 1)[0]
        self.assertLess(prepare.index("retireMessageMedia()"), prepare.index("val key = currentMessageMediaKey()"))
        self.assertLess(prepare.index("messageMediaRead = task"), prepare.index("task.start()"))
        self.assertIn("messageMediaRequested === key", prepare.split("finally {", 1)[1])

    def test_retained_media_display_is_scoped_and_refresh_requires_exact_key_and_lease(self):
        source = (SRC / "MainActivity.kt").read_text()
        prepare = source.split("private fun prepareMessageMedia()", 1)[1].split("private var toolPresentations", 1)[0]
        self.assertIn(
            "MessageMediaKey(selected?.id, controller.dataRevision, "
            "editorGeneration, messageMediaCommitRevision, currentShownWindow().owners.media)", source)
        self.assertIn("val owners = key.owners.mapTo(hashSetOf()) { it.value }", prepare)
        self.assertIn("controller.messageMediaProjection(id, owners)", prepare)
        self.assertIn(
            "if (messageMediaSnapshot?.conversation != key.conversation || "
            "messageMediaKey?.data != key.data)\n"
            "            messageMediaSnapshot = null", prepare)
        admission = prepare.split("val snapshot = try", 1)[1].split("if (snapshot != null) messageMediaSnapshot = snapshot", 1)[0]
        for guard in ("!activityUsable()", "currentMessageMediaKey() != key", "messageMediaRequested !== key", "displayWindow != null",
                      "if (imageHost.historyLoader !== loader) return@launch"):
            self.assertIn(guard, admission)
        self.assertIn("return@launch", admission)
        self.assertLess(admission.index("imageHost.historyLoader !== loader"), admission.index("messageMediaKey = key"))
        self.assertIn("messageMediaPreparedLoader = loader", admission)
        self.assertIn("messageMediaRequestedLoader === loader", prepare)
        self.assertIn("if (snapshot != null) messageMediaSnapshot = snapshot", prepare)
        self.assertIn("It does not gate saved bubbles.", prepare)

    def test_cloud_checks_include_video_host_and_exact_media_device_scope(self):
        workflow = (ROOT / ".github/workflows/media-inline-checks.yml").read_text()
        self.assertIn("--tests '*VideoChatHostTest'", workflow)
        self.assertIn("--tests '*ToolReceiptSourceTest'", workflow)
        self.assertIn("test_media_send_contract.py", workflow)
        smoke = (ROOT / "scripts/smoke_boot.sh").read_text()
        self.assertIn('media_send_only = command_for("", os.environ)[1] == "media-send-targeted"', smoke)
        self.assertIn("media_send_sources if media_send_only", smoke)
        discovery = next(line for line in smoke.splitlines() if 'discovery_scope="targeted" if ' in line)
        self.assertIn("media_send_only", discovery.split(' else "full"', 1)[0].split(" if ", 1)[1].split(" or "))

    def test_video_capability_probe_falls_back_to_files_and_preserves_reasoning(self):
        controller = (SRC / "ChatController.kt").read_text()
        send = controller.split("val hasVideoFiles =", 1)[1].split("val preparedContext =", 1)[0]
        self.assertIn("videoAttempt?.prepareFiles", send)
        self.assertIn("messageVideoFiles.preflight", send)
        self.assertNotIn("ReasoningEffort.OFF", send)
        self.assertIn("canProbeNativeVideo(requestProvider, videoInventory)", send)
        self.assertIn("fetchSavedVideoEvidence(requestProvider, epoch", send)
        self.assertIn("session.authorize(proof)", send)
        self.assertIn("if (hasVideoFiles && nativeVideo == null)", send)
        self.assertIn("ReasoningRequestPolicy.freeze", send)
        self.assertIn("nativeVideo.first.bindOwner(realOwner)", controller)
        self.assertIn("nativeVideo?.first?.accepted", controller)
        policy = (SRC / "model/videos/VideoRequestPolicy.kt").read_text()
        self.assertNotIn("disableReasoning", policy)
        self.assertIn("ReasoningRequestPolicy.validate", policy)
        route = (SRC / "ControllerVideoNativeRoute.kt").read_text()
        for expected in ("ProviderProtocol.RESPONSES", "OpenRouterVideoCapability.ENDPOINT", "videos.sumOf", "VideoRequestPolicy.preflight"):
            self.assertIn(expected, route)
        self.assertIn("messageVideoFiles.wrap(delegate, requestProvider", controller)
        ordinary = controller.split("val ordinaryRun =", 1)[1].split("val prepared = try", 1)[0]
        self.assertNotIn("video", ordinary)
        self.assertIn("--tests '*ControllerVideoFilesTest'", (ROOT / ".github/workflows/media-inline-checks.yml").read_text())

    def test_video_file_admission_records_route_invalidation_before_any_workspace_write(self):
        controller = (SRC / "ChatController.kt").read_text()
        invalidate = controller.split("internal fun invalidateVideo(", 1)[1].split("private fun invalidateVideoConfiguration", 1)[0]
        self.assertLess(invalidate.index("it.videoRouteEpoch == previousEpoch"), invalidate.index("it.videoRequired"))
        admission = controller.split("if (hasVideoFiles && nativeVideo == null) preparedVideoPlan = try {", 1)[1].split("val videoPlan = preparedVideoPlan", 1)[0]
        self.assertIn("DiagnosticEvent.VIDEO_FILES_ROUTE_STALE to token.videoRouteInvalidation?.event", admission)
        self.assertIn("preparationCancelled(token) -> DiagnosticEvent.VIDEO_FILES_ADMISSION_CANCELLED", admission)
        self.assertIn("videoFilesFailureStage = admissionFailure.first", admission)
        self.assertIn("admissionFailure.second?.let { diagnostics?.recordAsync(it) }", admission)
        self.assertIn("diagnostics?.recordAsync(videoFilesFailureStage)", admission)
        self.assertLess(admission.index('error("video_files_admission_rejected")'), admission.index("prepareFiles("))
        self.assertLess(admission.index("prepareFiles("), admission.index("messageVideoFiles.preflight("))

    def test_local_video_manifest_is_not_native_video_upload_or_android_frame_extraction(self):
        source = (SRC / "ControllerVideoFiles.kt").read_text()
        for expected in ("assets.openOriginal", "ATOMIC_MOVE", "ref.sha256", "Linux 路径:",
                         "当前已选 Linux 环境", "不要切换 Linux 后端", "withAppendedUserText"):
            self.assertIn(expected, source)
        self.assertNotIn("data:video/", source)
        self.assertNotIn("MediaMetadataRetriever", source)
        self.assertNotIn("OpenRouterVideoCapability", source)

    def test_video_reopens_validate_logical_order_but_freeze_physical_owners(self):
        for name in ("ControllerVideoFiles.kt", "ControllerVideoHistory.kt"):
            source = (SRC / name).read_text()
            self.assertIn('val full = normalized(source) == normalized(expected)', source)
            self.assertLess(source.index('matchesCompactedRunHistory(db, parent, source)'), source.index('check(authorized)'))
            self.assertLess(source.index('check(authorized)'), source.index('else retainedVideoModelRows(source)'))
            self.assertIn('if (full) physicalVideoHistoryCopy(ModelHistory.project(expected)', source)
            self.assertIn('MessageHistory.expand(rows).flatMap { it.inlineVideoInputs() }', source)
            self.assertIn("supplied.validate(provider.asModelSettings(), provider.protocol, provider.imageInputSupported, source)", source)
        authorization = (SRC / "ControllerCompactedHistory.kt").read_text()
        for required in ('SQLiteRuntimeStore.readCheckpointSnapshot(db, parent.id.value)',
                         'checkpoint.message.status != RunStatus.RUNNING',
                         'c.getString(3) == RunStatus.RUNNING.name',
                         'row.runId.value != summaryId', 'row.blocks.size != 1',
                         'SummaryCheckpoint.unframe(text.text) != null',
                         'hasTrustedSummary && normalized(raw) == normalized(checkpoint.history)',
                         'check(MessageHistory.expand(result) == logical)'):
            self.assertIn(required, authorization)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/storage/MessageVideoDatabaseTest.kt').read_text()
        for required in ('testCompactedHistoryRequiresExactLiveCheckpointAndTrustedSummaryWithoutWriting',
                         'history.reversed()', 'history.dropLast(1)', 'forged evidence',
                         'different-run', 'assertEquals(before, snapshot())', 'invalidSummaries.forEach'):
            self.assertIn(required, regression)
        files = (ROOT / "app/src/test/kotlin/app/daiyu/android/ControllerVideoFilesTest.kt").read_text()
        self.assertIn("queuedSegmentsFreezeTheirPhysicalOwnerAndKeepExactExpandedOrder", files)
        self.assertIn("logical.dropLast(1)", files)
        self.assertIn("logical.reversed()", files)
        self.assertIn("it.copy(createdAt = 9999L)", files)
        native = (ROOT / "app/src/test/kotlin/app/daiyu/android/ControllerVideoSendingTest.kt").read_text()
        self.assertIn("nativeVideoReopensExpandedQueuedSegmentsUsingTheVerifiedPhysicalOwner", native)

    def test_video_frame_temporary_files_use_linux_tmp_and_cleanup_only_analysis_outputs(self):
        source = (SRC / "ControllerVideoFiles.kt").read_text()
        manifest = source.split("val manifest = buildString", 1)[1].split("row.copy(blocks", 1)[0]
        for expected in ("当前 Linux 环境的包管理器安装", "Linux /tmp", "本次分析新建的独立临时目录",
                         "mktemp -d /tmp/daiyu-video-XXXXXX", "完成分析后，立即删除", "失败或取消时也要清理",
                         "不能在图片读取完成前删除", "不得清空整个 /tmp", "不得删除输入视频原件",
                         ".daiyu-video-inputs 中的原视频副本", "其他任务、用户的文件"):
            self.assertIn(expected, manifest)
        self.assertNotIn("及其已有工具", manifest)

    def test_local_video_and_image_tool_share_timestamped_grid_first_guidance(self):
        manifest = (SRC / "ControllerVideoFiles.kt").read_text().split("val manifest = buildString", 1)[1].split("row.copy(blocks", 1)[0]
        reader = (SRC / "integration/tools/RunCommandTools.kt").read_text().split('ToolDefinition("read_image", 1,', 1)[1].split("CAPABILITY,", 1)[0]
        guidance = (SRC / "media/video/VideoFrameGuidance.kt").read_text()
        self.assertIn("append(VIDEO_FRAME_GUIDANCE)", manifest)
        self.assertIn("VIDEO_FRAME_GUIDANCE", reader)
        for expected in ("按时间顺序每 4～6 帧", "每格标注原视频时间戳", "每张拼图只调用一次 read_image",
                         "单独查看关键帧", "含整张拼图", "128 KiB", "超限时优先拆成更小的组"):
            self.assertIn(expected, guidance)
        self.assertIn("优先拆分拼图", (SRC / "terminal/TerminalRegistry.kt").read_text())

    def test_linux_frame_reader_is_owned_memory_only_and_attaches_actual_images(self):
        tool = (SRC / "integration/tools/RunCommandTools.kt").read_text()
        for expected in ('ToolDefinition("read_image", 1', 'registries["linux"]', "imageReceipt", "readLinuxTmpPng", "linux_terminal_exec_required_before_read_image"):
            self.assertIn(expected, tool)
        terminal = (SRC / "terminal/TerminalRegistry.kt").read_text()
        for expected in ("memoryOnly = true", "O_NOFOLLOW", "MAX_TMP_PNG_BYTES = 128 * 1024", "linux_tmp_png_python3_required", "linux_tmp_png_incomplete_frame"):
            self.assertIn(expected, terminal)
        self.assertIn("if (job.memoryOnly) return", terminal)
        controller = (SRC / "ChatController.kt").read_text()
        self.assertIn("screenToolImages.fileReceipt(realOwner.conversationId.value, realOwner.runId.value", controller)
        projection = (SRC / "model/ScreenToolImageInput.kt").read_text()
        for expected in ("NativeFileImage", "pendingCallIds", "consumed_read_image"):
            self.assertIn(expected, projection)

    def test_draft_video_uses_shared_fullscreen_player_and_orientation_controls(self):
        ui = (SRC / "ui/screens/chat/attachments/VideoAttachments.kt").read_text()
        self.assertIn("ChatMediaPreviewDialog(selection, onSaveDocument", ui)
        self.assertIn("host.openPreviewOriginal", ui)
        self.assertNotIn("封面预览（非视频播放）", ui)
        controls = (SRC / "ui/media/ChatMediaPreviewVideoControls.kt").read_text()
        for expected in ("chat-media-video-play-pause", "chat-media-video-progress", "chat-media-video-orientation",
                         "切换横屏", "切换竖屏"):
            self.assertIn(expected, controls)

    def test_legacy_draft_video_save_result_is_owned_by_route_not_preview_composition(self):
        source = (SRC / "ui/screens/chat/attachments/VideoPickerBinding.kt").read_text()
        save = source.split("fun savePreviewOriginal", 1)[1].split("override fun close", 1)[0]
        self.assertLess(save.index("item.openOriginal()"), save.index("launcher.launch(item.displayName)"))
        self.assertIn("ActivityResultContracts.CreateDocument(item.mimeType)", save)
        self.assertIn("result.await()", save)
        self.assertIn("saveScope.cancel()", source)
        self.assertIn("staged?.delete()", save)
