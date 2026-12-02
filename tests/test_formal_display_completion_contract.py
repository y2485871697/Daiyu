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
        for token in ('it.matches(turn) && it.stopped',
                      'if (stoppedAtVisible) generationComplete && reveal.settledAtVisibleFrontier()',
                      'else reveal.settled &&', 'generationComplete && reveal.bodyInkComplete()',
                      'textSettled && reasoningReady', '(!requestComplete || workflowSettled.value)',
                      'replyDraw.value === receipt && admissionFrame() == receipt',
                      'actions.onReplyAdmissionReady(receipt.revision)'):
            self.assertIn(token, source)
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('exact && target != null && publication.settledAtVisibleFrontier()', typing)
        self.assertIn('!active || activeInk.isEmpty() && ready', typing)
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
        self.assertLess(preview.index('awaitDialogEnter('), preview.index('sendKeyDownUpSync('))
        self.assertIn('assertEquals(1, dismissals)', preview)
        self.assertIn('assertEquals(0, fixture.opens.get())', preview)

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
