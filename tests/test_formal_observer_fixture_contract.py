"""Keep observer readiness and mount-only fixture isolation on their real production boundaries."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class FormalObserverFixtureContractTests(unittest.TestCase):
    def test_replacement_reasoning_waits_for_the_published_complete_owner_identity(self):
        source = (DEVICE / 'haptics/ControllerHapticsStopTest.kt').read_text()
        order = ('val observed = AtomicReference<Message?>()',
                 'controlMain { changedObserver = changed; f.controller.observe(changed) }',
                 'f.controller.send(conversation, "next run")',
                 'awaitControl("new run observer mounted")',
                 'published.conversationId == current.conversationId',
                 'published.runId == current.runId && published.id == current.id',
                 'assertFalse(f.controller.stop(checkNotNull(owner)))',
                 'ModelEvent.ReasoningFinal("new-run", "")',
                 'awaitControl("replacement run still plays")',
                 'changedObserver?.let(f.controller::unobserve)')
        cursor = 0
        for token in order:
            position = source.find(token, cursor)
            self.assertGreaterEqual(position, cursor, token)
            cursor = position + len(token)
        self.assertEqual(1, source.count('ModelEvent.ReasoningFinal("new-run", "")'))
        self.assertIn('awaitControl("replacement provider exits") { f.controller.active == null }', source)

    def test_submitted_mount_finishes_through_real_preconnection_rejection_without_cancellation(self):
        source = (DEVICE / 'ui/ShizukuApprovalHostTest.kt').read_text()
        for token in ('internal override fun createFixture()', 'beforeModel = {',
                      'preparationsRejected.incrementAndGet()',
                      'error("mount-only preparation rejection")'):
            self.assertIn(token, source)
        body = source.split('fun testDisposalDoesNotRejectOwnSubmittedPreparation()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('withBlockedShizukuWorker {', 'assertSame(original, fixture.controller.shizukuPreparation())',
                      'assertTrue(original.isSubmitted())', 'assertFalse(original.isCancelled())',
                      'ui.waitUntil(5_000) { fixture.controller.shizukuPreparation() == null }',
                      'assertEquals(1, preparationsRejected.get())',
                      'assertEquals(0, fixture.opens.get())',
                      'assertTrue(fixture.database.conversations().isEmpty())'):
            self.assertIn(token, body)
        self.assertNotIn('rejectShizuku', body)

    def test_mimo_preview_uses_the_actual_shared_lazy_page_without_changing_title_or_geometry(self):
        source = (DEVICE / 'VoiceSettingsStructureActivityTest.kt').read_text()
        body = source.split('fun testMimoPreviewEditorHasVisibleContainerAndKeepsMultilineDraftOnReturn()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('reveal("voice-mimo-preview-card", "语音设置")',
                      'reveal("settings-field:试听文字", "语音设置")',
                      'assertEquals(outer.left, card.left, 1f)',
                      'assertEquals(outer.right, card.right, 1f)',
                      'assertTextEquals("声".repeat(300))'):
            self.assertIn(token, body)
        self.assertNotIn(', "MiMo 语音")', body)
        production = (ROOT / 'app/src/main/kotlin/app/daiyu/android/VoiceSettingsPanel.kt').read_text()
        self.assertIn('testTag("page:语音设置")', production)

    def test_streaming_append_stays_uncommitted_until_the_real_sampling_boundary(self):
        source = (DEVICE / 'RunControlActivityTest.kt').read_text()
        body = source.split('private fun streamingAppendAcrossRecreation(', 1)[1].split('fun testStreamingAppendReceiptSurvivesRecreation', 1)[0]
        for token in ('"queued steering must not cancel the current stream", 1L, first.cancelled.count',
                      'assertEquals(1L, first.release.count)',
                      'assertNull(fixture.controller.supplementDraft.receipt)',
                      'assertEquals(0, fixture.database.messages(owner.conversationId).count { it.second.id == pendingId })',
                      'assertEquals(owner.id, fixture.controller.active!!.id)',
                      'activity = recreateActivity(activity)',
                      'assertEquals(pendingId, fixture.controller.supplementDraft.pending?.messageId)',
                      'if (editAfterRecreate) setDraft("newer draft")',
                      'first.release.countDown()',
                      'assertEquals(1, fixture.database.messages(owner.conversationId).count { it.second.id == pendingId })',
                      'assertEquals(2, fixture.opens.get())',
                      'gate = TextSendDeliveryGate(fixture.controller); gate.hold()',
                      'assertNull(fixture.controller.supplementDraft.queuedReceipt)',
                      'gate.deliveredCount == released',
                      'fixture.controller.queuedSupplements(owner.conversationId).single().message.id',
                      'ui.onNodeWithTag("queued-message:${pendingId.value}").assertExists()'):
            self.assertIn(token, body)
        self.assertNotIn('first.cancelled.await', body)
