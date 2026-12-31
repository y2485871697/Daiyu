"""The real MainActivity return path, not the Compose-only retained-chat harness."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'


def body(source, signature):
    start = source.index('{', source.index(signature)) + 1
    depth = 1
    for end in range(start, len(source)):
        depth += (source[end] == '{') - (source[end] == '}')
        if depth == 0:
            return source[start:end]
    raise AssertionError(f'unclosed function: {signature}')


class ChatReturnRefreshContractTest(unittest.TestCase):
    def setUp(self):
        self.main = (APP / 'MainActivity.kt').read_text()

    def test_return_keeps_cleanup_order_guards_and_only_the_final_refresh(self):
        entry = body(self.main, 'private fun returnToChat(refreshState: Boolean)')
        self.assertEqual('commitChatReturn(refreshState)', entry.strip())
        returned = body(self.main, 'private fun commitChatReturn(refreshState: Boolean)')
        for cleanup in ('dismissSidebarState()', 'dismissChatModels()', 'cancelRestorePreview()', 'retainedPage = "chat"'):
            self.assertIn(cleanup, returned)
        self.assertIn('chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, refreshState)', returned)
        self.assertIn('pending.full = pending.full || refreshState', returned)
        self.assertNotIn('chatState.composer.copy(enabled = false)', returned)
        self.assertIn('chatState = chatState.copy(composer = withComposerAdmission(chatState.composer))', returned)
        self.assertNotIn('refresh()', returned)
        self.assertNotIn('publishChat(', returned)
        idle = body(self.main, 'private fun finishChatReturn(')
        self.assertEqual('settleChatReturn(request)', idle.strip())
        settled = body(self.main, 'private fun settleChatReturn(')
        for guard in ('chatReturnRefresh !== request', '!activityUsable()', '!voiceForeground',
                      'retainedPage != "chat"', 'Lifecycle.State.RESUMED', 'request.conversation != selected?.id',
                      'request.editor != editorGeneration'):
            self.assertIn(guard, settled)
        # While covered, a stream invalidates the visible snapshot without rebuilding it.
        # It is a full-refresh reason only for this conversation and editor generation.
        pending = self.main.split('private fun streamPending(): Boolean =', 1)[1].split('private fun streamChanged(', 1)[0]
        self.assertEqual('deferredStream?.let { it.owner == selected?.id && it.editor == editorGeneration } == true',
                         ' '.join(pending.split()))
        self.assertIn('if (request.full || streamPending() || controller.videoSendState() != null) refresh() else publishChat(rowsChanged = false)', settled)
        self.assertEqual(1, settled.count('refresh()'))
        self.assertLess(settled.index('request.editor != editorGeneration'), settled.index('streamPending()'))
        self.assertLess(settled.index('chatReturnRefresh = null'), settled.index('if (request.full'))
        self.assertIn('private fun returnToChat() = returnToChat(refreshState = true)', self.main)
        self.assertIn('private val listener: () -> Unit = { refresh() }', self.main)
        self.assertIn('"settings", "permission-check" -> returnToChat(refreshState = false)', self.main)
        self.assertIn('"permission-check" -> app.daiyu.android.ui.screens.settings.PermissionCheckScreen(\n                        onBack = { returnToChat(refreshState = false) }', self.main)
        self.assertIn('onBack = { returnToChat(refreshState = false) }, onRoute = { route -> openSettingsFromPage(route) }', self.main)
        self.assertIn('if (skillsReturnPage == "settings") retainedPage = "settings" else returnToChat(refreshState = false)', self.main)
        state = body(self.main, 'private fun dismissSidebarState()')
        self.assertIn('sidebarVisible = false; speechHost.setVisible(retainedPage == "chat")', state)
        self.assertIn('imageHost.setVisible(retainedPage == "chat", selected?.id?.value,\n'
                      '            keepThumbnails = retainsChatThumbnails(retainedPage))', state)
        dismiss = body(self.main, 'private fun dismissSidebar()')
        self.assertEqual('''
        dismissSidebarState()
        if (activityUsable()) refresh()
    ''', dismiss)

    def test_return_idle_defers_work_without_masking_admission_and_keeps_owner_boundaries(self):
        self.assertIn('retainedRootActive = retainedPage == "chat"', self.main)
        self.assertIn('onTransitionIdle = { finishChatReturn(returnRefreshRequest) }', self.main)
        self.assertIn('idleRequestKey = returnRefreshRequest', self.main)
        self.assertIn('composer = projectedVoiceComposer().copy(', self.main)
        self.assertNotIn('it.enabled && routeActive', self.main)
        for signature in ('private fun composerShortcutAvailable()', 'private fun currentChatControlAvailable()',
                          'private fun composerPageAvailable(', 'private fun composerProjectionCurrent(',
                          'private fun composerInputIdle('):
            expression = self.main.split(signature, 1)[1].split('\n    private ', 1)[0]
            self.assertNotIn('chatReturnRefresh', expression)
        self.assertIn('voiceForeground && messageActionVisit', self.main)
        self.assertIn('private fun composerPageAvailable(ignoreSidebar: Boolean = false) = (ignoreSidebar || !sidebarVisible) && controller.ready && selectionReady', self.main)
        self.assertNotIn('if (chatReturnRefresh != null) return@guard', self.main)
        # The only null guard deduplicates a pending stream catch-up on a direct
        # route change (e.g. an external intent). It must never gate a control.
        route = body(self.main, 'private var retainedPage: String')
        catch_up = ('if (value == "chat" && streamPending() && voiceForeground && chatReturnRefresh == null) '
                    'chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, true)')
        self.assertIn(catch_up, ' '.join(route.split()))
        self.assertEqual(1, self.main.count('chatReturnRefresh == null'))
        self.assertNotIn('null == chatReturnRefresh', self.main)
        self.assertIn('val allowed = composerAvailable && currentPage', self.main)
        admission = body(self.main, 'private fun withComposerAdmission(')
        self.assertIn('val currentPage = composerProjectionCurrent(composer)', admission)
        projection = self.main.split('private fun composerProjectionCurrent(', 1)[1].split('private fun composerInputIdle(', 1)[0]
        self.assertIn('dataRevision == controller.dataRevision', projection)
        self.assertIn('composer.editorGeneration == editorGeneration', projection)
        self.assertNotIn('chatReturnRefresh', admission)
        self.assertNotIn('publishChat(', admission)
        self.assertIn(').let(::withComposerAdmission)', self.main)
        self.assertIn('if (value != "chat") chatReturnRefresh = null', self.main)
        for signature in ('override fun onPause()', 'override fun onResume()', 'override fun onDestroy()'):
            self.assertIn('chatReturnRefresh = null', body(self.main, signature))
        self.assertIn('if (field != value) { chatReturnRefresh = null;', self.main)
        host = (APP / 'ui/navigation/PageBackGestures.kt').read_text()
        idle = host.split('val currentTransitionIdle by rememberUpdatedState', 1)[1].split('val showDeparture', 1)[0]
        self.assertIn('idleRequestKey', idle)
        self.assertIn('resumed && !transitionRunning && !state.active && !state.gestureVisualActive', idle)
        self.assertIn('val returnMotionActive = resumed && !departureInterrupted && departing && departure?.forward == false', host)
        self.assertIn('val transitionRunning = activeDeparture || returnMotionActive', host)
        self.assertNotIn('layers.setMotionActive(', host)
        self.assertNotIn('delay(', idle)
        self.assertNotIn('visualProgress', idle)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for method in ('testTransitionIdleWaitsForCommittedDeparture', 'testTransitionIdleWaitsForCancelledGesture',
                       'testTransitionIdleConsumesNewRequestOnAlreadyIdleRoute'):
            self.assertIn('fun ' + method + '()', regression)

    def test_real_return_tail_regression_uses_first_drag_before_idle_or_manual_publication(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        regression = body(source, 'fun testRealChatReturnFirstDrawerSwipeAndControlsWorkBeforeMotionIdle()')
        drag = regression.index('the first drawer drag works while return work is pending')
        publish = 'invokeHost(activity, "publishChat", false, state.scrollRequest, false)'
        self.assertEqual(1, regression.count('"publishChat"'))
        self.assertLess(drag, regression.index(publish))
        pending = regression.index('publication does not consume the pending refresh')
        self.assertLess(regression.index(publish), pending)
        self.assertLess(pending, regression.index('advanceTimeBy(1000)'))
        self.assertIn('ui.onNodeWithTag("chat-reasoning").performTouchInput { click() }', regression)
        self.assertIn('getThinkingPicker', regression)
        self.assertIn('page-back-departure', regression)
        self.assertIn('ui.onNodeWithTag("page-back-target").assertExists()', regression)
        capture = regression.index('captureScreenNode(ui.onNodeWithTag("page-back-host"), advanceAnimationClock = false)')
        release = regression.index('ui.onNodeWithTag("page-back-host").performTouchInput { up() }', capture)
        self.assertLess(capture, release)
        self.assertLess(release, regression.index('ui.onNodeWithTag("page-back-departure").assertExists()'))
        self.assertIn('first drawer swipe opens the sidebar', regression)
        self.assertIn('fun testReturnAdmissionKeepsUnsynchronizedDataAndEditorDisabled()', source)

    def test_retained_tools_keep_display_structure_and_gate_only_actions_and_reads(self):
        self.assertIn('dedicatedTool = { step -> DedicatedQuestion(step, routeActive && pageCurrent && presented) }', self.main)
        self.assertIn('toolContent = { step -> ToolTrustedContent(step, routeActive && pageCurrent && presented) }', self.main)
        self.assertNotIn('routeActive && DedicatedQuestion(step)', self.main)
        self.assertNotIn('if (routeActive) ToolTrustedContent(step)', self.main)
        trusted = body(self.main, 'private fun ToolTrustedContent(')
        self.assertIn('val currentActive by rememberUpdatedState(active)', trusted)
        self.assertIn('if (currentActive && editorGeneration == editor', trusted)
        self.assertNotIn('retainedPage == "chat"', trusted)
        question = body(self.main, 'private fun DedicatedQuestion(')
        self.assertIn('active && !sidebarVisible && displayWindow == null && question.canAnswer', question)
        folder = APP / 'ui/screens/chat/conversation'
        child = (folder / 'ChildTaskToolContent.kt').read_text()
        self.assertIn('if (!active) return@LaunchedEffect', child)
        self.assertIn('repeatOnLifecycle(Lifecycle.State.STARTED)', child)
        self.assertIn('finally { controller.unobserve(observer); changed.close() }', child)
        generation = (folder / 'GenerationToolContent.kt').read_text()
        self.assertIn('if (!active || !controller.ready || controller.dataBusy) return@DisposableEffect', generation)
        self.assertNotIn('items = emptyList();', generation)
        self.assertIn('if (--remaining == 0)', generation)
        screenshot = (folder / 'ToolScreenshotContent.kt').read_text()
        self.assertIn('if (!active || !controller.ready || controller.dataBusy) return@DisposableEffect', screenshot)
        self.assertIn('if (cached != null) { image = cached.image;', screenshot)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        test = body(regression, 'fun testRealMainChatReturnKeepsExpandedTrustedToolHeightAndLocalState()')
        for token in ('activity.select(conversation)', 'openSettings()', 'repeat(4)', 'assertRetained()',
                      'retains its composition', 'retains measured height', 'no vertical handoff jump',
                      'node("tool-children:handoff-call").assertIsNotDisplayed()',
                      'ui.onNodeWithTag("tool-children:handoff-call", useUnmergedTree = false).assertDoesNotExist()'):
            self.assertIn(token, test)
        self.assertNotIn('activity.setContent', test)

    def test_custom_subagent_toolbars_share_the_final_copy_entry(self):
        source = (APP / 'ui/SubAgentSettingsScreen.kt').read_text()
        self.assertEqual(2, source.count('LocalPageBackToolbarReturn.current'))
        self.assertEqual(2, source.count('if (pageReturn == null) onBack() else pageReturn(onBack)'))
        self.assertNotIn('IconButton(onClick = onBack)', source)

    def test_fixed_sync_phases_wrap_original_entry_bodies_not_composables_or_io(self):
        self.assertEqual('refresh(null)', body(self.main, 'private fun refresh()').strip())
        refresh = body(self.main, 'private fun refresh(stream: DeferredStream?)')
        publish = body(self.main, 'private fun publishChat(rowsChanged: Boolean,')
        self.assertTrue(refresh.strip().startswith('app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.refresh") {'))
        self.assertTrue(publish.strip().startswith('app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.publish") {'))
        self.assertEqual(1, self.main.count('synchronousTrace("daiyu.chat.refresh")'))
        self.assertEqual(1, self.main.count('synchronousTrace("daiyu.chat.publish")'))
        self.assertIn('if (!activityUsable()) return', refresh)
        self.assertIn('if (controller.dataBusy)', refresh)
        self.assertIn('cancelRestorePreview(); publishChat(); return', refresh)
        self.assertIn('if (!controller.ready || controller.problem?.startsWith("会话恢复失败") == true) { publishChat(); return }', refresh)
        self.assertIn('if (dataRevision != controller.dataRevision)', refresh)
        self.assertIn('if (titleRevision != controller.titleRevision)', refresh)
        self.assertIn('private fun publishChat() = publishChat(rowsChanged = true)', self.main)
        self.assertIn('RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_PUBLISH)', publish)
        self.assertIn('if (rowsChanged) { refreshTimeline(projection) ensureHistoryIndex() }',
                      ' '.join(publish.split()))
        for block in (refresh, publish):
            self.assertNotIn('@Composable', block)
            self.assertNotIn('withContext(', block)
            self.assertNotIn('delay(', block)

    def test_rendered_revision_is_single_entry_deep_list_projection_not_authority(self):
        prepare = body(self.main, 'private fun prepareMessageActionSnapshot()')
        lookup = 'messageActionRenderedRevision.rows(owner, currentShownWindow().messages)'
        self.assertIn('private val messageActionRenderedRevision = MessageActionRenderedRevision(', self.main)
        self.assertIn(lookup, prepare)
        self.assertLess(prepare.index(lookup), prepare.index('if (messageActionKey == key'))
        callback = prepare.split('controller.loadMessageActionSnapshot(owner,', 1)[1]
        self.assertNotIn('messageActionRenderedRevision', callback)
        for guard in ('messageActionVisit === visit', 'messageActionLoading === key',
                      'obsolete = { messageActionLoading !== key }',
                      'activityUsable() && voiceForeground', 'selected?.id == key.conversation',
                      'editorGeneration == key.editor', 'controller.dataRevision == key.data',
                      'key.matchesShown()', 'snapshot.matchesRendered(requested)'):
            self.assertIn(guard, callback)
        self.assertIn('snapshot.matchesRendered(shown.map { it.second })', self.main)
        self.assertIn('messageActionKey?.matchesShown() == true', self.main)
        self.assertIn('rows.size == shown.size && rows.indices.all { index -> rows[index] == shown[index].second }', self.main)
        self.assertIn('snapshot.matchesRendered(rows)', self.main)
        self.assertEqual(1, self.main.count('synchronousTrace("daiyu.chat.action-match")'))
        self.assertEqual(1, self.main.count('synchronousTrace("daiyu.chat.action-revision")'))
        self.assertNotIn('ContextRevision.digest', prepare)
        self.assertIn('snapshot.matchesRendered(requested)', callback)
        helper = (APP / 'MessageActionRenderedRevision.kt').read_text()
        self.assertIn('private var entry: Entry? = null', helper)
        self.assertIn('it.owner == owner && it.rows == rows', helper)
        self.assertIn('current.revision ?: digest(current.rows)', helper)
        self.assertIn('snapshot.rowRevisions.toMap()', helper)
        self.assertIn('it.snapshot === snapshot && it.revisions == revisions', helper)
        self.assertIn('matcher(snapshot, current.rows)', helper)
        self.assertIn('freezeContextMessages(rows)', helper)
        self.assertIn('messageActionRenderedRevision.clear()', body(self.main, 'private fun suspendMessageActionEditor()'))
        freezer = (APP / 'context/ContextPreparationCoordinator.kt').read_text().split('private fun freezeRow(', 1)[1]
        for owner in ('message', 'segment'):
            for field, copy in [('blocks', 'frozenBlocks'), ('protocolItems', 'frozenProtocol'),
                                ('reportedReasoning', 'immutable')]:
                self.assertIn(f'{field} = {copy}({owner}.{field})', freezer)
        self.assertIn('Collections.unmodifiableList(message.historySegments.map', freezer)
        self.assertIn('values is ColdHistoryList<*> -> values', freezer)
        self.assertIn('Collections.unmodifiableList(ArrayList(values))', freezer)
        self.assertIn('@Volatile private var messageActionLoading', self.main)
        worker = (APP / 'ChatController.kt').read_text().split('internal fun loadMessageActionSnapshot(', 1)[1].split('internal fun loadMessageBranchSnapshot(', 1)[0]
        self.assertIn('messageActionStore.snapshot(owner, obsolete = obsolete)', worker)
        self.assertEqual(2, worker.count('if (obsolete()) throw java.util.concurrent.CancellationException()'))
        self.assertIn('messageActionReaders--', worker)
        store = (APP / 'storage/MessageActionStore.kt').read_text().split('private fun readActionProjection(', 1)[1].split('private fun authorizeProjection(', 1)[0]
        self.assertLess(store.index('if (obsolete())'), store.index('database.storedActionMessage('))
        for forbidden in ('toByteArray(', 'MessageDigest', 'hashCode(', 'IdentityHashMap',
                          'serialize', 'database.', 'JSONObject', 'isCurrent', 'MessageActionTarget'):
            self.assertNotIn(forbidden, helper)
        self.assertIn('ContextRevision::digest', helper)

    def test_real_main_regression_counts_sync_work_and_keeps_existing_scope(self):
        android = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        regression = body(android, 'fun testRealMainChatReturnReusesRowsAndSidebarDismissStillRefreshesImmediately()')
        self.assertIn('openSettings()', regression)
        self.assertIn('activity.onBackPressedDispatcher.onBackPressed()', regression)
        self.assertIn('invokeHost(activity, "dismissSidebar")', regression)
        self.assertNotIn('setContent', regression)
        self.assertNotIn('assertRealChatReturn', regression)
        self.assertIn('runtime.enabled = false', regression)
        self.assertIn('recorder.frame(System.nanoTime(), 40_000_000L', regression)
        self.assertIn('expectedRefresh, refreshCount', regression)
        self.assertIn('expectedRefresh = 0', regression)
        self.assertIn('before.turns, after.turns', regression)
        self.assertIn('before.contentRevision, after.contentRevision', regression)
        video = body(android, 'fun testPureChatReturnStillAdoptsVideoReceiptThatRequiredVisibleEditor()')
        self.assertIn('fixture.controller.videoSendState()', video)
        self.assertIn('invokeHost(activity, "settleRetainedVideoReceipt")', video)
        self.assertIn('activity.onBackPressedDispatcher.onBackPressed()', video)
        self.assertIn('transition idle takes the video business refresh fallback', video)
        self.assertIn('listOf("permission-check", "skills", "providers")', regression)
        self.assertIn('recordSynchronous(startWindow = true, expectedRefresh = 0, expectedPublish = 0) { invokeHost(activity, "returnToChat") }', regression)
        self.assertIn('expectedPublish, publishCount', regression)
        for source in ('expectedRefresh = if (full) 1 else 0', 'invokeHost(activity, "finishChatReturn", pending)',
                       'same-owner return requests coalesce', 'settled work consumes the request exactly once',
                       'settled pure return retains rows', 'settled publication recalculates current composer admission'):
            self.assertIn(source, regression)
        self.assertIn('invokeHost(activity, "getChatReturnRefresh")', regression)
        self.assertNotIn('getDeclaredField("chatReturnRefresh")', regression)
        self.assertLess(regression.index('action()'), regression.index('recorder.end('))
        self.assertLess(regression.index('recorder.end('), regression.index('runtime.export()'))
        flow = (ROOT / '.github/workflows/screen-observation-jank-checks.yml').read_text()
        page_scope = flow.split("if os.environ['SCREEN_JANK_CHECK_SCOPE'] == 'page-back':", 1)[1].split('if os.environ', 1)[0]
        self.assertIn('test_chat_return_refresh_contract.py', page_scope)
        self.assertIn('"MESSAGE_ACTION_REVISION"', regression)
        self.assertIn('"MESSAGE_ACTION_MATCH"', regression)
        self.assertIn('warm Compose binding must reuse the unchanged content match', regression)
        self.assertIn('fixture.database.send(user, assistant)', regression)
        self.assertIn('message action snapshot admitted before warm returns', regression)
        self.assertIn('recordSynchronous(startWindow = true) { invokeHost(activity, "refresh") }', regression)
        for name in ('BackPerformanceRecorderTest', 'BackPerformanceRuntimeTest', 'MessageActionRenderedRevisionTest'):
            self.assertEqual(2, flow.count(name))
        classes = flow.split('if [[ $SCREEN_JANK_CHECK_SCOPE == page-back ]]; then', 1)[1].split('\n          fi', 1)[0]
        expected = flow.split("if os.environ['SCREEN_JANK_CHECK_SCOPE'] == 'page-back':", 2)[2].split('suites =', 1)[0]
        self.assertIn('app.daiyu.android.MessageActionRenderedRevisionTest', classes)
        self.assertIn("'MessageActionRenderedRevisionTest'", expected)
        self.assertIn('checks_only.init.gradle', flow)



class ContentRecoveryWitnessContract(unittest.TestCase):
    def test_chat_recovery_is_normal_release_native_draw_numeric_only_and_bounded(self):
        root = Path(__file__).resolve().parents[1]
        code = (root / "app/src/main/kotlin/app/daiyu/android/diagnostics/ChatRecoveryDiagnostics.kt").read_text()
        runtime = (root / "app/src/main/kotlin/app/daiyu/android/diagnostics/RuntimeDiagnostics.kt").read_text()
        chat = (root / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt").read_text()
        self.assertIn("ObserveChatRecovery(pageActive && scrollResumed)", chat)
        start = chat.index("ObserveChatRecovery(pageActive && scrollResumed) {")
        body = chat.index("{", start)
        depth = 1
        for end in range(body + 1, len(chat)):
            depth += (chat[end] == "{") - (chat[end] == "}")
            if depth == 0:
                break
        self.assertEqual(0, depth, "unterminated recovery observer")
        witness = chat[body + 1:end]
        for source in ("listState.layoutInfo", "positionInWindow()", "currentNestedTail.viewportOffset",
                       "currentNestedTail.scrollOffset", "currentNestedTail.contentHeight",
                       "ChatRecoveryGeometry.Item(it.index, it.offset, it.size)"):
            self.assertIn(source, witness)
        # The key is required to reject a different row at the same index.
        # Its only two uses are equality and a numeric trace handle, never the payload.
        match = 'it.index == replyIndex && it.key == turn.listKey'
        handle = 'ChatGeometryTrace.replayOwnerId(turn.listKey)'
        self.assertEqual(1, witness.count(match))
        self.assertEqual(1, witness.count(handle))
        self.assertIn('data class Reply(val owner: Long?', code)
        witness = witness.replace(match, '').replace(handle, '')
        for forbidden in (".key", ".listKey", "scrollToItem", "scrollBy", "forceRemeasure", "invalidate", "turns"):
            self.assertNotIn(forbidden, witness)
        self.assertIn("ViewTreeObserver.OnDrawListener", code)
        self.assertIn("MAX_FRAMES = 16", code)
        self.assertIn("MAX_ITEMS = 6", code)
        self.assertIn("WINDOW_MS = 750L", code)
        self.assertNotIn("BuildConfig", code)
        self.assertNotIn("invalidate", code)
        self.assertIn("NATIVE_DRAW_LAYOUT_NOT_PRESENTATION", runtime)
        self.assertIn("handler.removeCallbacksAndMessages(recorder)", code)
        method = runtime.split("internal fun chatRecovery(", 1)[1].split("private val active", 1)[0]
        self.assertNotIn("!enabled", method)
        self.assertIn("incident.epoch != backGeneration.get()", method)
        self.assertIn('appendRetainedRow(CHAT_RECOVERY, row)', method)
        self.assertIn('"before", incident.before?.json()', method)
        self.assertIn('control?.diagnosticBodyProgress()', witness)
        self.assertIn('control?.hasTerminalDrawReceipt(turn)', witness)
        self.assertIn('body?.first, body?.second', witness)
        self.assertIn('recorder.active(activeNow, before)', code)


    def test_chat_status_bar_space_ignores_visibility_but_keeps_live_bottom_insets(self):
        root = Path(__file__).resolve().parents[1]
        chat = (root / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatScreen.kt").read_text()
        self.assertIn("val statusBars = WindowInsets.statusBarsIgnoringVisibility", chat)
        self.assertIn("remember(view, statusBars) { NativeChatStatusBarInsets(view, statusBars) }", chat)
        self.assertIn(".windowInsetsPadding(stableStatusBars)", chat)
        native = body(chat, "override fun getTop(density: Density)")
        self.assertIn("val composeTop = source.getTop(density)", native)
        self.assertIn("ViewCompat.getRootWindowInsets(view)", native)
        self.assertIn("getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top ?: composeTop", native)
        self.assertLess(native.index("source.getTop(density)"), native.index("ViewCompat.getRootWindowInsets(view)"))
        self.assertNotIn("coerceAtLeast", native)
        self.assertIn("@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)", chat)
        self.assertNotIn("statusBarsPadding", chat)
        self.assertIn(".windowInsetsPadding(conversationInsets)", chat)
        self.assertIn("else WindowInsets.navigationBars.union(WindowInsets.ime)", chat)
        self.assertNotIn("systemBarsIgnoringVisibility", chat)
        self.assertNotIn("navigationBarsIgnoringVisibility", chat)

    def test_status_bar_regression_observes_native_draws_before_visibility_and_home_resume(self):
        root = Path(__file__).resolve().parents[1]
        android = (root / "app/src/androidTest/kotlin/app/daiyu/android/ChatStatusBarInsetsTest.kt").read_text()
        for source in ("ViewTreeObserver.OnDrawListener", "controller.hide(status)", "controller.show(status)",
                       "getInsetsIgnoringVisibility(status)", "GLOBAL_ACTION_HOME", "Lifecycle.Event.ON_RESUME",
                       "restoreOriginalHost(original)", 'node("chat-messages")', "awaitImeFrame",
                       "testStatusBarVisibilityKeepsEveryNativeChatDrawStableAndImeLive",
                       "testHomeReturnKeepsChatGeometryFromFirstNativeDraw"):
            self.assertIn(source, android)
        for forbidden in ("setContent", "captureScreenNode", "takeScreenshot", "Thread.sleep"):
            self.assertNotIn(forbidden, android)
        native = body(android, "private fun assertNativeDraws(")
        self.assertLess(native.index("observer.addOnDrawListener(listener)"), native.index("change()"))
        self.assertIn("if (withIme) atBottom(expected, frame.geometry.list.bottom) else expected", native)
        self.assertIn("nativeExpected(expected, it) == it.geometry", native)
        self.assertIn("nativeExpected(expected, settled), settled.geometry", native)
        self.assertIn("SYSTEM_UI_FLAG_FULLSCREEN", android)
        readiness = body(android, "private fun statusReady(")
        self.assertIn("Build.VERSION.SDK_INT < 30", readiness)
        self.assertIn("getInsetsIgnoringVisibility(status).top == physicalTop", readiness)
        oracle = body(android, "private fun nativeFrame(")
        for source in ("view.getLocationInWindow(position)", "position[1] + view.height",
                       "Type.ime()", "Type.navigationBars()", "getInsetsIgnoringVisibility"):
            self.assertIn(source, oracle)
        self.assertIn("maxOf(frame.imeBottom, frame.navigationBottom)", android)
        visibility = body(android, "fun testStatusBarVisibilityKeepsEveryNativeChatDrawStableAndImeLive()")
        # Only the API 29+ contrast property is conditional, never the draw/IME regression.
        contrast = ('if (Build.VERSION.SDK_INT >= 29) assertFalse("Chat status bar must not add a system scrim", '
                    'activity.window.isStatusBarContrastEnforced)')
        self.assertIn(contrast, ' '.join(visibility.split()))
        self.assertEqual(visibility.count("SDK_INT"), 1)
        self.assertIn('for (withIme in listOf(false, true))', visibility)
        self.assertIn('for (visible in listOf(false, true))', visibility)
        self.assertIn('assertNativeDraws(view, geometry, expected, withIme,', visibility)
        self.assertNotIn("SDK_INT", body(android, "fun testHomeReturnKeepsChatGeometryFromFirstNativeDraw()"))
        flow = (root / "scripts/smoke_boot.sh").read_text()
        self.assertIn("app.daiyu.android.ChatStatusBarInsetsTest", flow)
        self.assertIn("chat_status_bar_only", flow)

if __name__ == '__main__':
    unittest.main()
