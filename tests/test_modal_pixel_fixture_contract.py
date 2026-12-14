"""Preserve real modal and screen-pixel oracles while synchronizing their fixtures."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'

class ModalPixelFixtureContractTest(unittest.TestCase):
    def test_thinking_picker_waits_for_real_entry_and_focus(self):
        text = (TESTS / 'ChatThinkingPickerActivityTest.kt').read_text()
        opened = text.split('private fun openPicker(manualClock: Boolean = false)', 1)[1].split('private fun closePicker()', 1)[0]
        self.assertLess(opened.index('awaitNodeTouchReady(reasoning)'), opened.index('reasoning.performClick()'))
        self.assertLess(opened.index('if (manualClock) ui.mainClock.autoAdvance = false'), opened.index('reasoning.performClick()'))
        self.assertIn('awaitUniqueTag("chat-thinking-title")', opened)
        self.assertLess(opened.index('performClick()'), opened.index('awaitUniqueTag("chat-thinking-title")'))
        self.assertLess(opened.index('awaitDialogEnter(node("chat-thinking-title"))'), opened.index('assertIsDisplayed()'))
        self.assertIn('awaitNodeWindowFocus(node("chat-thinking-title"))', opened)
        closed = text.split('private fun closePicker()', 1)[1].split('fun testLegacy', 1)[0]
        self.assertLess(closed.index('awaitNodeWindowFocus('), closed.index('sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)'))
        self.assertEqual(1, closed.count('sendKeyDownUpSync('))
        self.assertIn('ui.waitUntil(5_000)', closed)
        self.assertIn('fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()', closed)
        self.assertIn('assertDoesNotExist()', closed)
        self.assertNotIn('Thread.sleep', opened + closed)

    def test_subagent_draft_back_waits_for_sheet_and_native_ime_before_single_delivery(self):
        text = (TESTS / 'SubAgentDialogAffordanceTest.kt').read_text()
        helper = text.split('fun backFromDraft(title: String)', 1)[1].split('fun openDraft(', 1)[0]
        order = ['val current = ui.onNodeWithText(title)', 'awaitNodeWindowFocus(current)',
                 'awaitDialogEnter(current)', 'dismissIme()',
                 'awaitDialogImeFrame(current, visible = false)', 'pressBack()']
        for before, after in zip(order, order[1:]):
            self.assertLess(helper.index(before), helper.index(after))
        self.assertEqual(1, helper.count('pressBack()'))
        for forbidden in ('Thread.sleep', 'SystemClock.sleep', 'repeat(', 'active = null', 'session.dismiss()'):
            self.assertNotIn(forbidden, helper)
        closed = text.split('fun awaitDraftClosed()', 1)[1].split('fun backFromDraft(', 1)[0]
        self.assertIn('ui.waitUntil(5_000) { active == null }', closed)
        self.assertIn('node("subagent-config-body").assertDoesNotExist()', closed)
        draft = text.split('private fun draftThinkingSlider(', 1)[1]
        self.assertEqual(3, draft.count('backFromDraft(') - 1)
        self.assertEqual(5, draft.count('awaitDraftClosed()') - 1)
        for oracle in ('assertEquals(initialPreferences, preferences.all.toMap())',
                       'assertEquals(savedHigh, preferences.all.toMap())',
                       'repository.snapshot(owner).profiles.singleOrNull()?.reasoning == ReasoningEffort.HIGH',
                       'repository.snapshot(owner).profiles.singleOrNull()?.reasoning == ReasoningEffort.OFF',
                       'assertEquals(1, repository.snapshot(owner).profiles.size)',
                       'assertEquals(0, fixture.opens.get())'):
            self.assertIn(oracle, draft)

    def test_switch_screen_pixels_are_below_system_status_bar(self):
        text = (TESTS / 'ui/screens/settings/SettingsSwitchOffStateTest.kt').read_text()
        self.assertIn('Column(Modifier.statusBarsPadding())', text)
        self.assertIn('WindowInsetsCompat.Type.statusBars()', text)
        self.assertIn('frameNode.positionOnScreen.y >= statusBarBottom', text)
        for oracle in ('captureScreenNode(frame)', 'distance(pixels[thumbX, y], thumb) < .035f',
                       'distance(pixels[trackX, y], surface) < .035f',
                       'distance(pixels[thumbX, y], pixels[trackX, y]) > .08f',
                       'outline.copy(alpha = .38f).compositeOver(surface)',
                       'listOf(1f, .8f)', 'LayoutDirection.Ltr, LayoutDirection.Rtl'):
            self.assertIn(oracle, text)

if __name__ == '__main__':
    unittest.main()
