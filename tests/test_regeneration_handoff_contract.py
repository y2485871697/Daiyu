"""Regeneration has one cancellable preparation owner and one visual handoff."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'

class RegenerationHandoffContract(unittest.TestCase):
    def test_regeneration_reserves_and_cancels_only_its_exact_preparation_attempt(self):
        source = (APP / 'ChatController.kt').read_text()
        action = source.split('internal fun messageAction(', 1)[1].split('internal fun skillManagement()', 1)[0]
        self.assertLess(action.index('reservePreparation(target.conversationId)'), action.index('actionExecutor.execute'))
        self.assertIn('it.revisionKey = regenerationPreview?.key', action)
        self.assertIn('finally { revisionPreparation?.let(::finishPreparation) }', action)
        self.assertIn('cancelled = outcome == RegenerationSendOutcome.NOT_SENT && preparationCancelled(token)', action)
        cancel = source.split('internal fun cancelRegeneration(', 1)[1].split('/** Explicit gestures only.', 1)[0]
        for token in ('regenerationPreview?.takeIf { it.key == preview.key }', 'it.revisionKey == preview.key',
                      '!token.committing', 'token.admittedVoiceOwner == null', 'token.revoked = true',
                      'cancelled?.cancellation?.cancel()', 'replyAdmission.wake()'):
            self.assertIn(token, cancel)
        self.assertLess(cancel.index('token.revoked = true'), cancel.index('cancelled?.cancellation?.cancel()'))
        main = (APP / 'MainActivity.kt').read_text()
        callback = main.split('onCancelSend = {', 1)[1].split('onPrimaryTap =', 1)[0]
        self.assertIn('controller.regenerationPreview()?.key == renderedRegeneration.key', callback)
        self.assertIn('admitted?.let(::pause)', cancel)
        self.assertIn('token?.pauseAfterCommit = true', cancel)
        self.assertIn('if (token.pauseAfterCommit) owned.pause()', source)
        self.assertIn('controller.cancelRegeneration(renderedRegeneration)', callback)
        self.assertNotIn('guard {', callback)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        commit = device.split('fun testRegenerationCommitBoundaryRetainsPauseUntilRunnerPublication()', 1)[1].split('    fun ', 1)[0]
        for token in ('afterSend.set {', 'committing.getBoolean(token)', 'assertNull(fixture.controller.active)',
                      'fixture.controller.cancelRegeneration(preview)', 'paused.getBoolean(token)',
                      'pauseRecorded.await(5, TimeUnit.SECONDS)', 'fixture.controller.runState(it)?.pauseRequested',
                      'assertEquals(0, fixture.opens.get())', 'it.second.id == owner.id',
                      'it.second.id.value == "preview-answer"'):
            self.assertIn(token, commit)
        self.assertNotIn('committing.setBoolean', commit)
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/RunControlFixture.kt').read_text()
        self.assertIn('afterSendRowsWritten: () -> Unit = {}', fixture)
        self.assertIn('ConversationDatabase(application, afterSendRowsWritten)', fixture)


    def test_edited_tail_keeps_extent_but_regeneration_positions_the_real_bottom(self):
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        for token in ('RegenerationTailSpace()', 'turnHeights[turn.listKey] = it.height',
                      'replacementSpace.placeholderKey?.let', '!holdingReplacement',
                      'replacementSpace.record(turns)', 'replacementSpace.captureAnchor', 'replacementSpace.anchorMessageId'):
            self.assertIn(token, rows)
        space = (CHAT / 'ChatSubmissionPreview.kt').read_text().split('internal class RegenerationTailSpace', 1)[1]
        for token in ('previous.indexOfFirst { it.matchesKey(preview.replaceFromKey) }',
                      'previewKey != preview.key', 'touchEpoch != gesture', 'scrollSerial != navigation',
                      'turns.indexOfLast { it.id == anchorId }', 'extent - filled - pendingGap'):
            self.assertIn(token, space)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        for token in ('it.replaceFromKey != null && it.text == null', 'listState.scrollToItem(currentTailIndex)', 'followBottom = true'):
            self.assertIn(token, rows)
        for oracle in ('Retained question must land beside the composer', '"revision-tail-space").assertDoesNotExist()',
                       '"composer geometry must not change", composerBounds, composer',
                       'assertEquals(original, fixture.database.messages(conversation.id))',
                       'testRegenerationCancelPreservesHistoryAndRejectsControlsFromThePreviousAttempt'):
            self.assertIn(oracle, device)

    def test_regeneration_handoff_never_reenters_the_conversation_or_loses_frozen_identity(self):
        main = (APP / 'MainActivity.kt').read_text()
        receipt = main.split('is MessageActionResult.Regenerated -> {', 1)[1].split('is MessageActionResult.Rejected', 1)[0]
        self.assertNotIn('shown.clear()', receipt)
        self.assertNotIn('select(', receipt)
        self.assertIn('refresh()', receipt)
        self.assertIn('regeneration.replyIdentity?.let { identity -> replyIdentities = replyIdentities + (id to identity) }', main)
        controller = (APP / 'ChatController.kt').read_text()
        self.assertIn('replyIdentity = acceptedReplyIdentity', controller)
        composer = (CHAT / 'ChatComposer.kt').read_text()
        for token in ('val visualEnabled = state.enabled || state.gptSpeedSaving || regenerating',
                      'val submitting = preparingSend || mediaSubmitting || regenerating',
                      'regenerating -> ChatPreviewIcons.Pause', '"regeneration-send-cancel"',
                      'iconCrossfade = !mediaSubmitting && !regenerating'):
            self.assertIn(token, composer)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatComposerActionMotionTest.kt').read_text()
        self.assertIn('testRegenerationKeepsChromeAndPausePaintUntilTheAcceptedRunOwnsControl', device)
        self.assertIn('testRegenerationBranchChromeDoesNotFlickerWhileItsMutationFenceIsHeld', device)
        self.assertIn('differentPixels(pause, frameWithoutClockAdvance("chat-control"))', device)
        self.assertIn('assertEquals(0, mutations)', device)

if __name__ == '__main__':
    unittest.main()
