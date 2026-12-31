"""Source wiring only: Android regression verifies real drawer selection and explicit dismissal."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class SidebarSelectionContractTest(unittest.TestCase):
    def test_sidebar_selection_switches_owner_without_close_or_navigation(self):
        host = (SRC / 'MainActivity.kt').read_text()
        callback = host.split('onConversationSelected = ', 1)[1].split('\n', 1)[0]
        self.assertEqual('{ id -> selectPaneConversation(id) },', callback)
        self.assertNotIn('dismissSidebar', callback)
        self.assertNotIn('returnToChat', callback)
        select = host.split('internal fun select(conversation: Conversation?) {', 1)[1].split('private fun sendDraft(', 1)[0]
        self.assertNotIn('sidebarVisible = false', select)
        self.assertIn('check(controller.ready && !controller.dataBusy', select)
        self.assertIn('check(!selectionReady || (pendingTextSend == null && controller.textSendState() == null))', select)
        self.assertIn('controller.database.draft(id, draft)', select)
        self.assertIn('selections[id] = selectionStart to selectionEnd', select)
        self.assertIn('selected = conversation; selectionReady = true; draft = targetDraft', select)
        self.assertIn('val landing = prepared?.scrollTarget?.copy(serial = ++scrollSerial) ?: ChatScrollRequest(++scrollSerial, allowPendingProjection = prepared?.sidebarSwitch == true, bottomAlignRecentWindow = (initialSelection || prepared?.sidebarSwitch == true) && (prepared?.display?.deferredRows ?: 0) > 0)', ' '.join(select.split()))

    def test_selection_feedback_precedes_async_history_and_keeps_pending_highlight(self):
        host = (SRC / 'MainActivity.kt').read_text()
        click = host.split('private fun selectPaneConversation(', 1)[1].split('private fun retainedConversation(', 1)[0]
        self.assertLess(click.index('paneState = paneState.copy(selectedConversationId = id)'),
                        click.index('withContext(Dispatchers.IO) {'))
        self.assertIn('paneSelectionRequest !== request', click)
        self.assertIn('selected?.id != owner || editorGeneration != editor', click)
        self.assertIn('catch (cancelled: kotlinx.coroutines.CancellationException)', click)
        self.assertIn('select(snapshot.conversation, snapshot)', click)
        self.assertIn(
            'if (snapshot.timeline != null && snapshot.timeline.revision != controller.timelineVersion(snapshot.conversation.id)) {',
            ' '.join(click.split()),
        )
        pause = host.split('override fun onPause() {', 1)[1].split('override fun onStop()', 1)[0]
        self.assertIn('cancelPaneConversationSelection()', pause)
        opening = host.split('private fun openSidebar()', 1)[1].split('private fun dismissSidebar()', 1)[0]
        self.assertIn('cancelPaneConversationSelection()', opening)
        self.assertNotIn('retainedConversation(id)', click)
        self.assertIn('selectedConversationId = pendingPaneConversationId ?: selected?.id?.value', host)
        selected = host.split('private fun select(conversation: Conversation?, prepared:', 1)[1].split('private fun sendDraft(', 1)[0]
        self.assertIn('prepared?.conversation?.takeIf { it.id == id } ?: controller.database.visibleConversation(id)', selected)
        self.assertNotIn('database.conversations()', selected)
        self.assertIn('shown = prepared?.messages.orEmpty().toMutableList()', selected)
        self.assertIn('displayWindow = prepared?.display', selected)
        self.assertNotIn('database.messages(', selected)
        self.assertLess(selected.index('paneState = paneState.copy(selectedConversationId = conversation?.id?.value)'),
                        selected.index('val landing = prepared?.scrollTarget'))
        pane = (SRC / 'ui/components/ConversationSidePaneScaffold.kt').read_text()
        self.assertIn('val rowSelected = if (managing) checked else selected', pane)
        self.assertIn('this.selected = rowSelected', pane)

    def test_async_selection_regressions_cover_blocking_latest_failure_and_destroy(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneSwitchActivityTest.kt').read_text()
        for name in ['testSelectionFeedbackPrecedesSlowHistoryAndPaneRefresh',
                     'testLastClickWinsWhenCancelledReadFailsLate',
                     'testFailedHistoryReadRestoresOriginalSelectionAndDraft',
                     'testDestroyedActivityRejectsLateConversationRead']:
            self.assertIn(name, test)
        for fragment in ['assertIsSelected()', 'assertIsNotSelected()',
                         'Looper.myLooper() == Looper.getMainLooper()',
                         'realReader(id)', 'paneRelease.countDown()', 'ui.mainClock.advanceTimeByFrame()',
                         'oldJob.isCompleted', 'closingJob.isCompleted',
                         'assertEquals(0, fixture.opens.get())']:
            self.assertIn(fragment, test)

    def test_display_preparation_is_private_cancelable_and_adopted_only_after_freshness(self):
        host = (SRC / 'MainActivity.kt').read_text()
        click = host.split('private fun selectPaneConversation(', 1)[1].split('private fun retainedConversation(', 1)[0]
        io = click.split('withContext(Dispatchers.IO) {', 1)[1].split('if (paneSelectionRequest !== request', 1)[0]
        self.assertIn('preparePaneSnapshot(id, snapshot, prepare, revision.data,', io)
        prepare = click.split('private suspend fun preparePaneSnapshot(', 1)[1]
        self.assertIn('prepareRestoredMarkdown(snapshot.display, checkActive = checkActive)', prepare)
        self.assertIn('prepare(id, snapshot, checkActive)', prepare)
        self.assertIn(
            'snapshot.copy(presentations = presentations, '
            'timeline = timeline,',
            ' '.join(prepare.split()),
        )
        self.assertNotIn('RetainedToolOutcomes.Snapshot.read(', prepare)
        self.assertIn('toolReceipts = toolReceipts', prepare)
        self.assertIn('toolReceiptReader(snapshot.messages.map { it.second }, snapshot.display)', prepare)
        self.assertIn('installPreparedToolReceipts(prepared)', host)
        self.assertIn('key?.canDisplayFor(currentToolReceiptKey()) == true', host)
        self.assertNotIn('adoptPreparedToolReceipts', host)
        self.assertNotIn('toolPresentations', io)
        normalized_click = ' '.join(click.split())
        self.assertLess(normalized_click.index('if (revision != currentPaneRevision()) {'),
                        normalized_click.index('if (snapshot == null)'))
        self.assertLess(
            normalized_click.index('if (snapshot.timeline != null && snapshot.timeline.revision != controller.timelineVersion(snapshot.conversation.id)) {'),
            normalized_click.index('select(snapshot.conversation, snapshot)'),
        )
        selected = host.split('private fun select(conversation: Conversation?, prepared:', 1)[1].split('private fun sendDraft(', 1)[0]
        self.assertIn('prepared?.presentations?.let { toolPresentations = it }', selected)
        self.assertLess(selected.index('refresh()'), selected.index('publishChat(rowsChanged = false, scrollRequest'))
        self.assertIn('val remapTurns = rowsChanged || chatState.conversationKey != selected?.id?.value ||', host)
        helper = (SRC / 'ui/screens/chat/conversation/HistoryPresentationPreparation.kt').read_text()
        self.assertIn('presentations: ToolPresentationCache = ToolPresentationCache()', helper)
        self.assertIn('presentations.retainBlocks(blocks)', helper)
        self.assertIn('checkActive()', helper)
        for forbidden in ('controller', 'preferences', 'database', 'toolReceipt'):
            self.assertNotIn(forbidden, helper)

    def test_inert_drawer_preview_does_not_start_authority_hydration_until_close(self):
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('displayWindow != null && (sidebarVisible || refreshHistoryLoading || paneDisplayPreparationPending(conversation.id))', host)
        closing = host.split('private fun dismissSidebar()', 1)[1].split('private fun paneRefreshAllowed', 1)[0]
        self.assertIn('dismissSidebarState()', closing)
        self.assertIn('refresh()', closing)
        self.assertIn('ChatTurnMapper.mapDisplay(window, toolReceipt = visibleDisplayReceipts, '
                      'presentations = toolPresentations,', ' '.join(host.split()))
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneSwitchActivityTest.kt').read_text()
        for name in ('testPreparedDisplayDoesNotReparseToolsOrHydrateAuthorityBehindDrawer',
                     'testCancelledPresentationPreparationCannotInstallItsCacheIntoLastSelection',
                     'testOptionalPresentationPreparationFailureStillPublishesIntactHistory'):
            self.assertIn(name, test)
        self.assertIn('assertEquals(0, hydrationReads.get())', test)
        self.assertIn('assertEquals(4, builds.get())', test)
        self.assertIn('assertFalse(onMain.get())', test)

    def test_drawer_settles_visible_reply_without_loading_message_authority(self):
        host = (SRC / 'MainActivity.kt').read_text()
        # Bound the drawer-only method at its own closing brace. The independent
        # post-dismissal reader may compare a reader identity, never hydrate here.
        refresh, after = host.split('private fun refreshDrawerTerminalDisplay(', 1)[1].split('\n    }\n', 1)
        self.assertIn('private data class RefreshReceipts(', after.split('private fun startingPaneTail(', 1)[0])
        for forbidden in ('loadRefreshedHistory(', 'readAcceptedWindow(', 'database.chatMessages('):
            self.assertNotIn(forbidden, refresh)
        start = after.split('private fun startingPaneTail(', 1)[1].split('\n    }\n', 1)[0]
        self.assertLess(start.index('if (sidebarVisible || retainedPage != "chat"'), start.index('return tail'))
        self.assertIn('loadedWindowReader !== databaseWindowReader', start)
        self.assertNotIn('database.chatMessages(', start)
        read = after.split('private fun loadRefreshedHistory(', 1)[1].split('private fun loadAcceptedHistory(', 1)[0]
        self.assertLess(read.index('displayWindow != null && (sidebarVisible ||'), read.index('withContext(Dispatchers.IO)'))
        self.assertIn('row.status == RunStatus.RUNNING', refresh)
        self.assertIn('active.owns(row)', refresh)
        self.assertIn('controller.database.paneDisplayMessages(id, before = end + 1, limit = window.rows.size)',
                      ' '.join(refresh.split()))
        self.assertNotIn('controller.database.displayMessages(', refresh)
        self.assertIn('controller.database.paneDisplayMessages(id)', host)
        database = (SRC / 'storage/ConversationDatabase.kt').read_text()
        pane = database.split('internal fun paneDisplayMessages(', 1)[1].split('internal fun displayMessagesAfter(', 1)[0]
        self.assertIn('latestRunOnly = false, minimumTailRows = 0, pane = true', pane)
        reader = database.split('private fun readDisplayMessages(', 1)[1].split('internal fun galleryMessage(', 1)[0]
        self.assertIn('pane && !db.inTransaction()', reader)
        self.assertIn('Build.VERSION.SDK_INT >= 35 && db.isWriteAheadLoggingEnabled', reader)
        self.assertIn('db.beginTransactionReadOnly()', reader)
        self.assertIn('persistCache = !snapshot', reader)
        self.assertNotIn('loadedWindowReader', refresh)
        self.assertIn('displayWindow !== window', refresh)
        self.assertIn('selected?.id != id', refresh)
        self.assertIn('displayWindow = settled', refresh)
        self.assertIn('refreshDrawerTerminalDisplay(conversation.id, active)', host)

    def test_failure_divider_center_does_not_depend_on_drawer(self):
        divider = (SRC / 'ui/screens/chat/conversation/ChatTimelineDivider.kt').read_text()
        for side in ('left', 'right'):
            self.assertIn(f'Box(Modifier.weight(1f).height(.5.dp).background(line).testTag("timeline-line-{side}:$id"))', divider)
        for token in ('LocalConversationDrawer', 'labelAtEnd', 'centerOutsideDrawer'):
            self.assertNotIn(token, divider)

    def test_search_and_new_conversation_keep_explicit_chat_navigation(self):
        host = (SRC / 'MainActivity.kt').read_text()
        normalized = ' '.join(host.split())
        ordinary_open = 'guard { dismissSidebar(); returnToChat(); selectPaneConversation(id) }'
        self.assertIn('onOpenConversation = { id -> ' + ordinary_open + ' }', normalized)
        self.assertIn('if (searchPage === page && retainedPage == page.route) ' + ordinary_open, normalized)
        self.assertIn('onNewConversation = { guard { createNewConversation(); dismissSidebar() } }', host)
        hit = host.split('private fun openHistoryHit(', 1)[1].split('private fun toast(', 1)[0]
        self.assertLess(hit.index('dismissSidebar(); returnToChat()'), hit.index('selectPaneConversation(hit.conversationId,'))
        self.assertIn('hit.segmentIndex, ownerMessageId = hit.ownerMessageId', ' '.join(hit.split()))
        self.assertNotIn('shown =', hit)

    def test_drawer_never_gates_a_prepared_destination_on_gesture_completion(self):
        host = (SRC / 'MainActivity.kt').read_text()
        switch = host.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        publish = switch.split('if (snapshot != null) trace(HC.HISTORY_HIT_PREPARED)', 1)[1]
        publish = publish.split('traceHistoryPublication("expanded")', 1)[0]
        order = ['paneSelectionRequest !== request', 'editorGeneration != editor', 'revision != currentPaneRevision()',
                 'snapshot.timeline.revision != controller.timelineVersion(snapshot.conversation.id)', 'select(snapshot.conversation, snapshot)',
                 'fun attachHistory(', 'paneSelectionRequest !== request', 'historyTimeline != controller.timelineVersion(snapshot.conversation.id)',
                 'indexedHistory = history', 'if (pendingNear.getAndSet(near) == null) selection.launch',
                  'val latest = pendingNear.getAndSet(null)', 'request.offer { attachHistory(latest) }', 'val full = try',
                 'request.finish()', 'if (full != null) attachHistory(full)', 'request.beforeExpansion()',
                 'paneSelectionRequest !== request', 'displayWindow !== firstWindow',
                 'val expanded =', 'paneSelectionRequest === request',
                 'displayWindow === firstWindow', 'displayWindow = expanded.display']
        pos = 0
        for step in order:
            pos = publish.index(step, pos) + len(step)
        for wait in ('awaitRest', 'drawerState', 'delay(', 'withFrame', 'snapshotFlow'):
            self.assertNotIn(wait, publish)
        self.assertNotIn('sidebarVisible', publish.split('select(snapshot.conversation, snapshot)', 1)[0])
        dismissed = host.split('private fun onDrawerDismissed()', 1)[1].split('private fun dismissSidebar()', 1)[0]
        self.assertIn('dismissSidebarState()', dismissed)
        self.assertIn('displayWindow != null', dismissed)
        self.assertIn('chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, full)', dismissed)
        self.assertIn('withComposerAdmission(chatState.composer)', dismissed)
        self.assertNotIn('refresh()', dismissed)

    def test_drawer_back_scrim_gestures_and_management_are_unchanged(self):
        pane = (SRC / 'ui/components/ConversationSidePaneScaffold.kt').read_text()
        self.assertIn('onBackCompleted = { currentOnDismiss() }', pane)
        self.assertIn('gesturesEnabled = backHandlerEnabled', pane)
        self.assertIn('else if (currentVisible) {\n                    currentOnDismiss()', pane)
        self.assertIn('if (managing) selectedIds =', pane)
        self.assertIn('else onConversationSelected(conversation.id)', pane)
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('onOpen = { openSidebar() }, onDismiss = { if (chatRouteSelected) onDrawerDismissed() }', host)
        self.assertIn('val chatRouteSelected by ReplayFrameProbe.tag(ReplayFrameProbe.Source.ROUTE, derivedStateOf(structuralEqualityPolicy()) { retainedPageState == "chat" })', host)
        self.assertIn('onOpenModelProviders = { dismissSidebarState(); guard { modelSettings() } }', host)
        self.assertIn(
            'private fun composerPageAvailable(ignoreSidebar: Boolean = false) = (ignoreSidebar || !sidebarVisible) && '
            'controller.ready && selectionReady && controller.problem?.startsWith("会话恢复失败") != true && '
            '!shizukuWritesBlocked && !mcpPreparing && mcpApproval == null',
            ' '.join(host.split()),
        )
        self.assertIn('val currentPage = composerProjectionCurrent(composer)', host)
        projection = host.split('private fun composerProjectionCurrent(', 1)[1].split('private fun composerInputIdle(', 1)[0]
        self.assertIn('!controller.dataBusy && dataRevision == controller.dataRevision', projection)
        self.assertIn('val allowed = composerAvailable && currentPage', host)
        self.assertIn('val toolsAvailable = pageAvailable && currentPage', host)
        self.assertIn('val drawerKeepsComposerAppearance = sidebarVisible && currentPage && composerPageAvailable(ignoreSidebar = true)', host)
        composer = (SRC / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        paint = composer.split('val visualEnabled =', 1)[1].split('val colors =', 1)[0]
        self.assertIn('state.drawerKeepsComposerAppearance', paint)
        self.assertNotIn('drawerKeepsComposerAppearance', composer.split('val toolEntriesEnabled =', 1)[1].split('val regenerating', 1)[0])

    def test_activity_regression_covers_reselection_drafts_filter_and_explicit_close(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneManagementActivityTest.kt').read_text()
        for fragment in ['testSelectingConversationKeepsSidebarAndSearchUntilExplicitBackOrScrimDismissal',
                         'listOf(second, second, first)', 'paneState().selectedConversationId == conversation.id.value',
                         'assertEquals(true, hostValue("getSidebarVisible"))',
                         'fixture.controller.preferences.getString("selected", null)',
                         'node("drawer-search-input").assertEditableText("保留侧栏")',
                         'assertEquals(before, fixture.database.exportBackup())',
                         'KeyEvent.KEYCODE_BACK', 'drawerRoot.performTouchInput',
                         'isRoot() and hasAnyDescendant(hasTestTag("conversation-drawer"))',
                         'awaitNodeWindowFocus(drawer)',
                         'assertEquals(false, hostValue("getSidebarVisible"))',
                         'assertDraft("乙草稿")', 'assertSelection(1, 3)',
                         'node("chat-draft").assertIsNotEnabled()',
                         'testManageSelectsInPlacePreservesOwnerDraftAndReopensWithoutLosingSelection',
                         'assertEquals(0, fixture.opens.get())']:
            self.assertIn(fragment, test)


    def test_inactive_drawer_search_never_clears_another_editors_focus(self):
        pane = (SRC / 'ui/components/ConversationSidePaneScaffold.kt').read_text()
        search = pane.split('private fun PaneSearchRow(', 1)[1].split('private fun PaneDrawerActions(', 1)[0]
        self.assertNotIn('clearFocus(', search)
        self.assertNotIn('LocalFocusManager', search)
        self.assertIn('if (!searchFocusEnabled) {\n            searchActive = false', search)
        self.assertIn('enabled = searchFocusEnabled && searchActive', search)
        self.assertIn('canFocus = searchFocusEnabled && searchActive', search)
        self.assertIn('if (shouldHide) hideManagedInputIme(view)', pane)

    def test_single_sidebar_back_waits_for_hidden_native_ime_at_dispatch_boundary(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneManagementActivityTest.kt').read_text()
        body = test.split('fun testSelectingConversationKeepsSidebarAndSearchUntilExplicitBackOrScrimDismissal()', 1)[1].split('\n    fun ', 1)[0]
        before, after = body.split('instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)')
        self.assertLess(before.rindex('dismissIme()'), before.index('awaitImeFrame(node("drawer-search-input"), visible = false)'))
        self.assertLess(before.index('awaitNodeWindowFocus(node("conversation-drawer"))'), before.rindex('dismissIme()'))
        self.assertIn('awaitControl("explicit hardware Back dismisses sidebar")', after)
        self.assertIn('.assertIsNotEnabled().assert(isFocused().not())', after)
        self.assertIn('assertSelection(1, 3)', after)
        self.assertNotIn('Thread.sleep', body)

    def test_recreation_diagnostic_preserves_both_selection_endpoints_and_hide_boundary(self):
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ComposeActivityTestCase.kt').read_text()
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ActivityTest.kt').read_text()
        helper = fixture.split('protected fun recreateActivity(', 1)[1].split('protected fun finishExistingMainActivities', 1)[0]
        self.assertLess(helper.index('dismissIme(waitForVisualIdle = waitForVisualIdle)'), helper.index('afterImeHidden()'))
        self.assertLess(helper.index('afterImeHidden()'), helper.index('ActivityCompat.recreate(activity)'))
        self.assertIn('selection expected=($start,$end) actual=(${range.start},${range.end})', fixture)
        for fragment in ['selectionCheckpoint("before-hide")', 'selectionCheckpoint("after-hide-before-recreate")',
                         'selectionCheckpoint("replacement-focused")', 'after-destroy retained=',
                         'assertDraft(" B新稿\\n "); assertSelection(1, 2)']:
            self.assertIn(fragment, test)

    def test_drawer_reveal_uses_lazy_key_and_only_owner_changes_require_fresh_generation(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneManagementActivityTest.kt').read_text()
        helper = test.split('private fun revealConversation(', 1)[1].split('private fun assertSelectedWithSidebarOpen', 1)[0]
        self.assertLess(helper.index('performScrollToKey(conversation.id.value)'), helper.index('awaitUniqueTag(tag)'))
        self.assertLess(helper.index('awaitUniqueTag(tag)'), helper.index('assertIsDisplayed().performClick()'))
        self.assertIn('getDeclaredField("editorGeneration")', test)
        self.assertIn('selectedConversation()?.id == conversation.id && editorGeneration() > generation', test)
        self.assertIn('if (reselect) assertEquals("reselecting the current row must not replay it", generation, editorGeneration())', test)
        self.assertIn('paneState().searchResults().map { it.id }.toSet() == expectedResults', test)

    def test_recreation_collapse_diagnostic_does_not_change_selection_acceptance(self):
        host = (SRC / 'MainActivity.kt').read_text()
        diagnostic = host.split('if (BuildConfig.DEBUG && selectionStart != selectionEnd && start == end)', 1)[1].split('selectionStart = start; selectionEnd = end', 1)[0]
        self.assertIn('Throwable("selection-collapse-origin")', diagnostic)
        self.assertIn('windowFocused=', diagnostic)
        self.assertNotIn('return', diagnostic)
        self.assertNotIn('draft', diagnostic)

    def test_subagent_reopened_name_field_exists_before_window_focus(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/SubAgentSettingsButtonTest.kt').read_text()
        body = test.split('fun testAddGroupButtonStillOpensFormAndSavesOnlyOnConfirmation()', 1)[1]
        for opening in body.split('addGroupButton().performClick()')[1:]:
            self.assertLess(opening.index('fetchSemanticsNodes().size == 1'), opening.index('awaitNodeWindowFocus(name)'))
            self.assertIn('ui.waitUntil(5_000)', opening)
        self.assertIn('assertEquals(listOf("新子代理组"), repository.presets().map { it.name })', body)
        self.assertIn('assertEquals(0, fixture.opens.get())', body)

    def test_slot_restore_isolates_toolbar_without_changing_semantics_default(self):
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ComposeActivityTestCase.kt').read_text()
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ActivityTest.kt').read_text()
        self.assertIn('relativeToOriginalText: Boolean = false', fixture)
        self.assertIn('it(start, end, relativeToOriginalText)', fixture)
        body = test.split('fun testDraftSlotsRunningSwitchAndActivityRecreation()', 1)[1].split('\n    fun ', 1)[0]
        self.assertEqual(4, body.count('relativeToOriginalText = true'))
        self.assertIn('assertSelection(1, 2)', body)
        self.assertIn('testSelectionSemanticsKeepTraversalAndToolbarRangesAndCollapsedCursor', test)
        self.assertIn('setSelection(2, 4, relativeToOriginalText = false)', test)
        self.assertIn('setSelection(4, 4, relativeToOriginalText = false)', test)


    def test_sidebar_metadata_reuses_only_a_fresh_projection_and_matching_archive(self):
        host = (SRC / 'MainActivity.kt').read_text()
        select = host.split('val beforeRefresh = chatState.contentRevision', 1)[1].split('refreshConfirmedModelLabel()', 1)[0]
        for guard in ('prepared?.sidebarSwitch == true', 'selectionGeneration == editorGeneration',
                      'selected?.id == prepared.conversation.id', 'chatState.conversationKey == prepared.conversation.id.value',
                      'chatState.contentRevision != beforeRefresh', 'displayWindow === prepared.display'):
            self.assertLess(select.index(guard), select.index('chatState.copy(scrollRequest = landing)'))
        self.assertIn('else publishChat(rowsChanged = false, scrollRequest = landing)', select)
        attach = host.split('fun attachHistory(history: IndexedChatHistory)', 1)[1].split('traceHistoryPublication(stage)', 1)[0]
        for check in ('history.index.conversation != snapshot.conversation.id', 'chatState.conversationKey != id',
                      'paneSelectionRequest !== request', 'editorGeneration != generation', 'displayWindow !== firstWindow',
                      'revision != currentPaneRevision()', 'historyTimeline != controller.timelineVersion(snapshot.conversation.id)',
                      'timestamps != appearance.messageTimestampsEnabled', '(!ownRead && refreshHistoryLoading)) {', 'return',
                      '!paneRefreshAllowed()', 'retainedPage != "chat"', 'selected?.id != snapshot.conversation.id'):
            self.assertLess(attach.index(check), attach.index('indexedHistory = history'))
        self.assertIn('val prefix = history.prefixSize(firstWindow?.rows?.firstOrNull()?.first)', attach)
        self.assertIn('chatState = chatState.copy(indexedHistory = history, indexedPrefixSize = prefix)', attach)
        self.assertIn('if (latest != null && paneSelectionRequest === request) request.offer { attachHistory(latest) }', host)
        self.assertIn('if (full != null) attachHistory(full)', host)
        for guard in ('joint === paneTail', 'joint.serial == historyRequestSerial',
                      'joint.read == refreshHistoryRequestSerial', 'joint?.admitted == true',
                      'joint.window.matchesRunningTail(controller.activeFor(snapshot.conversation.id), shown)',
                      '(displayWindow !== firstWindow && !joined)'):
            self.assertLess(attach.index(guard), attach.index('indexedHistory = history'))
        self.assertNotIn('publishChat(', attach)
        read = host.split('private fun loadRefreshedHistory', 1)[1].split('private fun loadAcceptedHistory', 1)[0]
        for guard in ('landing.releasedTo === indexedHistory', 'indexedLiveTail(id, window)',
                      'window.matchesRunningTail(active, prepared.rows)', 'acceptedRequest != historyRequestSerial',
                      'request != refreshHistoryRequestSerial', 'refreshHistoryTailConversation = id'):
            self.assertLess(read.index(guard), read.index('displayWindow = null'))

    def test_latest_body_precedes_expansion_and_late_results_cannot_replace_it(self):
        host = (SRC / 'MainActivity.kt').read_text()
        click = host.split('private fun selectPaneConversation(', 1)[1].split('private suspend fun preparePaneSnapshot(', 1)[0]
        self.assertLess(click.index('select(snapshot.conversation, snapshot)'), click.index('paneDisplayWindowReader('))
        self.assertIn('firstWindow.deferredRows > 0', click)
        self.assertIn('displayWindow === firstWindow', click)
        self.assertIn('revision == currentPaneRevision()', click)
        self.assertIn('editorGeneration == generation', click)
        self.assertIn('if (published) refresh()', click)
        self.assertIn('it.rows.size + it.deferredRows', host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneSwitchActivityTest.kt').read_text()
        for name in ('testLatestBodyIsVisibleBeforeOlderDisplayReadCompletes',
                     'testCancelledOlderPreparationCannotReplaceNewSelection',
                     'testFailedOlderReadKeepsLatestBodyAndHydratesFullTailAfterClose'):
            self.assertIn(name, test)

if __name__ == '__main__':
    unittest.main()
