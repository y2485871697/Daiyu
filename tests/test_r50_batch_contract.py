"""Production dismissal shares window focus ownership; rendering oracles stay unchanged."""
from pathlib import Path
import unittest
R=Path(__file__).resolve().parents[1]
M=R/'app/src/main/kotlin/app/daiyu/android/ui/components'
T=R/'app/src/androidTest/kotlin/app/daiyu/android'
class R50BatchContract(unittest.TestCase):
 def test_chat_hiding_uses_window_owned_dismissal_before_focus_is_cleared(self):
  managed=(M/'ManagedInput.kt').read_text();chat=(M/'ChatInputIme.kt').read_text()
  helper=managed.split('internal fun clearManagedInputFocus',1)[1].split('private class ComposeInputRegion',1)[0]
  for token in ['view.inputWindow()?.let { InputWindows.windows[it] }','host.dismiss(view, action, hideIme)','view.rootView.requestFocus()','clear()','if (before !is EditText)']:self.assertIn(token,helper)
  self.assertLess(helper.index('if (before !is EditText)'),helper.index('view.rootView.requestFocus()'))
  self.assertLess(helper.index('view.rootView.requestFocus()'),helper.index('action()'))
  self.assertIn('clearManagedInputFocus(view, hideIme = {',chat)
  self.assertIn('if (keyboard != null) keyboard.hide() else hideManagedInputIme(view)',chat)
  self.assertIn('clearManagedInputFocus(view, hideIme = { requestChatImeHide(keyboard, view, source) }) { focusManager.clearFocus(force = true) }', ' '.join(chat.split()))
  common=managed.split('fun dismiss(view: View, clear: () -> Unit, hideIme: () -> Unit = {',1)[1].split('fun remove(entry:',1)[0]
  self.assertLess(common.index('if (nativeBefore !is EditText)'),common.index('holdRestingFocus()'))
  self.assertLess(common.index('holdRestingFocus()'),common.index('clear()'))
  self.assertIn('if (entries.any { it.focused() } ||',common)
  self.assertEqual(1,common.count('hideIme()'))
  self.assertLess(common.index('return false'),common.index('hideIme()'))
  self.assertLess(common.index('hideIme()'),common.index('return true'))
  native=managed.split('internal fun hideManagedInputIme(',1)[1].split('private fun clearWithoutNativeFocusFallback',1)[0]
  for token in ['if (controller != null) controller.hide(WindowInsetsCompat.Type.ime())',
                'else (view.context.getSystemService','hideSoftInputFromWindow(view.windowToken, 0)']:
   self.assertIn(token,native)
 def test_lazy_last_row_waits_for_queued_scroll_without_losing_height_checks(self):
  source=(T/'BottomSheetEdgeActivityTest.kt').read_text();body=source.split('if (state == 4)',1)[1].split('close("conversation-agent-sheet")',1)[0]
  self.assertLess(body.index('performScrollToIndex(rows.lastIndex)'),body.index('ui.mainClock.advanceTimeByFrame()'))
  self.assertLess(body.index('ui.waitForIdle()'),body.index('node("subagent-status:task-39").scrollToVisible()'))
  self.assertEqual(2,body.count('rawBounds(node("conversation-agent-sheet").fetchSemanticsNode()).height, 2f'))
  self.assertIn('scrollToVisible().performClick()',body)
 def test_speed_overflow_keeps_the_same_oracle_and_records_geometry(self):
  source=(T/'SubAgentCollaborationLayoutTest.kt').read_text()
  for token in ['assertFalse(geometry, label.hasVisualOverflow)','label.didOverflowWidth','label.didOverflowHeight','label.layoutInput.constraints','label.layoutInput.density','label.isLineEllipsized(0)','assertEquals(10f, label.layoutInput.style.fontSize.value, .01f)','assertEquals(16f, label.layoutInput.style.lineHeight.value, .01f)']:self.assertIn(token,source)
if __name__=='__main__':unittest.main()
