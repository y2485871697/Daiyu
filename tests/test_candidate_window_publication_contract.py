"""检查候选窗口发布的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'
TEST = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class CandidateWindowPublicationContract(unittest.TestCase):
    def test_video_disposes_only_its_own_publication_and_keeps_callback_fence(self):
        source = (MAIN / 'ui/screens/chat/attachments/VideoAttachments.kt').read_text()
        self.assertRegex(source, r'VideoAttachmentsContent\(host, state, text, onHandoff, picker, modifier,\s*'
                                 r'enabled && !selectionBusy, enabled && !parentBusy, compact, pickRequest, '
                                 r'onControls, onControlsDisposed, hideDraft,\s*composerStrip\)')
        source = source.split('private fun VideoAttachmentsContent(', 1)[1]
        self.assertIn('val controls by rememberUpdatedState(onControls)', source)
        self.assertIn('val releaseControls by rememberUpdatedState(onControlsDisposed)', source)
        self.assertLess(source.index('controls(published)'), source.index('if (hideDraft) return'))
        self.assertIn('val published = VideoComposerControls(', source)
        self.assertIn('controls(published)', source)
        dispose = source.split('        controls(published)', 1)[1].split('    val colors', 1)[0]
        self.assertLess(dispose.index('live = false'), dispose.index('release(published)'))
        self.assertIn('else controls(null)', dispose)
        self.assertIn('live && canSelect && sameVideoVisit(state, host.state)', source)
        publication = source.split('val published = VideoComposerControls(', 1)[1].split('controls(published)', 1)[0]
        self.assertIn('send = { if (live) send() }', publication)
        send = source.split('    fun send() {', 1)[1].split('    DisposableEffect(', 1)[0]
        self.assertLess(send.index('if (!canSubmit || !sameVideoVisit(state, host.state)) return'),
                        send.index('host.submit(text.text, state)'))
        host = (MAIN / 'MainActivity.kt').read_text()
        self.assertIn('if (videoComposerControls === disposed) videoComposerControls = null', host)
        self.assertIn('DisposableEffect(videoHost, this@MainActivity)', host)
        self.assertNotIn('DisposableEffect(videoHost, editorGeneration)', host)

    def test_input_attach_waits_for_natural_traversal_and_cancels_registration(self):
        source = (MAIN / 'ui/components/ManagedInput.kt').read_text()
        attach = source.split('private fun bindInput(', 1)[1].split('private object InputWindows', 1)[0]
        self.assertIn('ready = ViewTreeObserver.OnPreDrawListener', attach)
        self.assertEqual(1, attach.count('it.addOnPreDrawListener(ready)'))
        self.assertIn('if (host != null) return true', attach)
        self.assertNotIn('view.post(', attach)
        self.assertNotIn('invalidate()', attach)
        self.assertIn('disposed || !view.isAttachedToWindow', attach)
        self.assertIn('val window = explicitWindow ?: view.inputWindow() ?: return false', attach)
        self.assertIn('removeOnPreDrawListener(ready)', attach)
        self.assertIn('view.windowToken == null || window.decorView.windowToken != view.windowToken', attach)
        self.assertGreaterEqual(attach.count('stopWaiting()'), 4)
        self.assertIn('disposed = true', attach)
        self.assertIn('override fun onViewDetachedFromWindow(v: View) { detach() }', attach)
        self.assertIn('host?.remove(entry); host = null', attach)

    def test_home_uses_test_driver_with_same_intent_and_keeps_original_host(self):
        source = (TEST / 'ComposeActivityTestCase.kt').read_text()
        helper = source.split('protected fun restoreOriginalHost', 1)[1].split('protected fun awaitHostWindowFocus', 1)[0]
        self.assertIn('executeShellCommand("am start -n $component -f 0x30020000")', helper)
        self.assertIn('outputTask.get(5, java.util.concurrent.TimeUnit.SECONDS)', helper)
        self.assertIn('outputTask.cancel(true)', helper)
        self.assertNotIn(' -W', helper)
        self.assertNotIn('CLEAR_TASK', helper)
        for name in ['ManagedInputActivityTest.kt', 'ChatComposerImeActivityTest.kt']:
            test = (TEST / name).read_text()
            self.assertIn('restoreOriginalHost(original)', test)
            self.assertIn('awaitHostWindowFocus(original)', test)
            self.assertIn('stopped.await(5, java.util.concurrent.TimeUnit.SECONDS)', test)
        self.assertIn('check(currentHost === host)', source)
        self.assertIn('HOME must retain the original host', (TEST / 'ChatComposerImeActivityTest.kt').read_text())

    def test_voice_closes_retained_mode_menu_before_business_entry(self):
        fixture = (TEST / 'ComposeActivityTestCase.kt').read_text()
        picker = fixture.split('protected fun pickVoiceEntryMode(', 1)[1].split('protected fun withoutCallOverlayPermission(', 1)[0]
        self.assertLess(picker.index('assertIsSelected()'), picker.index('Espresso.pressBack()'))
        self.assertLess(picker.index('Espresso.pressBack()'), picker.index('awaitNodeWindowFocus(node("chat-draft"))'))
        self.assertIn('node("voice-universal-control").assertDoesNotExist()', picker)
        source = (TEST / 'P32ProductionEntryActivityTest.kt').read_text().split('fun testVoiceModeSelectionThenExplicitEntryStopsAtOverlayPermission()', 1)[1].split('    fun ', 1)[0]
        self.assertLess(source.index('pickVoiceEntryMode('), source.index('requests.isEmpty()'))
        self.assertLess(source.index('requests.isEmpty()'), source.index('performTouchInput { click() }'))
        self.assertLess(source.index('performTouchInput { click() }'), source.index('requests.single()'))

    def test_footer_baseline_is_stable_without_hiding_after_scroll(self):
        source = (TEST / 'SubAgentCollaborationLayoutTest.kt').read_text().split('fun testProfileFormKeepsEqualFooter', 1)[1]
        self.assertIn('dismissIme(view.rootView)', source)
        self.assertLess(source.index('dismissIme(view.rootView)'), source.index('val (deleteBounds, confirmBounds, actionsBefore)'))
        after_scroll = source.split('val speed =', 1)[1]
        self.assertNotIn('dismissIme', after_scroll)
        self.assertIn('assertEquals("Pure scrolling must keep window and IME unchanged: $geometry", windowBefore, windowAfter)', source)
        self.assertIn('assertEquals(geometry, actionsBefore.top, after.top, 1f)', source)

    def test_pixels_keep_independent_stable_baseline_and_safe_viewport(self):
        managed = (TEST / 'ManagedInputActivityTest.kt').read_text()
        self.assertIn('unfocused.contentEquals(pixels(tag))', managed)
        self.assertNotIn('val stable = hidden.contentEquals(next)', managed)
        self.assertIn('hidden.contentEquals(unfocused)', managed)
        tool = (TEST / 'ui/screens/chat/conversation/ToolOperationCardTest.kt').read_text()
        self.assertIn('.systemBarsPadding().verticalScroll(rememberScrollState())', tool)
        self.assertIn('captureScreenNode(frame).toPixelMap()', tool)
        self.assertEqual(3, tool.split('fun testCommandAndShortLogKeepLavenderFramesAndMonospace', 1)[1].split('    fun ', 1)[0].count('.025f'))


if __name__ == '__main__':
    unittest.main()
