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

    def test_moon_rail_shares_the_message_capture_without_sampling_itself(self):
        layers = (CHAT / 'ChatComposerSurface.kt').read_text()
        screen = (CHAT / 'ChatScreen.kt').read_text()
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertEqual(1, layers.count('rememberTopBarBackdrop()'))
        self.assertIn('ChatMessageBackdrop(backdrop, background)', layers)
        self.assertIn('messageBackdrop = messageBackdrop', screen)
        self.assertIn('Layout(modifier = Modifier.fillMaxSize().then(messageBackdrop?.capture ?: Modifier)', listing)
        self.assertIn('backdrop = messageBackdrop?.layer', listing)
        self.assertNotIn('captureForTopBar(', controls)
        self.assertNotIn('rememberTopBarBackdrop(', controls)
        self.assertIn('if (backdrop == null) 1f', controls)
        self.assertIn('if (backdrop == null) Modifier else Modifier.textureBlur(', controls)
        self.assertLess(controls.index('MoonRailGlass(backdrop,'), controls.index('ChatIconButton(icon,'))

    def test_navigation_keeps_rail_surface_and_uses_soft_themed_linework(self):
        icons = (CHAT.parent.parent.parent / 'icons' / 'ChatPreviewIcons.kt').read_text()
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('M5.5 14.2 12 7.7l6.5 6.5', icons)
        self.assertIn('C8.1 12.1 10.2 9.3 12 9.3s3.9 2.8 6.5 6.1', icons)
        self.assertIn('C8.1 11.9 10.2 14.7 12 14.7s3.9-2.8 6.5-6.1', icons)
        self.assertIn('val keyInk = accent.copy', controls)
        self.assertIn('val disabledInk = colors.onSurface.copy', controls)
        self.assertIn('tint = if (enabled)', controls)
        self.assertIn('Box(modifier.size(RailKeySize, RailHeight)', controls)
        self.assertIn('.clip(CircleShape)', controls)

    def test_moon_rail_shares_short_viewports_and_keeps_all_four_actions(self):
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('RailKeySize = 48.dp', controls)
        self.assertIn('RailGap = 14.dp', controls)
        self.assertIn('RailKeySize * 4 + RailGap * 3 + RailInset * 2', controls)
        self.assertIn('Arrangement.SpaceBetween', controls)
        self.assertIn('weight(1f, fill = false)', controls)
        for action in ('Top', 'Previous', 'Next', 'Bottom'):
            self.assertIn(f'MessageNavigationAction.{action.upper()} -> ChatPreviewIcons.Navigation{action}', controls)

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
