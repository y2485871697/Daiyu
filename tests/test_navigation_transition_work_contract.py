"""Source guardrails; device tests exercise the actual layout and effect scheduling."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui'
ANDROID = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
CHAT = APP / 'screens/chat/conversation'
SETTINGS = APP / 'screens/settings'


class NavigationTransitionWorkContract(unittest.TestCase):
    def test_return_configuration_receipts_do_not_rebind_the_message_page(self):
        main = (APP.parent / 'MainActivity.kt').read_text()
        binding = main.split('val bindingWork = work?.begin(NavigationStage.BIND)', 1)[1].split('val returnRefreshRequest', 1)[0]
        self.assertNotIn('automaticCompressionPending', binding)
        self.assertIn('val pageCompression = remember(pageState.conversationKey, editorGeneration, routeActive)', binding)
        self.assertLess(binding.index('BindPageCompression(pageCompression)'), binding.index('ChatPageHost('))
        self.assertEqual(1, binding.count('pageCompression.value'))
        self.assertIn('readAutomaticCompression = { pageCompression.value }', binding)
        publish = main.split('private fun BindPageCompression(', 1)[1].split('private fun chatActions(', 1)[0]
        self.assertIn('automaticCompression, automaticCompressionPending)', publish)
        self.assertIn('output.value = pageCompression', publish)
        self.assertNotIn('LaunchedEffect', publish)

    def test_drawer_width_does_not_subcompose_the_chat_during_reactivation(self):
        drawer = (APP / 'components/ConversationSidePaneScaffold.kt').read_text()
        scaffold = drawer.split('internal fun ConversationSidePaneScaffold(', 1)[1].split('private fun ConversationPanePanel(', 1)[0]
        before, panel = scaffold.split('drawerContent = {', 1)
        self.assertNotIn('BoxWithConstraints', before)
        self.assertIn('gesturesEnabled = backHandlerEnabled', before)
        self.assertIn('BoxWithConstraints {', panel)
        self.assertIn('minOf(maxWidth * DrawerMetrics.PaneWidthFraction, DrawerMetrics.PaneMaxWidth)', panel)
        self.assertIn('width = paneWidth', panel)
        self.assertIn('.captureForTopBar(backdrop).pageBackPreviewSource()) { content() }', panel)

    def test_hidden_binding_never_delays_live_or_switching_pages(self):
        page = (CHAT / 'ChatPageHost.kt').read_text()
        binding = page.split('val bound = if (', 1)[1].split('SideEffect', 1)[0]
        for term in ('coveredEditor != null', 'owner != null', '!routeVisible', '!active',
                     '!parentInputOwned', 'front === wanted', 'receipt.ready && receipt.placed',
                     'remember(wanted, coveredEditor) { content }', '} else content'):
            self.assertIn(term, binding)
        gate = (CHAT / 'ChatPageHandoff.kt').read_text()
        self.assertIn('wanted.publish(bound, retained)', page)
        self.assertIn('ChatVisitBody(visit, requested, authorized, evidence.report)', page)
        self.assertIn('val body = visit.body', page)
        self.assertIn('content.value = next', gate)
        self.assertIn('remember(epoch, window) { ChatLayoutReceipt(epoch) }', gate)
        self.assertIn('LaunchedEffect(receipt)', gate)
        self.assertNotIn('committed =', gate.split('LaunchedEffect(receipt)', 1)[1].split('SideEffect', 1)[0])
        self.assertEqual(1, gate.count('committed = wanted'))
        main = (APP.parent / 'MainActivity.kt').read_text()
        self.assertIn('coveredEditor = if (chatBodyVisible) null else pageGeneration', main)
        self.assertIn('frameChatOwner by derivedStateOf(structuralEqualityPolicy())', main)

    def test_private_navigation_measures_both_drags_and_frames_crossing_up(self):
        perf = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        motion = (perf / 'ComplexMotionReplay.kt').read_text()
        self.assertIn('val release = kind == "release" || kind == "child_swipe"', motion)
        sample = motion.split('// substitute the driver', 1)[1].split('if (control) {', 1)[0]
        self.assertIn('val observed = gestureStart in start until releaseNs && releaseNs <= returned', sample)
        self.assertIn('if (control || child) check(observed)', sample)
        self.assertIn('if (observed) row.put("drag_ns", gestureStart).put("release_ns", releaseNs)', sample)
        self.assertIn('else row.put("release_evidence_missing", true)', sample)
        collector = (perf / 'SyntheticFrameCollector.kt').read_text()
        measure = collector.split('fun reportNavigation(', 1)[1].split('fun editStats(', 1)[0]
        self.assertIn('val down = if (phase == 1) from else row.getLong("drag_ns")', measure)
        self.assertIn('frames.navigation(vsync, total, down, from, end, drag, window)', measure)
        self.assertNotIn('from - period', measure)
        self.assertIn('if (gap != null) log("nav_gap_us=${gap / 1000}")', measure)
        self.assertNotIn('.maxOrNull() ?: 0L', measure)
        self.assertNotIn('?: 0L) / 1000', measure)
        self.assertIn('val crossing = window.filter { it.values[vsync] < from }', measure)
        for metric in ('nav_drag_frames', 'nav_drag_peak_us', 'nav_cross_frames', 'nav_cross_slow', 'nav_cross_peak_us'):
            self.assertIn(metric, measure)

    def test_generated_frame_work_is_opt_in_and_only_joined_after_drain(self):
        perf = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        storage = (perf / 'StorageSessionPressureTest.kt').read_text()
        guard = storage.split('val frameWork =', 1)[1].split('val handset =', 1)[0]
        self.assertIn('args.getString("dbFrameWork") ?: "false"', guard)
        self.assertIn('rich && motion && lanes == 5 && seconds == 120 && plan == null', guard)
        self.assertIn('workflow && !expanded && !sendPressure', guard)
        self.assertIn('args.getString("dbArchiveLoad") == null', guard)
        self.assertIn('args.getString("privateChatDigest") == null', guard)
        report = storage.split('try { liveHeap?.end(sendEvidence, "live") }', 1)[1].split('markFlow("before_drain")', 1)[0]
        self.assertLess(report.index('frames?.close()'), report.index('replay?.frameWorkEvidence()'))
        collector = (perf / 'SyntheticFrameCollector.kt').read_text().split('fun generatedMotionWork(', 1)[1].split('fun scenario(', 1)[0]
        self.assertIn('check(closed && !thread.isAlive)', collector)
        self.assertIn('FrameMetrics.INTENDED_VSYNC_TIMESTAMP', collector)
        self.assertIn('row.getLong("release_ns")', collector)
        self.assertIn('row.optBoolean("release_evidence_missing")', collector)
        self.assertNotIn('returned_ns', collector)
        self.assertNotIn('frame.label', collector)
        replay = (perf / 'ComplexMotionReplay.kt').read_text()
        self.assertEqual(1, replay.count('frameWork?.pauseWorkflow()'))
        workflow = replay.split('segment("workflow_live", 0L)', 1)[1].split('// Do not turn a slow drag', 1)[0]
        self.assertLess(workflow.index('frameWork?.pauseWorkflow()'), workflow.index('probe.begin('))
        self.assertIn('try { probe.finish() } finally { frameWork?.resumeWorkflow() }', workflow)
        self.assertIn('checkNotNull(timing).frameWorkTap = frameWork', replay)
        install = replay.split('if (frameWork != null) {', 1)[1].split('if (rich)', 1)[0]
        self.assertIn('timing.rowClock = ScrollTextTiming.RowClock()', install)
        self.assertIn('timing.rowClock = null', replay.split('override fun close()', 1)[1])
        for key in ('initial_row_bands', 'below_row_work', 'native_row_work'):
            self.assertIn(f'row.put("{key}",', replay)

    def test_up_waits_for_next_frame_without_queued_start(self):
        host = (APP / 'navigation/PageBackGestures.kt').read_text()
        cancel = host.split('val previous = settleJob', 1)[1].split('private class PageBackCallbackSession', 1)[0]
        self.assertLess(cancel.index('settleJob = null'), cancel.index('previous?.cancel()'))
        self.assertIn('scope.launch(start = CoroutineStart.UNDISPATCHED)', cancel)
        self.assertLess(cancel.index('settleJob = currentCoroutineContext()[Job]'), cancel.index('settle.animateTo'))
        self.assertIn('if (settleJob === kotlinx.coroutines.currentCoroutineContext()[Job])', cancel)

    def test_covered_root_retains_lifecycle_and_slots_but_bypasses_measurement(self):
        source = (APP / 'navigation/PageRetainedContent.kt').read_text()
        self.assertIn('import androidx.compose.ui.layout.Layout', source)
        self.assertIn('content = { content(active) }', source)
        self.assertIn('Modifier.then(gate)', source)
        self.assertIn('val covering = wasVisible && !visible', source)
        self.assertIn('if (covering) host?.forceRemeasure()', source)
        self.assertIn('SideEffect { ReplayFrameProbe.timed(ReplayFrameProbe.Area.GATE_COMMIT) { '
                      'gate.commit(visible) owner.update(parent.lifecycle.currentState, active) } }', ' '.join(source.split()))
        layout = source.split(') { children, constraints ->', 1)[1]
        covered, visible = layout.split('} else {', 1)
        self.assertIn('if (!visible)', covered)
        self.assertNotIn('.measure(', covered)
        self.assertNotIn('.place(', covered)
        self.assertNotIn('.placeRelative(', covered)
        self.assertIn('val loose = constraints.copy(minWidth = 0, minHeight = 0)', visible)
        self.assertIn('Snapshot.withoutReadObservation { currentActive.value }', visible)
        self.assertNotIn('if (active)', visible)
        self.assertIn('children.single().measure(loose)', visible)
        self.assertIn('children.map { it.measure(loose) }', visible)
        self.assertIn('remember(*inputs) { create() }', source)
        main = (APP.parent / 'MainActivity.kt').read_text()
        inputs = main.split('= rememberRetainedRootContent(', 1)[1].split(') {', 1)[0]
        self.assertNotIn('retainedPage', inputs)
        self.assertNotIn('rootBodyRoute', inputs)
        for key in ('renderedAssistantConversation', 'renderedAssistantGeneration', 'balanceState',
                    'settingsPageState', 'chatPageState', 'chatBodyVisible', 'conversationDrawerListState',
                    'conversationDrawerControlsState'):
            self.assertIn(key, inputs)
        self.assertNotIn('RetainedContentSlot', source)
        host = (APP / 'navigation/PageBackGestures.kt').read_text()
        retained = host.split('private fun RetainedRootPage(', 1)[1].split(') {', 1)[0]
        for unrelated in ('routeKey', 'contentKey', 'departure', 'exit', 'toolbarBack'):
            self.assertNotIn(unrelated, retained)
        self.assertIn('minOf(parent, Lifecycle.State.CREATED)', source)
        test = (ANDROID / 'ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        self.assertIn('fun testParentUpdatesReachTheSameVisibleAndRestoredRoot()', test)
        self.assertIn('fun testCoveredRootDoesNotMeasureUntilTheSameInstanceReturns()', test)

    def test_settings_uses_one_visited_parent_outside_the_replaced_child(self):
        source = (APP / 'navigation/PageBackGestures.kt').read_text()
        parent = source.split('if (retainedParentContent != null', 1)[1].split('key(contentKey) { content() }', 1)[0]
        self.assertIn('contentKey == retainedParentKey || backTargetKey == retainedParentKey', parent)
        self.assertIn('val visible = contentKey == retainedParentKey', parent)
        self.assertIn('PageRetainedContent(visible, active = visible) { retainedParentContent() }', parent)
        main = (APP.parent / 'MainActivity.kt').read_text()
        self.assertIn('retainedParentKey = if (retainedPage == "linux-settings") null else "settings"', main)
        slot = main.split('retainedParentContent = {', 1)[1].split('BackHandler(enabled = retainedPage', 1)[0]
        self.assertIn('settingsPageState.SaveableStateProvider(settingsHomeKey)', slot)
        self.assertIn('DaiyuSettingsScreen(', slot)
        self.assertEqual(1, main.count('DaiyuSettingsScreen('))
        self.assertIn('settingsPageState.removeState(settingsHomeKey)', main)
        host = (SETTINGS / 'SettingsDiagnosticsHost.kt').read_text()
        before_start = host.split('var started by remember', 1)[0]
        self.assertIn('!app.daiyu.android.ui.navigation.LocalPageContentActive.current', before_start)
        self.assertIn('SideEffect { output.value = LoadingDiagnosticsUi }', before_start)

    def test_nonvisual_diagnostics_work_is_deferred_and_only_its_rows_read_the_result(self):
        navigation = (APP / 'navigation/PageBackGestures.kt').read_text()
        self.assertIn('LocalPageEntering provides (activeDeparture && departure?.forward == true)', navigation)
        diagnostics = (SETTINGS / 'SettingsDiagnosticsHost.kt').read_text()
        gate, after = diagnostics.split('    if (started) {', 1)
        self.assertIn('if (!entering)', gate)
        self.assertIn('withFrameNanos { }', gate)
        self.assertNotIn('rememberSettingsDiagnostics(store, isCurrent)', gate)
        self.assertIn('val ui = rememberSettingsDiagnostics(store, isCurrent)', after)
        self.assertIn('pickerReturned && resumed && LocalWindowInfo.current.isWindowFocused', after)
        home = (SETTINGS / 'SettingsHomeScreen.kt').read_text()
        self.assertIn('SettingsDiagnosticRow(entry, diagnostics.value)', home)
        self.assertEqual(1, home.count('diagnostics.value'))
        self.assertIn('diagnosticsUi.value.retirePicker()', home)
        test = (ANDROID / 'SettingsDiagnosticsActivityTest.kt').read_text()
        self.assertIn('fun testDiagnosticsHostDoesNotPublishOrStartUntilForwardIsIdle()', test)

    def test_reconnect_receipt_reuse_never_replaces_live_display_or_action_owner(self):
        source = (CHAT / 'ReconnectedAssistantTurn.kt').read_text()
        for gate in ('ready', 'displayed', 'settled', 'terminalDrawn', 'resumeSections'):
            self.assertIn('parts.parts.all { ' + gate + '[it.turn.listKey] == it }', source)
            self.assertIn(gate + '.recordReconnectReceipt(receipt, it)', source)
        for token in ('val current = publication.value', 'val parts = rememberReconnectReceiptSources(publication)',
                      'current.parts.forEachIndexed { index, part -> key(part.turn.listKey)',
                      'val receipt = parts.parts[index]', 'AssistantTurn(part.turn, actions,', 'actionTurn = turn',
                      'workflowContent = part.workflow', 'part.after.forEach',
                      'rememberEqualNavigationInput(NavigationInput(part))', 'if (this[key] !== part)'):
            self.assertIn(token, source)
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('AssistantTextContent(ReplySnapshotKey(turn), NavigationInput(ordered),', listing)
        renderer = listing.split('private fun AssistantTextContent(', 1)[1]
        self.assertIn('val turn = snapshot.reply', renderer)
        self.assertIn('val ordered = workflow.value', renderer)

    def test_message_actions_do_not_invalidate_the_pure_body_renderer(self):
        body = (CHAT / 'MessageContent.kt').read_text()
        self.assertNotIn('ChatScreenActions', body)
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        text = listing.split('private fun AssistantTextContent(', 1)[1].split('internal fun UserMessageText(', 1)[0]
        self.assertNotIn('ChatScreenActions', text)
        self.assertIn('MessageActionBar(actionTurn.actionKey, actions,', listing)
        # An already running entrance still sees route revocation; a static row does not need it.
        entrance = (CHAT / 'ReplyEntrance.kt').read_text()
        self.assertIn('eligible && allowed && LocalChatPresentationActive.current', entrance)
        self.assertIn('} ?: return this\n    val active = allowed && LocalChatPresentationActive.current', entrance)

    def test_navigation_actions_are_read_at_the_footer_and_never_replace_the_reply(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        source = (CHAT / 'ReplySectionBindings.kt').read_text()
        forward, reply = listing.split('private fun AssistantTurnContent(', 1)
        self.assertIn('rememberReplySectionBindings(replies, actions, onVisibleAdvance, dedicatedTool, toolContent)', forward)
        self.assertIn('AssistantTurnContent(replies, bindings, callbacks,', forward)
        signature = reply.split(') = key(', 1)[0]
        self.assertNotIn('ChatScreenActions', signature)
        self.assertNotIn('->', signature)
        self.assertIn('actions: ReplySectionBindings', signature)
        self.assertIn('callbacks: State<ReplyReceiptCallbacks>', signature)
        self.assertIn('ReplyReceiptSlot(callbacks, allReady, allDisplayed, allSettled, allDrawn, allBackgroundSectionsLaidOut)', reply)
        self.assertIn('val current = callbacks.value', forward)
        self.assertNotIn('callbacks.value', reply.split('internal class SectionReplies', 1)[0])
        self.assertIn('AssistantTurnSection(SectionReplies(sectionTurn, actionTurn), actions,', listing)
        section = listing.split('private fun AssistantTurnSection(', 1)[1].split('private fun rememberWorkflowEntrances', 1)[0]
        self.assertIn('actions: ReplySectionBindings,', section)
        self.assertNotIn('actions.current.value', section)
        self.assertIn('if (actionsVisible || reserveHistoryActionSlot) ReplyActionSlot(actions) { actions ->', section)
        self.assertIn('remember(actions.replyAdmissionKeys, actions.workflowClosingKeys)', source)
        self.assertIn('content(bindings.current.value)', source)
        for gate in ('replyAdmissionKeys', 'workflowClosingKeys'):
            for owner in ('turn', 'actionTurn'):
                self.assertIn(f'{owner}.listKey in actions.{gate}', section)
        self.assertIn('ReplyBodyWait(workflow, scope, reveal, bodyVisible, reasoningReady)', listing)
        wait = listing.split('private fun ReplyBodyWait(', 1)[1].split('private fun AssistantTextContent(', 1)[0]
        self.assertIn('if (LocalChatPresentationActive.current &&', wait)
        self.assertIn('RecordReplyUiWait(scope, text.itemId, stage)', wait)

    def test_reply_gates_invalidate_readers_and_question_baselines_skip_workflow_partitioning(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        reply = (CHAT / 'ReplyPresentationControl.kt').read_text()
        clearance = (CHAT / 'StreamingTextClearance.kt').read_text()
        for name, owner in (('LocalReplyPlayback', reply), ('LocalReplyCursorDetached', reply),
                            ('LocalStreamingTextClearance', clearance), ('LocalChatBottomFollowIntent', listing)):
            self.assertIn(f'val {name} = compositionLocalOf', owner)
        # The tail viewport is prepared before question seeding on a restored page.
        # End at the applied-row commit, not at the next unrelated message renderer.
        start = listing.index('val initialQuestionContent =')
        end = listing.index('DisposableEffect(rowBasis, workflowAdmissions)', start)
        baseline = listing[start:end]
        self.assertIn('if (initialQuestionContent) DisposableEffect(turnSnapshot, rowStructure)', baseline)
        self.assertIn('state.seedQuestions(turn)', baseline)
        self.assertLess(baseline.index('state.registerExistingQuestion(step)'),
                        baseline.index('questionsSeeded[0] = true'))
        self.assertNotIn('workflowContent()', baseline)
        self.assertIn('val questionsSeeded = remember(turnSnapshot)', baseline)
        self.assertIn('if (!questionsSeeded[0])', baseline)
        self.assertIn('turn.forEachSourceTool { step ->', baseline)
        source = (CHAT / 'AssistantWorkflowContent.kt').read_text().split('Assistant.forEachSourceTool(', 1)[1].split('Assistant.workflowContent()', 1)[0]
        self.assertIn('if (content.isNotEmpty())', source)
        self.assertIn('if (item is MessageContentUi.Tool) visit(item.step)', source)
        self.assertIn('for (segment in workProcess?.segments.orEmpty()) for (step in segment.steps) visit(step)', source)
        self.assertIn('state.registerExistingQuestion(step)', baseline)
        self.assertIn('if (step.toolName == "ask_user") step.dedicatedKey', listing)

    def test_route_can_pause_the_reveal_without_recomputing_the_markdown_source_shape(self):
        reveal = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('val partIds = remember(sources) { sources.map { it.id } }', reveal)
        self.assertIn('val exactProjection = remember(projection, sources)', reveal)
        self.assertIn('val compatible = remember(projection, baseline, sources, allowBaselinePrefix)', reveal)
        self.assertIn('val typingPaused = playback?.paused == true || !presentationActive || cursorDetached', reveal)
        self.assertIn('remember(motion, sources, typingPaused, cursorDetached)', reveal)


if __name__ == '__main__':
    unittest.main()
