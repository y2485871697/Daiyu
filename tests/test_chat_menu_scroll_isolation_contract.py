"""Production wiring guards; work/isolation behavior lives in Compose runtime JUnit tests."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class ChatMenuScrollIsolationContract(unittest.TestCase):
    def test_outside_assistant_dismiss_finishes_chat_cleanup_with_one_refresh(self):
        source = (APP / 'MainActivity.kt').read_text()
        close = source.split('private fun dismissAssistantFlow()', 1)[1].split('private var assistantAvatarRevision', 1)[0]
        chat, other = close.split('if (returnPage == "chat") returnToChat() else {', 1)
        self.assertNotIn('dismissSidebar()', chat)
        self.assertNotIn('refresh()', close)
        for cleanup in ('assistantEditingId = null', 'assistantPicker = false',
                        'assistantSelectionOwner = null', 'assistantEditReturnPage = "chat"',
                        'assistantEditReturnToSidebar = false'):
            self.assertIn(cleanup, chat)
        self.assertIn('dismissSidebar()', other)
        self.assertIn('retainedPage = returnPage', other)
        def normalized_code(block):
            return ' '.join('\n'.join(line.partition('//')[0]
                                      for line in block.splitlines()).split())

        self.assertIn('private fun returnToChat() = returnToChat(refreshState = true)', source)
        restore, finish = source.split('private fun returnToChat(refreshState: Boolean)', 1)[1].split(
            'private fun finishChatReturn(request: ChatReturnRefresh?)', 1)
        finish = finish.split('private fun openSkillManagement()', 1)[0]
        self.assertEqual(normalized_code("""
            : Unit = ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_HANDLER) {
                commitChatReturn(refreshState)
            }
            private fun commitChatReturn(refreshState: Boolean) {
            dismissSidebarState()
            dismissChatModels(); modelDraft = null; editingSettings = null; editingCatalogIdentity = null; modelEditingOwner = null; modelError = null
            cancelRestorePreview(); prompt = null; searchPage = null; retainedPage = "chat"
            if (activityUsable() && voiceForeground) {
                val pending = chatReturnRefresh?.takeIf { it.conversation == selected?.id && it.editor == editorGeneration }
                if (pending == null) chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, refreshState)
                else pending.full = pending.full || refreshState
                ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_ADMIT) {
                    chatState = chatState.copy(composer = withComposerAdmission(chatState.composer))
                }
            }
        }
        """), normalized_code(restore))
        self.assertEqual(normalized_code("""
            : Unit = ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_IDLE) {
                settleChatReturn(request)
            }
            private fun settleChatReturn(request: ChatReturnRefresh?) {
            if (request == null || chatReturnRefresh !== request || !activityUsable() || !voiceForeground ||
                retainedPage != "chat" || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
            chatReturnRefresh = null
            if (request.conversation != selected?.id || request.editor != editorGeneration) return
            ReplayFrameProbe.timed(ReplayFrameProbe.Area.RESUME) {
                if (request.full || streamPending() || controller.videoSendState() != null) refresh() else publishChat(rowsChanged = false)
            }
        }
        """), normalized_code(finish))
        self.assertEqual(1, (restore + finish).count('refresh()'))
        pending = source.split('private fun streamPending(): Boolean =', 1)[1].split('private fun streamChanged(', 1)[0]
        self.assertIn('it.owner == selected?.id && it.editor == editorGeneration', normalized_code(pending))
        host = source.split('val returnRefreshRequest = chatReturnRefresh', 1)[1].split(
            'BackHandler(enabled = retainedPage != "chat") {', 1)[0]
        self.assertIn('app.daiyu.android.ui.navigation.PageBackGestureHost(', host)
        self.assertIn(normalized_code("""
            retainedRootActive = retainedPage == "chat",
            idleRequestKey = returnRefreshRequest,
            onTransitionIdle = { finishChatReturn(returnRefreshRequest) },
        """), normalized_code(host))
        self.assertEqual(1, host.count('finishChatReturn('))

    def test_covered_navigation_does_not_subscribe_chat_actions_to_each_pop(self):
        activity = (APP / 'MainActivity.kt').read_text()
        self.assertIn('chatActionRoute by retainedChatActionRoute({ retainedPageState }, { contextManagementEntryEpoch })', activity)
        build = activity.split('internal fun buildChatActions(', 1)[1].split('return ChatScreenActions(', 1)[0]
        self.assertIn('val actionRoute = chatActionRoute', build)
        self.assertIn('val renderedContextEntryEpoch = actionRoute.entryEpoch', build)
        self.assertIn('val behindCompressionDialog = actionRoute.behindCompressionDialog', build)
        self.assertIn('renderedContextEntryEpoch != null && renderedContextEntryEpoch == contextManagementEntryEpoch', build)
        self.assertNotIn('val renderedContextEntryEpoch = contextManagementEntryEpoch', build)
        self.assertNotIn('val behindCompressionDialog = retainedPage', build)

    def test_retained_overflow_loses_ownership_on_navigation_not_lifecycle_pause(self):
        activity = (APP / 'MainActivity.kt').read_text()
        call = activity.split('DaiyuChatScreen(pageState, pageActions,', 1)[1].split('readAutomaticCompression = {', 1)[0]
        self.assertIn('derivedStateOf(structuralEqualityPolicy()) { retainedPageState == "chat" }', activity)
        self.assertIn('menuAvailable = chatRouteSelected && retainedPage == "chat" && !sidebarVisible', call)
        self.assertNotIn('menuAvailable = routeActive', call)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('menuAvailable: Boolean = true', screen)
        self.assertIn('menuAvailable = menuAvailable', screen)
        top = (CHAT / 'ChatTopBar.kt').read_text()
        self.assertIn('val menuExpanded = expanded && menuAvailable', top)
        self.assertIn('SideEffect { if (!menuAvailable && expanded) expanded = false }', top)
        self.assertIn('ChatOverflowMenu(menuExpanded,', top)
        self.assertNotIn('if (menuAvailable) ChatOverflowMenu(', top)
        self.assertIn('enabled = menuAvailable', top)
        self.assertIn('{ expanded = false; actions.onOpenSidebar() }', top)
        self.assertIn('{ expanded = false; actions.onMenuAction(ChatMenuAction.COLLABORATION) }', top)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatMenuEntryActivityTest.kt').read_text()
        self.assertIn('testExternalPageEntryClosesRetainedOverflowAndReturnDoesNotReopenIt', tests)
        self.assertIn('testOpeningSidebarClosesOverflowBeforeSettingsAndKeepsDraft', tests)
        self.assertIn('controls.onMenuAction(ChatMenuAction.SETTINGS)', tests)

    def test_page_passes_a_deferred_configuration_reader_to_the_menu_leaf(self):
        activity = (APP / 'MainActivity.kt').read_text()
        call = activity.split('DaiyuChatScreen(pageState, pageActions,', 1)[1].split('callUi =', 1)[0]
        before_reader, reader = call.split('readAutomaticCompression = {', 1)
        self.assertNotIn('automaticCompression = automaticCompression', before_reader)
        self.assertNotIn('automaticCompressionPending = automaticCompressionPending', before_reader)
        self.assertIn('pageCompression', reader)
        self.assertIn('val pageCompression = app.daiyu.android.ui.screens.chat.conversation.ChatAutomaticCompressionState(', activity)
        self.assertIn('automaticCompression, automaticCompressionPending)', activity)
        for name in ('ChatScreen.kt', 'ChatTopBar.kt'):
            source = (CHAT / name).read_text()
            self.assertIn('readAutomaticCompression: (() -> ChatAutomaticCompressionState)? = null', source)
            self.assertIn('readAutomaticCompression = readAutomaticCompression', source)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('chatHeaderBinding(state, actions.headerWrites(), readAutomaticCompression, menuAvailable)', screen)
        self.assertIn('readAutomaticCompression = header.readAutomaticCompression', screen)
        overflow = (CHAT / 'ChatMenus.kt').read_text().split('internal fun ChatOverflowMenu(', 1)[1].split('private fun ChatMenuItem(', 1)[0]
        self.assertLess(overflow.index('ChatAnchoredMenu('), overflow.index('ChatAutomaticCompressionContent('))
        self.assertIn('ChatAutomaticCompressionContent(readAutomaticCompression ?: {', overflow)
        self.assertIn('ChatAutomaticCompressionState(automaticCompression, automaticCompressionPending)', overflow)
        self.assertIn('ChatMenuAction.AUTO_COMPRESS -> compression.enabled', overflow)
        self.assertIn('ChatMenuAction.AUTO_COMPRESS -> compression.enabled != null && !compression.pending', overflow)

    def test_overlay_ownership_is_read_below_the_captured_page_restart_scope(self):
        source = (CHAT / 'ChatMenuLayer.kt').read_text()
        host, overlay = source.split('private fun BoxScope.ChatMenuOverlay(', 1)
        host = host.split('internal fun ChatMenuLayer(', 1)[1]
        overlay = overlay.split('internal fun ChatAnchoredMenu(', 1)[0]
        self.assertIn('ChatMenuCaptureContent(state) { capture ->', host)
        self.assertIn('Box(Modifier.fillMaxSize().captureForTopBar(if (capture) backdrop else null)) { content() }', host)
        self.assertIn('ChatMenuOverlay(state, backdrop, diagnostic, probe)', host)
        self.assertNotIn('state.active', host)
        self.assertNotIn('mutableStateOf(Rect.Zero)', host)
        self.assertIn('Modifier.matchParentSize().windowInsetsPadding(', overlay)
        self.assertIn('ChatMenuOverlayContent(state) { menu ->', overlay)
        runtime = (CHAT / 'ChatMenuOverlayContent.kt').read_text()
        self.assertIn('var active by mutableStateOf<T?>(null)', runtime)
        self.assertIn('content(state.active != null)', runtime)
        self.assertIn('state.active?.let { menu ->', runtime)
        self.assertIn('key(menu) { content(menu) }', runtime)
        leaf = (CHAT / 'ChatAutomaticCompressionContent.kt').read_text()
        self.assertIn('@Composable\ninternal fun ChatAutomaticCompressionContent(', leaf)
        self.assertIn('content(readState())', leaf)

    def test_capture_gates_only_the_modifier_for_the_full_mounted_lifetime(self):
        source = (CHAT / 'ChatMenuLayer.kt').read_text()
        host = source.split('internal fun ChatMenuLayer(', 1)[1].split('private fun BoxScope.ChatMenuOverlay(', 1)[0]
        self.assertEqual(1, host.count('{ content() }'))
        self.assertEqual(1, host.count('.captureForTopBar('))
        self.assertIn('captureForTopBar(if (capture) backdrop else null)', host)
        runtime = (CHAT / 'ChatMenuOverlayContent.kt').read_text()
        capture = runtime.split('internal fun <T : Any> ChatMenuCaptureContent(', 1)[1].split('/** Keep menu ownership', 1)[0]
        self.assertIn('content(state.active != null)', capture)
        self.assertNotIn('expanded', capture)
        owner = source.split('internal fun ChatAnchoredMenu(', 1)[1].split('internal fun ChatGlassMenuSurface(', 1)[0]
        for token in ('if ((expanded || mounted) && layer != null)', 'delay(PopupExitRetentionMillis)',
                      'DisposableEffect(layer, menu)', 'if (layer.active === menu) layer.active = null'):
            self.assertIn(token, owner)
        wrapper = (APP / 'ui/components/TopBarBackdrop.kt').read_text()
        self.assertIn('if (Build.VERSION.SDK_INT < 33 || backdrop == null) this else layerBackdrop(backdrop)', wrapper)
        # The shared production wrapper protects both nested hosts, not only an isolated fixture.
        self.assertIn('ChatMenuLayer(modifier.fillMaxSize())', (APP / 'ui/components/ConversationSidePaneScaffold.kt').read_text())
        self.assertIn('ChatMenuLayer(', (CHAT / 'ChatScreen.kt').read_text())

    def test_capture_replays_an_inner_display_list_instead_of_drawing_the_page_twice(self):
        source = (APP / 'ui/components/TopBarBackdrop.kt').read_text()
        helper = source.split('internal fun Modifier.captureForTopBar(', 1)[1].split('@Composable', 1)[0]
        self.assertIn('layerBackdrop(backdrop).graphicsLayer()', helper)
        self.assertNotIn('graphicsLayer().layerBackdrop', helper)
        self.assertIn('Build.VERSION.SDK_INT < 33 || backdrop == null', helper)
        renderer = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/BackdropDrawIsolationTest.kt').read_text()
        for token in ('Modifier.layerBackdrop(checkNotNull(backdrop))', 'AtomicIntegerArray',
                      'testProductionMenuOpenExitAndReopenDoNotRedrawTheStaticBodyPerAnimationFrame',
                      'testParentRedrawReusesBodyAndContentChangesAndResizeStayLive',
                      'node("draw-count-body").captureToImage()', 'initial, draws.get(0)',
                      'assertSame(modifier, modifier.captureForTopBar(null))'):
            self.assertIn(token, renderer)

    def test_resume_invalidates_inside_the_capture_display_list_without_remounting_content(self):
        source = (APP / 'ui/components/TopBarBackdrop.kt').read_text()
        helper = source.split('internal fun Modifier.captureForTopBar(', 1)[1].split('private data object', 1)[0]
        self.assertIn('layerBackdrop(backdrop).graphicsLayer().then(ResumeBackdropCaptureElement)', helper)
        node = source.split('private class ResumeBackdropCaptureNode', 1)[1].split('@Composable', 1)[0]
        for token in ('CompositionLocalConsumerModifierNode', 'ObserverModifierNode', 'LifecycleEventObserver',
                      'override fun onAttach() = observeLifecycle()',
                      'override fun onObservedReadsChanged() = observeLifecycle()',
                      'observeReads {', 'currentValueOf(LocalLifecycleOwner).lifecycle',
                      'if (current !== lifecycle)', 'current.addObserver(this)',
                      'if (event == Lifecycle.Event.ON_RESUME) invalidateDraw()',
                      'override fun ContentDrawScope.draw() = drawContent()'):
            self.assertIn(token, node)
        owner = node.split('if (current !== lifecycle)', 1)[1].split('override fun onStateChanged', 1)[0]
        self.assertLess(owner.index('lifecycle?.removeObserver(this)'), owner.index('current.addObserver(this)'))
        detach = node.split('override fun onDetach()', 1)[1]
        self.assertIn('lifecycle?.removeObserver(this)', detach)
        self.assertIn('lifecycle = null', detach)
        self.assertNotIn('delay(', node)
        self.assertNotIn('withFrameNanos', node)
        self.assertNotIn('key(', node)

    def test_real_chat_drawer_visual_state_does_not_follow_lifecycle_activation(self):
        activity = (APP / 'MainActivity.kt').read_text()
        root = activity.split('val rootChatContent: @Composable (Boolean) -> Unit = rememberRetainedRootContent(', 1)[1]
        call = root.split('ConversationSidePaneScaffold(', 1)[1].split('onOpen =', 1)[0]
        self.assertIn('visible = chatRouteSelected && sidebarVisible', call)
        self.assertIn('backHandlerEnabled = routeActive', call)
        self.assertNotIn('visible = routeActive && sidebarVisible', call)
        # Pausing still revokes interaction; only the visual-intent wiring changes.
        host = (APP / 'ui/navigation/PageBackGestures.kt').read_text()
        self.assertIn('val rootActive = retainedRootActive && resumed', host)
        self.assertIn('PageRetainedContent(retainedRootVisible, rootActive, inputOwned = retainedRootActive)', host)
        self.assertIn('retainedRootContent(active)', host)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneVisualTest.kt').read_text()
        for token in ('testRealOpenedDrawerKeepsPositionAcrossPauseResume',
                      'testRealOpenedDrawerKeepsPositionAcrossHomeResume',
                      'ViewTreeObserver.OnDrawListener', 'ViewTreeObserver.OnGlobalLayoutListener',
                      'whilePaused = {'):
            self.assertIn(token, tests)
        sample = tests.split('sample = { kind ->', 1)[1].split('catch (failure: Throwable)', 1)[0]
        self.assertIn('val coordinates = drawerNode.layoutInfo.coordinates', sample)
        self.assertIn('val placed = drawerNode.layoutInfo.isPlaced', sample)
        self.assertIn('val attached = coordinates.isAttached', sample)
        self.assertIn('Closed control must no longer place the drawer', tests)
        self.assertIn('assertEquals(message, baseline.placed, frame.placed)', tests)

    def test_refresh_and_toggle_keep_authoritative_io_and_pending_gates(self):
        source = (APP / 'MainActivity.kt').read_text()
        on_more = source.split('onMore = { if (currentChat()) {', 1)[1].split('} },', 1)[0]
        self.assertIn('refreshAutomaticCompression()', on_more)
        self.assertIn('if (manualCompressionSeed == null) loadManualCompression()', on_more)
        refresh = source.split('private fun refreshAutomaticCompression() {', 1)[1].split('private fun loadManualCompression()', 1)[0]
        self.assertIn('if (automaticCompressionPending) return', refresh)
        self.assertIn('automaticCompressionPending = true', refresh)
        self.assertIn('withContext(Dispatchers.IO)', refresh)
        self.assertIn('ProductionCompressionSettingsStore(applicationContext).snapshot()', refresh)
        self.assertIn('snapshot().automatic', refresh)
        self.assertIn('automaticCompression = value', refresh)
        self.assertNotIn('manualCompressionSeed', refresh)
        self.assertNotIn('ManualCompressionSettingsStore', refresh)
        self.assertIn('automaticCompressionPending = false', refresh)
        toggle = source.split('private fun toggleAutomaticCompression() {', 1)[1].split('private fun openChatModels(', 1)[0]
        for guard in ('val expected = automaticCompression ?: return', 'if (automaticCompressionPending) return',
                      'store.changeAutomatic(expected).automatic', 'automaticCompression = result.getOrNull()'):
            self.assertIn(guard, toggle)

    def test_glass_placement_exit_and_scroll_mechanisms_remain_enabled(self):
        source = (CHAT / 'ChatMenuLayer.kt').read_text()
        for token in ('rememberTopBarBackdrop()', 'blurRadius = 24f', 'saturation = 1.35f',
                      '.clip(shape).then(blur)', 'rememberPopupMotion(menu.expanded())',
                      'BackHandler(enabled = menu.expanded(), onBack = menu.onDismiss)',
                      '0.15f + 0.85f * motion.fraction.value', 'TransformOrigin(1f, if (menu.preferAbove) 1f else 0f)',
                      'surface.place(x, y)', 'delay(PopupExitRetentionMillis)',
                      'if (!menu.expanded()) event.changes.forEach { it.consume() }',
                      'else Modifier.clearAndSetSemantics { testTag = "chat-menu-exiting" }', 'menu.onDismiss()',
                      '.verticalScroll(rememberScrollState())'):
            self.assertIn(token, source)
        messages = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('snapshotFlow { Triple(scrollResumed, currentDragging, listState.isScrollInProgress) }', messages)
        self.assertIn('LazyColumn(state = listState, flingBehavior = archiveFling, userScrollEnabled = pageActive && !initialPositionPending && !retainingRows && presentationActive', messages)
        self.assertNotIn('readAutomaticCompression', messages)


if __name__ == '__main__':
    unittest.main()
