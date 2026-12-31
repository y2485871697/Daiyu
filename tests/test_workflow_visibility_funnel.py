"""Source contracts for the synthetic workflow funnel. No build, UI or replay required."""
import hashlib
import json
from pathlib import Path
import re
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src'
MAIN = SRC / 'main/kotlin/app/daiyu/android'
CHAT = MAIN / 'ui/screens/chat/conversation'
PERF = SRC / 'performanceTest/kotlin/app/daiyu/android'
PROBE = (PERF / 'WorkflowPaintProbe.kt').read_text()
CARD = (CHAT / 'WorkProcessCard.kt').read_text()


class WorkflowVisibilityFunnel(unittest.TestCase):
    def test_unfiltered_publication_is_not_reconstructed_from_survivors(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)', listing)
        self.assertIn('it.step.isVisibleInWorkflow', (CHAT / 'AssistantWorkflowContent.kt').read_text())
        self.assertIn('private var chatState by ReplayFrameProbe.tag(ReplayFrameProbe.Source.CHAT, mutableStateOf(', (MAIN / 'MainActivity.kt').read_text())
        tap = PROBE.split('private fun observePublication()', 1)[1].split('override fun preparing', 1)[0]
        for token in ('BuildConfig.APPLICATION_ID != "app.daiyu.android.synthetic"', 'Stage.RESUMED',
                      'Snapshot.withoutReadObservation', 'prep !== window', 'foreground?.invoke() != true',
                      'page.conversationKey != conversations[lane].id.value', 'state in changes',
                      'Thread.currentThread() === thread', 'val work = tail.workProcess ?: return@withoutReadObservation',
                      'val last = work.segments.lastOrNull() ?: return@withoutReadObservation', 'val steps = last.steps',
                      'targets[step.toolCallId] ?: continue', 'step.replayPreparing(this, atCard = false)'):
            self.assertIn(token, tap)
        self.assertNotIn('withResolvedTerminalCards()', tap)
        self.assertEqual(2, PROBE.count('publicationTap?.dispose(); publicationTap = null'))
        for token in ('postFrameCallback', 'Thread.sleep', 'invalidate(', 'requestLayout(', 'delay('):
            self.assertNotIn(token, tap)

    def test_actual_display_predicate_and_both_preparing_routes(self):
        self.assertIn('phase == ExecutionPhase.BOUNDARY || phase == ExecutionPhase.IDLE -> ToolActivityUi.PREPARING',
                      (CHAT / 'ToolActivityUi.kt').read_text())
        model = (CHAT / 'ChatScreenModels.kt').read_text()
        self.assertIn('awaitingExecutionTarget && activity == ToolActivityUi.RUNNING', model)
        self.assertIn('!awaitingDispatch && (category !in setOf("terminal", "background_job")', model)
        helper = CARD.split('internal fun WorkStepUi.replayPreparing', 1)[1].split('private class WorkflowSurfaceTrace', 1)[0]
        for token in ('displayActivity != ToolActivityUi.PREPARING', 'replayOwnerId(toolCallId)',
                      'isVisibleInWorkflow', 'category == "terminal" || category == "background_job"',
                      'terminal && executionTargetLabel.isNullOrBlank()', 'awaitingDispatch',
                      'activity == ToolActivityUi.PREPARING'):
            self.assertIn(token, helper)
        self.assertNotIn('.copy(', helper)
        card = CARD.split('internal fun WorkProcessCard(', 1)[1].split('val segments = displayedWork', 1)[0]
        self.assertIn('ChatGeometryTrace.replayWorkflow', card)
        self.assertIn('LocalChatPresentationActive.current', card)
        self.assertLess(card.index('remember(work)'), card.index('step.replayPreparing('))
        self.assertLess(card.index('step.replayPreparing('), card.index('work.withResolvedTerminalCards()'))
        self.assertIn('if (!step.isVisibleInWorkflow) return', CARD)

    def test_section_sampling_does_not_depend_on_force_expansion(self):
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('if (last && observedLive && replayWorkflowSampling)', listing)
        self.assertIn('if (sectionComplete && observedLive && replayWorkflowSampling)', listing)
        paint = (CHAT / 'ExpandedWorkflowPaint.kt').read_text()
        self.assertIn('BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && ChatGeometryTrace.replayWorkflow != null', paint)
        self.assertIn('ChatGeometryTrace.replayWorkflow?.expandCards == true', paint)
        self.assertNotIn('replayWorkflowSampling', CARD)

    def test_normal_thought_paint_is_observed_without_forcing_detail_or_crediting_the_first_source(self):
        paint = (CHAT / 'ExpandedWorkflowPaint.kt').read_text().split('internal fun Modifier.replayContentPaint', 1)[1]
        self.assertIn('val sampling = if (part == 0) replayWorkflowSampling else replayExpandedCards', paint)
        self.assertIn('if (!sampling || !LocalChatPresentationActive.current) return this', paint)
        self.assertLess(paint.index('drawContent()'), paint.index('replayWorkflow?.content('))
        self.assertIn('bounds.width >= size.width * .5f', paint)
        self.assertIn('bounds.height >= minOf(size.height * .9f, 48f * density)', paint)
        content = PROBE.split('override fun content(', 1)[1].split('override fun preparingHeader(', 1)[0]
        self.assertIn('(!expandCards && part != 0) || chars <= 0 || foreground?.invoke() != true', content)
        self.assertIn('if (previous > 0 && chars > previous) visibleAdvances++', content)
        self.assertIn('sourceOwner != null && sourceOwner == window.sourceOwner && length > window.lastSource', PROBE)
        self.assertEqual(1, PROBE.count('prep.thoughtDraws++'))
        for token in ('invalidate(', 'requestLayout(', 'postFrameCallback', 'prep.drawn =', 'activities ='):
            self.assertNotIn(token, paint + content)

    def test_glyph_and_label_must_co_sign_the_existing_receipts(self):
        ink = (CHAT / 'MarkdownInk.kt').read_text()
        for frontier, feedback in (
            ('end', 'ink.reportDraw(offset, end) { drawCursor.boundaries(text.text) }'),
            ('whole', 'ink.reportDraw(offset, whole, boundaries)'),
        ):
            draw = ink.split(feedback, 1)[1].lstrip()
            self.assertTrue(draw.startswith(f'drawCursor.receipt?.painted(layout, offset, {frontier}, density)'))
        paint = (CHAT / 'ExpandedWorkflowPaint.kt').read_text()
        self.assertIn('visible.contains(center)', paint)
        self.assertIn('if (part != 0) ChatGeometryTrace.replayWorkflow?.content', paint)
        self.assertIn('card.advancing.any { it in advancedInk }', PROBE)
        self.assertIn('if (previous > 0 && chars > previous) advancedInk += id', PROBE)
        self.assertIn('card.lastThought == thoughtId', PROBE)
        self.assertEqual(2, CARD.count('.then(label?.modifier ?: Modifier)'))
        draw = CARD.split('private fun Modifier.replayStepPaint(', 1)[1]
        self.assertLess(draw.index('label?.drawn = false'), draw.index('drawContent()'))
        self.assertLess(draw.index('drawContent()'), draw.index('label?.drawn == true'))
        self.assertLess(draw.index('label?.drawn == true'), draw.index('replayWorkflow?.step('))

    def test_only_existing_qualified_draw_earns_paint(self):
        draw = CARD.split('private fun Modifier.replayStepPaint(', 1)[1].split('internal fun Modifier.toolCardPaintFeedback', 1)[0]
        for token in ('drawContent()', 'bounds.height >= size.height * .9f', 'bounds.width >= size.width * .5f'):
            self.assertLess(draw.index(token), draw.index('replayWorkflow?.step('))
        self.assertIn('trace.replayOwnerId(step.toolCallId)', draw)
        self.assertIn('activity.ordinal, step.hasScreenScreenshot', draw)
        self.assertIn('val preparing = activity == ToolActivityUi.PREPARING', draw)
        self.assertIn('else -> activity.label', CARD)
        self.assertIn('val activity = rememberToolHeaderActivity(step, flowRunning, appearance, lineMotion)', CARD)
        self.assertEqual(1, PROBE.count('prep.drawn ='))
        step = PROBE.split('override fun step(', 1)[1].split('fun finish()', 1)[0]
        self.assertIn('if (activity == ToolActivityUi.PREPARING.ordinal) prep.drawn = prep.drawn or prep.bit(round, index)', step)
        gate = PROBE.split('override fun preparing(', 1)[1].split('override fun surface(', 1)[0]
        self.assertIn('if (visible) prep.allowed = prep.allowed or bit else prep.filtered = prep.filtered or bit', gate)
        for token in ('states =', 'activities =', 'prep.drawn', 'detailDraws++', 'received ='):
            self.assertNotIn(token, gate)
        for phase in (gate, step):
            for token in ('foreground?.invoke() != true', 'maxOf(0, pass - 2)..pass', 'index in 0..4',
                          'if (ChatGeometryTrace.replayOwnerId("wf-$lane-$round-$index") != id) continue'):
                self.assertIn(token, phase)

    def test_background_and_header_observation_never_score_and_totals_do_not_require_focus(self):
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        for token in ('val first = prefix.resume(rowKey, sections)', 'for (i in 0 until first)',
                      'replay.backgroundResume(first, bodies, firstResume, detachedAtAcquire)',
                      'for (index in first..sections.lastIndex)', 'previous?.resumeDetached(source)',
                      'val start = if (retained == null) baseline else kept',
                      'restored.coerceAtMost(text.length) - start'):
            self.assertIn(token, body)
        reuse = PROBE.split('override fun backgroundResume(', 1)[1].split('private var prep = Preparing', 1)[0]
        self.assertIn('if (bodies > 0)', reuse)
        self.assertNotIn('foreground', reuse)
        header = PROBE.split('override fun preparingHeader(', 1)[1].split('override fun step(', 1)[0]
        for token in ('activities =', 'states =', 'prep.drawn', 'running +=', 'changed +=', 'received ='):
            self.assertNotIn(token, header + reuse)
        step = PROBE.split('override fun step(', 1)[1].split('fun finish()', 1)[0]
        self.assertIn('prep.preparingToRunning or (prep.drawn and bit)', step)
        self.assertIn('prep.preparingToResult or (prep.preparingToRunning and bit)', step)

    def test_batch_edge_promotes_one_pending_generation_without_capturing_a_receipt(self):
        controller = (MAIN / 'ChatController.kt').read_text()
        section = controller.split('private fun enqueueChange(', 1)[1].split('/** Real accepted runner events', 1)[0]
        self.assertLess(section.index('changedStreams[stream] = ++streamVersion'), section.index('if (batchEdge'))
        self.assertIn('if (batchEdge && !batchDispatchPending)', section)
        self.assertIn('handler.post { drainChanges(ticket) }', section)
        self.assertIn('handler.postDelayed({ drainChanges(ticket) }, 16L)', section)
        self.assertLess(section.index('if (dispatchTicket !== ticket) return'), section.index('dispatchTicket = null'))
        self.assertLess(section.index('batchDispatchPending = false'), section.index('dispatchChanged(updates)'))
        self.assertEqual(1, controller.count('batchEdge = true'))
        self.assertIn('owner.owns(original.initial)) enqueueChange(owner.conversationId, batchEdge = true)', controller)

    def test_fixed_slots_do_not_alias_neighboring_rounds_or_lanes(self):
        self.assertIn('prep = Preparing(maxOf(0, roundStart - 2))', PROBE)
        self.assertIn('if (round - first in 0..5) 1 shl ((round - first) * 5 + index) else 0', PROBE)
        for start in (0, 1, 27):
            base = max(0, start - 2)
            slots = {1 << ((r - base) * 5 + i) for r in range(base, base + 6) for i in range(5)}
            self.assertEqual(30, len(slots))
            self.assertEqual((1 << 30) - 1, sum(slots))
        self.assertIn('ToolCallId("wf-$lane-$round-$index")', (PERF / 'WorkflowReplay.kt').read_text())
        self.assertIn('Thread.sleep(15_000L)', (PERF / 'ComplexMotionReplay.kt').read_text())

    def test_body_ticks_and_close_stages_cannot_grant_paint(self):
        ink = (CHAT / 'MarkdownInk.kt').read_text()
        sample = ink.split('if (bodyPaintFeedback && replayWorkflowSampling)', 1)[1].split('if (trace.active)', 1)[0]
        self.assertIn('Snapshot.withoutReadObservation', sample)
        self.assertIn('val advanced = ink.position - cursorBefore', sample)
        self.assertIn('bodyTick(reveal.diagnosticOwner, now - before, advanced, pace,', sample)
        self.assertIn('advanced == 0.0 && allowed && !ink.canStep(currentText, limit)', sample)
        self.assertIn('prep.blockedKey = priorKey.takeIf { waitingBody && !admitted }', PROBE)
        observer = PROBE.split('override fun bodyOwner(', 1)[1].split('override fun sectionFrontier(', 1)[0]
        self.assertIn('prep.owners[key] != owner || foreground?.invoke() != true', observer)
        self.assertIn('id !in cards || foreground?.invoke() != true', observer)
        for token in ('advance(', 'acknowledgeDraw', 'withFrameNanos', 'prep.drawn', 'transitions', 'activities =', 'cards.getOrPut'):
            self.assertNotIn(token, sample + observer)

    def test_only_the_same_visible_live_entrance_can_keep_its_label(self):
        header = CARD.split('private fun rememberToolHeaderActivity(', 1)[1].split('private fun Modifier.replayStepPaint(', 1)[0]
        for token in ('val current = step.displayActivity', 'appearance.settled', 'line.incoming == null',
                      '!flowRunning', '!LocalChatPresentationActive.current', '!LocalWorkflowNodeMotionEnabled.current',
                      'step.owner == null', 'step.awaitingDispatch', 'step.awaitingExecutionTarget',
                      'step.state != WorkStepState.PENDING', 'WaitSecondsTool.NAME',
                      'current != ToolActivityUi.PREPARING && current != ToolActivityUi.RUNNING',
                      'remember(appearance, step.owner, step.renderKey, step.toolCallId, step.toolName)',
                      '!appearance.arrived && current == ToolActivityUi.PREPARING'):
            self.assertIn(token, header)
        for forbidden in ('delay(', 'LaunchedEffect', 'animateTo(', 'snapTo(', '.copy(', 'replay', 'PaintStage', 'BuildConfig'):
            self.assertNotIn(forbidden, header)
        row = CARD.split('internal fun WorkStepRow(', 1)[1]
        self.assertLess(row.index('if (!step.isVisibleInWorkflow) return'), row.index('rememberToolHeaderActivity('))
        self.assertIn('Text(stateLabel,', row)
        self.assertIn('.toolCardPaintFeedback(step).replayStepPaint(step, activity, preparingMount, label)', row)

    def test_preparing_before_admission_is_keyed_and_cannot_create_a_line(self):
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertIn('rememberWorkflowLineMotions(content, timelineIndices, workflowTimeline, flowRunning)', content)
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        gate = motion.split('if (continuous && flowRunning && enabled && LocalChatPresentationActive.current)', 1)[1].split('return result', 1)[0]
        for token in ('step.state != WorkStepState.PENDING', 'step.owner == null', 'step.dedicatedKey != null',
                      'step.awaitingDispatch', 'step.awaitingExecutionTarget', '!step.isVisibleInWorkflow',
                      'WaitSecondsTool.NAME', 'step.activity != ToolActivityUi.PREPARING && step.activity != ToolActivityUi.RUNNING',
                      'val key = item.workflowKey(index)', 'owner.reachedInBackground(key)', 'runtime.key(key)',
                      'remember(owner, step.owner, step.renderKey, step.toolCallId, step.toolName)',
                      'step.activity == ToolActivityUi.PREPARING && visible.binarySearch(index) < 0',
                      'if (preparing && line?.incoming != null) result[index] = line.copy(preparingAtGate = true)'):
            self.assertIn(token, gate)
        self.assertIn('!appearance.arrived && line.preparingAtGate', CARD)
        for token in ('WorkflowLineMotion(', 'connect(', 'animateTo(', 'LaunchedEffect', 'step.copy(', 'replayWorkflow'):
            self.assertNotIn(token, gate)

    def test_preparing_parent_draw_is_only_an_observation(self):
        row = CARD.split('internal fun WorkStepRow(', 1)[1]
        parent = row.split('if (preparingMount != null)', 1)[1].split('if (showConnector)', 1)[0]
        self.assertIn('activity == ToolActivityUi.PREPARING && LocalChatPresentationActive.current', row)
        self.assertIn('Snapshot.withoutReadObservation', parent)
        self.assertIn('appearance.progress.value > 0f', parent)
        self.assertIn('.replayStepPaint(step, activity, preparingMount, label)', row)
        path = PROBE.split('override fun paintStage(', 1)[1].split('private var publicationTap', 1)[0]
        self.assertLess(path.index('if (bit == 0 || !focused()) return'), path.index('prep.entrance(bit,'))
        for stage in ('PARENT_CONNECTING', 'PARENT_ZERO_ALPHA', 'PARENT_POSITIVE_ALPHA'):
            self.assertIn(stage, parent)
            self.assertIn(stage, path)
        for forbidden in ('?.step(', 'drawContent()', 'prep.drawn', 'requestLayout(', 'animateTo(', 'snapTo('):
            self.assertNotIn(forbidden, parent + path)
        self.assertIn('"entry_phase_ms" to prep.entranceRows()', PROBE)

    def test_bounded_numeric_additions_and_unchanged_scorecard(self):
        trace = (MAIN / 'diagnostics/ChatGeometryTrace.kt').read_text()
        callback = trace.split('fun preparing(', 1)[1].split(') {}', 1)[0]
        self.assertEqual({'Long', 'Boolean'}, set(re.findall(r': (\w+)', callback)))
        # The independent pace line follows the scored row. Pin both schemas rather
        # than treating the last ten keys in the entire file as the preparing masks.
        scored, rest = PROBE.split('rows.put(row)')
        self.assertIn('val row = JSONObject().put("stage", "workflow_paint")', scored)
        self.assertIn('JSONObject().put("kind", "workflow_body_pace")', rest)
        self.assertEqual(re.findall(r'\.put\("(\w+)"', rest), [
            'kind', 'lane', 'visit', 'frames', 'gate_handoff_selected', 'max_step_chars', 'advanced_chars', 'pace'])
        keys = re.findall(r'\.put\("(\w+)"', scored)
        extra = re.findall(r'\.put\("(p_\w+)", prep\.(\w+)\)', PROBE)
        self.assertEqual(dict(extra), dict(p_pub='published', p_map='mapped', p_cut='filtered', p_ok='allowed',
            p_draw='drawn', p_card='card', p_notgt='missingTarget', p_nt='nonTerminal', p_wait='awaitingDispatch', p_raw='raw'))
        self.assertEqual(keys[-10:], [name for name, _ in extra])
        payload = json.dumps(dict.fromkeys(keys[-10:], (1 << 30) - 1), separators=(',', ':'))
        self.assertLessEqual(len(payload.encode()) - 1, 200)  # replace braces with one comma
        # Pin the ordered original keys and the entire eight-check verify block, not just its labels.
        additions = """gate_open gate_blocked prior_body_unsettled prior_text prior_reason prior_hidden prior_work
            prior_generation prior_unknown prior_ready prior_displayed prior_drawn thought_clipped terminal_clipped
            thought_draws first_ink_ms first_growth_ms last_growth_ms projection_samples projection_running
            projection_growth surface_calls surface_open surface_clipped projection_attached""".split()
        self.assertEqual(keys[-10-len(additions):-10], additions)
        self.assertEqual(hashlib.sha256('\n'.join(keys[:-10-len(additions)]).encode()).hexdigest(),
                         '4fd2be4d8b09e44bdc113ce12bb733124ba97fe8289b06ab95011bedb289b63b')
        verify = PROBE[PROBE.index('    fun verify('):]
        self.assertEqual(8, verify.count('check('))
        self.assertEqual(hashlib.sha256(verify.encode()).hexdigest(),
                         '21b282bcd5cc3c6e474b89187368e7004d4ed683360b6edb3a1180018d2a7a44')


if __name__ == '__main__':
    unittest.main()
