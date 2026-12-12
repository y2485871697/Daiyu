"""Guard live attachment input, shared preview and full-screen sheet bar behavior."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"


class AttachmentPreviewSystemBarsContract(unittest.TestCase):
    def test_sheet_draws_system_bar_background_before_forcing_full_window(self):
        text = (SRC / "ui/components/PreviewDialog.kt").read_text()
        effect = text.split("DisposableEffect(window, bottomSheet)", 1)[1].split("onDispose", 1)[0]
        sheet = effect.split("if (bottomSheet) {", 1)[1]
        self.assertLess(sheet.index("FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS"), sheet.index("setLayout("))
        self.assertIn("window?.setDimAmount(0f)", effect)
        self.assertIn("else window?.usePlatformDialogFade()", effect)
        self.assertIn(".windowInsetsPadding(WindowInsets.safeDrawing).imePadding()", text)
        fixture = (DEVICE / "PreviewDialogStatusBarActivityTest.kt").read_text()
        for value in ("testBottomSheetStatusBarUsesTheSameTranslucentScrimAsThePage", "FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS",
                      "Type.statusBars()", "captureScreenNode(viewport)", "listOf(statusY, pageY)",
                      "listOf(false, true)", "background.red * .75f", "closeOuter()"):
            self.assertIn(value, fixture)
        pixel_test = fixture.split("fun testBottomSheetStatusBarUsesTheSameTranslucentScrimAsThePage()", 1)[1].split("fun testNestedSheet", 1)[0]
        ordered = ("initiallyOpen = false", 'captureScreenNode(node("modal-page"))',
                   "background.red, pixel.red, .035f", "outerOpen.value = true",
                   'assertDialogWindowAndHostBars("modal-outer")', "captureScreenNode(viewport)",
                   "background.red * .75f, pixel.red, .035f")
        cursor = 0
        for token in ordered:
            cursor = pixel_test.index(token, cursor) + len(token)
        self.assertIn("activity.window.statusBarColor = background.toArgb()", fixture)
        self.assertIn("activity.window.navigationBarColor = background.toArgb()", fixture)
        self.assertIn('val expectedBar = if (android.os.Build.VERSION.SDK_INT >= 35) android.graphics.Color.TRANSPARENT', pixel_test)
        self.assertIn('else background.toArgb()', pixel_test)
        self.assertIn('assertEquals("Host status bar follows the platform edge-to-edge contract", expectedBar, activity.window.statusBarColor)', pixel_test)
        self.assertIn("visual-diagnostics/sheet-status-bars/$dark.png", pixel_test)
        self.assertIn("throw failure", pixel_test)

    def test_live_attachment_pixels_are_native_and_only_retiring_frames_use_raster(self):
        text = (SRC / "ui/screens/chat/conversation/ComposerAttachmentExit.kt").read_text()
        live = text.rsplit(".drawWithContent {", 1)[1]
        self.assertIn("this@drawWithContent.drawContent()", live)
        self.assertEqual(2, live.count("drawContent()"))
        self.assertLess(live.index("drawContent()"), live.index("draw(this, layoutDirection"))
        self.assertNotIn("drawImage(", live)
        self.assertIn("drawImage(pixels, topLeft = Offset(0f, size.height - pixels.height)", text)
        self.assertIn("animateContentSize(tween(180", text)
        fixture = (DEVICE / "ui/screens/chat/attachments/ImageAttachmentsUiTest.kt").read_text()
        for value in ("testCompactStripScrollsRealPixelsAndCaptionClicksNeverRemoveAttachments", "performTouchInput { swipeLeft() }",
                      "performTouchInput { swipeRight() }", "colorPixels(\"image_attachments_strip\"",
                      "testAcceptedRealImageChipKeepsItsPixelsUntilItsComposerHeightRetires"):
            self.assertIn(value, fixture)

    def test_compact_caption_and_thumbnail_share_preview_without_overriding_remove(self):
        text = (SRC / "ui/screens/chat/attachments/ImageAttachments.kt").read_text()
        compact = text.split("if (compact) {", 1)[1].split("        return", 1)[0]
        self.assertIn('modifier = Modifier.testTag("image_attachments_item:${item.key.id}").then(previewModifier)', compact)
        self.assertIn('thumbnailModifier = previewModifier.testTag("image_attachments_thumbnail:${item.key.id}")', compact)
        self.assertIn("onRemove = { actions.onRemove(item.key) }", compact)
        self.assertIn("else Modifier", compact)

    def test_compact_preview_uses_frozen_ordered_gallery_and_keeps_decode_retry(self):
        text = (SRC / "ui/screens/chat/attachments/ImageAttachments.kt").read_text()
        self.assertIn("if (compact) ComposerImageAttachmentPreview(state, item, actions, loadPreview, numberOffset)", text)
        viewer = text.split("private fun ComposerImageAttachmentPreview(", 1)[1].split("/** Full-screen", 1)[0]
        for value in ("remember(opened.key)", "state.ready.mapIndexed", "key = item.key.id", "loadPreview(item.attachment, edge)",
                      "actions.openOriginal(item.attachment)", 'ChatMediaPreviewDialog(selection, draftPreviewKind = "image")', "actions.onDismissPreview(opened.key)"):
            self.assertIn(value, viewer)
        self.assertNotIn("DialogProperties", viewer)
        modern = (SRC / "ui/media/ChatMediaPreviewHost.kt").read_text()
        self.assertIn("LaunchedEffect(item, attempt)", modern)
        self.assertIn('testTag("chat-media-preview-retry:${item.key}")', modern)
        fixture = (DEVICE / "ui/screens/chat/attachments/ImageAttachmentsUiTest.kt").read_text()
        self.assertIn("testCompactPreviewPagesBothWaysAndRetriesWithoutChangingTheDraft", fixture)
        self.assertIn("assertEquals(4096, fullEdge.get())", fixture)

    def test_draft_preview_covers_ime_without_taking_editor_focus(self):
        host = (SRC / "ui/media/ChatMediaPreviewHost.kt").read_text()
        window = (SRC / "ui/media/DraftMediaPreviewWindow.kt").read_text()
        self.assertIn("draftPreviewKind != null &&", host)
        self.assertIn("isVisible(WindowInsetsCompat.Type.ime()) == true", host)
        self.assertIn("if (keepHostIme) DraftMediaPreviewWindow(viewer) else Dialog(", host)
        self.assertIn('testTag("chat-media-preview-close")', host)
        self.assertNotIn("WindowInsets.ime", host)
        self.assertIn("window.clearFlags(FLAG_ALT_FOCUSABLE_IM)", window)
        self.assertIn("window.setSoftInputMode(SOFT_INPUT_ADJUST_NOTHING)", window)
        self.assertNotIn("FLAG_NOT_TOUCHABLE", window)
        self.assertLess(window.index("window.addFlags(FLAG_NOT_FOCUSABLE)"),
                        window.index("dialog.show()"))
        self.assertNotIn(".hide(", window)
        device = (DEVICE / "ImageChatHostActivityTest.kt").read_text()
        probe = device.split("fun testDraftImagePreviewKeepsKeyboardAndEditorFocus()", 1)[1].split("\n    fun ", 1)[0]
        self.assertIn("viewport.positionOnScreen.y - location[1]", probe)
        self.assertIn("kotlin.math.abs(viewportBottom - windowBottom) <= slack", probe)
        self.assertIn("setFitInsetsTypes(0)", window)
        self.assertIn("FLAG_LAYOUT_IN_SCREEN", window)
        self.assertIn("Theme_Daiyu_DraftMediaPreview", window)
        self.assertIn('"android:windowIsFloating">false', (ROOT / "app/src/main/res/values/styles.xml").read_text())
        self.assertNotIn(".then(controlInsets)", host.split("BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)", 1)[1].split("HorizontalPager", 1)[0])
        self.assertEqual(2, host.count(".then(controlInsets)"))
        self.assertEqual(3, probe.count("awaitImeFrame(editor, visible = true)"))
        self.assertIn('node("chat-media-preview-close").performTouchInput', probe)

    def test_draft_originals_require_current_membership_and_route_or_edit_lifetime(self):
        host = (SRC / "ImageChatHost.kt").read_text()
        actions = host.split("fun actions(launch:", 1)[1].split("    fun send(", 1)[0]
        for value in ("val previewLease = mediaPreviews", "current() && image.owner == target.owner",
                      "target.attachments.state.value.ready.any { it.attachment == image }",
                      "previewLease?.openDraftOriginal(target.owner, image)"):
            self.assertIn(value, actions)
        self.assertIn("mediaPreviews = if (visible && !closed) PreviewLease(controller, conversation) else null", host)
        self.assertIn("controller.imageAttachments.store.read(owner, image).inputStream()", host)
        edit = (SRC / "MessageEditImageDraft.kt").read_text()
        for value in ("private val originals = MessageMediaOriginals()", "!live || image.owner != owner || image !in ready",
                      "originals.retain(stream)", "originals.close()"):
            self.assertIn(value, edit)
        self.assertIn("testDraftPreviewOriginalsAreExactOwnerScopedAndRevokedWithoutSending", (DEVICE / "ImageChatHostActivityTest.kt").read_text())
        self.assertIn("testEditDraftPreviewReadsOnlyItsOwnOriginalAndCloseRevokesTheStream", (DEVICE / "EditingAttachmentSelectionTest.kt").read_text())


if __name__ == "__main__":
    unittest.main()
