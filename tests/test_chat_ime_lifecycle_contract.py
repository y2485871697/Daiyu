"""Narrow source wiring guards; device IME behavior remains instrumentation coverage."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = Path('app/src/main/kotlin/app/daiyu/android')
CHAT = MAIN / 'ui/screens/chat/conversation'
ANDROID = Path('app/src/androidTest/kotlin/app/daiyu/android')


class ChatImeLifecycleContractTest(unittest.TestCase):
    def read(self, path):
        return (ROOT / path).read_text()

    def test_window_owns_insets_before_content_and_keeps_resize_dispatch(self):
        host = self.read(MAIN / 'MainActivity.kt')
        create = host.split('override fun onCreate(state: Bundle?)', 1)[1]
        self.assertLess(create.index('enableEdgeToEdge()'), create.index('setContent {'))
        self.assertIn('android:windowSoftInputMode="adjustResize"', self.read(Path('app/src/main/AndroidManifest.xml')))

    def test_ime_padding_is_local_to_conversation_not_header(self):
        screen = self.read(CHAT / 'ChatScreen.kt')
        self.assertEqual(2, screen.count('.windowInsetsPadding('))
        self.assertEqual(1, screen.count('.windowInsetsPadding(stableStatusBars)'))
        self.assertEqual(1, screen.count('.windowInsetsPadding(conversationInsets)'))
        self.assertIn('if (drawerSearchOwnsIme) WindowInsets.navigationBars', screen)
        self.assertIn('WindowInsets.navigationBars.union(WindowInsets.ime)', screen)
        self.assertNotIn('.navigationBarsPadding()', screen)
        self.assertNotIn('.imePadding()', screen)
        header = screen.split('Column(', 1)[1].split('ChatTopBar(', 1)[0]
        self.assertNotIn('imePadding()', header)
        for forbidden in ('animateDpAsState', 'translationY', 'WindowInsets.ime.getBottom'):
            self.assertNotIn(forbidden, screen)

    def test_drawer_coverage_does_not_cut_chat_ime_animation_and_search_claims_its_own_insets(self):
        screen = self.read(CHAT / 'ChatScreen.kt')
        layout_insets = screen.split('val conversationInsets', 1)[1].split('val motionState', 1)[0]
        self.assertNotIn('LocalConversationDrawerBlocksIme', layout_insets)
        self.assertNotIn('drawerBlocksInputForTrace', layout_insets)
        self.assertIn('LocalConversationDrawerSearchOwnsIme.current', screen)
        self.assertIn('if (drawerSearchOwnsIme) 0 else', screen)
        drawer = self.read(MAIN / 'ui/components/ConversationSidePaneScaffold.kt')
        self.assertIn('LocalConversationDrawerBlocksIme provides drawerBlocksIme', drawer)
        self.assertIn('LocalConversationDrawerSearchOwnsIme provides (drawerBlocksIme && searchImeClaimed)', drawer)
        self.assertIn('if (!drawerBlocksIme) searchImeClaimed = false', drawer)
        self.assertIn('claimSearchIme()\n                searchActive = true', drawer)

    def test_drawer_releases_served_editor_only_after_all_ime_insets_rest(self):
        composer = self.read(CHAT / 'ChatComposer.kt')
        self.assertIn('maxOf(ime.getBottom(density), imeSource.getBottom(density), imeTarget.getBottom(density)) > 0', composer)
        self.assertIn('val retainInputConnection = inputOwned || holdClosingEditor', composer)
        self.assertIn('!drawerBlocksInput && pageActive && lifecycle.currentState', composer)
        self.assertIn('.onPreviewKeyEvent { drawerBlocksInput || exitingTextEditor != null }', composer)
        self.assertIn('holdClosingEditor && editorFocus.captureFocus()', composer)
        self.assertIn('onDispose { if (captured) editorFocus.freeFocus() }', composer)
        self.assertIn('.focusRequester(editorFocus)', composer)
        header = self.read(CHAT / 'ChatTopBar.kt')
        drawer_button = header.split('"打开侧边栏"', 1)[1].split('Column(', 1)[0]
        self.assertIn('.keepManagedInputOnTap()', drawer_button)
        self.assertNotIn('dismissImeOnTap', drawer_button)

    def test_drawer_ime_trace_records_same_frame_geometry_without_driving_layout(self):
        screen = self.read(CHAT / 'ChatScreen.kt')
        trace = self.read(CHAT / 'DrawerImeGeometryTrace.kt')
        composer = self.read(CHAT / 'ChatComposer.kt')
        self.assertIn('if (ChatGeometryTrace.active && presentationActive && !drawerSearchOwnsIme)', screen)
        self.assertIn('traceDrawerIme(drawerImeTrace)', screen.split('OnPreDrawListener {', 1)[1])
        self.assertIn('traceDrawerIme(drawnDrawerImeTrace)', screen.split('.windowInsetsPadding(conversationInsets)', 1)[1])
        self.assertIn('bottom = ChatComposerBottomPadding', composer)
        for token in ('if (!keyboardPresent && !armed) return', 'getRootWindowInsets(view)',
                      'composer.positionOnScreen().y + composer.size.height - composerBottomPadding',
                      'windowBottom - maxOf(ime, nav) - composerBottom'):
            self.assertIn(token, trace)

    def test_composer_reservation_uses_same_measure_not_snapshot_feedback(self):
        layers = self.read(CHAT / 'ChatComposerSurface.kt').split('internal fun ChatConversationLayers', 1)[1]
        self.assertIn('SubcomposeLayout', layers)
        self.assertLess(layers.index('subcompose("composer", editorContent)'), layers.index('val bottomInset = editor.height.toDp()'))
        self.assertLess(layers.index('val bottomInset = editor.height.toDp()'), layers.index('subcompose("messages", messageContent.forInsets(topInset, bottomInset))'))
        self.assertLess(layers.index('subcompose("header", headerContent)'), layers.index('val topInset = (bar?.height ?: 0).toDp()'))
        self.assertLess(layers.index('val topInset = (bar?.height ?: 0).toDp()'), layers.index('messageContent.forInsets(topInset, bottomInset)'))
        self.assertIn('rememberUpdatedState(messages)', layers)
        self.assertIn('val messageContent = remember(backdrop, background)', layers)
        self.assertIn('MessageLayerContent { topInset, bottomInset -> currentMessages.value(topInset, bottomInset, source) }', layers)
        self.assertNotIn('currentMessages.value', layers.split('SubcomposeLayout(modifier', 1)[1])
        self.assertLess(layers.index('content.placeRelative(0, 0)'), layers.index('editor.placeRelative(0, height - editor.height)'))
        for forbidden in ('onSizeChanged', 'mutableIntStateOf', 'mutableStateOf'):
            self.assertNotIn(forbidden, layers)

    def test_message_update_reaches_its_own_slot_without_replacing_the_measure_host(self):
        layers = self.read(CHAT / 'ChatComposerSurface.kt')
        relay, host = layers.split('private fun MeasuredChatLayers(', 1)
        self.assertIn('currentMessages.value(topInset, bottomInset, source)', relay)
        self.assertIn('MeasuredChatLayers(modifier, header != null, headerContent, editorContent, messageContent, floatingContent)', relay)
        self.assertNotIn('currentMessages', host)
        self.assertIn('subcompose("messages", messageContent.forInsets(topInset, bottomInset))', host)
        screen = self.read(CHAT / 'ChatScreen.kt')
        self.assertIn('val activeDraw = rememberUpdatedState(presentationActive)', screen)
        self.assertIn('remember(conversationInsets, callCoordinates, drawnDrawerImeTrace, activeDraw)', screen)
        self.assertIn('if (activeDraw.value) callCoordinates.read()?.copy', screen)
        self.assertIn('currentEditor.value(backdrop)', relay)
        self.assertIn('currentHeader.value?.invoke(backdrop)', relay)
        self.assertNotIn('currentEditor', host)
        self.assertNotIn('currentHeader', host)
        self.assertIn('latestCallAnchorChanged(anchor)', screen)
        activity = self.read(MAIN / 'MainActivity.kt')
        lane = activity.split('composerAttachments = { if (routeActive && !sidebarVisible)', 1)[1].split('} })', 1)[0]
        self.assertIn('val hideDraft = pageState.composer.mediaSubmissionKey != null', activity)
        self.assertIn('key(editorGeneration)', lane)
        self.assertIn('VideoComposerPanel(hideDraft)', lane)
        self.assertNotIn('pageState.', lane)

    def test_background_does_not_dismiss_or_restore_chat_input(self):
        helper = self.read(MAIN / 'ui/components/ChatInputIme.kt')
        composer = self.read(CHAT / 'ChatComposer.kt')
        for forbidden in ('DismissImeOnStop', 'pendingStopDismiss', 'postOnAnimation', 'LifecycleEventObserver'):
            self.assertNotIn(forbidden, helper)
        self.assertNotIn('DismissImeOnStop', composer)
        self.assertIn('!lifecycleDismissInProgress && !isInputDismissInProgress()', composer)
        self.assertIn('hideChatInputIme(focus, keyboard, view)', composer)

    def test_lifecycle_activation_does_not_revoke_route_input_ownership(self):
        retained = self.read(MAIN / 'ui/navigation/PageRetainedContent.kt')
        host = self.read(MAIN / 'ui/navigation/PageBackGestures.kt')
        page = self.read(CHAT / 'ChatPageHost.kt')
        composer = self.read(CHAT / 'ChatComposer.kt')
        activity = self.read(MAIN / 'MainActivity.kt')
        self.assertIn('inputOwned: Boolean = active', retained)
        self.assertIn('LocalPageInputOwned = compositionLocalOf { true }', retained)
        self.assertIn('LocalPageContentActive provides active', retained)
        self.assertIn('LocalPageInputOwned provides inputOwned', retained)
        self.assertIn('focusProperties { canFocus = inputOwned }', retained)
        self.assertIn('owner.update(parent.lifecycle.currentState, active)', retained)
        self.assertIn('val rootActive = retainedRootActive && resumed', host)
        self.assertIn('PageRetainedContent(retainedRootVisible, rootActive, inputOwned = retainedRootActive)', host)
        # The initial chat can draw before any visit owns input. Resume state still only gates actions.
        self.assertIn('val drawn = visit === (front ?: wanted)', page)
        self.assertIn('val authorized = visit === front && requested && active && parentAuthorized', page)
        self.assertIn('val inputOwned = visit === front && requested && parentInputOwned', page)
        self.assertIn('LocalPageInputOwned provides inputOwned', page)
        self.assertIn('focusProperties { canFocus = inputOwned }.onPreviewKeyEvent { !authorized }', page)
        effect = composer.split('LaunchedEffect(retainInputConnection)', 1)[1].split('val lifecycle =', 1)[0]
        self.assertIn('if (!retainInputConnection && inputFocused)', effect)
        self.assertIn('val inputOwned = routeInputOwned && !drawerBlocksInput', composer)
        self.assertIn('readOnly = !retainInputConnection', composer)
        self.assertIn('focusProperties { canFocus = retainInputConnection }', composer)
        self.assertNotIn('canFocus = pageActive', composer)
        navigation = self.read(ANDROID / 'ui/navigation/PageImeCompositionActivityTest.kt')
        self.assertIn('testRetainedRootKeepsInputOwnershipButNotActivityWhileParentPaused', navigation)
        self.assertIn('assertTrue(inputOwned)', navigation)
        self.assertIn('assertFalse(contentActive)', navigation)
        self.assertNotIn('it.copy(enabled = it.enabled && routeActive)', activity)
        change = composer.split('onValueChange = { value ->', 1)[1].split('enabled = state.enabled', 1)[0]
        self.assertIn('pageActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)', change)
        self.assertIn('if (!pageActive) return false', composer)
        for forbidden in ('requestFocus(', '.show(', 'postOnAnimation'):
            self.assertNotIn(forbidden, effect)

    def test_drawer_focus_check_handles_only_disabled_missing_semantics(self):
        text = self.read(ANDROID / 'ChatComposerImeActivityTest.kt')
        check = text.split('private fun assertBackgroundDraftDoesNotOwnFocus()', 1)[1].split('fun testDrawerSearchIme', 1)[0]
        self.assertIn('true -> false', check)
        self.assertIn('null -> it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)', check)
        search = text.split('fun testDrawerSearchIme', 1)[1].split('    @OptIn', 1)[0]
        self.assertLess(search.index('node("drawer-search-input").assertIsFocused()'), search.index('performTextReplacement'))
        self.assertIn('assertEquals(baseline.composerBottom, searching.composerBottom, 2f)', search)

    def test_stopped_editor_preserves_local_value_and_host_selection(self):
        composer = self.read(CHAT / 'ChatComposer.kt')
        change = composer.split('onValueChange = { value ->', 1)[1].split('enabled = state.enabled', 1)[0]
        guard = change.index('lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)')
        accepted = change.index('val accepted = editReferenceDraft(next,')
        self.assertLess(guard, accepted)
        self.assertLess(accepted, change.index('if (accepted) {'))
        self.assertLess(change.index('if (accepted) {'), change.index('editingValue = TextFieldValue('))
        self.assertNotIn('actions.onTextChange(', change)
        self.assertNotIn('actions.onSelectionChange(', change)
        fallback = composer.split('fun editReferenceDraft(', 1)[1].split('var contextMode', 1)[0]
        self.assertLess(fallback.index('if (!pageActive) return false'), fallback.index('val edit ='))
        self.assertLess(fallback.index('return edit(references.source, next, start, end)'), fallback.index('actions.onTextChange(next)'))
        self.assertIn('actions.onSelectionChange(start, end)', fallback)
        self.assertNotIn('value.selection.collapsed', change)

    def test_programmatic_show_does_not_repeat_or_use_two_channels(self):
        helper = self.read(MAIN / 'ui/components/ChatInputIme.kt').split('internal suspend fun showChatInputIme', 1)[1].split('/** Observe', 1)[0]
        self.assertEqual(1, helper.count('requestFocus()'))
        self.assertIn('if (keyboard != null) keyboard.show()', helper)
        self.assertIn('else (view.context as? Activity)', helper)
        self.assertEqual(2, helper.count('if (!view.hasWindowFocus()) return'))
        self.assertNotIn('repeat(', helper)
        self.assertNotIn('delay(', helper)

    def test_regressions_cover_home_return_reopen_pause_only_and_same_measure(self):
        android = self.read(ANDROID / 'ChatComposerImeActivityTest.kt')
        home = android.split('private fun keyboardBackgroundRoundTrip', 1)[1].split('fun testReturningFromHome', 1)[0]
        self.assertIn('GLOBAL_ACTION_HOME', home)
        self.assertIn('Lifecycle.Event.ON_STOP', home)
        self.assertIn('stopped.await(5,', home)
        self.assertIn('restoreOriginalHost(original)', home)
        self.assertLess(home.index('stopped.await(5,'), home.index('awaitHomeWindowSettled()'))
        self.assertLess(home.index('awaitHomeWindowSettled()'), home.index('restoreOriginalHost(original)'))
        self.assertIn('assertEquals(originalEditorId, node("chat-draft").fetchSemanticsNode().id)', home)
        self.assertIn('testRealPausedEditorCallbacksCannotChangeDraftOrSelection', android)
        self.assertIn('testRouteDepartureRevokesInputOwnershipWithoutExplicitDismiss', android)
        driver = self.read(ANDROID / 'ComposeActivityTestCase.kt').split('protected fun restoreOriginalHost', 1)[1].split('protected fun awaitHostWindowFocus', 1)[0]
        self.assertIn('am start -n $component -f 0x30020000', driver)
        self.assertNotIn('FLAG_ACTIVITY_CLEAR_TASK', home)
        returned = home.split('awaitHostWindowFocus(original)', 1)[1]
        for forbidden in ('dismissIme()', '.performTouchInput', '.show()', 'requestFocus('):
            self.assertNotIn(forbidden, returned)
        for expected in ('assertIsFocused()', 'assertDraft(draft)', 'assertSelection(1, 4)', 'assertHostSelection(1, 4)',
                         'assertEquals(database, fixture.database.exportBackup())',
                         'settledFrame(visible = !hideBeforeLeaving, before = before)'):
            self.assertIn(expected, returned)
        self.assertIn('sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)', home)
        self.assertIn('repeat(2) { keyboardBackgroundRoundTrip(hideBeforeLeaving = false) }', android)
        self.assertIn('repeat(2) { keyboardBackgroundRoundTrip(hideBeforeLeaving = true) }', android)
        self.assertIn('realPauseResume(activity)', android)
        self.assertIn('onSelectionChange = { start, end ->', android)
        measure = self.read(ANDROID / 'ui/screens/chat/conversation/ChatComposerMeasurePhaseTest.kt')
        self.assertIn('actual > 0', measure)
        self.assertIn('actual, reserved', measure)
        self.assertIn('editorHeight = 150.dp', measure)
        self.assertIn('viewportHeight = 240.dp', measure)


if __name__ == '__main__':
    unittest.main()
