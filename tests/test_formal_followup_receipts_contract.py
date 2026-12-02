"""Keep the formal regression fixes on real input, receipt and paint boundaries."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"
CHAT = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation"


class FormalFollowupReceiptsContract(unittest.TestCase):
    def test_tick_spacing_starts_after_the_actual_callback(self):
        source = (CHAT / "ReplyCharacterTicks.kt").read_text()
        body = source.split('override fun run()', 1)[1].split('fun close()', 1)[0]
        tokens = ['HapticTrace.mark(HC.TICK_FIRE)', 'tick()', 'due = now() + PERIOD', 'schedule()']
        self.assertEqual(sorted(body.index(t) for t in tokens), [body.index(t) for t in tokens])
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownRevealHapticsTest.kt').read_text()
        self.assertIn('callbackWorkCannotShortenTheNextMotorInterval', unit)
        self.assertIn('listOf(12L, 74L, 136L)', unit)
        self.assertIn('slowCharactersPulseSeparatelyAndFastOutputCannotBuildUpDebt', unit)

    def test_rename_keeps_single_real_touch_and_exact_save_counts(self):
        source = (DEVICE / 'RenamePresentationActivityTest.kt').read_text()
        body = source.split('fun testControlledNamesRetainLimitsAndOnlyConfirmSaves()', 1)[1].split('fun testModelAndProvider', 1)[0]
        for target in ('dialog-cancel', 'dialog-confirm'):
            self.assertIn(f'awaitDialogImeFrame(node("{target}"), visible = false)', body)
            self.assertIn(f'awaitDialogTouchReady(node("{target}"))', body)
        for token in ('node("prompt-input").assertTextEquals("新名称")',
                      'assertEquals(beforeSave + 1, saves.get())', 'assertEquals(beforeDismiss + 1, dismissals.get())',
                      'assertTextEquals("字".repeat(80))', 'assertIsNotEnabled()'):
            self.assertIn(token, body)
        self.assertEqual(2, body.count('performClick()'))

    def test_generating_actions_use_the_activity_owned_send_receipt(self):
        source = (DEVICE / 'MessageActionsActivityTest.kt').read_text()
        body = source.split('fun testGeneratingActivityOnlyAllowsCopyAndActualBranchWithoutTheSnapshotDialog()', 1)[1].split('fun testPendingPreview', 1)[0]
        for token in ('setDraft("held message")', 'SemanticsActions.OnClick', 'awaitTextSendResult(activity)',
                      'assertDraft("")', 'assertEquals(source.id, fixture.controller.active?.id)',
                      'assertEquals(1L, session.cancelled.count)', 'assertEquals(1, fixture.opens.get())'):
            self.assertIn(token, body)
        self.assertNotIn('acknowledgeTextSend(', body)
        self.assertNotIn('controller.sendText(', body)
        projection = (DEVICE / 'ConversationPaneProjectionActivityTest.kt').read_text()
        prefix = projection.split('fun testStreamingRefreshPublishesBeforeTheActiveRunCompletes()', 1)[1].split('val owner =', 1)[0]
        tokens = ['setDraft(', 'dismissIme()', 'awaitImeFrame(', 'awaitNodeTouchReady(', 'performClick()', 'awaitTextSendResult(activity)', 'session.entered.await(']
        self.assertEqual(sorted(prefix.index(t) for t in tokens), [prefix.index(t) for t in tokens])

    def test_live_question_barrier_retains_expanded_workflow_and_durable_safety(self):
        source = (DEVICE / 'QuestionBarrierIntegrationTest.kt').read_text()
        waiting = source.split('private fun waiting(', 1)[1].split('private fun recreate()', 1)[0]
        self.assertIn('node("work-process-header").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))', waiting)
        for token in ('ExecutionPhase.WAITING_USER', 'ToolDisposition.IN_FLIGHT', 'assertNull(record.answer)', 'drainWorker(f)'):
            self.assertIn(token, waiting)
        for name in ('testFailedStopRetainsResourcesAndExplicitRetryCompletesCleanup',
                     'testCloseFromMainDrainsPendingBeforeReleasingStore',
                     'testPublicQuestionReleasesWorkerAndDurableAnswerContinuesExactlyOnce',
                     'testStopAfterAnswerQueuedBeforeResumeDrainsOriginalContinuation',
                     'testStopFencesPendingCardAndNeverContinuesModel'):
            self.assertIn('fun ' + name + '()', source)


if __name__ == '__main__':
    unittest.main()
