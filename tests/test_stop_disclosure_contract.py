from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'

class StopDisclosureContractTest(unittest.TestCase):
    def test_stopped_thinking_is_retained_in_the_workflow_even_without_a_tool(self):
        source = (CHAT / 'ChatTurnMapper.kt').read_text()
        self.assertIn('val hasWorkflow = hasTools || message.reportedReasoning.any { hasReportedReasoningText(it.text) || it.activeSinceNanos != null }', source)
        self.assertIn('reasoning[index].orEmpty().forEach { segments += WorkSegmentUi(reasoning = it) }', source)
        self.assertIn('workProcess = if (hasWorkflow) WorkProcessUi(segments, summary, running) else null', source)
        self.assertIn('integrateReasoning = hasWorkflow', source)
        self.assertIn('message.status == RunStatus.STOPPED -> "已停止"', source)
        self.assertIn('status = message.status', source)
        self.assertIn('stopRequested && live != null && turn.ownerMessageId == live.id.value', source)
        self.assertIn('!stopRequested && (phase == null || phase == ExecutionPhase.STREAMING)', source)

    def test_stop_resets_disclosure_and_visibility_without_waiting_for_reveal(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        for marker in ('rememberSaveable(ownerKey, stopped)', 'remember(ownerKey, stopped, detailItems, backgroundCompletion) { MutableTransitionState(expanded) }',
                       '(!stopped || currentOverride == true)', 'val handoffReady = stopped ||',
                       '(!stopped && !backgroundCompletion && (isThinking || presenting && (!settled || waitingForReveal)))'):
            self.assertIn(marker, card)
        self.assertIn("val detailItems = reported.map { it.itemId }", card)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        assistant = chat.split('internal fun AssistantTurn(', 1)[1].split('private fun AssistantTextContent', 1)[0]
        self.assertIn('reportedReasoning.filter { turn.workflowPrefixSealed || turn.reasoningStopped ||', assistant)
        self.assertNotIn('requestComplete || turn.reasoningStopped', assistant)
        self.assertIn('.forEach(handoff::complete)', assistant)
        self.assertIn('val reasoningReady = turn.workflowPrefixSealed || turn.reasoningStopped || handoff.ready(reportedReasoning)', assistant)
        ordered = chat.split('private fun AssistantTextContent', 1)[1]
        self.assertIn('val reasoningReady = turn.workflowPrefixSealed || turn.reasoningStopped || handoff.ready(workReasoning)', ordered)
        self.assertIn('stopped = turn.reasoningStopped', ordered)
        self.assertIn('reasoningReady = { stopped || handoff.ready(it) }', ordered)
        self.assertIn('onHandoffReady = { if (it) handoff.complete(reported) }', ordered)
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertIn('if (visible && block is MessageContentUi.Reasoning) precedingReady = reasoningReady(block.reported)', content)
        entry = (CHAT / 'WorkflowEntry.kt').read_text()
        self.assertIn('entrances.enter(key, animate && !stopped)', entry)
        self.assertIn('val visibility = remember(key, stopped)', entry)
        self.assertIn('MutableTransitionState(!enter || stopped).apply { targetState = true }', entry)
        self.assertEqual(2, chat.count('stopped = turn.reasoningStopped'))
        self.assertIn('generationComplete = generationComplete, stopped = stopped', ordered)
        self.assertIn('stopped = stopped, content = body', ordered)

    def test_workflow_lifetime_is_independent_of_each_thought_and_leaf_details(self):
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        for marker in ('val finished = finishing && reasoningReady', 'rememberSaveable(ownerKey, finishing, stopped)',
                       'val expanded = currentOverride?.takeUnless { requireClose && finished }',
                       'SideEffect { if (finished) automaticallyClosed = true }',
                       'reasoningReady && fullyClosed',
                       'rememberSaveable(step.renderKey) { mutableStateOf(replayExpandedCards) }'):
            self.assertIn(marker, work)
        # Expansion at first mount is opt-in for the isolated performance variant only.
        flag = (CHAT / 'ExpandedWorkflowPaint.kt').read_text().split('internal val replayExpandedCards: Boolean', 1)[1]
        self.assertEqual('get() = BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && '
                         'ChatGeometryTrace.replayWorkflow?.expandCards == true', flag.strip().splitlines()[0])

        mapper = (CHAT / 'ChatTurnMapper.kt').read_text()
        self.assertIn('renderKey = toolRenderKey(message, block, occurrence)', mapper)
        self.assertIn('listOf(message.conversationId.value, message.runId.value, message.id.value,', mapper)
        self.assertIn('block.invocation.id.value, occurrence.toString()', mapper)

    def test_stopped_divider_never_installs_a_click_action_or_error_sheet(self):
        divider = (CHAT / 'ChatTimelineDivider.kt').read_text()
        self.assertIn('is ChatTimelineEntry.Stopped -> "已停止"', divider)
        self.assertIn('if (!hasDetails) Modifier else Modifier.clickable', divider)
        self.assertIn('entry !is ChatTimelineEntry.ContextLimit && entry !is ChatTimelineEntry.Stopped', divider)
        self.assertIn('if (showDetails && hasDetails)', divider)
        self.assertIn('"stopped" -> "已停止重连"', divider)

    def test_projection_uses_final_physical_owner_and_retains_real_reconnect_evidence(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/StoppedTimeline.kt').read_text()
        for marker in ('MessageHistory.expandWithSources(messages)', 'sourcePhysicalIndex', 'lastByOwner[owner]',
                       '(entry.status == "running" || entry.status == "stopped")', 'ownerByAnchor[entry.anchor.listKey] in stoppedOwners'):
            self.assertIn(marker, source)
        self.assertNotIn('SQLite', source)
        store = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/ChatTimelineStore.kt').read_text()
        self.assertEqual(2, store.count('is ChatTimelineEntry.Stopped -> error("display_only_timeline_entry")'))
        self.assertNotIn('"kind", "stopped"', store)

    def test_stopping_keeps_positioned_source_cuts_without_persisting_display_flags(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/StoppedTimeline.kt').read_text()
        self.assertEqual(2, source.count('return timeline.withStoppedOwners('))
        self.assertIn('sourceAt = { expanded[it].sourcePhysicalIndex }', source)
        self.assertIn('sourceAt = { entries[it].sourcePhysicalIndex }', source)
        common = source.split('private inline fun List<ChatTimelineEntry>.withStoppedOwners(', 1)[1]
        self.assertIn('if (entry.position != null) result.add(entry.copy(status = "stopped", noticeVisible = false))', common)
        divider = (CHAT / 'ChatTimelineDivider.kt').read_text()
        self.assertIn('is ChatTimelineEntry.Reconnect -> noticeVisible', divider)
        guard = 'if (!entry.showsDivider()) return'
        self.assertLess(divider.index(guard), divider.index('LaunchedEffect(entry.id, status, supplied)'))
        store = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/ChatTimelineStore.kt').read_text()
        self.assertNotIn('noticeVisible', store.split('fun encode(', 1)[1])
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReconnectBoundaryPlacementTest.kt').read_text()
        self.assertIn('testStoppingReconnectKeepsAcceptedBodyPaintAndDoesNotReleaseTheUndisplayedSuffix', device)
        self.assertIn('control.stopAtVisible()', device)
        self.assertIn('assertPrefixPainted()', device)
        self.assertIn('assertEquals(stoppedAdvances, advances.get())', device)

    def test_main_projects_stop_boundaries_before_mapping_from_the_same_message_snapshot(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        begin = source.index('val savedTimeline = timelineEntries.takeIf { timelineConversation == selected?.id }')
        end = source.index('turns = ChatTurnMapper.withStreamingOwner', begin)
        before_map = source[begin:end]
        self.assertIn('projection.displayRows(it).withStoppedRuns(savedTimeline)', before_map)
        self.assertIn('projection.timelineRows().withStoppedRuns(savedTimeline)', before_map)
        rows = source.split('fun timelineRows(): ChatTimelineRows {', 1)[1].split('fun displayRows(', 1)[0]
        self.assertIn('val window = currentShownWindow()', rows)
        self.assertIn('val messages = window.messages', rows)
        self.assertIn('batch?.takeIf { it.messages === messages }', rows)
        self.assertIn('?: ChatTimelineRows(messages, window.timelinePrefix)', rows)
        self.assertIn('ChatTurnMapper.Publication(projection.timelineRows())', before_map)
        self.assertIn('projection.timelineRows().prefix?.mappingFor(visibleTimeline)', before_map)
        self.assertIn('val workflowBoundaries = timelineMapping?.boundaries', before_map)
        self.assertIn('?: app.daiyu.android.timeline.workflowBoundaries(visibleTimeline)', before_map)
        stopped = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/StoppedTimeline.kt').read_text()
        self.assertIn('val boundaries = workflowBoundaries(visible)', stopped)
        placement = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/CompressionPlacement.kt').read_text()
        projection = placement.split('fun workflowBoundaries(', 1)[1].split('internal fun compressionActivitiesByAnchor', 1)[0]
        self.assertIn('timeline.filterNot { it is ChatTimelineEntry.Stopped', projection)
        self.assertIn('it.anchor.listKey', projection)
        self.assertEqual(2, before_map.count('boundariesAfter = workflowBoundaries'))
        self.assertIn('else mapPublishedTurns()', source[end:])
        self.assertIn('timeline = visibleTimeline', before_map)

if __name__ == '__main__': unittest.main()
