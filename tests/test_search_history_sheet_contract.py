"""检查搜索历史弹层展示的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class SearchHistorySheetContract(unittest.TestCase):
    def test_retained_page_content_freezes_its_call_site_snapshot(self):
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('val pageActions = rememberRetainedPageActions(routeActive, pageState.conversationKey,', host)
        page = host.split('ChatPageHost(', 1)[1].split('val returnRefreshRequest', 1)[0]
        keys, body = page.split('content = remember(', 1)[1].split(') {', 1)
        self.assertEqual({key.strip() for key in keys.split(',') if key.strip()}, {
            'chatPageState', 'pagePublication', 'draftAvailable', 'pageCompression', 'pageActions', 'pageGeneration', 'mediaParameters',
            'pageImageLoader', 'pageAssistant', 'pageUserMessageEntrance',
            'mediaLease', 'mediaGallery', 'pendingMediaGalleries', 'speechMessageId', 'speechPreparingMessageId', 'routeActive',
        })
        self.assertIn('pendingGalleries = pendingMediaGalleries', body)
        self.assertIn('suppliedUserMessageEntrance = pageUserMessageEntrance', body)
        self.assertIn('call.sessionKey == floatingCallMotionKey', body)
        self.assertIn('ChatPageContent { presented, onReady ->', body)
        self.assertIn('chatPageState.SaveableStateProvider(switchDrawOwner ?: "new-chat")', body)
        self.assertIn('switchDrawOwner == frameChatOwner && pageGeneration == editorGeneration', body)
        self.assertIn('val switchDrawOwner = pageState.conversationKey', host)
        self.assertIn('frameChatOwner by derivedStateOf(structuralEqualityPolicy()) { chatState.conversationKey }', host)
        self.assertIn('val display = rememberChatDisplay(ChatPageSnapshotKey(pageState),', host)
        self.assertIn('val pagePublication = display.publication', host)
        self.assertIn('window = display.window', page)
        self.assertIn('pageGeneration, live = routeActive && chatBodyVisible && retainedPage == "chat"', host)
        shell, screen = body.split('val pageState = pagePublication.value', 1)
        self.assertNotIn('pageState.', shell)
        self.assertIn('ChatMediaPreviewHost(', shell)
        self.assertIn('DaiyuChatScreen(pageState, pageActions,', screen)
        self.assertIn('DaiyuChatScreen(pageState, pageActions,', body)
        self.assertIn('routeActive && pageCurrent && presented', body)

    def test_blank_query_is_silent_without_falling_into_loading(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        self.assertIn('request.query.isBlank() -> Unit', dialog)
        self.assertNotIn('search_history_empty', dialog)
        self.assertNotIn('"search:prompt"', dialog)
        self.assertIn('search_history_no_results', dialog)
        self.assertIn('phase == SearchPhase.ReadError', dialog)

    def test_both_consumers_use_the_same_search_field(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        picker = (SRC / 'ui/screens/assistants/AssistantPickerDialogs.kt').read_text()
        self.assertIn('AssistantSearchField(', dialog)
        self.assertIn('AssistantSearchField(', picker)
        self.assertNotIn('AssistantPreviewField', dialog)
        self.assertIn('fieldModifier = Modifier.testTag("search:query")', dialog)
        self.assertIn('Modifier.testTag("assistant-search-input")', picker)
        field = (SRC / 'ui/screens/assistants/AssistantSearchField.kt').read_text()
        for token in ('44.dp * s', '42.dp * s', '13.dp * s', '11.dp * s', '8.dp * s',
                      '18.dp * s', '(14f * s).sp', '(20f * s).sp', 'managedInput()',
                      'imeCursorBrush(colors.accent)', 'if (focused) colors.accent else colors.line',
                      'AssistantPreviewIcons.Search', 'if (value.isEmpty())'):
            self.assertIn(token, field)

    def test_only_history_opts_into_the_existing_default_height(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        shell = (SRC / 'ui/components/UsagePresentation.kt').read_text()
        self.assertIn('useDefaultHeight = true', dialog)
        self.assertIn('useDefaultHeight: Boolean = false', shell)
        self.assertIn('if (useDefaultHeight && !compact)', shell)
        self.assertIn('Modifier.height(defaultBottomSheetHeight(maxHeight))', shell)
        self.assertIn('else Modifier.heightIn(max = minOf(if (compact) 620.dp else 550.dp, available))', shell)
        self.assertLess(shell.index('.padding(10.dp)'), shell.index('Modifier.height(defaultBottomSheetHeight(maxHeight))'))

    def test_results_fill_the_remainder_without_the_old_360dp_cap(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        self.assertNotIn('fill = false', dialog)
        self.assertNotIn('360.dp', dialog)
        self.assertIn('LazyColumn(Modifier.fillMaxSize()', dialog)
        self.assertIn('state = if (useResultsPosition) listState else loadingListState', dialog)

    def test_search_and_owner_guards_remain_wired(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        for token in ('it.take(1000)', 'MessageSearchRequest(query.trim(), if (searchAll) null else conversationId)',
                      'debounceMillis = 180', 'now.generation == generation', 'hit.conversationId == conversationId',
                      'requests.cancel(); onDismiss()', 'SearchAppendPhase.Invalidated'):
            self.assertIn(token, dialog)

    def test_body_only_search_preserves_roles_and_centers_only_initial_loading(self):
        source = (SRC / 'ui/RetainedMessageText.kt').read_text()
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        self.assertIn('filterIsInstance<MessageBlock.Text>()', source)
        self.assertNotIn('block.invocation', source)
        self.assertIn('highlightSearchBody(hit.roleLabel, hit.snippet, request.query', dialog)
        self.assertIn('contentAlignment = Alignment.Center', dialog)
        self.assertIn('SearchHistoryLoading()', dialog)
        self.assertIn('SearchAppendPhase.Loading -> SearchHistoryLoading(', dialog)
        self.assertIn('testTag("search-history-content")', dialog)

    def test_initial_and_append_loading_have_no_cancel_button(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        self.assertNotRegex(dialog, r'R\.string\.search_cancel\b')
        self.assertNotIn('"search:cancel"', dialog)
        self.assertNotIn('fun cancelSearch()', dialog)
        self.assertNotIn('import app.daiyu.android.ui.screens.search.SearchLoading', dialog)
        self.assertIn('SearchAppendPhase.Loading -> SearchHistoryLoading(', dialog)
        loading = dialog.split('private fun SearchHistoryLoading(', 1)[1]
        self.assertNotIn('TextButton(', loading)
        self.assertNotIn('onCancel', loading)
        self.assertIn('horizontalArrangement = Arrangement.Center', loading)
        self.assertIn('R.string.search_loading', loading)
        self.assertIn('requests.cancel(); onDismiss()', dialog)
        tests = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SearchHistoryDialogTest.kt").read_text()
        helper = tests.split("private fun assertInitialLoadingCentered()", 1)[1].split("fun testInitialLoadingStaysCentered", 1)[0]
        self.assertIn("awaitStableWindowFrame(view)", helper)
        self.assertIn("else contentNode.boundsInRoot to loadingNode.boundsInRoot", helper)
        self.assertIn("assertEquals(content.center.y, loading.center.y, 2f)", helper)
        self.assertIn('awaitDialogImeFrame(node("usage-glass-dialog"), visible = true)', tests)

    def test_resume_keeps_request_and_results_without_automatic_reread(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        self.assertIn('searchedQuery != query', dialog)
        self.assertIn('searchedQuery = query', dialog)
        self.assertIn('visit = Any()', dialog)
        self.assertNotIn('if (!resumed) requests.cancel()', dialog)
        self.assertNotIn('restoreCount', dialog)
        self.assertNotIn('requests.loadMore()\n                else', dialog)
        self.assertIn('onDispose { lifecycle.removeObserver(observer); requests.cancel() }', dialog)

    def test_android_regressions_keep_page_prompt_but_remove_dialog_prompt(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/SearchHistoryDialogTest.kt').read_text()
        host = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/SearchHostActivityTest.kt').read_text()
        self.assertIn('testSameAssistantHeightAcrossBlankLoadingResultsEmptyAndClear', test)
        self.assertIn('AssistantPreviewDialog(true', test)
        self.assertIn('node("search:prompt").assertDoesNotExist()', test)
        manage = host.split('fun testManageMessageEntryHasNoFakeCurrentScopeAndBackDoesNotExitManage()', 1)[1].split('\n    fun ', 1)[0]
        self.assertIn('node("search:prompt").assertExists()', manage)
        failure = host.split('fun testRealReaderFailureIsRetryableAndDifferentFromEmptyAndBlank()', 1)[1].split('\n    fun ', 1)[0]
        self.assertIn('node("search:prompt").assertDoesNotExist()', failure)

    def test_history_hit_navigates_by_exact_owner_and_segment(self):
        host = (SRC / 'MainActivity.kt').read_text()
        action = host.split('private fun openHistoryHit(hit: MessageSearchHit,', 1)[1].split('private fun toast', 1)[0]
        self.assertIn('selectPaneConversation(hit.conversationId', action)
        self.assertIn('hit.messageId, false, hit.segmentIndex,', action)
        self.assertIn('ownerMessageId = hit.ownerMessageId, snapToTarget = page != null', action)
        self.assertNotIn('chatMessages(', action)

    def test_search_sheet_hands_off_only_after_the_exact_position_draws(self):
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('else searchPage === historyPage && retainedPage == historyPage.route', host)
        self.assertIn('historyHitLanding = HistoryHitLanding(historyPage, serial)', host)
        close = host.split('private fun reportHistoryHitDraw(', 1)[1].split('private fun toast', 1)[0]
        self.assertIn('historyHitLanding !== landing', close)
        self.assertIn('chatState.scrollRequest?.serial == serial', close)
        messages = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        placement = (SRC / 'ui/screens/chat/conversation/ChatRequestPlacement.kt').read_text()
        self.assertIn('if (request.snapToTarget) track.scrollToItem(liveTarget)', placement)
        self.assertIn('inputs.placeRequest(listMotion, position, scrollIntent,', messages)
        self.assertIn('scrollRequest.serial == consumedScrollSerial', messages)
        self.assertIn('onHistoryHitDraw(scrollRequest.serial)', messages)

    def test_hit_context_is_bounded_and_keeps_keyword_visible_in_multiline_previews(self):
        reader = (SRC / 'ui/RetainedConversationData.kt').read_text()
        helper = (SRC / 'ui/RetainedMessageText.kt').read_text()
        highlight = (SRC / 'ui/screens/search/SearchHighlight.kt').read_text()
        self.assertIn('retainedSearchSnippet(text, at, needle.length)', reader)
        self.assertNotIn('(at - 36)', reader)
        self.assertIn('repeat(12)', helper)
        self.assertIn('offsetByCodePoints', helper)
        self.assertIn("if (char.isWhitespace()) ' ' else char", highlight)
        instrumentation = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/SearchHistoryDialogTest.kt').read_text()
        self.assertIn('testMultilineAndEmojiHitContextsKeepHighlightsInsideVisibleLines', instrumentation)
        self.assertIn('SemanticsActions.GetTextLayoutResult', instrumentation)
        self.assertIn('visibleEnd = true', instrumentation)

    def test_scope_toggle_reuses_log_button_and_restarts_scope_without_losing_query(self):
        dialog = (SRC / 'ui/app/SearchHistoryDialog.kt').read_text()
        field = (SRC / 'ui/screens/assistants/AssistantSearchField.kt').read_text()
        host = (SRC / 'MainActivity.kt').read_text()
        for token in ('trailingContent = {', 'AssistantPreviewButton(', 'compact = true',
                      'requests.cancel()\n                            searchAll = !searchAll',
                      'searchedAll != searchAll', 'scopeAvailable = searchAll || conversationId != null'):
            self.assertIn(token, dialog)
        self.assertIn('trailingContent?.invoke()', field)
        self.assertIn('retainedData.searchPage(request.query, request.conversationId, cursor', host)
        action = host.split('private fun historySearchHitAction(', 1)[1].split('private fun closeSearch', 1)[0]
        self.assertNotIn('hit.conversationId == page.conversationId', action)
        for guard in ('epoch == historySearchEpoch', 'searchPage === page',
                      'selected?.id?.value == page.conversationId', 'Lifecycle.State.RESUMED'):
            self.assertIn(guard, action)

    def test_highlight_is_literal_body_only_and_targeted_cloud_tests_include_it(self):
        source = (SRC / 'ui/screens/search/SearchHighlight.kt').read_text()
        self.assertIn('val bodyStart = length', source)
        self.assertIn('body.indexOf(needle, startIndex = from, ignoreCase = true)', source)
        self.assertIn('addStyle(highlight, bodyStart + at, bodyStart + at + needle.length)', source)
        self.assertNotIn('Regex(', source)
        workflow = (ROOT / '.github/workflows/chat-workflow-checks.yml').read_text()
        self.assertIn('--tests app.daiyu.android.ui.screens.search.SearchHighlightTest', workflow)
