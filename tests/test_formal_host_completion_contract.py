"""Keep real host completion boundaries in the migrated instrumentation fixtures."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


def method(source, name):
    body = source.split('fun ' + name + '(', 1)[1]
    return body.split('\n    fun ', 1)[0].split('\n    private fun ', 1)[0]


class FormalHostCompletionContractTests(unittest.TestCase):
    def test_activity_send_consumes_its_exact_receipt_before_branching(self):
        body = method((DEVICE / 'MessageActionsActivityTest.kt').read_text(),
                      'testGeneratingActivityOnlyAllowsCopyAndActualBranchWithoutTheSnapshotDialog')
        order = ('try {', 'setDraft("held message")',
                 'performSemanticsAction(SemanticsActions.OnClick)',
                 'awaitTextSendResult(activity)',
                 'assertTrue(session.entered.await(15, java.util.concurrent.TimeUnit.SECONDS))',
                 'assertDraft("")', 'assertEquals("held message", fixture.database.messages(conversation.id)',
                 'awaitControl("generating controls disabled")')
        cursor = 0
        for token in order:
            position = body.find(token, cursor)
            self.assertGreaterEqual(position, cursor, token)
            cursor = position + len(token)
        self.assertNotIn('controller.acknowledgeTextSend(', body)
        self.assertNotIn('controller.sendText(', body)
        for token in ('branch selected while model remains held', 'finally {', 'session.release.countDown()',
                      'assertEquals(source.id, fixture.controller.active?.id)', 'assertEquals(1, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_lazy_tone_header_is_materialized_by_its_production_key_before_click(self):
        source = (DEVICE / 'VoiceToneSelectionActivityTest.kt').read_text()
        body = method(source, 'testToneTitleIsCenteredAndSelectionPaintUpdatesWithoutClosingInBothThemes')
        key = 'node("voice-tone-list").performScrollToKey("heading:个人音色")'
        click = 'node("voice-tone-group:个人音色").assertIsDisplayed().performClick()'
        self.assertLess(body.index(key), body.index(click))
        self.assertNotIn('node("voice-tone-group:个人音色").scrollToVisible()', body)
        production = (ROOT / 'app/src/main/kotlin/app/daiyu/android/VoiceTonePicker.kt').read_text()
        self.assertIn('item(key = "heading:$category")', production)
        self.assertIn('.testTag("voice-tone-group:$category")', production)
        for token in ('node("voice-tone-option:S_personal").assertIsDisplayed()',
                      'node("voice-tone-option:$first").assertIsSelected()'):
            self.assertIn(token, body)

    def test_root_return_waits_for_real_route_and_draw_without_an_extra_back(self):
        source = (DEVICE / 'RootExitConfirmationActivityTest.kt').read_text()
        self.assertIn('override val requiresWindowDraw = true', source)
        body = method(source, 'testSettingsReturnDoesNotCountAsFirstExitPress')
        for token in ('ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                      'invokeHost(activity, "getRetainedPage") == "chat"',
                      'invokeHost(activity, "getSidebarVisible") == false',
                      'node("chat-draft").isDisplayed()',
                      'ui.onAllNodesWithTag("page-back-target").fetchSemanticsNodes().isEmpty()',
                      'assertFalse(hasExitPrompt())', 'assertTrue(hasExitPrompt())',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)
        self.assertEqual(2, body.count('pressBack()'))

    def test_sidebar_waits_for_the_exact_predecessor_and_preserves_single_back(self):
        source = (DEVICE / 'SidebarShortcutNavigationTest.kt').read_text()
        self.assertIn('override val requiresWindowDraw = true', source)
        body = method(source, 'backOnce')
        self.assertEqual(1, body.count('activity.onBackPressedDispatcher.onBackPressed()'))
        self.assertEqual(1, body.count('.assertIsDisplayed().performClick()'))
        for token in ('expectedTag: String = "chat-draft"', 'ui.mainClock.advanceTimeByFrame()',
                      'invokeHost(activity, "getRetainedPage") == expectedPage',
                      'invokeHost(activity, "getChatReturnRefresh") == null',
                      'node(expectedTag).isDisplayed()',
                      'ui.onAllNodesWithTag("page-back-target").fetchSemanticsNodes().isEmpty()'):
            self.assertIn(token, body)
        self.assertIn('backOnce(system, expectedTag = "page:设置", expectedPage = "settings")', source)
        self.assertIn('backOnce(system, expectedTag = "page:模型提供商", expectedPage = "providers")', source)
