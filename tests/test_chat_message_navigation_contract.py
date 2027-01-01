from pathlib import Path
import re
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

    def test_navigation_overlays_messages_without_sampling_them(self):
        layers = (CHAT / 'ChatComposerSurface.kt').read_text()
        screen = (CHAT / 'ChatScreen.kt').read_text()
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertEqual(1, layers.count('rememberTopBarBackdrop()'))
        self.assertIn('ChatMessageBackdrop(backdrop, background)', layers)
        self.assertIn('messageBackdrop = messageBackdrop', screen)
        self.assertIn('Layout(modifier = Modifier.fillMaxSize().then(messageBackdrop?.capture ?: Modifier)', listing)
        self.assertNotIn('backdrop = messageBackdrop?.layer', listing)
        for blurred_rail in ('captureForTopBar(', 'rememberTopBarBackdrop(', 'textureBlur(', '.shadow('):
            self.assertNotIn(blurred_rail, controls)

    def test_navigation_uses_individual_translucent_discs_and_switch_track_ink(self):
        icons = (CHAT.parent.parent.parent / 'icons' / 'ChatPreviewIcons.kt').read_text()
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('Color(if (dark) 0xFF3A3B4C else 0xFFE5E5F1).copy(alpha = .65f)', controls)
        self.assertIn('val keyInk = DaiyuPalette.switchTrack', controls)
        self.assertIn('enabled = interactive && enabled, containerColor = keyFill, containerSize = RailDiscSize', controls)
        self.assertIn('if (enabled) keyInk else keyInk.copy(alpha = .44f)', controls)
        for name, path in (
            ('Top', 'M5.9 10.8'), ('Previous', 'M5.9 14.8'),
            ('Next', 'M18.1 9.2'), ('Bottom', 'M18.1 13.2'),
        ):
            self.assertRegex(icons, rf'previewIcon\("Navigation{name}"\) \{{\s+outline\("{re.escape(path)}[^"\n]+", 1\.95f\)')

    def test_rail_adapts_to_short_viewports_and_keeps_all_four_actions(self):
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('RailKeySize = 48.dp', controls)
        self.assertIn('RailDiscSize = 32.dp', controls)
        self.assertIn('RailIconSize = 22.dp', controls)
        self.assertIn('RailGap = 11.dp', controls)
        self.assertIn('RailKeySize * MessageNavigationAction.entries.size', controls)
        self.assertIn('RailGap * (MessageNavigationAction.entries.size - 1)', controls)
        self.assertIn('Box(Modifier.size(RailKeySize, RailHeight)', controls)
        self.assertIn('Arrangement.SpaceBetween', controls)
        self.assertIn('weight(1f, fill = false)', controls)
        for action in ('Top', 'Previous', 'Next', 'Bottom'):
            self.assertIn(f'MessageNavigationAction.{action.upper()} -> ChatPreviewIcons.Navigation{action}', controls)

    def test_hide_slides_toward_configured_physical_edge_and_fades(self):
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('AnimatedVisibility(visible = show', controls)
        self.assertIn('exit = slideOutHorizontally', controls)
        self.assertIn('val distance = width + edgeInset', controls)
        self.assertIn('if (onRight) distance else -distance', controls)
        self.assertIn('+ fadeOut(animationSpec = tween(MessageNavigationExitMillis))', controls)
        self.assertIn('interactive = show', controls)
        self.assertIn('AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft', listing)
        self.assertIn('clipToBounds().padding(start = MessageNavigationEdgeInset', listing)
        self.assertIn('available = navigationAvailable, onRight = onRight', listing)

    def test_only_message_steps_animate_and_a_new_action_or_user_scroll_can_interrupt(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        nav = listing.split('fun navigateMessages(', 1)[1].split('val viewportHeightPx', 1)[0]
        steps = (CHAT / 'ChatNavigationSteps.kt').read_text()
        select = steps.split('fun select(destination: ScrollSlot)', 1)[1].split('}', 1)[0]
        self.assertLess(select.index('cancelStep()'), select.index('anchor = destination'))
        interrupt = steps.split('fun interrupt(', 1)[1].split('}', 1)[0]
        self.assertLess(interrupt.index('cancelStep()'), interrupt.index('anchor = null'))
        self.assertLess(nav.index('navigation.select(destination)'), nav.index('scrollIntent.navigate(toBottom)'))
        self.assertIn('listMotion.requestScrollToItem(index, Int.MAX_VALUE / 4)', nav)
        self.assertRegex(nav, r'if \(action == MessageNavigationAction.TOP\) \{\s+listMotion.requestScrollToItem\(index\)\s+\} else')
        self.assertLess(nav.index('navigation.select(destination)'), nav.index('navigation.animate(navigationScope, listMotion, destination,'))
        self.assertIn('currentScrollSerial == serial && touchEpoch == gesture', nav)
        self.assertIn('if (ownsStep()) {\n                    track.animateScrollToItem(destination.index)', steps)
        self.assertIn('landed = ownsStep()', steps)
        self.assertIn('eligible() && anchor == destination && slotAt(destination.index) == destination', steps)
        self.assertIn('if (job === coroutineContext[Job])', steps)
        pre_scroll = listing.split('override fun onPreScroll(available: Offset, source: NestedScrollSource)', 1)[1]
        self.assertIn('navigation.interrupt()', pre_scroll.split('override fun onPostScroll', 1)[0])
        self.assertIn('scrollIntent.press()\n                navigation.interrupt()', listing)
        self.assertIn('keepingVisible = { currentDragging || wasDragged || navigation.running }', listing)

    def test_follow_uses_live_last_message_before_saved_or_visible_anchor(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        targets = listing.split('fun navigationTargets()', 1)[1].split('return MessageNavigationTargets', 1)[0]
        self.assertIn('val anchor = if (followBottom) lastMessage else', targets)
        self.assertLess(targets.index('if (followBottom)'), targets.index('navigation.anchor'))
        self.assertLess(targets.index('navigation.anchor'), targets.index('listState.firstVisibleItemIndex'))

    def test_next_is_disabled_when_latest_message_end_is_readable_without_a_pinned_step(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        geometry, targets = listing.split('fun visibleMessageEnd(index: Int)', 1)[1].split('fun navigationTargets()', 1)
        targets = targets.split('fun navigateMessages(', 1)[0]
        self.assertIn('val bottom = layout.viewportEndOffset - currentOcclusionPx', geometry)
        self.assertIn('it.index == index && it.key == key', geometry)
        self.assertIn('item.size > 0 && item.offset < bottom && end > visibleTop(layout) && end <= bottom + 1', geometry)
        self.assertIn('?: if (visibleMessageEnd(lastMessage)) lastMessage', targets)
        self.assertLess(targets.index('navigation.anchor?.takeIf'), targets.index('visibleMessageEnd(lastMessage)'))
        self.assertLess(targets.index('visibleMessageEnd(lastMessage)'), targets.index('listState.firstVisibleItemIndex'))
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('MessageNavigationAction.NEXT -> anchor < lastMessageIndex', controls)

    def test_bottom_navigation_requires_detached_follow_even_with_outer_or_inner_scroll_room(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        targets = listing.split('fun navigationTargets()', 1)[1].split('fun navigateMessages(', 1)[0]
        self.assertRegex(targets, r'canGoBottom = !followBottom && \(listState\.canScrollForward \|\|\s+'
                         r'inner\.bounded && inner\.scrollOffset < inner\.maxOffset \|\| listState\.canScrollBackward\)')
        controls = (CHAT / 'ChatMessageNavigation.kt').read_text()
        self.assertIn('MessageNavigationAction.BOTTOM -> canGoBottom', controls)
        self.assertIn('if (!targets.enabled(action)) return', listing)

    def test_step_indexes_exclude_status_rows_and_only_bottom_restores_follow(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        nav = listing.split('fun navigationTargets()', 1)[1].split('val viewportHeightPx', 1)[0]
        self.assertIn('val lastMessage = currentHistoryPrefix + currentTurns.lastIndex', nav)
        self.assertIn('PREVIOUS -> targets.anchor - 1', nav)
        self.assertIn('NEXT -> targets.anchor + 1', nav)
        self.assertIn('BOTTOM -> currentTailIndex', nav)
        self.assertIn('disclosureViewport.cancelAnchor()', nav)
        self.assertIn('scrollIntent.navigate(toBottom)', nav)
        intent = (CHAT / 'ChatScrollIntent.kt').read_text()
        navigate = intent.split('fun navigate(toBottom: Boolean) {', 1)[1].split('}', 1)[0]
        self.assertIn('touch.value++', navigate)
        self.assertIn('saved.value = toBottom', navigate)
        self.assertIn('pending.value = toBottom', navigate)
        self.assertIn('listMotion.requestScrollToItem(index, Int.MAX_VALUE / 4)', nav)


if __name__ == '__main__':
    unittest.main()
