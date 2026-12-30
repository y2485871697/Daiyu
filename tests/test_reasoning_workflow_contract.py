from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
DOMAIN = ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain'

class ReasoningWorkflowContractTest(unittest.TestCase):
    def test_workflow_waiting_rotates_and_failure_uses_animated_red_cross(self):
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        thought = (CHAT / 'ReportedReasoningCard.kt').read_text()
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        self.assertIn('val spinning = flowRunning && !terminal', work)
        self.assertIn('expanded && !stopped && work.controlActivity != ToolActivityUi.PAUSED', work)
        self.assertIn('fresh && enabled', motion)
        self.assertIn('ToolActivityUi.WAITING', work)
        self.assertIn('if (spinning) WorkflowWaitingIndicator', work)
        self.assertIn('val spinning = displayThinking && !stopped && !displayPaused && LocalWorkflowNodeMotionEnabled.current', thought)
        self.assertIn('if (spinning) WorkflowWaitingIndicator', thought)
        self.assertIn('CircularProgressIndicator(Modifier.size(10.dp)', motion)
        self.assertIn('strokeWidth = 1.5.dp', motion)
        self.assertIn('failed = step.state == WorkStepState.FAILED', work)
        self.assertIn('Icon(DaiyuIcons.Close, "执行失败"', work)
        self.assertNotIn('Text("!"', work)
        self.assertIn('step.state == WorkStepState.FAILED -> colors.error', work)
        self.assertIn('fun fail(key: String) = failed.add(key)', motion)
        self.assertIn('if (item.step.state == WorkStepState.FAILED) failed.add(key)', motion)

    def test_terminal_glyph_waits_for_real_incoming_connector_before_its_spring(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        completion = motion[motion.index('internal fun Modifier.workflowCompletion'):motion.index('internal fun WorkflowWaitingIndicator')]
        self.assertIn('rememberUpdatedState(LocalWorkflowLineMotion.current.incoming)', completion)
        wait = 'snapshotFlow { incoming.value?.fraction() ?: 1f }.first { it >= 1f }'
        self.assertIn(wait, completion)
        self.assertLess(completion.index(wait), completion.index('progress.animateTo(1f, spring('))
        self.assertNotIn('delay(', completion)
        self.assertIn('if (animate && sharedAppearance == null) {', completion)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for name in ('testAppendedSuccessWaitsForIncomingConnector', 'testAppendedFailureWaitsForIncomingConnector',
                     'testReasoningCompletionWaitsForActualArrivalThenPopsIn'):
            self.assertIn('fun ' + name, regression)

    def test_tool_body_and_glyph_share_incoming_arrival_without_moving_the_line_or_text(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('fun appear(key: String) = appeared.add(key)', motion)
        self.assertIn('val key = item.workflowKey(index)\n            baselineNodes.add(key)\n            arrive(key)\n            appeared.add(key)', motion)
        self.assertIn('lastBaseline?.get() === items', motion)
        self.assertIn('!(edge.from in baselineNodes && edge.to in baselineNodes) && connected.add(edge)', motion)
        self.assertNotIn('workflowMotionEdges(', motion)
        appearance = motion[motion.index('internal fun rememberWorkflowToolAppearance'):motion.index('internal fun Modifier.workflowToolAppearance')]
        self.assertIn('remember(owner, key, alreadyReached)', appearance)
        self.assertIn('WorkflowToolAppearance(owner.appear(key) && enabled && !alreadyReached)', appearance)
        self.assertIn('snapshotFlow { incoming.value?.fraction() ?: 1f }.first { it >= 1f }', appearance)
        self.assertIn('appearance.progress.animateTo(1f, spring(', appearance)
        self.assertIn('else appearance.progress.snapTo(1f)', appearance)
        self.assertNotIn('delay(', appearance)
        self.assertIn('appearance?.takeUnless { it.settled }', motion)
        self.assertIn('val progress = sharedAppearance?.progress ?: remember(', motion)
        self.assertIn('val fraction = progress.value', motion)
        self.assertIn('if (!animate && sharedAppearance == null) return this', motion)
        body = motion[motion.index('internal fun Modifier.workflowToolAppearance'):motion.index('internal fun Modifier.workflowCompletion')]
        self.assertNotIn('translationY', body)
        self.assertIn('return drawWithContent {', body)
        self.assertNotIn('graphicsLayer', body)
        self.assertIn('if (fraction >= 1f) drawContent()', body)
        self.assertIn('else if (fraction > 0f)', body)
        self.assertIn('paint.alpha = fraction', body)
        self.assertIn('drawContext.canvas.withSaveLayer(Rect(Offset.Zero, size), paint) { drawContent() }', body)
        self.assertIn('if (incoming.value != null) appearance.progress.snapTo(.12f)', appearance)
        self.assertIn('val appearance = rememberWorkflowToolAppearance("tool:${step.renderKey}")', work)
        self.assertIn('failed = step.state == WorkStepState.FAILED, appearance = appearance', work)
        self.assertIn('testTag("tool-step-body:${step.toolCallId}").workflowToolAppearance(appearance)', work)
        row = work[work.index('internal fun WorkStepRow'):]
        self.assertLess(row.index('.drawBehind {'), row.index('.workflowToolAppearance(appearance)'))
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertNotIn('workflowToolAppearance', content)
        self.assertIn('val timelineIndices = visibleIndices.filter', content)
        narration = (CHAT / 'WorkflowNarration.kt').read_text()
        self.assertIn('if (!cursorDetached && !paused && !exiting && playback?.paused != true) admission?.admit(if (waitFor < 0) keys else keys.take(waitFor + 1))', narration)
        self.assertNotIn('entry.precedingText.all { currentReveal.ready(it.id, it.text, it.window) }', narration)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for name in ('testNewPendingToolAndFastCompletionShareActualArrival',
                     'testExistingToolReceiptUpdateDoesNotReplayItsBody',
                     'testNarrationWaitDoesNotDrawADanglingLineOrExposeTheNextTool'):
            self.assertIn('fun ' + name, regression)

    def test_reasoning_arrival_keeps_header_and_typewriter_behind_the_node(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        row = card[card.index('internal fun ReasoningStepRow('):]
        identity = chr(34) + 'reasoning:${reported.itemId}' + chr(34)
        self.assertIn('rememberWorkflowToolAppearance(' + identity + ')', row)
        self.assertIn('.workflowCompletion(' + identity + ', complete, appearance = appearance)', row)
        self.assertIn('onHandoffReady = onHandoffReady, appearance = appearance', row)
        header = card[card.index('Row(Modifier.fillMaxWidth().heightIn'):card.index('WorkflowAnimatedDetail(')]
        self.assertIn('.workflowToolAppearance(appearance)', header)
        self.assertIn('val arrived = appearance?.arrived != false', card)
        self.assertIn('val revealEnabled = !settledBeforeEntry && arrived && revealGate && !staticExpansion && hasReportedReasoningText(text)', card)
        self.assertIn('val reveal = key(revealGate, staticExpansion)', card)
        self.assertNotIn('key(revealEnabled)', card)
        gate = card[card.index('val revealGate ='):card.index('val revealEnabled =')]
        self.assertNotIn('hasReportedReasoningText', gate)
        for token in ('live = isThinking || firstPresentation,', 'paceTerminal = firstPresentation,',
                      'initialBaseline = if (firstPresentation || queuedEmptyBaseline) emptyList() else null,',
                      'onHandoffReady(appearanceSettled && handoffReady)'):
            self.assertIn(token, card)
        body = card[card.index('WorkflowAnimatedDetail('):card.index('internal fun rememberReasoningElapsed(')]
        self.assertIn('animateOpening = manualExpansion', body)
        self.assertIn('false isTransitioningTo true && !animateOpening -> snap()',
                      (CHAT / 'WorkflowExpandableContent.kt').read_text())
        self.assertNotIn('workflowToolAppearance', body)
        appearance = motion[motion.index('internal fun rememberWorkflowToolAppearance'):motion.index('internal fun Modifier.workflowToolAppearance')]
        wait = 'snapshotFlow { incoming.value?.fraction() ?: 1f }.first { it >= 1f }'
        self.assertIn('var arrived by mutableStateOf(!animate)', motion)
        self.assertLess(appearance.index(wait), appearance.index('appearance.arrived = true'))
        self.assertLess(appearance.index('appearance.arrived = true'), appearance.index('appearance.progress.animateTo(1f, spring('))
        self.assertLess(appearance.index('appearance.progress.animateTo(1f, spring('), appearance.index('appearance.settled = true'))
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('if (baseline.isEmpty()) 0 else markdownTypingBaselineLength(', typing)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for name in ('testNewActiveReasoningWaitsForActualArrival',
                     'testMixedLiveToolReasoningToolReasoningWaitsForEachFrontier',
                     'testLegacyLiveToolReasoningToolReasoningWaitsForEachFrontier'):
            self.assertIn('fun ' + name, regression)

    def test_successive_edges_wait_for_their_upstream_incoming(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        lines = motion[motion.index('internal fun rememberWorkflowLineMotions'):motion.index('internal fun WorkflowLineScope')]
        self.assertIn('val upstream = rememberUpdatedState(result[from]?.incoming)', lines)
        wait = 'snapshotFlow { upstream.value?.fraction() ?: 1f }.first { it >= 1f }'
        self.assertLess(lines.index(wait), lines.index('progress.animateTo(1f, tween('))
        self.assertIn('val insidePrefix = remember(owner, edge) { at <= lastReached }', lines)
        self.assertIn('val backfill = insidePrefix && !owner.arrived(edge.from)', lines)
        self.assertIn('result[from]?.copy(outgoing = outgoing, backfill = backfill)\n                    ?: WorkflowLineMotion(outgoing = outgoing, backfill = backfill)', lines)
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        self.assertIn('item?.motion?.backfill == true -> {\n                    item.consumeDisplayed(item.spacingAfter.roundToPx())\n                    child.height', layout)
        self.assertIn('val outgoing = WorkflowLinePart(clock, 0, count)', lines)
        self.assertIn('remember(owner, edge) { SettledWorkflowLine() }', lines)
        self.assertIn('result[to] = WorkflowLineMotion(incoming = WorkflowLinePart(clock, count - 1, count))', lines)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        self.assertIn('fun testNewEdgesWaitForUpstreamIncoming', regression)

    def test_motion_check_keeps_an_exact_contract_and_jvm_scope(self):
        workflow = (ROOT / '.github/workflows/chat-workflow-checks.yml').read_text()
        self.assertIn('workflow-node-motion', workflow.split('check_scope:', 1)[1].split('options: [', 1)[1].split(']', 1)[0].split(', '))
        self.assertIn("if os.environ['WORKFLOW_CHECK_SCOPE'] == 'workflow-node-motion':\n              patterns = ('test_reasoning_workflow_contract.py', 'test_work_timeline_connector_contract.py',", workflow)
        self.assertIn('if [[ "$WORKFLOW_CHECK_SCOPE" == workflow-node-motion ]]; then\n            classes=(WorkflowConnectorsTest WorkflowNarrationCompositionTest MarkdownRevealTest ReasoningHandoffTest AssistantWorkflowCompositionTest)\n            filters=()', workflow)
        self.assertIn("if os.environ['WORKFLOW_CHECK_SCOPE'] == 'workflow-node-motion':\n              expected = {'WorkflowConnectorsTest', 'WorkflowNarrationCompositionTest', 'MarkdownRevealTest', 'ReasoningHandoffTest', 'AssistantWorkflowCompositionTest'}", workflow)

    def test_captured_position_is_display_metadata_not_protocol(self):
        source = (DOMAIN / 'Conversation.kt').read_text()
        self.assertIn('val blockOffset: Int? = null', source)
        runner = (DOMAIN / 'ChatRunner.kt').read_text()
        self.assertEqual(2, runner.count('blockOffset = current.blocks.size'))
        history = (DOMAIN / 'RunnerHistorySegments.kt').read_text()
        self.assertIn('if (previous == null) blockOffset else previous.blockOffset', history)
        self.assertIn('retainedOffsets(blocks, reportedToolsOnly && reasoning.isNotEmpty(), ::keep)', history)
        self.assertIn('ranks[index + 1] = ranks[index] + if (keep(blocks[index])) 1 else 0', history)
        self.assertIn('retained?.get(it - start) ?: (it - start)', history)
        self.assertIn('assigned?.add(value.itemId) == false', history)
        self.assertNotIn('blocks.take(offset - start)', history)
        self.assertIn('it.protocolReasoning = protocolReasoning', history)

    def test_codec_preserves_legacy_shape_and_validates_new_metadata(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/ReportedReasoningCodec.kt').read_text()
        self.assertIn('value.blockOffset?.let', source)
        self.assertIn('raw is Int || raw is Long', source)
        self.assertIn('0..Int.MAX_VALUE.toLong()', source)
        self.assertIn('blockOffset = offset', source)

    def test_both_mapper_paths_share_real_boundary_positions(self):
        source = (CHAT / 'ChatTurnMapper.kt').read_text()
        self.assertIn('MessageContentUi.Reasoning(it)', source)
        self.assertIn('WorkSegmentUi(reasoning = it)', source)
        self.assertIn('.groupBy { it.blockOffset ?: 0 }', source)
        self.assertIn('val hasWorkflow = hasTools || message.reportedReasoning.any { '
                      'hasReportedReasoningText(it.text) || it.activeSinceNanos != null }', source)
        self.assertIn('workProcess = if (hasWorkflow) WorkProcessUi(segments, summary, running) else null', source)
        self.assertIn('integrateReasoning = hasWorkflow', source)
        self.assertIn('val display = mutableListOf<DisplayMessage>()', source)
        self.assertNotIn('val orderedTail', source)

    def test_integrated_card_reuses_disclosure_and_preserves_dedicated_tool_route(self):
        source = (CHAT / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('embedded: Boolean = false', source)
        self.assertIn('embedded = true', source)
        self.assertIn('rememberMarkdownProjection(listOf(text), streaming = streamingProjection, windows = listOf(sourceWindow))', source)
        self.assertIn('generationComplete && projection != null && displayed == summary.text', source)
        self.assertIn('ReasoningDisclosureDurationMillis = 220', source)
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertIn('reasoningBody(block.reported,', content)
        self.assertEqual(1, content.count('dedicatedTool(block.step)'))
        self.assertIn('key(block.step.renderKey)', content)
        self.assertIn('val dedicated = dedicatedTool(block.step)', content)
        self.assertIn('if (visible && !dedicated) SpacedMessageEntry(index, block, connector, entryBody, fillWidth, spacingAfter, lineMotions[index]) {', content)
        self.assertEqual(1, content.count('WorkStepRow('))
        self.assertLess(content.index('val dedicated = dedicatedTool(block.step)'),
                        content.index('if (visible && !dedicated) SpacedMessageEntry'))

    def test_top_card_is_not_duplicated_and_timing_has_exact_owner_gate(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertNotIn('ReportedReasoningCard(', source)
        self.assertEqual(1, source.count('WorkProcessCard('))
        self.assertIn('val sourceWorkflow = workflowContent ?: rememberAssistantWorkflowContent(turn)', source)
        self.assertIn('val ordered = remember(WorkflowSnapshotKey(sourceWorkflow), requestComplete) {', source)
        self.assertIn('sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)', source)
        projection_source = (CHAT / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('val snapshot = ReplySnapshotKey(turn)', projection_source)
        self.assertIn('val ordered = remember(snapshot, applied) { applied.project(turn) }', projection_source)
        self.assertIn('SideEffect { applied.commit(turn, ordered) }', projection_source)
        delta = (CHAT / 'WorkflowTail.kt').read_text()
        self.assertIn('return next.workflowContent()', delta)
        self.assertIn('before.sourceSegmentIndices != next.sourceSegmentIndices', delta)
        self.assertIn('MessageContent(steps,', source)
        self.assertIn('ReasoningStepRow(ownerKey, reported, connector,', source)
        self.assertIn('live = !turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING, observedLive = observedLive', source)
        self.assertNotIn('live = turn.isStreaming &&', source)
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('key(ownerKey, "reasoning", reported.itemId)', work)
        self.assertNotIn('key(ownerKey, "reasoning", reported.itemId, expanded)', work)
        self.assertIn('reasoningState.SaveableStateProvider(reported.itemId)', work)
        self.assertIn('val progressSummary = displayedWork.progressSummary', work)
        self.assertIn('reasoningState.SaveableStateProvider("ordered-content")', work)
        self.assertIn('key(block.workflowKey(index))', (CHAT / 'MessageContent.kt').read_text())

    def test_outer_workflow_uses_one_title_icon_and_completed_tool_progress(self):
        model = (CHAT / 'ChatScreenModels.kt').read_text()
        self.assertIn('val title: String get() = "工作流程"', model)
        count = model.split('val completedStepCount:', 1)[1].split('val failedStepCount:', 1)[0]
        self.assertIn('segment.steps.count { step ->', count)
        self.assertIn('when (step.state)', count)
        self.assertIn('WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED -> true', count)
        self.assertIn('WorkStepState.UNKNOWN -> step.activity == ToolActivityUi.UNKNOWN ||', count)
        self.assertIn('step.activity == ToolActivityUi.STOPPED || step.activity == ToolActivityUi.INTERRUPTED', count)
        self.assertIn('WorkStepState.PENDING, WorkStepState.AWAITING_EXIT -> false', count)
        self.assertNotIn('setOf(', count)
        self.assertNotIn('segment.reasoning', count)
        self.assertNotIn('segment.narration', count)
        self.assertNotIn('步待确认', model)
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('val title = work.title', work)
        self.assertIn('ToolOperationIcons.operation("chain")', work)
        self.assertEqual(2, work.count('Text(progressSummary'))
        self.assertNotIn('processTitleForSteps', work)
        self.assertNotIn('$stepCount 项', work)
        presentation = (CHAT / 'ToolCardPresentation.kt').read_text()
        self.assertNotIn('categoryTitles', presentation)
        self.assertNotIn('fun processTitle', presentation)
        icons = (CHAT / 'ToolOperationIcons.kt').read_text()
        self.assertNotIn('fun category(', icons)
        self.assertIn('ToolCategoryContent(step.category, it)', work)

    def test_runtime_controls_use_the_exact_owner_even_after_tools_finish(self):
        mapper = (CHAT / 'ChatTurnMapper.kt').read_text()
        self.assertIn('phase == ExecutionPhase.PAUSED -> ToolActivityUi.PAUSED', mapper)
        self.assertIn('stopRequested -> ToolActivityUi.STOPPING', mapper)
        self.assertIn('controlActivity.takeIf { index == last }', mapper)
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        self.assertIn('controlOwner, phase = state?.phase ?: ExecutionPhase.IDLE, pauseRequested = state?.pauseRequested == true', host)
        self.assertIn('stopRequested = controlOwner?.let(controller::runStopping) == true', host)

    def test_settled_counts_are_unified_without_replacing_real_outcomes_or_controls(self):
        model = (CHAT / 'ChatScreenModels.kt').read_text()
        self.assertIn('val failedStepCount: Int get()', model)
        self.assertIn('val unconfirmedStepCount: Int get()', model)
        self.assertIn('segment.steps.count { it.state == WorkStepState.FAILED }', model)
        self.assertIn('segment.steps.count { it.state == WorkStepState.UNKNOWN && !(running && it.activity.inFlight) }', model)
        self.assertNotIn('步失败', model)
        self.assertNotIn('步待确认', model)
        self.assertIn('if (status != null && (running || status != "已完成")) add(status)', model)
        self.assertIn('val status = controlActivity?.label?.takeIf { it.isNotBlank() }', model)
        mapper = (CHAT / 'ChatTurnMapper.kt').read_text()
        self.assertIn('message.status == RunStatus.FAILED -> "流程失败"', mapper)
        terminal = mapper.split('val summary = when {', 1)[1].split('return ChatTurnUi.Assistant(', 1)[0]
        terminal = terminal.split('message.status == RunStatus.FAILED', 1)[1]
        self.assertNotIn('segments.any', terminal)
        for hint in ('含未完成步骤', '含未执行步骤', '结果未确认'):
            self.assertNotIn(hint, terminal)
        self.assertIn('message.status == RunStatus.STOPPED -> "已停止"', terminal)
        self.assertIn('message.status == RunStatus.INTERRUPTED -> "已中断"', terminal)
        self.assertIn('else -> "已完成"', terminal)
        regression = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkProcessProgressTest.kt').read_text()
        for name in ('settledUnknownAndSkippedToolsCountWithoutReasoning',
                     'reasoningOnlyWorkflowAlwaysCountsZeroToolSteps',
                     'liveSequenceCountsOnlyClosedStepsAndSwitchesCurrentPhase',
                     'failedAndUnknownReceiptsRemainVisibleDuringAllControlStates',
                     'failedRunWithoutFailedToolIsNotInventedAsToolFailure',
                     'resultCountsAccumulateAcrossSegmentsRatherThanBecomingFlags',
                     'pendingReceiptAndEmptySummaryKeepAnExplicitStatus'):
            self.assertIn('fun ' + name, regression)

    def test_handoff_waits_for_reveal_and_exit_before_releasing_successors(self):
        card = ' '.join((CHAT / 'ReportedReasoningCard.kt').read_text().split())
        self.assertIn('val presenting = observedLive || summaryDisplays.any { it.firstPresentation }', card)
        self.assertIn('val waitingForReveal = summaryDisplays.any { it.waitingForReveal }', card)
        self.assertIn('val handoffReady = stopped || !presenting || !paused && !isThinking && settled && !waitingForReveal && '
                      '(manualExpansion || visibility.isIdle && !visibility.currentState && !visibility.targetState)', card)
        self.assertIn('val appearanceSettled = appearance?.settled != false', card)
        self.assertIn('SideEffect { onHandoffReady(appearanceSettled && handoffReady)', card)
        handoff = (CHAT / 'ReasoningHandoff.kt').read_text()
        self.assertIn('initial.filter { it.activeSinceNanos == null }.forEach { put(it.itemId, true) }', handoff)
        self.assertIn('fun ready(reported: ReportedReasoning): Boolean = completed[reported.itemId] == true', handoff)
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertIn('val visible = precedingReady', content)
        self.assertIn('if (visible && block is MessageContentUi.Reasoning) precedingReady = reasoningReady(block.reported)', content)
        work = ' '.join((CHAT / 'WorkProcessCard.kt').read_text().split())
        self.assertIn('val fullyClosed = visibility.isIdle && !visibility.currentState && !visibility.targetState', work)
        self.assertIn('val disclosureHandoffReady = reasoningReady && '
                      'fullyClosed', work)
        self.assertIn('val manuallyClosed = currentOverride == false && fullyClosed', work)
        host = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('reasoningReady = { stopped || handoff.ready(it) }', host)
        self.assertIn('onHandoffReady = { if (it) handoff.complete(reported) }', host)
        self.assertIn('onAnswerReleased = { if (reasoningReady && answerPending) onAnswerReleased() }', host)
        self.assertIn('ordered.body.isNotEmpty() && bodyVisible', host)

    def test_single_thought_host_and_entrances_keep_order_and_do_not_replay(self):
        ordered = (CHAT / 'AssistantWorkflowContent.kt').read_text()
        for token in ['val firstStep = indexOfFirst { it.isStep() }', 'val lastStep = indexOfLast { it.isStep() }',
                      'index < firstStep -> AssistantContentRole.LEADING',
                      'item.isStep() -> AssistantContentRole.WORKFLOW',
                      'val work = workProcess ?: reportedReasoning.filter',
                      'WorkProcessUi(reasoning.map { WorkSegmentUi(reasoning = it) }',
                      'if (item is MessageContentUi.Reasoning && !handoff.ready(item.reported)) break',
                      'is MessageContentUi.Reasoning -> "reasoning:${reported.itemId}"',
                      'is MessageContentUi.Tool -> "tool:${step.renderKey}"']:
            self.assertIn(token, ordered)
        entry = ' '.join((CHAT / 'WorkflowEntry.kt').read_text().split())
        for token in ['fun enter(key: String, animate: Boolean): Boolean = shown.add(key) && animate',
                      'fun suppress(keys: Collection<String>) { shown.addAll(keys) }',
                      'val enter = remember(key) { entrances.enter(key, animate && !stopped) }',
                      'val visibility = remember(key, stopped)', 'MutableTransitionState(!enter || stopped)',
                      'expandVertically(tween(220, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(220))',
                      'exit = ExitTransition.None']:
            self.assertIn(token, entry)
        host = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('val entrances = remember(turn.listKey) { WorkflowEntrances(visibleWorkflowKeys(ordered.steps, handoff)) }', host)
        available = host.index('work?.takeIf { workflowVisible }?.let {')
        self.assertLess(host.index('val entrances = remember(turn.listKey)'), available)
        self.assertLess(available, host.index('AssistantWorkflow(it, ordered.steps'))
        self.assertIn('entrances?.suppressSteps(steps)', host)
        self.assertIn('lastClosed?.get() === steps', entry)
        self.assertIn('steps.forEachIndexed { index, item -> shown.add(item.workflowKey(index)) }', entry)
        self.assertIn('val detailEntrances = entrances ?: remember(ownerKey) { WorkflowEntrances() }', host)
        self.assertIn('WorkflowEntry(key, detailEntrances, animate = false,', host)
        body = host.split('private fun AssistantTextContent(', 1)[1].split('internal fun UserMessageText(', 1)[0]
        self.assertIn('(item as? MessageContentUi.Text)?.workflowKey(index)', body)
        self.assertIn('WorkflowEntry(key, bodyEntrances, animate = observedLive && key !in bodyTextEntries,', body)
        self.assertIn('streamAnswer = true', body)

if __name__ == '__main__':
    unittest.main()
