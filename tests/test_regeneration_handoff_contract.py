"""Regeneration has one cancellable preparation owner and one visual handoff."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'

class RegenerationHandoffContract(unittest.TestCase):
    def test_regeneration_commits_exact_cut_before_send_and_pause_targets_replacement(self):
        source = (APP / 'ChatController.kt').read_text()
        action = source.split('internal fun messageAction(', 1)[1].split('internal fun skillManagement()', 1)[0]
        self.assertLess(action.index('reservePreparation(target.conversationId)'), action.index('actionExecutor.execute'))
        self.assertLess(action.index('messageActionStore.commitRegenerationCut(revision)'), action.index('sendPrepared(token, owner'))
        self.assertIn('it.revisionKey = preview.key', action)
        self.assertIn('finally { revisionPreparation?.let(::finishPreparation) }', action)
        pause = source.split('internal fun pauseRegeneration(', 1)[1].split('/** Explicit gestures only.', 1)[0]
        for token in ('it.key == preview.key && !it.pausing', 'it.revisionKey == preview.key',
                      'token?.pauseAfterCommit = true', 'admitted?.let(::pause)'):
            self.assertIn(token, pause)
        for token in ('.revoked = true', '.cancellation.cancel()'):
            self.assertNotIn(token, pause)
        self.assertIn('if (token.pauseAfterCommit) owned.pause()', source)
        main = (APP / 'MainActivity.kt').read_text()
        callback = main.split('onPauseRegeneration = {', 1)[1].split('onPrimaryTap =', 1)[0]
        self.assertIn('controller.pauseRegeneration(renderedRegeneration)', callback)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        commit = device.split('fun testRegenerationCommitBoundaryRetainsPauseUntilRunnerPublication()', 1)[1].split('    fun ', 1)[0]
        for token in ('afterSend.set {', 'committing.getBoolean(token)', 'assertNull(fixture.controller.active)',
                      'fixture.controller.pauseRegeneration(preview)', 'paused.getBoolean(token)',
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
        self.assertIn('it.replaceFromKey != null && it.text == null', rows)
        self.assertIn('regenerationPlacement.request(listMotion, scrollIntent, sendWindow,', rows)
        self.assertIn('eligible = regeneration != null, accepted = landedReply', rows)
        regeneration = (CHAT / 'ChatSendPlacement.kt').read_text().split('class ChatRevisionPlacement(', 1)[1].split('\n}', 1)[0]
        self.assertIn('track.requestScrollToItem(window.tailIndex, Int.MAX_VALUE / 4)', regeneration)
        self.assertLess(regeneration.index('beforeRequest()'), regeneration.index('track.requestScrollToItem('))
        self.assertLess(regeneration.index('track.requestScrollToItem('), regeneration.index('intent.acceptSend()'))
        self.assertLess(regeneration.index('intent.acceptSend()'), regeneration.index('stage.value = accepted'))
        intent = (CHAT / 'ChatScrollIntent.kt').read_text()
        self.assertIn('saved.value = true', intent.split('fun acceptSend() {', 1)[1].split('}', 1)[0])
        for oracle in ('Retained question must land beside the composer', '"revision-tail-space").assertDoesNotExist()',
                       '"composer geometry must not change", composerBounds, composer',
                       'assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))',
                       'testPauseBeforeModelPreparationDoesNotCancelOrRestoreTheCut'):
            self.assertIn(oracle, device)

    def test_geometry_fixture_checks_the_first_post_cut_draw_without_waiting_for_correct_position(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        fixture = device.split('fun testRegenerationFirstDrawAfterCutLandsOnRetainedQuestionAndDoesNotHop()', 1)[1].split('    fun test', 1)[0]
        first_frame = fixture.split('val firstAfterCut = ', 1)[1].split('assertTrue("Preparation is held', 1)[0]
        self.assertTrue(first_frame.startswith('replacementProjected && fadingReply == null'))
        self.assertIn('if (firstAfterCut) assertLanded(', first_frame)
        self.assertNotIn('question.isDisplayed()', first_frame)
        self.assertIn('regenerate.performClick()', fixture)
        self.assertIn('fadingReply.positionInRoot.y, fadeTolerance', fixture)
        self.assertNotIn('state().turns.none', fixture)
        for token in ('ui.mainClock.autoAdvance = false', 'awaitNativeWindowDraw(activity.window.decorView)',
                      'composerBounds.top - questionBounds.bottom', 'assertEquals(0, fixture.opens.get())',
                      'assertLanded("handoff before any reply text")', 'session.release.countDown()'):
            self.assertIn(token, fixture)

    def test_position_diagnostics_distinguish_the_gate_request_and_draw(self):
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        gate = rows.split('val issued = regenerationPlacement.request(', 1)[1].split('if (scrollRequest?.snapToTarget', 1)[0]
        self.assertLess(gate.index('report = { regenerationCanPlace ->'), gate.index('"regeneration_position_gate"'))
        self.assertLess(gate.index('"regeneration_position_gate"'), gate.index('traceSendScroll("regeneration_bottom")'))
        self.assertLess(gate.index('if (issued)'), gate.index('"regeneration_position"'))
        request = (CHAT / 'ChatSendPlacement.kt').read_text().split('class ChatRevisionPlacement(', 1)[1].split('\n}', 1)[0]
        self.assertLess(request.index('report(allowed)'), request.index('if (!allowed) return false'))
        self.assertLess(request.index('if (!allowed) return false'), request.index('beforeRequest()'))
        self.assertLess(request.index('track.requestScrollToItem(window.tailIndex'), request.index('return true'))
        for token in ('"fading_original"', '"touch_changed"', '"navigation_changed"',
                      '"trace" to regenerationTrace.id', '"trace" to regenerationTrace?.id'):
            self.assertIn(token, gate)
        draw = rows.split('.drawWithContent {\n                    if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)', 1)[1]
        draw = draw.split('"chat_list_draw"', 1)[0]
        for token in ('it.key == currentTailKey', 'layout.afterContentPadding - layout.viewportEndOffset',
                      'trace.drawState != state', '"regeneration_position_draw"',
                      '"trace" to trace.id', '"tail_overflow_px"'):
            self.assertIn(token, draw)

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
                      'val submitting = preparingSend || regenerating',
                      'val primaryEnabled = !needsParameters && (pendingSendControl || !mediaSubmitting && !state.regenerationPausing',
                      'regenerating -> ChatPreviewIcons.Pause', '"regeneration-pause"',
                      'iconCrossfade = !mediaSubmitting && !regenerating'):
            self.assertIn(token, composer)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatComposerActionMotionTest.kt').read_text()
        self.assertIn('testRegenerationKeepsChromeAndPausePaintUntilTheAcceptedRunOwnsControl', device)
        self.assertIn('testRegenerationBranchChromeDoesNotFlickerWhileItsMutationFenceIsHeld', device)
        self.assertIn('differentPixels(pause, frameWithoutClockAdvance("chat-control"))', device)
        self.assertIn('assertEquals(0, mutations)', device)
        branch = device.split('fun testRegenerationBranchChromeDoesNotFlickerWhileItsMutationFenceIsHeld()', 1)[1].split('private fun ', 1)[0]
        for token in ('awaitVisualIdle()', 'awaitNativeWindowDraw(activity.window.decorView)',
                      'val current = frameWithoutClockAdvance("regeneration-action-bar")',
                      'val changed = differentPixels(preparing, current)', 'evidence=$evidence", 0, changed)',
                      'assertEquals(1, branches)', 'assertEquals(0, mutations)'):
            self.assertIn(token, branch)

if __name__ == '__main__':
    unittest.main()
