"""Native-window regression fixtures observe the production boundary they assert."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"
CHAT = DEVICE / "ui/screens/chat/conversation"


class CurrentNativeWindowFixtureContract(unittest.TestCase):
    def test_short_card_waits_for_pre_draw_before_asserting_unchanged_clearance(self):
        source = (CHAT / "ChatMessageListMeasurePhaseTest.kt").read_text()
        self.assertIn('override val requiresWindowDraw get() = name == "testActiveShortCardKeepsItsBottomCornersAndLastLineAboveGrowingComposer"', source)
        correction = source.split('mainThread { composerHeight = 136.dp }', 1)[1]
        self.assertLess(correction.index('awaitNativeWindowDraw(activity.window.decorView)'),
                        correction.index('val card = physical("work-process-surface")'))
        self.assertIn('card.bottom <= safe + 1f', correction)
        self.assertIn('referenceCard.height, card.height, 1f', correction)

    def test_nested_disclosure_keeps_each_original_frame_and_physical_assertions(self):
        source = (CHAT / "WorkflowDisclosureDirectionTest.kt").read_text()
        method = source.split('fun testNestedWorkflowAndToolMoveTheirReadingWindowInsteadOfClippingTheIdentity()', 1)[1].split('fun testClosingWorkflowReports', 1)[0]
        loop = method.split('repeat(frames)', 1)[1]
        self.assertLess(loop.index('awaitNativeWindowDraw(activity.window.decorView)'), loop.index('val current = nestedFrame()'))
        for token in ('bottom() <= safeBottom + 1f', 'identity.height, 1f', 'frames = 5', 'frames = 3',
                      'kotlin.math.abs(compensation) <= 14f * density + 1f'):
            self.assertIn(token, method)

    def test_question_pixels_use_the_real_window_without_extra_animation_frames(self):
        source = (CHAT / "WorkflowDisclosureDirectionTest.kt").read_text()
        method = source.split('private fun verifyQuestionArrival(', 1)[1]
        self.assertIn('awaitNativeWindowDraw(activity.window.decorView)', method)
        self.assertIn('captureScreenNode(ui.onNodeWithTag("question-arrival-root"), advanceAnimationClock = false)', method)
        for token in ('repeat(160)', 'first.top!!, top!!, 1f', 'colored > pixels.width / 2'):
            self.assertIn(token, method)

    def test_overlay_uses_real_system_input_and_keeps_pointer_behavior_assertions(self):
        source = (DEVICE / "VoiceCallFloatingWindowTest.kt").read_text()
        self.assertIn('event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN', source)
        self.assertIn('instrumentation.uiAutomation.injectInputEvent(event, true)', source)
        self.assertNotIn('instrumentation.sendPointerSync(', source)
        for token in ('light touch must retain the squeezed height', 'light touch must retain composer following',
                      'real pointer stream moves the same native window without losing displacement'):
            self.assertIn(token, source)
