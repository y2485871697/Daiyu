"""Revision display transitions retain request, reading and delivery ownership."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class MessageRevisionExitContract(unittest.TestCase):
    def test_edit_exit_and_send_entrance_are_separate_ordered_visual_phases(self):
        exit = (CHAT / 'MessageRevisionExit.kt').read_text()
        for token in ('it.replaceFromKey != null }', 'original.dropWhile',
                      'alpha.animateTo(0f, tween(180', 'val original = turns.takeIf', '?: previousTurns'):
            self.assertIn(token, exit)
        for forbidden in ('database', 'controller', 'Thread.sleep', 'postDelayed'):
            self.assertNotIn(forbidden, exit)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('revisionExit?.original ?: projectedTurns', screen)
        self.assertIn('request?.revisionReady = revisionExit == null', screen)
        entrance = (CHAT / 'UserMessageEntrance.kt').read_text()
        self.assertEqual(2, entrance.count('request.revisionReady && (!awaitPlacement || motion.positioned)'))
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('turn.listKey in revisionExit.suffix', rows)
        self.assertIn('alpha = revisionExit.alpha.value', rows)
        self.assertIn('userMessageEntrance.takeUnless { revisionExit != null', rows)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageRevisionExitTest.kt').read_text()
        for token in ('captureScreenNode', 'suffix ${turn.id} must share exit opacity',
                      'assertFalse(checkNotNull(entrance).claimed)', 'testFastReceiptRetainsOriginalSuffixUntilExitFinishes'):
            self.assertIn(token, device)

    def test_regeneration_fade_and_landing_do_not_gate_runner_and_report_waits_separately(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('revision?.regeneration == true -> projectedTurns', screen)
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        # Search instrumentation and local-send failure positioning have separate effects.
        placement = rows.split('val regenerationPlacement = remember(regeneration?.key)', 1)[1]
        landing = placement[:placement.index('\n    }\n', placement.index('SideEffect {'))]
        self.assertIn('ChatRevisionPlacement(composedOrigin)', landing)
        self.assertIn('SideEffect {\n        val issued = regenerationPlacement.request(listMotion, scrollIntent, sendWindow,', landing)
        self.assertIn('eligible = regeneration != null, accepted = landedReply', landing)
        self.assertIn('val placedRegeneration by regenerationPlacement.requested', landing)
        self.assertIn('override val exiting get() = currentRevisionExit != null', rows)
        self.assertIn('val composedOrigin = remember(scrollIntent, resumeFollowEpoch, touchEpoch, scrollRequest?.serial)', rows)
        motion = (CHAT / 'ChatSendPlacement.kt').read_text()
        self.assertIn('fun available() = interactive && !retaining && !exiting && !dragging', motion)
        request = motion.split('class ChatRevisionPlacement(', 1)[1].split('\n}', 1)[0]
        for token in ('eligible && stage.value != accepted && origin.matches(intent, window.serial)',
                      'window.available() && window.tailIndex >= 0', 'if (!allowed) return false',
                      'track.requestScrollToItem(window.tailIndex, Int.MAX_VALUE / 4)', 'stage.value = accepted'):
            self.assertIn(token, request)
        origin = (CHAT / 'ChatScrollIntent.kt').read_text().split('class ScrollOrigin(', 1)[1].split('\n}', 1)[0]
        self.assertIn('epoch == intent.epoch.value && gesture == intent.gesture.value && serial == request', origin)
        self.assertNotIn('withFrameNanos', request)
        self.assertNotIn('suspend ', request)
        self.assertNotIn('withFrameNanos', landing)
        self.assertNotIn('LaunchedEffect', landing)
        self.assertIn('pendingRegeneration || lastUser.pending', rows)
        self.assertIn('Stage.REPLY_WAIT_REASONING', rows)
        self.assertIn('Stage.REPLY_WAIT_ADMISSION', rows)
        self.assertIn('else -> reveal.waitStage(text)', rows)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageRevisionExitTest.kt').read_text()
        self.assertIn('testRegenerationFadesOriginalReplyEvenIfReceiptArrivesBeforeFade', device)
        self.assertIn('fading.alpha.value in .1f.. .9f', device)

    def test_edited_replacement_reading_anchor_and_gesture_release(self):
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertNotIn('replacementGesture', rows)
        self.assertIn('item(key = key, contentType = "revision-tail-space")', rows)
        viewport = rows.split('val replacementViewportHeight by', 1)[1].split('val replacementAnchor =', 1)[0]
        self.assertIn('remember(listState, anchoredReplacement?.replaceFromKey)', viewport)
        self.assertIn('derivedStateOf {', viewport)
        self.assertIn('listState.layoutInfo.viewportSize.height - currentHeaderInsetPx', viewport)
        self.assertIn('replacementViewportHeight, touchEpoch, scrollRequest?.serial)', rows)
        self.assertNotIn('listState.layoutInfo.viewportSize.height, touchEpoch', rows)
        self.assertIn('replacementSpace.anchorMessageId', rows)
        self.assertIn('correctReadingAnchor(listMotion, anchor?.offset, offset)', rows)
        correction = (CHAT / 'ChatAnchorMotion.kt').read_text().split('fun correctReadingAnchor(', 1)[1].split('\n}', 1)[0]
        self.assertIn('abs(measured - offset) > 1', correction)
        self.assertIn('track.dispatchRawDelta((measured - offset).toFloat())', correction)
        space = (CHAT / 'ChatSubmissionPreview.kt').read_text()
        self.assertIn('scrollSerial != navigation) { extent = 0; clearAnchor() }', space)
        main = (APP / 'MainActivity.kt').read_text()
        self.assertIn('val hideSubmittedDraft = hideTextSubmission || regeneration?.editedText != null', main)
        self.assertIn('refreshHistoryTailConversation = outcome.conversation.id', main)
        stale = main.split('Code.CHAT_HISTORY_STALE', 1)[1].split('if (prepared == null)', 1)[0]
        self.assertIn('refreshHistoryTailConversation = id', stale)

    def test_sparse_sse_flushes_only_confirmed_events_before_blocking(self):
        stream = (APP / 'model/ResponsesStream.kt').read_text()
        self.assertIn('SseReader.read(reader, beforeBlockingRead = ::flushPending,', stream)
        reader = (APP / 'model/SseReader.kt').read_text()
        self.assertLess(reader.index('!reader.ready()'), reader.index('val next = reader.read()'))
        self.assertIn('An unterminated frame is not a confirmed event', reader)
        self.assertIn('if (pending) throw ModelRequestException(ModelFailure.INCOMPLETE', reader)
        tests = (ROOT / 'app/src/test/kotlin/app/daiyu/android/model/ResponsesDeltaBatchTest.kt').read_text()
        self.assertIn('completeThoughtDeltaIsCommittedBeforeNextPartialFrameBlocks', tests)
        self.assertIn('failureAtSparseReadBoundaryNeverRetriesAnUncertainDelivery', tests)

    def test_background_port_uses_the_same_touch_usage_as_foreground_ticks(self):
        port = (APP / 'haptics/AndroidHapticPort.kt').read_text()
        self.assertIn('!request.background && request.agentAction == null', port)
        self.assertIn('.setUsage(VibrationAttributes.USAGE_TOUCH)', port)
        self.assertIn('.setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)', port)
        self.assertNotIn('USAGE_NOTIFICATION', port)
        self.assertIn('if (!systemEnabled()) HapticDelivery.SYSTEM_DISABLED', port)
        engine = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/haptics/HapticEngine.kt').read_text()
        self.assertIn('generation = true, background = !foreground', engine)
        main = (APP / 'MainActivity.kt').read_text()
        self.assertIn('voiceForeground && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)', main)
        self.assertIn('else controller.replyAdmission.detach(this@MainActivity)', main)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ProductionBodyHapticsTest.kt').read_text()
        self.assertIn('testScrollingToEarlierMessagesKeepsThePaintedLiveBodyTicking', device)
        self.assertIn('testEnabledBackgroundOutputCommitsAndUsesBackgroundMotorRequestsWithoutReopen', device)
