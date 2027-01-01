"""First-position source wiring; draw-frame behavior is covered by Android regressions."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt'
HOST = ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt'


class ChatInitialPositionContract(unittest.TestCase):
    def test_ready_whole_page_is_committed_outside_the_conversation_provider(self):
        screen = (CHAT.parent / 'ChatScreen.kt').read_text()
        page = (CHAT.parent / 'ChatPageHost.kt').read_text()
        host = HOST.read_text()
        self.assertLess(host.index('ChatPageHost('), host.index('chatPageState.SaveableStateProvider('))
        self.assertIn('retainedRootIdentityKey = "chat"', host)
        navigation = (CHAT.parents[3] / 'navigation/PageBackGestures.kt').read_text()
        self.assertIn('key(retainedRootIdentityKey, retainedRootScopeKey)', navigation)
        self.assertNotIn('ChatViewportFrame(', screen)
        self.assertIn('onPresentationReady = onPresentationReady', screen)
        self.assertIn('historyReady = state.historyReady', screen)
        self.assertIn('retainUnconfirmedRows = !state.historyReady', screen)
        chat = CHAT.read_text()
        feed = (CHAT.parent / 'ChatFeed.kt').read_text()
        self.assertIn('rememberChatFeed(publication, physicalHistory, physicalPrefix, retainUnconfirmedRows)', chat)
        self.assertIn('val turns = if (retainingRows) retainedTurns else incomingTurns', feed)
        self.assertIn('val confirmedEmpty = currentHistoryReady && currentTurns.isEmpty()', chat)
        self.assertIn('currentScrollSerial == consumedScrollSerial', chat)
        self.assertIn('LaunchedEffect(listState, onPresentationReady)', chat)
        self.assertIn('onPresentationReady(ready)', chat)
        self.assertIn('val visits = remember(front, wanted) { if (front != null && front !== wanted) '
                      'listOf(front, wanted) else listOf(wanted) }', ' '.join(page.split()))
        self.assertIn('lifecycleState.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', page)
        self.assertIn('Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> lifecycleState.value = false', page)
        gate = (CHAT.parent / 'ChatPageHandoff.kt').read_text()
        display = (CHAT.parent / 'ChatDisplay.kt').read_text()
        self.assertIn('window = display.window', host)
        self.assertIn('active && parentAuthorized && routeVisible, lifecycleState', page)
        self.assertIn('val retained = committed', gate)
        self.assertIn('retained?.takeIf { it.owner == owner } ?: ChatPageVisit(owner)', gate)
        self.assertIn('val front = if (promote) wanted else retained', gate)
        self.assertIn('if (promote) committed = wanted', gate)
        self.assertIn('!staying && accepting && receipt.complete', gate)
        self.assertIn('visible && (staying || resumed.value)', gate)
        self.assertIn('eligible && retained != null && completeSidebarWindow', gate)
        self.assertIn('waitForFrame', gate)
        self.assertNotIn('wanted.content === content', page + gate)
        for condition in ('!historyReady', '!request.allowPendingProjection', '!request.followBottom',
                          'request.messageId != null', 'request.viewportOffsetPx != null',
                          'if (!request.bottomAlignRecentWindow) return true', 'history.preview'):
            self.assertIn(condition, display)
        self.assertIn('it.measure(Constraints.fixed(width, height))', page)
        self.assertIn('for (it in pages.lastIndex downTo 0) pages[it].placeRelative(0, 0)', page)
        self.assertIn('if (drawn)', page)
        self.assertIn('LaunchedEffect(receipt)', gate)
        self.assertEqual(2, page.count('receipt.placedAt(width, height)'))
        self.assertIn('LocalChatPresentationActive provides authorized', page)
        self.assertIn('Modifier.clearAndSetSemantics {}', page)
        self.assertNotIn('toImageBitmap', page)

    def test_recreated_chat_draws_real_chrome_without_waiting_for_history(self):
        host = HOST.read_text()
        self.assertNotIn('holdRestoredChatFirstDraw', host)
        self.assertNotIn('CHAT_FIRST_DRAW_DEFERRED', host)
        self.assertIn('composer = ComposerUi(enabled = false), historyReady = false', host)
        page = (CHAT.parent / 'ChatPageHost.kt').read_text()
        self.assertIn('val drawn = visit === (front ?: wanted)', page)
        self.assertIn('val authorized = visit === front && requested && active && parentAuthorized', page)
        self.assertIn('val inputOwned = visit === front && requested && parentInputOwned', page)
        self.assertIn('val evidence = if (requested) receipt else checkNotNull(visit.applied)', page)
        self.assertIn('LocalChatPageLanding provides rememberChatDrawLanding(evidence,', page)
        self.assertIn('if (authorized && routeVisible) window?.request?.landing else null', page)
        gate = (CHAT.parent / 'ChatPageHandoff.kt').read_text()
        self.assertIn('val complete get() = ready && placed', gate)
        self.assertIn('remember(receipt, landing)', gate)
        self.assertIn('approved.value = if (receipt.complete) landing else null', gate)
        self.assertIn('onDispose { approved.value = null }', gate)
        self.assertIn('val pageLanding = drawLanding?.value', CHAT.read_text())
        self.assertIn('pageLanding.confirm(currentScrollSerial, consumedScrollSerial)', CHAT.read_text())
        self.assertNotIn('pendingThumbnails', page)
        prefetch = CHAT.read_text().split('LaunchedEffect(listState, imageLoader, pageActive, scrollResumed)', 1)[1]
        self.assertLess(prefetch.index('if (!pageActive || !scrollResumed) return@LaunchedEffect'),
                        prefetch.index('val prefetch = MessageThumbnailPrefetch'))
        self.assertNotIn('chat_initial_loading', page)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/RestoredMarkdownActivityTest.kt').read_text()
        self.assertIn('testRecreatedWindowDrawsChatBeforeBlockedHistoryRead', device)
        self.assertIn('releaseRead.count != 0L', device)
        self.assertIn('assertIsDisplayed().assertIsNotEnabled()', device)

    def test_recreated_partial_window_keeps_bottom_without_overriding_bookmarks(self):
        host = HOST.read_text()
        select = host.split('private fun select(conversation: Conversation?, prepared:', 1)[1].split('private fun compressionSendBlocked', 1)[0]
        self.assertLess(select.index('val initialSelection = !selectionReady'), select.index('selectionReady = true'))
        landing = ' '.join(select.split('val landing = ', 1)[1].split('//', 1)[0].split())
        self.assertTrue(landing.startswith('prepared?.scrollTarget?.copy(serial = ++scrollSerial) ?: ChatScrollRequest('))
        self.assertIn('allowPendingProjection = prepared?.sidebarSwitch == true,', landing)
        self.assertIn('bottomAlignRecentWindow = (initialSelection || prepared?.sidebarSwitch == true) && (prepared?.display?.deferredRows ?: 0) > 0', landing)
        chat = ' '.join(CHAT.read_text().split())
        layout = chat.split('verticalArrangement = if (turnSpacing) {', 1)[1].split('if (indexedHistory != null', 1)[0]
        for gap in ('ArchiveTurnSpacing', 'ChatTurnSpacing'):
            self.assertIn('if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom) '
                          f'Arrangement.spacedBy({gap}, Alignment.Bottom) else Arrangement.spacedBy({gap})', layout)
        self.assertIn('ChatTurnSpacing.roundToPx() - ArchiveTurnSpacing.roundToPx()', chat)
        self.assertIn('physicalHistory?.listView(exploration)', chat)
        self.assertIn('if (turnSpacing && !indexedHistory.continuedAfter(index)', chat)

    def test_selection_publishes_target_and_fresh_bottom_request_together(self):
        host = HOST.read_text()
        select = host.split('private fun select(conversation: Conversation?, prepared:', 1)[1].split('private fun sendDraft(', 1)[0]
        self.assertLess(select.index('refresh()'), select.index('val landing = prepared?.scrollTarget?.copy(serial = ++scrollSerial)'))
        self.assertIn('ChatScrollRequest(++scrollSerial, allowPendingProjection = prepared?.sidebarSwitch == true,', select)
        self.assertIn('chatState = chatState.copy(scrollRequest = landing)', select)
        self.assertIn('else publishChat(rowsChanged = false, scrollRequest = landing)', select)
        self.assertNotIn('publishChat(); jumpToBottom()', select)
        publish = host.split('private fun publishChat(rowsChanged:', 1)[1].split('private fun requestScroll(', 1)[0]
        self.assertIn('val remapTurns = rowsChanged || chatState.conversationKey != selected?.id?.value ||', publish)
        self.assertIn('scrollRequest: ChatScrollRequest? = chatState.scrollRequest', publish)
        self.assertIn('scrollRequest = scrollRequest,', publish)
        self.assertIn('conversationKey = selected?.id?.value', publish)

    def test_only_fresh_initial_bottom_position_is_concealed(self):
        chat = CHAT.read_text()
        initial = CHAT.with_name('ChatPosition.kt').read_text()
        self.assertIn('val position = rememberChatPosition(scrollRequest, scrollIntent.following)', chat)
        self.assertIn('val initialPositionPending by position.initial', chat)
        policy = (CHAT.parent / 'ChatInitialPosition.kt').read_text()
        self.assertIn('initialChatPositionPending(initialRequest, serial.value, following)', initial)
        self.assertIn('it.serial != consumedSerial', policy)
        self.assertIn('it.followBottom && it.messageId == null && it.listKey == null', policy)
        self.assertIn('} ?: followBottom', policy)
        list_draw = chat.split('LazyColumn(state = listState, flingBehavior = archiveFling, userScrollEnabled = pageActive && !initialPositionPending && !retainingRows && presentationActive', 1)[1].split('.then(if (initialPositionPending)', 1)[0]
        self.assertIn('.drawWithContent {', list_draw)
        draw = list_draw.split('.drawWithContent {', 1)[1]
        self.assertIn('if (!initialPositionPending) chatScrollTrace("daiyu.chat.list.draw") { drawContent() }', draw)
        self.assertLess(draw.index('drawContent()'), draw.index('traceTailFollowDraw()'))
        self.assertIn('if (!initialPositionPending) {', draw.split('traceTailFollowDraw()', 1)[1].split('val receipt = replyDraw.value', 1)[0])
        self.assertLess(draw.index('drawContent()'), draw.index('val receipt = replyDraw.value'))
        self.assertIn('admissionFrame() == receipt) chatView.post', draw)
        self.assertIn('replyDraw.value === receipt && admissionFrame() == receipt', draw)
        self.assertEqual(1, draw.count('drawContent()'))

    def test_initial_alignment_waits_for_measured_ready_content_and_snaps(self):
        chat = CHAT.read_text()
        self.assertIn('override fun ready(row: ChatTurnUi.Assistant) = projectionReady(row)', chat)
        initial = CHAT.with_name('ChatRequestPlacement.kt').read_text().split('if (initialPositionPending || entrance?.request?.claimed == false) {', 1)[1].split('position.placed(request)', 1)[0]
        for token in ('withFrameNanos', 'layout.viewportSize.height', 'layout.visibleItemsInfo',
                      '!ready(row)', 'layout.visibleItemsInfo.any { item ->', 'row.status != RunStatus.RUNNING',
                      'layout.afterContentPadding - layout.viewportEndOffset', 'track.canScrollForward',
                      'track.scrollBy(overflow.toFloat())', 'position.aligned(followBottom)'):
            self.assertIn(token, initial)
        self.assertNotIn('settled(', initial)  # Hidden content cannot acknowledge a draw.
        self.assertIn('projectionReady(it) && revealSettled(it)', chat)
        self.assertNotIn('animateScroll', initial)
        self.assertLess(initial.index('track.scrollBy(overflow.toFloat())'), initial.rindex('position.aligned(followBottom)'))

    def test_cold_sidebar_terminal_is_history_before_the_first_workflow_section(self):
        screen = (CHAT.parent / 'ChatScreen.kt').read_text()
        mount = screen.split('val enteringWithHistory =', 1)[1].split('Triple(control, retained?.let', 1)[0]
        for guard in ('retained == null && !presentationActive && !hasPresentedPage',
                      'state.historyReady && state.conversationKey != null && state.submissionPreview == null',
                      'val coldTerminal = enteringWithHistory && reply != null && !reply.isStreaming',
                      'RunStatus.COMPLETED && !reply.stopRequested', 'RunStatus.STOPPED)',
                      'runtimePhase == ComposerPhase.IDLE && (coldTerminal ||',
                      'canRestoreSnapshot && reply?.status == app.daiyu.android.domain.RunStatus.COMPLETED',
                      'if (restoreTerminal) ReplyPresentationControl(reply?.listKey, initiallyLive = false).apply { finish() }',
                      'else retained ?: ReplyPresentationControl', 'runtimePhase == ComposerPhase.RUNNING'):
            self.assertIn(guard, mount)
        chat = CHAT.read_text()
        gate = chat.split('val savedStop =', 1)[1].split('private fun AssistantTurnSection(', 1)[0]
        for guard in ('turn.status == RunStatus.STOPPED && !turn.isStreaming', 'scope?.historicalBaseline == true',
                      'playbackControl?.hasObservedLive() != true', '!observedLive && (!turn.reasoningStopped || savedStop)',
                      'playbackControl.finished && !playbackControl.stopped', 'if (historicalSections ||',
                      'settledHistory = historicalSections && (turn.status == RunStatus.COMPLETED || savedStop ||'):
            self.assertIn(guard, gate)

    def test_failed_history_skips_retained_playback_and_releases_body_on_first_layout(self):
        screen = (CHAT.parent / 'ChatScreen.kt').read_text()
        mount = ' '.join(screen.split('val retained = presentationRetention?.find', 1)[1]
                         .split('Triple(control, retained?.let', 1)[0].split())
        self.assertIn('retained != null && !retained.stopped && !retained.pauseRequested', mount)
        self.assertIn('val failedHistory = reply?.status == app.daiyu.android.domain.RunStatus.FAILED && '
                      '!reply.isStreaming && !reply.stopRequested && (enteringWithHistory || canRestoreSnapshot)', mount)
        self.assertIn('runtimePhase == ComposerPhase.IDLE && (coldTerminal || failedHistory ||', mount)
        self.assertIn('if (restoreTerminal) ReplyPresentationControl(reply?.listKey, initiallyLive = false).apply { finish() }', mount)
        chat = ' '.join(CHAT.read_text().split())
        self.assertIn('settledHistory = historicalSections && (turn.status == RunStatus.COMPLETED || savedStop || '
                      'turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING && !turn.isStreaming && !turn.stopRequested || '
                      '(turn.status == RunStatus.FAILED || turn.status == RunStatus.INTERRUPTED) && !turn.isStreaming)', chat)
        self.assertIn('val showSettledHistory = settledHistory && ordered.work?.running != true && ordered.pending.isEmpty()', chat)

    def test_interrupted_history_includes_saved_prose_before_workflow_handoff(self):
        chat = ' '.join(CHAT.read_text().split())
        gate = chat.split('val historicalSections = ', 1)[1].split('LaunchedEffect(', 1)[0]
        self.assertIn('!observedLive', gate)
        self.assertIn('playbackControl.finished && !playbackControl.stopped', gate)
        section = chat.split('settledHistory = historicalSections && (', 1)[1].split('backgroundBodyComplete =', 1)[0]
        self.assertIn('RunStatus.INTERRUPTED) && !turn.isStreaming', section)
        self.assertIn('val showSettledHistory = settledHistory && ordered.work?.running != true && ordered.pending.isEmpty()', chat)
        self.assertIn('val bodyVisible = showSettledHistory || answerReleased', chat)
        self.assertIn('if (bodyVisible) emptySet() else ordered.body', chat)

    def test_only_measured_offscreen_sidebar_prefix_waits_for_first_placement(self):
        source = CHAT.read_text()
        placement = source.split('val archiveMotion = if (', 1)[1].split('val indexedPrefixSize = publishedPrefix - hidden', 1)[0]
        for gate in ('bottomAlignRecentWindow == true', 'messageId == null', 'listKey == null',
                     'publishedPrefix > 0', 'publishedHistory?.preview == false',
                     'initialPositionPending && followBottom && !retainingRows', 'allowPendingProjection == true',
                     'scrollRequest.followBottom && !scrollRequest.snapToTarget && scrollRequest.viewportOffsetPx == null',
                     'archiveMotion.shown == 0', 'archiveMotion.coversRecent(turns.size, turns.last().listKey)',
                     'placingRecent -> publishedPrefix', 'archiveMotion.hiddenPrefix(publishedHistory, publishedPrefix)'):
            self.assertIn(gate, placement)
        measured = source.split('fun coversRecent(', 1)[1].split('\n    }', 1)[0]
        for gate in ('Snapshot.withoutReadObservation', 'layout.viewportSize.height > 0', 'layout.totalItemsCount == count',
                     'last.index == count - 1 && last.key == tail', 'first.index > 0 || first.offset <= 1'):
            self.assertIn(gate, measured)
        for value in ('delay(', 'LaunchedEffect(', 'withFrameNanos', 'drawContent('):
            self.assertNotIn(value, measured + placement)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        sample = device.split('fun testFullIndexDuringSidebarPlacementKeepsOneBottomSeekAndShowsLiveTail()', 1)[1].split('\n    fun test', 1)[0]
        for gate in ('snapshot.height > 0', 'snapshot.flags and 4L != 0L', 'posStarts=1 ', 'posAborts=0',
                     'tailOverflow=0 ', 'tail=111:', 'assertIsDisplayed()', 'captureToImage()'):
            self.assertIn(gate, sample)

    def test_sidebar_skips_only_projection_wait_after_measured_tail_alignment(self):
        chat = CHAT.read_text()
        initial = CHAT.with_name('ChatRequestPlacement.kt').read_text().split('if (initialPositionPending || entrance?.request?.claimed == false) {', 1)[1].split('position.placed(request)', 1)[0]
        self.assertIn('if (!allowsPending) {', initial)
        gate = initial.split('if (!allowsPending) {', 1)[1].split('position.aligned(followBottom)', 1)[0]
        self.assertIn('val replies = assistants', gate)
        self.assertIn('layout.visibleItemsInfo.any { item ->', gate)
        self.assertIn('val row = replies[item.key] ?: return@any false', gate)
        self.assertIn('row.status != RunStatus.RUNNING && !ready(row)', gate)
        self.assertNotIn('rows.filterIsInstance', gate)
        self.assertLess(initial.index('track.scrollBy(overflow.toFloat())'), initial.index('if (!allowsPending) {'))
        self.assertLess(initial.index('if (!allowsPending) {'), initial.index('position.aligned(followBottom)'))
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('testSidebarHandoffCommitsPositionedPageWhileOneProjectionIsBlocked', device)

    def test_sidebar_late_tail_growth_aligns_before_handoff_without_paced_follow(self):
        chat = CHAT.read_text()
        self.assertIn('mutableStateOf(allowPendingProjection && initialPositionPending)', chat)
        self.assertIn('followBottom && touchEpoch == requestTouchEpoch', chat)
        self.assertIn('val landingReady = !sidebarLandingOwnsFollow() || sidebarLandingAligned(layout)', chat)
        self.assertIn('formatted && landingReady', chat)
        driver = CHAT.with_name('ChatFollowDriver.kt').read_text()
        self.assertIn('override fun ownsSidebar() = sidebarLandingOwnsFollow()', chat)
        self.assertIn('val alignment = align(visit, tail)', driver)
        self.assertIn('readiness.align(visit, tail, ownsSidebar(), viewport.textClearance)', chat)
        readiness = CHAT.with_name('ChatReturnReadiness.kt').read_text()
        self.assertIn('shouldAlignFollow(sidebar, pending, paced = { pacing.pacedFollowing }', readiness)
        self.assertIn('sidebar || pending && !paced() || received()', readiness)
        self.assertIn('var delta = if (alignment || documentOverflow) followDistance else 0f', driver)
        self.assertIn('(!sidebarLandingOwnsFollow() || sidebarLandingAligned(listState.layoutInfo))', chat)
        self.assertIn('chatView.post { sidebarLandingPending = false }', chat)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('testSidebarTailGrowthBeforeHandoffDoesNotAnimateIntoView', device)

    def test_async_archive_reindexes_the_measured_recent_anchor_before_drawing(self):
        chat = CHAT.read_text()
        wiring = chat.split('val archivePrefixPlacement = remember(listState)', 1)[1].split('val allowPendingProjection', 1)[0]
        for token in ('ArchivePrefixPlacement(indexedPrefixSize)', 'SideEffect {',
                      'archivePrefixPlacement.attach(listMotion, indexedPrefixSize, indexedHistory, turns,',
                      'initialPositionPending, currentRetainingRows, currentScrollSerial, consumedScrollSerial,',
                      'ArchiveKeyStep, movingArchive = { archiveMotion != null && listState.isScrollInProgress }',
                      'firstVisibleIndex = { listState.firstVisibleItemIndex }', 'layoutInfo = { listState.layoutInfo }',
                      'firstVisibleOffset = { listState.firstVisibleItemScrollOffset }',
                      'if (sendScroll.active()) sendScroll.emit("history_attach", "gesture" to touchEpoch',
                      '"first_index" to firstIndex, "target_index" to target',
                      '"first_offset_px" to listState.firstVisibleItemScrollOffset, "follow" to followBottom'):
            self.assertIn(token, wiring)
        placement = CHAT.with_name('ChatHistoryPlacement.kt').read_text()
        attach = placement.split('class ArchivePrefixPlacement(', 1)[1].split('\n}', 1)[0]
        for token in ('private var appliedArchivePrefix: Int', 'fun attach(', 'listMotion: MeasureTrack',
                      'val previousPrefix = appliedArchivePrefix', 'appliedArchivePrefix = indexedPrefixSize',
                      'indexedPrefixSize > previousPrefix', '!initialPositionPending && !currentRetainingRows',
                      'currentScrollSerial == null || currentScrollSerial == consumedScrollSerial',
                      'val firstIndex = firstVisibleIndex()', 'layoutInfo().visibleItemsInfo.firstOrNull { it.index == firstIndex }',
                      'relocatedArchiveIndex(previousPrefix, indexedPrefixSize, firstIndex, anchor?.key, indexedHistory)',
                      'if (archived >= 0) archived else anchor?.let', 'it.listKey == row.key',
                      'plus(indexedPrefixSize)', 'target >= 0 && target != firstIndex && !movingByKey',
                      'movingArchive() && target - firstIndex in 1..archiveKeyStep'):
            self.assertIn(token, attach)
        self.assertLess(attach.index('appliedArchivePrefix = indexedPrefixSize'), attach.index('indexedPrefixSize > previousPrefix'))
        self.assertLess(attach.index('trace(firstIndex, target)'),
                        attach.index('listMotion.requestScrollToItem(target, firstVisibleOffset())'))
        for token in ('LaunchedEffect', 'withFrameNanos', 'chatView.post', 'dispatchRawDelta', 'listState.requestScrollToItem'):
            self.assertNotIn(token, wiring + attach)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('testLargeAsyncArchiveKeepsRecentRowsStillOnEveryPresentedDraw', device)
        self.assertIn('testSidebarFirstDragCanReachPreparedHistory', device)
        self.assertIn('testSidebarFirstDragAcrossArchivePublication', device)
        self.assertIn('publishedHistory?.visibleSuffix(hidden)', chat)
        window = chat.split('fun ArchiveMotionWindow.hiddenPrefix(', 1)[1].split('\n}', 1)[0]
        # Publish one more key-safe step only after measuring the current one. Waiting
        # until 16 rows remain can starve an active fling in a single slow frame.
        self.assertIn('count - shown > ArchiveKeyStep && pointer?.pressed == false', window)
        self.assertIn('mutableIntStateOf(count - shown - ArchiveKeyStep)', window)
        measured = 'snapshotFlow { !state.isScrollInProgress || state.layoutInfo.totalItemsCount >= count - hidden + 1 }.first { it }'
        advance = 'pending.intValue = if (state.isScrollInProgress) (hidden - ArchiveKeyStep).coerceAtLeast(0) else 0'
        self.assertLess(window.index(measured), window.index(advance))
        self.assertNotIn('state.firstVisibleItemIndex < 16', window)

    def test_sidebar_late_history_growth_only_corrects_the_previous_aligned_anchor_before_draw(self):
        chat = CHAT.read_text()
        anchor = chat.split('private class SidebarHistoryAnchor {', 1)[1].split('\n}', 1)[0]
        for token in ('first.index >= tailIndex', 'layout.totalItemsCount != tailIndex + 1',
                      'last.key == tailKey && last.offset + last.size == end', 'if (aligned)',
                      'key == first.key && index == first.index && viewportBottom == end',
                      'minOf(first.size - height, first.offset + first.size - bottom)',
                      'if (drift > 0)', 'state.dispatchRawDelta(drift.toFloat())', 'val corrected = state.layoutInfo'):
            self.assertIn(token, anchor)
        gate = chat.split('val historyAnchor = if (', 1)[1].split('\n    }', 1)[0]
        for token in ('OnPreDrawListener', 'tail == currentTurns.lastOrNull()?.listKey',
                      'touchEpoch == requestTouchEpoch', '!exactNavigationOwnsScroll', 'canFollowBottom()',
                      '!listState.isScrollInProgress', 'anchor.correctBeforeDraw(', 'else anchor.clear()',
                      'removeOnPreDrawListener(listener)'):
            self.assertIn(token, gate)
        self.assertNotIn('chatView.post', gate)
        self.assertIn('!projectionReady(earlier)) measure?.forceRemeasure()', gate)
        self.assertIn('state.dispatchRawDelta(drift.toFloat()) > 0f) measure?.forceRemeasure()', anchor)
        self.assertIn('historyAnchor.recordAligned(listMotion, currentTailIndex, tail)', chat)
        self.assertIn('indexedHistory?.expandedMarkdown(indexedPrefixSize, turn)', chat)

    def test_sidebar_window_expansion_only_reanchors_an_aligned_unchanged_tail(self):
        chat = CHAT.read_text()
        gate = chat.split('if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom) {', 1)[1]
        gate = gate.split('disclosureViewport.diagnostics =', 1)[0]
        for token in ('remember(listState, scrollRequest.serial) { RecentWindowPlacement(turns.size) }', 'SideEffect {',
                      'recentWindowPlacement.expand(listMotion, turns, tailIndex, currentTailKey,',
                      'touchEpoch, requestTouchEpoch, exactNavigationOwnsScroll, ::canFollowBottom',
                      'scrolling = { listState.isScrollInProgress }', 'layoutInfo = { listState.layoutInfo }',
                      'traceSendScroll("history_expand")'):
            self.assertIn(token, gate)
        placement = CHAT.with_name('ChatHistoryPlacement.kt').read_text()
        expand = placement.split('class RecentWindowPlacement(', 1)[1].split('\n}', 1)[0]
        for token in ('private var appliedTurnCount: Int', 'fun expand(', 'listMotion: MeasureTrack',
                      'turns.size > appliedTurnCount', 'appliedTurnCount = turns.size',
                      'expanded && touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll',
                      'canFollowBottom() && !scrolling() && currentTailKey == turns.lastOrNull()?.listKey',
                      'val layout = layoutInfo()', 'val last = layout.visibleItemsInfo.lastOrNull()',
                      'last.index == layout.totalItemsCount - 1', 'last.key == currentTailKey',
                      'last.offset + last.size + layout.afterContentPadding == layout.viewportEndOffset'):
            self.assertIn(token, expand)
        self.assertLess(expand.index('appliedTurnCount = turns.size'), expand.index('if (expanded'))
        self.assertLess(expand.index('trace()'), expand.index('listMotion.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)'))
        for token in ('LaunchedEffect', 'withFrameNanos', 'chatView.post', 'followBottom =', 'dispatchRawDelta',
                      'listState.requestScrollToItem'):
            self.assertNotIn(token, gate + expand)

    def test_empty_snapshot_preserves_pending_and_first_measure_is_seeded(self):
        chat = CHAT.read_text()
        self.assertIn('rememberLazyListState(initialFirstVisibleItemIndex = initialIndex,', chat)
        self.assertIn('initialChatListIndex(scrollRequest, requestedIndex, tailIndex)', chat)
        position = CHAT.with_name('ChatPosition.kt').read_text()
        placement = CHAT.with_name('ChatRequestPlacement.kt').read_text()
        self.assertIn('position.begin(followBottom)', placement)
        self.assertIn('pending.value = retainInitialChatPosition(pending.value, following)', position)
        self.assertNotIn('if (!followBottom || tailIndex < 0)', placement)
        self.assertIn('request != null || initialPositionPending && scrollRequest == null', placement)
        self.assertIn('it.index == index && it.key == endKey', placement)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('testEmptySnapshotKeepsFirstPlacementPendingUntilHistoryArrives', device)
        self.assertIn('testTemporaryEmptyRowsCannotEraseAnAlreadyCommittedViewport', device)
        self.assertIn('testFirstVisitWithoutScrollRequestDoesNotAnimateColdHistoryIntoPlace', device)

    def test_hidden_rows_cannot_take_touch_or_send_visibility_receipts(self):
        chat = CHAT.read_text()
        self.assertIn('userScrollEnabled = pageActive && !initialPositionPending', chat)
        self.assertIn('if (initialPositionPending) Modifier.clearAndSetSemantics {}', chat)
        gesture = chat.split('awaitEachGesture {', 1)[1].split('contentPadding =', 1)[0]
        hidden, visible = gesture.split('// A down over a child action', 1)
        self.assertIn('return@awaitEachGesture', hidden)
        self.assertIn('event.changes.forEach { it.consume() }', hidden)
        self.assertNotIn('position.', hidden)
        self.assertNotIn('scrollIntent.press()', hidden)
        self.assertIn('scrollIntent.press()', visible)
        intent = CHAT.with_name('ChatScrollIntent.kt').read_text()
        press = intent.split('fun press() {', 1)[1].split('}', 1)[0]
        self.assertLess(press.index('detach()'), press.index('touch.value++'))
        self.assertIn('!initialPositionPending && scrollResumed && turn.status', chat)
        receipts = chat.split('// Read confirmation', 1)[1].split('Box(modifier', 1)[0]
        self.assertGreaterEqual(receipts.count('!initialPositionPending'), 2)

    def test_empty_gestures_leave_parent_drawer_and_initial_position_ownership_intact(self):
        chat = CHAT.read_text()
        gesture = chat.split('val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)', 1)[1]
        gesture = gesture.split('contentPadding =', 1)[0]
        empty_guard = 'if (currentTailIndex < 0) return@awaitEachGesture'
        self.assertIn('val currentTailIndex by rememberUpdatedState(tailIndex)', chat)
        self.assertLess(gesture.index(empty_guard), gesture.index('if (initialPositionPending)'))
        self.assertLess(gesture.index(empty_guard), gesture.index('down.consume()'))
        self.assertLess(gesture.index(empty_guard), gesture.index('scrollIntent.press()'))
        self.assertLess(gesture.index(empty_guard), gesture.index('position.interrupt(currentScrollSerial)'))
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneVisualTest.kt').read_text()
        regression = device.split('fun testEmptyChatSwipesOpenDrawerWithoutCancellingInitialBottomPlacement()', 1)[1]
        regression = regression.split('fun testDrawerOnlyDims', 1)[0]
        for token in ('listOf(null, ChatScrollRequest(1))', 'initiallyVisible = false', 'DaiyuChatScreen(',
                      'performTouchInput', 'assertIsNotDisplayed()', 'assertIsDisplayed()', 'swipe row 59',
                      'assertTextEquals("保留草稿")', 'assertEquals(0, sends)'):
            self.assertIn(token, regression)

    def test_later_navigation_and_stream_motion_are_preserved(self):
        chat = CHAT.read_text()
        request = chat.split('LaunchedEffect(scrollRequest,', 1)[1].split('// Keep a single motion', 1)[0]
        self.assertIn('requestedIndex, requestSlot, turns.size, tailIndex, placementTail, placementViewport,', request)
        self.assertIn('touchEpoch, scrollResumed, pageActive, retainingRows, viewportRestore == null || historyReady', request)
        self.assertIn('inputs.placeRequest(listMotion, position, scrollIntent,', request)
        target = CHAT.with_name('ChatPosition.kt').read_text()
        request = CHAT.with_name('ChatRequestPlacement.kt').read_text()
        self.assertIn('target.matches(scrollIntent.gesture.value, serial, consumedScrollSerial,', request)
        self.assertIn('epoch == currentEpoch && touchEpoch == gesture', target)
        self.assertIn('slot, endIndex, endKey, viewport, scrollIntent.epoch.value)', request)
        self.assertIn('placementTail, placementViewport, scrollIntent.epoch.value)', request)
        self.assertIn('currentRequestSlot == requestSlot', target)
        self.assertIn('currentNestedTail === placementViewport', target)
        self.assertIn('val currentEntrance by rememberUpdatedState(userMessageEntrance)', chat)
        self.assertGreaterEqual(request.count('if (!resumed || !active || retaining) return'), 2)
        self.assertIn('track.animateScrollToItem(liveTarget)', request)
        self.assertIn('track.scrollToItem(requestedIndex, restoreOffset)', request)
        self.assertIn('viewportOffsetPx = null, followBottom = true', request)
        follow = CHAT.with_name('ChatFollowDriver.kt').read_text()
        self.assertIn('snapshotFlow {', follow)
        self.assertIn('Triple(canFollow(),', follow)
        guard = CHAT.with_name('ChatFollowAuthority.kt').read_text()
        self.assertIn('!initial &&', guard)
        self.assertIn('override val initial get() = initialPositionPending', chat)
        self.assertIn('val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())', follow)
        self.assertIn('delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale, continuous = viewport.textClearance.typingPending)', ' '.join(follow.split()))
        self.assertNotIn('System.nanoTime()', follow)


    def test_android_regressions_observe_draws_cold_parse_revisit_and_live_updates(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        for token in ('testLongTailIsBottomAlignedOnEveryDrawAfterSwitch',
                      'testColdMarkdownStaysUndrawnAndUnreadUntilItsRealHeightIsReady',
                      'testRevisitDoesNotDrawTheSavedHistoryPositionBeforeTheNewBottomRequest',
                      'testFastSwitchRejectsTheLateColdLayoutWithoutDrawingIt',
                      'testStreamingTargetCanAppearWithoutWaitingForGenerationToFinish',
                      'testContinuousStreamingUpdatesDoNotKeepTheEntireConversationHidden',
                      'drawWithContent', 'frame.toImageBitmap().toPixelMap()', 'this@drawWithContent.drawContent()',
                      'graphics.releaseGraphicsLayer(frame)', 'it.frameOwner == id',
                      'pixels.buffer.any { it ushr 24 != 0 }', 'unmarked visible content',
                      'boundsInRoot()', 'rememberSaveableStateHolder()',
                      'assertOnlyAlignedDraws("first")', 'body +=', 'release.await(5, TimeUnit.SECONDS)'):
            self.assertIn(token, device)

    def test_frame_capture_uses_original_draw_scope_and_real_capture_dispatcher(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('frame.record(size = IntSize(', device)
        self.assertNotIn('frame.record(this, layoutDirection,', device)
        self.assertIn('scope.launch(Dispatchers.Main)', device)
        self.assertNotIn('scope.launch(Dispatchers.Main.immediate)', device)
        self.assertIn('transparentProbes += probe', device)
        self.assertIn('probe in transparentProbes', device)
        self.assertIn('samples.isNotEmpty() && samples.all', device)
        viewport = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatViewportFrameTest.kt').read_text()
        self.assertIn('testDisposedLazyRowsCannotEraseThePendingViewport', viewport)
        self.assertIn('DisposableEffect(visit) { onDispose { disposed += visit } }', viewport)
        self.assertIn('"first" in disposed', viewport)
        self.assertIn('LazyColumn(Modifier.fillMaxSize())', viewport)
        for helper, next_helper in (('awaitCapturedFrames', 'awaitDraw'), ('awaitDraw', 'assertOnlyAlignedDraws')):
            body = device.split('private fun ' + helper + '(', 1)[1].split('private fun ' + next_helper + '(', 1)[0]
            wait = body.split('ui.waitUntil(5_000) {', 1)[1]
            self.assertLess(wait.index('throwCaptureFailure()'), wait.index('pendingCaptures.get()' if helper == 'awaitCapturedFrames' else 'draws.any'))

    def test_controlled_frames_require_new_successful_viewport_samples(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatInitialPositionTest.kt').read_text()
        self.assertIn('val probe = visit to probeEpoch', device)
        self.assertIn('capturedProbes += probe', device)
        completion = device.split('val pixels = frame.toImageBitmap().toPixelMap()', 1)[1].split('catch (failure:', 1)[0]
        self.assertIn('capturedProbes += probe', completion)
        frames = device.split('private fun frames(', 1)[1].split('private fun throwCaptureFailure(', 1)[0]
        self.assertLess(frames.index('val probe = requestProbe()'), frames.index('advanceTimeByFrame()'))
        self.assertIn('awaitProbe(probe)', frames)
        wait = device.split('private fun awaitProbe(', 1)[1].split('private fun frames(', 1)[0]
        self.assertLess(wait.index('throwCaptureFailure()'), wait.index('probe in capturedProbes'))
        self.assertIn('ui.onAllNodesWithTag("chat-turn:cold-tail").assertCountEquals(0)', device)
        self.assertIn('useUnmergedTree = true).assertCountEquals(1)', device)
        revisit = device.split('fun testRevisitDoesNotDrawTheSavedHistoryPositionBeforeTheNewBottomRequest()', 1)[1].split('    fun ', 1)[0]
        self.assertLess(revisit.index('awaitProbe(probe)'), revisit.index('val saved = draws.filter'))
        self.assertIn('it.frameOwner == "first" && it.probeEpoch == probe.second', revisit)
        self.assertIn('saved.isNotEmpty()', revisit)
        self.assertIn('saved.any { it.owner == "first" && it.tail && it.bottom >= viewportBottom - 2f }', revisit)
        self.assertIn('assertOnlyAlignedDraws("first")', revisit)


if __name__ == '__main__':
    unittest.main()
