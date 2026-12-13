from pathlib import Path
import unittest

CHAT = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class ChatMessageNavigationContract(unittest.TestCase):
    def test_buttons_only_wake_on_user_scroll_or_navigation_and_use_chat_haptics(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        gestures = listing.split('val historyGestures = remember', 1)[1]
        self.assertIn('source == NestedScrollSource.UserInput', gestures)
        self.assertIn('noteNavigationScroll()', gestures)
        self.assertIn('ChatIconButton(icon, action.label', controls)
        self.assertIn('import app.daiyu.android.ui.haptics.combinedClickable', (CHAT / 'ChatTopBar.kt').read_text())
        self.assertIn('AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft', listing)

    def test_follow_uses_live_last_message_before_saved_or_visible_anchor(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        targets = listing.split('fun navigationTargets()', 1)[1].split('return MessageNavigationTargets', 1)[0]
        self.assertIn('val anchor = if (followBottom) lastMessage else', targets)
        self.assertLess(targets.index('if (followBottom)'), targets.index('navigationAnchor'))
        self.assertLess(targets.index('navigationAnchor'), targets.index('listState.firstVisibleItemIndex'))

    def test_step_indexes_exclude_status_rows_and_only_bottom_restores_follow(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        nav = listing.split('fun navigationTargets()', 1)[1].split('val viewportHeightPx', 1)[0]
        self.assertIn('val lastMessage = currentHistoryPrefix + currentTurns.lastIndex', nav)
        self.assertIn('PREVIOUS -> targets.anchor - 1', nav)
        self.assertIn('NEXT -> targets.anchor + 1', nav)
        self.assertIn('BOTTOM -> currentTailIndex', nav)
        self.assertIn('disclosureViewport.cancelAnchor()', nav)
        self.assertIn('followBottom = toBottom', nav)
        self.assertIn('listState.requestScrollToItem(index, Int.MAX_VALUE / 4)', nav)


if __name__ == '__main__':
    unittest.main()
