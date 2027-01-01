"""检查侧栏图片能力与可见性的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


class ImageSidebarVisibilityContract(unittest.TestCase):
    def test_sidebar_retains_thumbnails_only_while_chat_is_retained(self):
        source = (SRC / "MainActivity.kt").read_text()
        opening = source.split("private fun openSidebar()", 1)[1].split("private fun dismissSidebar()", 1)[0]
        self.assertIn('keepThumbnails = retainsChatThumbnails(retainedPage)', opening)
        self.assertIn("imageHost.setVisible(false, selected?.id?.value,", opening)
        self.assertIn("speechHost.setVisible(false)", opening)

    def test_only_chat_and_its_covering_sheets_retain_thumbnails(self):
        source = (SRC / "MainActivity.kt").read_text()
        media = source.split('ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROUTE_MEDIA) {', 1)[1].split('retainedPageState = value', 1)[0]
        self.assertIn('imageHost.setVisible(value == "chat" && !sidebarVisible, selected?.id?.value, '
                      'keepThumbnails = retainsChatThumbnails(value))', ' '.join(media.split()))
        self.assertIn('private fun retainsChatThumbnails(page: String): Boolean = when (page) {\n'
                      '        "chat", "context-management", "history-search", "browser" -> true\n'
                      '        else -> false', source)
        dismissing = source.split("private fun dismissSidebarState()", 1)[1].split("private fun dismissSidebar()", 1)[0]
        self.assertIn('imageHost.setVisible(retainedPage == "chat", selected?.id?.value,\n'
                      '            keepThumbnails = retainsChatThumbnails(retainedPage))', dismissing)
        self.assertNotIn("keepThumbnails = true", source)

    def test_interaction_end_does_not_clear_or_renew_the_thumbnail_loader(self):
        source = (SRC / "ImageChatHost.kt").read_text()
        transition = source.split("fun setVisible(", 1)[1].split("private fun renewPreviews", 1)[0]
        self.assertIn("val showThumbnails = value || keepThumbnails", transition)
        self.assertIn("thumbnailsVisible == showThumbnails", transition)
        interactive = transition.split("if (interactionEnded) {", 1)[1].split("        }", 1)[0]
        self.assertIn("cancelTransient(session)", interactive)
        self.assertNotIn(".attempt?.cancel(", transition)
        self.assertNotIn("lease.close()", interactive)
        self.assertNotIn("historyLoader =", interactive)
        self.assertIn("if (thumbnailsChanged && showThumbnails)", transition)
        self.assertIn("if (!showThumbnails) { lease.close(); historyLoader = null }", transition)

    def test_hidden_chat_keeps_only_an_already_submitted_current_image_send(self):
        host = (SRC / "ImageChatHost.kt").read_text()
        send = host.split("pauseControl: ChatController.ComposerSendPause?", 1)[1].split("fun captureMixed", 1)[0]
        start, route = send.split("io.launch {", 1)
        self.assertIn("closed || !visible || busy", start)
        self.assertLess(start.index("target.attempt = attempt"), start.index("if (!persist())"))
        admission = route.split("withContext(Dispatchers.Main)", 1)[1].split("attempt.handle = controller.sendImages", 1)[0]
        self.assertNotIn("visible", admission)
        for guard in ("attempt.cancelled", "target.abandoned", "closed", "session !== target",
                      "target.attempt !== attempt", "!stillCurrent()", "route?.actual?.imageInputSupported != true"):
            self.assertIn(guard, admission)
        self.assertEqual(1, route.count("controller.sendImages("))
        self.assertIn("attempt.cancel(ImageSendCancellationSource.STOP_BUTTON)", host)
        self.assertIn("abandon(session, ImageSendCancellationSource.EDITOR_ENTER)", host)
        self.assertIn("abandon(session, ImageSendCancellationSource.HOST_CLOSED)", host)
        self.assertIn("target.attempt?.cancel(source)", host)

    def test_originals_and_thumbnails_have_independent_revocation(self):
        source = (SRC / "ImageChatHost.kt").read_text()
        media = source.split("private fun renewMediaPreviews(", 1)[1].split("fun syncConversation", 1)[0]
        self.assertIn("mediaPreviews?.close()", media)
        self.assertIn("if (visible && !closed) PreviewLease(controller, conversation) else null", media)
        actions = source.split("fun actions(launch:", 1)[1].split("    fun send(", 1)[0]
        for guard in ("val previewLease = mediaPreviews", "visit == generation", "session === target",
                      "current() && image.owner == target.owner",
                      "target.attachments.state.value.ready.any { it.attachment == image }"):
            self.assertIn(guard, actions)
        draft = source.split("suspend fun openDraftOriginal(", 1)[1].split("suspend fun openImageOriginal", 1)[0]
        self.assertIn("owner == image.owner && (conversation == null || owner.conversationId == conversation)", draft)
        history = source.split("private fun imageAuthority(", 1)[1].split("suspend fun loadDisplay", 1)[0]
        self.assertIn("conversation != null", history)
        self.assertIn("image.reference.owner == image.expectedOwner", history)
        self.assertNotIn("historyLoader =", media)
        close = source.split("    fun close() {", 1)[1].split("    private fun attach", 1)[0]
        self.assertIn("thumbnailsVisible = false", close)
        self.assertIn("lease.close(); mediaPreviews?.close()", close)
        self.assertIn("historyLoader = null; mediaPreviews = null", close)

    def test_owner_cancellation_guards_and_real_host_regressions_remain(self):
        loader = (SRC / "ui/screens/chat/conversation/MessageImageLoader.kt").read_text()
        host = (SRC / "ImageChatHost.kt").read_text()
        self.assertIn("image.expectedOwner != image.reference.owner", loader)
        self.assertIn("throw cancelled", loader)
        self.assertIn('bitmap.recycle(); throw CancellationException("Image page left")', host)
        regression = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ImageChatHostActivityTest.kt").read_text()
        for check in ("testSidebarKeepsHistoryImageAndLoaderAcrossRepeatedOpenAndDismiss",
                      "testCompressionSheetKeepsHistoryThumbnailWithoutOriginalPreviewLease",
                      "testHistorySearchKeepsHistoryThumbnailWithoutOriginalPreviewLease",
                      "testBrowserSheetKeepsHistoryThumbnailWithoutOriginalPreviewLease",
                      "testRealPageExitRevokesThumbnailRetainedWhileSidebarWasOpen",
                      "assertSame(loader, host().historyLoader)", "assertFalse(media.isOpen())",
                      'node("drawer-dock-settings").performClick()', "assertFalse(pickerOpened)",
                      "loader.load(image.expectedOwner, image.reference, 128)",
                      "testDraftPreviewOriginalsAreExactOwnerScopedAndRevokedWithoutSending",
                      "assertSame(thumbnails, host().draftLoader)", "actions.openOriginal(image)"):
            self.assertIn(check, regression)


if __name__ == "__main__":
    unittest.main()
