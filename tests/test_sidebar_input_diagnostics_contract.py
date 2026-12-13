"""Verify passive input samples, real switch milestones and export wiring."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class SidebarInputDiagnosticsContractTest(unittest.TestCase):
    def test_window_and_list_observe_the_same_gesture_without_consuming_it(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        window = activity.split('override fun dispatchTouchEvent(', 1)[1].split('override fun onPause()', 1)[0]
        self.assertIn('ChatGeometryTrace.active && sidebarVisible', window)
        self.assertIn('"down_uptime_ms" to ev.downTime', window)
        self.assertIn('MotionEvent.ACTION_CANCEL -> "cancel"', window)
        self.assertEqual(window.count('super.dispatchTouchEvent(ev)'), 1)
        self.assertIn('return super.dispatchTouchEvent(ev)', window)
        list_probe = (SRC / 'ui/components/SidebarListInputObservation.kt').read_text()
        self.assertIn('awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)', list_probe)
        self.assertIn('awaitPointerEvent(PointerEventPass.Final)', list_probe)
        self.assertIn('"down_uptime_ms" to down.uptimeMillis', list_probe)
        self.assertIn('"position_changed" to (firstIndex != state.firstVisibleItemIndex', list_probe)
        for intervention in ('.consume(', '.scrollToItem(', '.requestScrollToItem(', 'onClick('):
            self.assertNotIn(intervention, list_probe)

    def test_switch_samples_follow_click_acceptance_publication_and_draw(self):
        pane = (SRC / 'ui/components/ConversationSidePaneScaffold.kt').read_text()
        self.assertIn('.testTag("drawer-list")\n                    .observeSidebarListInput(listState)', pane)
        self.assertLess(pane.index('if (!managing) sidebarInputSample("selection", "row_click")'),
                        pane.index('else onConversationSelected(conversation.id)'))
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('it.published(editorGeneration, attempt)\n                        sidebarInputSample("selection", "published")', activity)
        self.assertIn('if (trace.firstDraw(owner, generation, drawerOpen)) {\n            sidebarInputSample("selection", "first_draw"', activity)

    def test_sidebar_has_bounded_dedicated_export_and_clear(self):
        recorder = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('sidebarInputFileBytes = minOf(maxFileBytes, 32L * 1024)', recorder)
        self.assertIn('writeRow(bytes, "sidebar-input", sidebarInputFileBytes)', recorder)
        self.assertIn('val sidebarInput = exportRows("sidebar-input", sidebarInputFileBytes)', recorder)
        self.assertIn('.put("sidebar_input", sidebarInput)', recorder)
        clear = recorder.split('fun clear() =', 1)[1].split('fun export()', 1)[0]
        self.assertIn('"sidebar-input"', clear)
