from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/'

class ReasoningFlowStabilityContractTest(unittest.TestCase):
    def read(self, name):
        return (ROOT / (CHAT + name)).read_text()

    def test_contiguous_exact_owners_keep_their_group_through_terminal_states(self):
        s = self.read('ChatTurnMapper.kt')
        for requirement in ('previous.message.status == message.status',
                            'previous.message.role == message.role && previous.owner == owner',
                            'val prepared = rowKeys?.get(index)',
                            'val key = prepared?.listKey ?: owner.listKey(segment)',
                            'previous.lastKey !in boundariesAfter && key !in boundariesAfter',
                            'val lastKey: String get() = join?.keys?.last() ?: key',
                            'if (joins) checkNotNull(previous).append(message, segment, key)',
                            'target.segments.add(segment)', 'target.keys.add(key)',
                            'val offset = target.blocks.size',
                            '(it.blockOffset ?: 0) + offset',
                            'sourceListKeys = source.keys, sourceSegmentIndices = source.segments'):
            self.assertIn(requirement, s)
        self.assertIn('toolReceipt(original, block)', s)
        self.assertNotIn('ownerHasWorkflow', s)

    def test_compact_workflow_does_not_switch_to_bare_rows_for_a_tail(self):
        s = self.read('ChatTurnMapper.kt')
        self.assertNotIn('val orderedTail', s)
        self.assertIn('val hasWorkflow = hasTools', s)
        self.assertIn('message.blocks.none { it is MessageBlock.Image ||', s)

    def test_disclosure_follows_the_flow_phase_not_each_thought(self):
        work = self.read('WorkProcessCard.kt')
        self.assertIn('rememberSaveable(ownerKey, finishing, stopped)', work)
        self.assertIn('val finished = finishing && reasoningReady', work)
        expansion = ' '.join(work.split('val expanded = currentOverride', 1)[1].split('//', 1)[0].split())
        self.assertEqual(expansion, '?.takeUnless { requireClose && finished } ?: '
            '((replayExpandedCards && generationComplete && !requireClose && !stopped) || '
            '(!stopped && !finished && !automaticallyClosed && !closedForQueuedUser))')
        # The extra OR branch must be unreachable in a normal installation.
        replay = (Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ExpandedWorkflowPaint.kt').read_text()
        guard = replay.split('internal val replayExpandedCards: Boolean', 1)[1].strip().split('\n\n', 1)[0]
        self.assertEqual(' '.join(guard.split()), 'get() = BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && ChatGeometryTrace.replayWorkflow?.expandCards == true')
        self.assertIn('rememberSaveable(ownerKey) { mutableStateOf(finishing) }', work)
        self.assertIn('rememberSaveable(ownerKey) { mutableStateOf(stopped) }', work)
        self.assertNotIn('rememberSaveable(step.owner, step.toolCallId)', work)
        step = work.split('internal fun WorkStepRow(', 1)[1].split('private fun ToolDetailSection(', 1)[0]
        self.assertIn('WorkflowAnimatedDetail(visibility, disclosure, springMotion = true)', step)
        self.assertIn('val fullyClosed = visibility.isIdle && !visibility.currentState && !visibility.targetState', work)
        self.assertIn('val manuallyClosed = currentOverride == false && fullyClosed', work)
        card = self.read('ReportedReasoningCard.kt')
        self.assertIn('visibility.isIdle && !visibility.currentState && !visibility.targetState', card)
        self.assertNotIn('rememberSaveable(ownerKey, isThinking)', card)
        self.assertIn('key(ownerKey, summary.itemId)', card)
        self.assertNotIn('key(ownerKey, summary.itemId, disclosureExpanded)', card)

    def test_queued_handoff_retains_automatic_close_separately_from_the_answer(self):
        host = self.read('ChatMessageList.kt')
        self.assertIn('closeForQueuedUser = requireWorkflowClose,', host)
        self.assertIn('requireWorkflowClose = requireWorkflowClose || (answerPending && !bodyVisible),', host)
        work = self.read('WorkProcessCard.kt')
        self.assertIn('var closedForQueuedUser by rememberSaveable(ownerKey)', work)
        self.assertIn('SideEffect { if (finished && closeForQueuedUser) closedForQueuedUser = true }', work)
        self.assertIn('val expanded = currentOverride?.takeUnless { requireClose && finished }', work)

    def test_display_request_completion_does_not_finish_the_workflow(self):
        host = self.read('ChatMessageList.kt')
        boundary = host.split('val ordered = remember(WorkflowSnapshotKey(sourceWorkflow), requestComplete)', 1)[1].split('val bodySources', 1)[0]
        self.assertNotIn('running = false', boundary)
        self.assertIn('sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)', boundary)
        self.assertIn('running = work.running && !requestComplete', host)
        self.assertIn('(!requestComplete || workflowSettled.value)', host)
        work = self.read('WorkProcessCard.kt')
        self.assertIn('var automaticallyClosed by rememberSaveable(ownerKey, finishing, stopped)', work)
        self.assertIn('SideEffect { if (finished) automaticallyClosed = true }', work)
        runtime = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        for token in ('testRequestDisplayBoundariesAndNewStepsDoNotToggleWorkflowDisclosure',
                      'testAutomaticClosureDoesNotReopenWhenContentSettlementChanges',
                      'repeat(20) { ui.mainClock.advanceTimeByFrame(); assertDisclosure',
                      'for (expanded in listOf(true, false, true))'):
            self.assertIn(token, runtime)

    def test_reasoning_has_no_empty_loading_body_and_keeps_its_parser_owner(self):
        s = self.read('ReportedReasoningCard.kt')
        self.assertIn('val streamingProjection = remember(ownerKey, summary.itemId)', s)
        self.assertIn('display.projection?.sources?.any(::hasReportedReasoningText) == true', s)
        self.assertIn('it.projection?.sources?.any(::hasReportedReasoningText) == true', s)

    def test_resume_epoch_does_not_reset_handoff_or_close_a_blocked_prefix(self):
        chat = self.read('ChatMessageList.kt')
        handoff = chat.split('val handoff = remember(turn.listKey, visualScope) {', 1)[1].split('    }', 1)[0]
        self.assertIn('visualScope?.handoff(turn.listKey, reportedReasoning) ?: ReasoningHandoff(reportedReasoning)', handoff)
        self.assertNotIn('revealResetEpoch', handoff)
        self.assertNotIn('remember(turn.listKey, revealResetEpoch) { ReasoningHandoff', chat)
        scope = self.read('WorkflowNarration.kt')
        self.assertIn('private val handoffs = mutableMapOf<String, ReasoningHandoff>()', scope)
        self.assertIn('handoffs.getOrPut(owner)', scope)
        self.assertIn('turn.status != RunStatus.RUNNING && prefix.size == turn.content.size', self.read('MarkdownTyping.kt'))

    def test_completed_thought_has_a_check_without_tool_success_fabrication(self):
        s = self.read('ReportedReasoningCard.kt')
        self.assertIn('val complete = (generationComplete || reported.activeSinceNanos == null) && !displayThinking', s)
        self.assertIn('if (complete) Icon(DaiyuIcons.Check', s)
        self.assertNotIn('WorkStepState.OK', s)

    def test_reasoning_activity_does_not_use_sampling_permission_as_completion(self):
        s = self.read('ReportedReasoningCard.kt')
        self.assertIn('val isThinking = !stopped && !generationComplete && isReportedReasoningActive(reported)', s)
        self.assertIn('generationComplete: Boolean = !isReportedReasoningActive(reported)', s)
        self.assertIn('generationComplete: Boolean = reported.activeSinceNanos == null', s)
        self.assertIn('ReasoningElapsedTime(ownerKey, rememberReasoningTiming(reported), isThinking && allowLiveTiming', s)
        self.assertNotIn('isReportedReasoningActive(reported, allowLiveTiming)', s)
        self.assertNotIn('generationComplete: Boolean = !allowLiveTiming', s)

    def test_timeline_and_compression_async_changes_reproject_exact_aliases(self):
        main = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        for requirement in ('val remapTurns = rowsChanged || chatState.conversationKey != selected?.id?.value ||',
                            'workflowBoundaries != oldBoundaries ||',
                            'visibleTimeline !== chatState.timeline && !sameReconnectPositions(reconnects, chatState.timeline)',
                            'if (entry !is app.daiyu.android.timeline.ChatTimelineEntry.Reconnect) continue',
                            'val next = current.getOrNull(index++) ?: return false',
                            'if (entry.id != next.id || entry.anchor != next.anchor || entry.position != next.position ||',
                            '(entry.status == "failed") != (next.status == "failed")) return false',
                            'return index == current.size',
                            'boundariesAfter = workflowBoundaries',
                            'workflowBoundaries(visibleTimeline)'):
            self.assertIn(requirement, main)
        self.assertNotIn('compressionActivitiesByAnchor(visibleCompressions, visibleTimeline)', main)
        messages = self.read('ChatMessageList.kt')
        self.assertIn('rememberChatFeedTimeline(turnSnapshot, timeline, compressionActivity, compressionActivities)', messages)
        self.assertIn('val compressionAfter = content.compressionAfter', messages)
        self.assertIn('compressionNoticesForTurns(turns, allCompressions, timeline)', self.read('ChatFeed.kt'))
        models = self.read('ChatScreenModels.kt')
        self.assertIn('listKey in it.sourceListKeys', models)
        self.assertIn('segmentIndex in it.sourceSegmentIndices', models)

    def test_compression_transition_records_row_identity_separately_from_frame_capture(self):
        app = ROOT / 'app/src/main/kotlin/app/daiyu/android'
        main = (app / 'MainActivity.kt').read_text()
        runtime = (app / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        guard = main.split('val compressionChange =', 1)[1].split('chatState = chatState.copy', 1)[0]
        self.assertIn('RuntimeDiagnostics.enabled', guard)
        self.assertIn('oldReceipts != receipts || visibleCompressions != chatState.compressionActivities', guard)
        projection = main.split('compressionChange?.let', 1)[1].split('if (previousProjection != null)', 1)[0]
        self.assertIn('before[it].listKey == after[it].listKey', projection)
        self.assertIn('oldTail.actionKey == tail?.actionKey', projection)
        self.assertIn('RuntimeDiagnostics.compressionProjection(', projection)
        logger = runtime.split('internal fun compressionProjection', 1)[1].split('internal fun chatPresentation', 1)[0]
        self.assertIn('if (!enabled) return', logger)
        self.assertIn('Code.COMPRESSION_PROJECTION', logger)
        self.assertNotIn('ChatGeometryTrace', logger)

    def test_reply_actions_use_exact_tail_but_delete_and_copy_cover_the_whole_group(self):
        models = self.read('ChatScreenModels.kt')
        self.assertIn('val actionKey: String get() = sourceListKeys.lastOrNull() ?: listKey', models)
        self.assertIn('this is Assistant && key in sourceListKeys', models)
        listing = self.read('ChatMessageList.kt')
        self.assertIn('actionTurn: ChatTurnUi.Assistant = turn', listing)
        self.assertIn('MessageActionBar(actionTurn.actionKey, actions', listing)
        self.assertIn('else -> actionResponseVisible && generationComplete && revealSettled', listing)
        reconnect = self.read('ReconnectedAssistantTurn.kt')
        self.assertIn('actionRunning || actionTurn.stopRequested -> false', listing)
        self.assertIn('val actionsReady = turn.status != RunStatus.RUNNING && !turn.stopRequested', reconnect)
        self.assertIn('parts.parts.all', reconnect)
        self.assertNotIn('val actionsReady = turn.status == RunStatus.RUNNING', reconnect)
        self.assertIn('val allReady = parts.parts.all { ready[it.turn.listKey] == it }', reconnect)
        self.assertIn('val allSettled = parts.parts.all { settled[it.turn.listKey] == it }', reconnect)
        self.assertIn('allReady && allSettled)', reconnect)
        self.assertIn('showActions = index == parts.parts.lastIndex && actionsReady, actionTurn = turn', reconnect)
        main = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        self.assertIn('messageCallbacks.onDeleteTurn(firstSourceKey)', main)
        self.assertIn('ChatTurnMapper.sourceMessages(turn, shown.map { it.second })', main)
        self.assertIn('first.copy(blocks = sources.flatMap { it.blocks })', main)
        self.assertIn('firstOrNull { it.matchesKey(id) }?.messageActionText()', main)

if __name__ == '__main__':
    unittest.main()
