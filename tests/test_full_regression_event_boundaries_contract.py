"""检查 Android 回归用例中事件完成条件的源码。"""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'

class FullRegressionEventBoundariesContractTest(unittest.TestCase):
    def test_model_search_fixture_registers_catalog_before_activity_launch(self):
        source = (ANDROID / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        fixture = source.split('override fun createFixture()', 1)[1].split('private fun awaitLocalCatalogReady()', 1)[0]
        self.assertIn('RunControlFixture(instrumentation.targetContext,', fixture)
        self.assertIn('initialSettings = app.daiyu.android.storage.ModelSettings(', fixture)
        self.assertIn('"https://api.openai.com/v1", "gpt-4o-search-preview"', fixture)
        self.assertIn('it.settings.modelCatalogSnapshot()', fixture)
        for token in ('loadForRun().requestOptions.openAiWebSearchEnabled',
                      'assertFalse(fixture.settings.load().requestOptions.openAiWebSearchEnabled)',
                      'assertDraft("search settings unsent")'):
            self.assertIn(token, source)

    def test_oauth_success_checks_the_complete_label_and_registration_boundary(self):
        source = (ANDROID / 'ProviderOAuthCreationActivityTest.kt').read_text()
        self.assertIn('.assertTextEquals("重新登录 OpenAI")', source)
        self.assertIn('awaitLoginButton("重新登录 OpenAI", hits)', source)
        self.assertIn('assertEquals(before, fixture.controller.providers.snapshot())', source)

    def test_long_press_releases_the_same_chat_root_without_losing_pointer_oracle(self):
        source = (ANDROID / 'RunControlActivityTest.kt').read_text()
        test = source.split('fun testOtherConversationCannotControlOwnerAndLongClickStopsWithoutPause()', 1)[1].split('fun testGestureOwnerCannotRetargetNextRunBeforeRelease()', 1)[0]
        self.assertIn('isRoot() and hasAnyDescendant(hasTestTag("chat-draft"))', test)
        self.assertIn('performTouchInput { down(center) }', test)
        self.assertIn('root.performTouchInput { up() }', test)
        self.assertIn('session.cancelled.await(5, TimeUnit.SECONDS)', test)
        self.assertIn('assertEquals(RunStatus.STOPPED, saved.status)', test)

    def test_video_result_waits_for_exactly_one_picker_launch(self):
        source = (ANDROID / 'ui/screens/chat/attachments/VideoAttachmentsUiTest.kt').read_text()
        test = source.split('fun testCompactComposerBlockedVideoNeverSendsCaptionAndSingleClickFreezesText()', 1)[1].split('private fun pick(', 1)[0]
        self.assertIn('ui.waitUntil(5_000)', test)
        self.assertIn('node("video_attachments_confirmation").assertDoesNotExist()', test)
        self.assertLess(test.index('picker.launches.size == 1'), test.index('picker.result(picker.launches.single())'))
        self.assertIn('ui.mainClock.advanceTimeByFrame()', test)
        self.assertIn('assertEquals("first exact text", handed?.text)', test)
        self.assertIn('assertEquals("first exact text", frozenEditor?.text)', test)

    def test_first_text_video_menu_advances_compose_before_native_picker_waits(self):
        source = (ANDROID / 'TextSendActivityTest.kt').read_text()
        test = source.split('fun testFirstTextAcceptanceKeepsVideoMenuLiveAcrossRealPickerCancellation()', 1)[1].split('fun testCommittedReceiptKeepsPreparingControlUntilUiConsumesIt()', 1)[0]
        launch = 'ui.waitUntil(5_000) { launches.get() == index + 1 }'
        leave = 'awaitControl("actual picker pauses or stops the chat Activity") {'
        self.assertLess(test.index('node("chat-attachment:ATTACH_VIDEO")'), test.index(launch))
        self.assertLess(test.index(launch), test.index(leave))
        waiting = test.split(leave, 1)[1].split('}', 1)[0]
        self.assertIn('!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)', waiting)
        self.assertNotIn('Lifecycle.State.STARTED', waiting)
        back = 'instrumentation.uiAutomation.performGlobalAction('
        focus = 'awaitHomeWindowSettled()'
        self.assertLess(test.index(leave), test.index(focus))
        self.assertLess(test.index(focus), test.index(back))
        self.assertLess(test.index(back), test.index('awaitControl("actual picker returns to the same chat")'))
        self.assertEqual(2, test.count(back))
        self.assertEqual(2, test.count('AccessibilityService.GLOBAL_ACTION_BACK'))
        self.assertNotIn('sendKeyDownUpSync', test)
        self.assertNotIn('awaitControl("video GET_CONTENT launch")', test)
        for token in ('return null', 'repeat(2)', 'getVideoPickEntry',
                      'assertEquals(2, launches.get())', 'assertDraft(caption)'):
            self.assertIn(token, test)

    def test_ordinary_gui_fallback_observes_real_model_entry(self):
        source = (ANDROID / 'GuiMainActivityTest.kt').read_text()
        test = source.split('fun testInvalidFullParametersNeverReserveOrSaveAndOrdinarySendRemainsOrdinary()', 1)[1].split('fun testDisabledServiceRejects', 1)[0]
        for token in ('assertTrue(it())', 'ordinary.entered.count == 0L && fixture.opens.get() == 1',
                      'awaitTextSendResult(activity)', 'assertNull(fixture.controller.guiEntry())',
                      'assertTrue(fixture.database.conversations().isEmpty())'):
            self.assertIn(token, test)

    def test_timeline_samples_each_actual_line_without_relaxing_pixel_geometry(self):
        source = (ANDROID / 'ui/screens/chat/conversation/ChatTimelineDividerTest.kt').read_text()
        for token in ('minOf(maxWidth, 360.dp)', 'Modifier.fillMaxWidth().statusBarsPadding()', 'listOf("left", "right")',
                      'timeline-line-$side:contrast', 'lineBounds.center.x - rowBounds.left',
                      '.5.dp.roundToPx()', 'stripe.size', 'stripe.any { distance(it, expected) < .035f }',
                      'distance(previous, background) + .04f'):
            self.assertIn(token, source)
        self.assertNotIn('pixels.width - 1 - inset', source)

    def test_collaboration_reference_and_subject_share_native_ime_hidden_viewport(self):
        source = (ANDROID / 'CollaborationEmptyStateTest.kt').read_text()
        reference = source.split('private fun assistantHeight(', 1)[1].split('private fun rawBounds(', 1)[0]
        subject = source.split('private fun assertSpaciousWithBottomFooter(', 1)[1].split('private fun assertPrimaryFooterWithoutCross(', 1)[0]
        for body in (reference, subject):
            for token in ('awaitNodeWindowFocus(', 'dismissIme(view)', 'visible = false',
                          'awaitStableWindowFrame(view)', 'viewport(view)'):
                self.assertIn(token, body)
        self.assertIn('return bounds.height', reference)
        self.assertIn('assistantViewport = window', reference)
        self.assertIn('assistantViewport, window)', subject)
        self.assertIn('expectedHeight, surface.height, 2f', subject)
        self.assertIn('16f * density, surface.bottom - footer.bottom, 1.5f', subject)
        self.assertIn('assertEquals(before, prefs.all)', source)
        self.assertNotIn('return 520', reference)
        self.assertNotIn('return 368', reference)

if __name__ == '__main__':
    unittest.main()
