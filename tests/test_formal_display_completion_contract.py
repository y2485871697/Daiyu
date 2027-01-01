"""Keep exact display receipts and native fixture boundaries in formal regression."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


def method(source, name):
    return source.split('fun ' + name + '(', 1)[1].split('\n    private fun ', 1)[0].split('\n    fun ', 1)[0]


class FormalDisplayCompletionContractTest(unittest.TestCase):
    def test_explicit_stop_uses_only_its_own_exact_visible_publication(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        for token in ('actionTurn: ChatTurnUi.Assistant = turn',
                      'showActions = showActions && last,',
                      'AssistantTurnSection(SectionReplies(sectionTurn, actionTurn), actions,',
                      'val actionTurn = replies.owner',
                      'val bodyControl = LocalReplyPlayback.current?.control',
                      'val stoppedAtVisible = bodyControl?.let { it.matches(actionTurn) && it.stopped } == true',
                      'if (stoppedAtVisible) generationComplete && reveal.settledAtVisibleFrontier()',
                      'else reveal.settled &&', 'generationComplete && reveal.bodyInkComplete()',
                      'textSettled && reasoningReady', '(!requestComplete || workflowSettled.value)',
                      'replyDraw.value === receipt && admissionFrame() == receipt',
                      'actions.onReplyAdmissionReady(receipt.revision)'):
            self.assertIn(token, source)
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('exact && target != null && publication.settledAtVisibleFrontier()', typing)
        publication = typing.split('internal class MarkdownPaintPublication(', 1)[1].split('\n}', 1)[0]
        self.assertIn('private val inkIdle = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { activeInk.isEmpty() }', publication)
        self.assertIn('pending.isEmpty() && installing.isEmpty()', publication)
        self.assertIn('val ready: Boolean get() = publicationReady.value', publication)
        self.assertIn('fun settledAtVisibleFrontier(): Boolean = !active || inkIdle.value && ready', publication)
        self.assertIn('completion.value && publication.settled(target)', typing)
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/StoppedReplyAdmissionTest.kt').read_text()
        for token in ('publication.reserve(target, 0, 6)', 'publication.applied(target, "body", 6)',
                      'publication.setPending(owner, true)', 'publication.inkPending(owner, true)',
                      'exact = false', 'MarkdownReveal(null', 'assertFalse(publication.settled(target))'):
            self.assertIn(token, unit)

    def test_stopped_prefix_still_waits_for_current_parse_and_native_draw(self):
        source = (DEVICE / 'ui/screens/chat/conversation/MessageMarkdownTest.kt').read_text()
        name = 'testStoppedPresentationAdmitsOnlyItsCurrentParsedPrefixAfterNativeDraw'
        self.assertIn('name == "' + name + '"', source.split('private val opened', 1)[0])
        body = method(source, name)
        for token in ('control.stopAtVisible()', 'receipts.isEmpty()', 'revision = 2L',
                      'release.countDown()', 'assertEquals(listOf(2L), receipts.map { it.first })',
                      'assertTrue(receipts.single().second > beforeFinalDraw)',
                      'assertTextEquals(prefix)', 'assertCountEquals(0)', 'assertTrue(opened.isEmpty())'):
            self.assertIn(token, body)
        self.assertNotIn('replyAdmission.complete(', body)

    def test_recreated_queued_append_paints_instead_of_blocking_its_boundary(self):
        source = (DEVICE / 'RunControlActivityTest.kt').read_text()
        enabled = source.split('private class ParserGate', 1)[0]
        for name in ('testStreamingAppendReceiptAfterRecreationPreservesNewEdits',
                     'testStreamingAppendReceiptSurvivesRecreationAndClearsOriginalDraftOnce'):
            self.assertIn('"' + name + '"', enabled)
        body = method(source, 'streamingAppendAcrossRecreation')
        tail = body.split('first.release.countDown()', 1)[1]
        order = ('ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                 'ui.waitForIdle()', 'second.entered.count == 0L',
                 'assertEquals(0L, second.entered.count)', 'queued message leaves after boundary receipt')
        self.assertEqual(sorted(tail.index(token) for token in order), [tail.index(token) for token in order])
        self.assertNotIn('second.entered.await(', tail)
        for token in ('gate.deliveredCount == released', 'assertEquals(1L, first.release.count)',
                      'assertEquals(0, fixture.database.messages(owner.conversationId).count',
                      'assertEquals(1, fixture.database.messages(owner.conversationId).count',
                      'assertEquals(owner.runId, fixture.controller.active!!.runId)'):
            self.assertIn(token, body)

    def test_stream_read_counter_starts_after_exact_acceptance_application(self):
        body = method((DEVICE / 'AcceptedHistoryActivityTest.kt').read_text(),
                      'testStreamingDeltasDoNotReloadHistoryAndFinalTextStillReconciles')
        order = ('awaitTextSendResult(activity)', 'call("loadAcceptedHistory",',
                 '(field("scrollSerial") as Long) > acceptedScroll', 'call("refresh")',
                 'field("refreshHistoryLoading") == false', 'setField("loadedWindowReader", reader)',
                 'repeat(12)', '0, calls.get()', 'session.release.countDown()',
                 '"terminal state must reconcile stored history", calls.get() > 0')
        self.assertEqual(sorted(body.index(token) for token in order), [body.index(token) for token in order])

    def test_modal_return_hides_ime_before_a_single_real_back(self):
        picker = method((DEVICE / 'ChatThinkingPickerActivityTest.kt').read_text(), 'closePicker')
        preview = method((DEVICE / 'PreviewDialogStatusBarActivityTest.kt').read_text(), 'closeOuter')
        for body in (picker, preview):
            order = ('awaitNodeWindowFocus(', 'dismissIme()', 'awaitDialogImeFrame(', 'sendKeyDownUpSync(')
            self.assertEqual(sorted(body.index(token) for token in order), [body.index(token) for token in order])
            self.assertEqual(1, body.count('sendKeyDownUpSync('))
            self.assertIn('assertDoesNotExist()', body)
            self.assertNotIn('Espresso.pressBack()', body)
        self.assertLess(preview.index('if (outerBottomSheet.value) awaitDialogEnter('), preview.index('sendKeyDownUpSync('))
        self.assertIn('assertEquals(1, dismissals)', preview)
        self.assertIn('assertEquals(0, fixture.opens.get())', preview)

    def test_preview_return_waits_for_sheet_motion_without_requiring_it_from_centered_windows(self):
        source = (DEVICE / 'PreviewDialogStatusBarActivityTest.kt').read_text()
        close = method(source, 'closeOuter')
        self.assertIn('if (outerBottomSheet.value) awaitDialogEnter(node("modal-outer"))', close)
        self.assertEqual(1, close.count('awaitDialogEnter('))
        preview = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/components/PreviewDialog.kt').read_text()
        self.assertIn('val motion = if (bottomSheet) Modifier.dialogEnterMotion() else Modifier', preview)
        self.assertIn('if (bottomSheet) window?.setWindowAnimations(0) else window?.usePlatformDialogFade()', preview)
        centered = method(source, 'testCenteredAndBottomOverlaysRetainHostBarsAcrossThemesAndExactBackgrounds')
        for token in ('for (bottomSheet in listOf(false, true))', 'show(dark, bottomSheet, pureBlack)', 'closeOuter()'):
            self.assertIn(token, centered)

    def test_call_shadow_clears_only_verified_education_before_the_unchanged_pixel_oracle(self):
        source = (DEVICE / 'ui/screens/chat/conversation/DoubaoCallOverlayTest.kt').read_text()
        fixture = method(source, 'mount')
        blank = fixture.split('if (safeDrawingFixture) Box(', 1)[1]
        for token in ('Alignment.BottomStart', '.size(32.dp)',
                      'testTag("doubao-shadow-education-blank").pointerInput(Unit)',
                      'while (true) awaitPointerEvent().changes.forEach { it.consume() }'):
            self.assertIn(token, blank)
        self.assertLess(fixture.index('anchor, composerTop = composerTopPx, motion = motion)'),
                        fixture.index('testTag("doubao-shadow-education-blank")'))
        body = method(source, 'testFrozenEntranceAndLiveSurfaceHaveTheSameUnclippedShadowAtFullSize')
        order = ('mount(safeDrawingFixture = true)', 'val educationClock = ui.mainClock.currentTime',
                 'if (android.os.Build.VERSION.SDK_INT >= 36)',
                 'dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("doubao-shadow-education-blank"))',
                 'assertEquals(educationClock, ui.mainClock.currentTime)',
                 'assertEquals(0, outsideClicks + hangUps + muteToggles + speakerToggles + captionToggles)',
                 'assertTrue(completed.isEmpty())', 'ui.mainClock.advanceTimeBy(96L)',
                 'motion.progress.snapTo(1f)', 'captureScreenNode(container)')
        self.assertEqual(sorted(body.index(token) for token in order), [body.index(token) for token in order])
        self.assertEqual(1, body.count('dismissDesktopEducationTooltip('))
        for token in ('val outsideX = lightBackdrop.width / 2', 'val outsideY = 1',
                      'assertTrue(outsideY < panel.top - 28 * ui.density.density)',
                      'assertEquals(15, compared)', 'assertEquals(60, ringSamples)',
                      'The padded raster must retain the shadow below the panel',
                      'for (fraction in listOf(.15f, .35f, .5f, .65f, .85f))',
                      'for (gap in listOf(2f, 4f, 7f))'):
            self.assertIn(token, body)
        for channel in ('red', 'green', 'blue'):
            self.assertIn(f'assertEquals(1f, lightOutside.{channel}, .015f)', body)
            self.assertIn(f'assertEquals(0f, darkOutside.{channel}, .015f)', body)
            self.assertIn(f'assertEquals("shadow {channel} at $x,$y", a.{channel}, b.{channel}, .015f)', body)
            self.assertIn(f'assertEquals("preserved shadow {channel} at $ix,$iy", a.{channel}, b.{channel}, .015f)', body)
        for forbidden in ('catch (', 'Thread.sleep', 'SystemClock.sleep', 'pressBack', 'KEYCODE_BACK'):
            self.assertNotIn(forbidden, body)

    def test_context_picker_returns_once_after_native_ime_and_keeps_local_choices(self):
        body = method((DEVICE / 'ContextManagementEntryActivityTest.kt').read_text(),
                      'testCompressionChoicesStayLocalUntilConfirmationAndPickerBackKeepsConversation')
        order = ('awaitDialogEnter(node("settings-model-picker"))', 'dismissIme(pickerView)',
                 'awaitDialogImeFrame(node("settings-model-picker"), visible = false)',
                 'sendKeyDownUpSync(', 'fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()',
                 'awaitUniqueTag("context-management")', 'awaitNodeWindowFocus(node("context-management"))',
                 'awaitDialogTouchReady(node("context-close"))')
        self.assertEqual(sorted(body.index(token) for token in order), [body.index(token) for token in order])
        self.assertEqual(1, body.count('sendKeyDownUpSync('))
        for token in ('assertDraft("retained unsent draft")', 'assertNull(adapter.state.value.snapshot)',
                      'assertEquals(savedSelection, preferences.all)',
                      'assertEquals(configuration, fixture.settings.loadForEditing().settings)',
                      'assertEquals(before, fixture.database.exportBackup())',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)


if __name__ == '__main__':
    unittest.main()
