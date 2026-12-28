"""Wiring guards; actual frame/feedback behavior is exercised by composition tests."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class WorkflowNarrationContract(unittest.TestCase):
    def test_pending_never_enters_either_reveal_owner(self):
        workflow = (BASE / 'AssistantWorkflowContent.kt').read_text()
        chat = (BASE / 'ChatMessageList.kt').read_text()
        self.assertIn('item is MessageContentUi.Text -> AssistantContentRole.BODY', workflow)
        self.assertIn('index > lastStep -> if (running) AssistantContentRole.PENDING', workflow)
        self.assertIn('AssistantContentRole.PENDING -> pending += item', workflow)
        self.assertIn('pending = body, leading = leadingContent', workflow)
        self.assertIn('requireWorkflowClose = requireWorkflowClose || (answerPending && !bodyVisible)', chat)
        pages = (BASE / 'ArchiveRenderPages.kt').read_text()
        collector = pages.split('fun AssistantWorkflowContent.bodyTypingSources()', 1)[1].split('\n}', 1)[0]
        self.assertEqual(2, collector.count('if (item is MessageContentUi.Text) add(MarkdownTypingSource(item.itemId, item.text, item.markdownWindow))'))
        self.assertLess(collector.index('for (item in leading)'), collector.index('for (item in body)'))
        self.assertNotIn('pending', collector)
        self.assertNotIn('steps', collector)
        self.assertIn('val inputs = section.bodyTypingSources()', pages)
        self.assertIn('steps.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text, it.markdownWindow) }', chat)
        body_sources = chat.split('val bodySources = ', 1)[1].split('val sources =', 1)[0].strip()
        self.assertEqual('preparedBody?.inputs ?: remember(ordered.leading, ordered.body) { ordered.bodyTypingSources() }', body_sources)
        self.assertIn('if (ordered.body.isNotEmpty() && bodyVisible)', chat)
        diagnostic = chat.split('"reply_body_state"', 1)[1].split('val hasDisplayBody', 1)[0]
        self.assertIn('"pending_chars" to ordered.pending.filterIsInstance<MessageContentUi.Text>().sumOf { it.text.length }', diagnostic)
        self.assertIn('ordered.pending.isEmpty() && contentReady', chat)
        self.assertIn('live = !turn.workflowPrefixSealed && (turn.status == RunStatus.RUNNING || ordered.pending.isNotEmpty())', chat)

    def test_exit_keeps_the_same_owner_until_unmount_and_retires_only_the_closed_lane(self):
        narration = (BASE / 'WorkflowNarration.kt').read_text()
        chat = (BASE / 'ChatMessageList.kt').read_text()
        self.assertIn('val displayExpanded = expanded || exiting', narration)
        self.assertIn('val reveal = key(displayExpanded, stopped)', narration)
        self.assertIn('val displayPaused = paused || exiting || playback?.paused == true', narration)
        self.assertIn('val baselineOnly = !displayExpanded || stopped', narration)
        self.assertIn('admission = visualAdmission, exiting = !expanded', chat)
        handoff = chat.split('onDisclosureHandoffReady = { ready ->', 1)[1].split('onExpandedChange', 1)[0]
        self.assertIn('if (ready)', handoff)
        self.assertLess(handoff.index('skipLane(it, ReplyLaneSkip.WORKFLOW_HANDOFF)'), handoff.index('onAnswerReleased()'))
        tests = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNarrationCompositionTest.kt').read_text()
        for assertion in ('closingNarrationRetainsItsPrefixAndReversalResumesTheSameOwner',
                          'assertSame("Exit must not replace the reveal with a full-text baseline"',
                          'A final snapshot cannot pay the unshown suffix during exit',
                          'A completed close still reopens as a silent baseline'):
            self.assertIn(assertion, tests)

    def test_real_source_identity_and_all_trailing_text_items_are_retained(self):
        mapper = (BASE / 'ChatTurnMapper.kt').read_text()
        self.assertNotIn('WorkSegmentUi(narration = block.text', mapper)
        self.assertIn('!hasWorkflow -> 0', mapper)
        self.assertIn('interleavedProse -> firstStep', mapper)
        self.assertIn('else -> lastStep', mapper)
        self.assertIn('val finalContent = message.blocks.drop(answerStart)', mapper)
        self.assertIn('.map { displayText(message, it)', mapper)
        self.assertIn('MessageContentUi.Text(block.itemId, block.text, app.daiyu.android.model.LegacySearchDisplay.window(block), owner)', mapper)
        self.assertIn('finalContent = finalContent', mapper)
        reconnect = (BASE / 'ReconnectParts.kt').read_text()
        self.assertIn('source.content.assistantContentRoles(running)', reconnect)

    def test_confirmed_narration_uses_existing_budget_and_actual_visible_callback(self):
        narration = (BASE / 'WorkflowNarration.kt').read_text()
        chat = (BASE / 'ChatMessageList.kt').read_text()
        self.assertIn('rememberMarkdownReveal(sources, projection', narration)
        self.assertIn('enabled = expanded && !stopped && !paused', narration)
        self.assertIn('onVisibleAdvance = onVisibleAdvance', narration)
        self.assertIn('allowBaselinePrefix = false, blockedSources = blocked', narration)
        self.assertIn('terminal = !running && projection?.sources == texts', narration)
        self.assertIn('val reveal = key(displayExpanded, stopped)', narration)
        self.assertIn('!reasoningReady(item.reported)', narration)
        self.assertIn('currentReveal.value.visibility(text.itemId)', chat)
        self.assertIn('boundaries.end(visibility.value)', chat)
        self.assertIn('Text(displayed.take(end)', chat)
        self.assertNotIn('HapticEngine', narration)
        self.assertNotIn('TouchHaptics', narration)

    def test_received_entries_follow_composition_and_admission_survives_lazy_items(self):
        narration = (BASE / 'WorkflowNarration.kt').read_text()
        chat = (BASE / 'ChatMessageList.kt').read_text()
        content = (BASE / 'MessageContent.kt').read_text()
        typing = (BASE / 'MarkdownTyping.kt').read_text()
        self.assertIn('WorkflowVisualAdmissions(assistantTurns.keys, sentReplyKey)', chat)
        self.assertIn('else workflowAdmissions.scope(turn.listKey, initialPositionPending)', chat)
        self.assertIn('LocalWorkflowVisualScope provides visualScope', chat)
        self.assertIn('val scope = workflowAdmissions.scope(turn.listKey, initialPositionPending)', chat)
        self.assertIn('SideEffect { scope.retainReplyControl(playback.control) }', chat)
        self.assertIn('visualScope.replyPlayback(replyPlayback?.takeIf { it.control.matches(turn) })', chat)
        self.assertIn('admission = visualAdmission', chat)
        self.assertIn('entryVisible = narration.entryVisible', chat)
        self.assertIn('precedingReady && entryVisible(block.workflowKey(index))', content)
        self.assertIn('val playback = LocalReplyPlayback.current', narration)
        self.assertIn('val displayPaused = paused || exiting || playback?.paused == true', narration)
        self.assertIn('rememberMarkdownReveal(sources, projection, streaming = running && !displayPaused,', narration)
        self.assertIn('if (!cursorDetached && !paused && !exiting && playback?.paused != true) admission?.admit(if (waitFor < 0) keys else keys.take(waitFor + 1))', narration)
        self.assertIn('!this@WorkflowVisualAdmission.contains(item.workflowKey(index))', narration)
        self.assertNotIn('val entriesSettled = eagerAdmission?.settled(steps)', chat)
        self.assertIn('checkNotNull(visualScope).owner(ownerKey, steps, running = false)', chat)
        self.assertIn('} else eagerAdmission', chat)
        self.assertIn('(initialBaseline ?: sources).toList()', typing)
        tests = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNarrationCompositionTest.kt').read_text()
        for method in ('newPlainWorkflowAdmitsReceivedToolsAndStopsNewAdmissionWhilePaused',
                       'newMarkdownWorkflowAdmitsReceivedToolsAndStopsNewAdmissionWhilePaused',
                       'restoredAndTerminalOwnersHaveSilentBaselinesAndSurviveLazyRemount',
                       'admittedToolsReleaseFollowingTextWithoutWaitingForLaterTools'):
            self.assertIn(method, tests)

    def test_new_tools_wait_for_a_draw_receipt_not_a_fixed_delay(self):
        narration = (BASE / 'WorkflowNarration.kt').read_text()
        self.assertIn('SideEffect {', narration)
        self.assertIn('steps.mapIndexed { index, item -> item.workflowKey(index) }', narration)
        self.assertIn('if (!cursorDetached && !paused && !exiting && playback?.paused != true) admission?.admit(if (waitFor < 0) keys else keys.take(waitFor + 1))', narration)
        self.assertNotIn('withFrameNanos', narration)
        self.assertIn('!reveal.wasDrawn(it.itemId, it.text, it.markdownWindow)', narration)
        chat = (BASE / 'ChatMessageList.kt').read_text()
        self.assertIn('work?.takeIf { workflowVisible }', chat)
        self.assertIn('current.drawn(text.itemId)', chat)
        tests = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNarrationCompositionTest.kt').read_text()
        for token in ('receivedToolsWaitForActualNarrationDrawAfterProjection',
                      'A newly received tool must wait for resume',
                      'Already admitted cards remain visible while paused'):
            self.assertIn(token, tests)

    def test_automatic_close_waits_for_narration_but_manual_close_can_finish(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        card = (BASE / 'WorkProcessCard.kt').read_text()
        self.assertIn('workflowTextSettled = visualScope?.backgroundClosed(ownerKey, steps) == true || !disclosureExpanded ||', chat)
        self.assertIn('((textSources.isEmpty() || settledPhase == textPhase) && eagerAdmission?.settled(steps) != false)', chat)
        self.assertIn('if (narrationSettled) settledPhase = textPhase', chat)
        self.assertIn('finishing && reasoningReady && workflowTextSettled', card)
        self.assertIn('val expanded = currentOverride?.takeUnless { requireClose && finished }', card)
        expansion = ' '.join(card.split('val expanded = currentOverride', 1)[1].split('//', 1)[0].split())
        self.assertEqual(expansion, '?.takeUnless { requireClose && finished } ?: '
            '((replayExpandedCards && generationComplete && !requireClose && !stopped) || '
            '(!stopped && !finished && !automaticallyClosed && !closedForQueuedUser))')
        # The extra OR branch must be unreachable in a normal installation.
        replay = (Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ExpandedWorkflowPaint.kt').read_text()
        guard = replay.split('internal val replayExpandedCards: Boolean', 1)[1].strip().split('\n\n', 1)[0]
        self.assertEqual(' '.join(guard.split()), 'get() = BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && ChatGeometryTrace.replayWorkflow?.expandCards == true')
        self.assertIn('fullyClosed && !contentMounted', card)
        self.assertIn('workflowTimeline = true', chat)

    def test_node_check_reuses_the_existing_robolectric_repository(self):
        workflow = (ROOT / '.github/workflows/chat-workflow-checks.yml').read_text()
        setup = workflow.split('          robolectric_init=()', 1)[1].split('          ./gradlew', 1)[0]
        self.assertIn('if [[ "$WORKFLOW_CHECK_SCOPE" == task-scroll || "$WORKFLOW_CHECK_SCOPE" == workflow-node-motion ]]; then', setup)
        self.assertIn("systemProperty 'robolectric.dependency.repo.url', 'https://maven-central.storage-download.googleapis.com/maven2'", setup)
        self.assertIn('robolectric_init=(-I "$RUNNER_TEMP/daiyu-robolectric-mirror.init.gradle")', setup)
        self.assertIn('          fi\n          if [[ "$WORKFLOW_CHECK_SCOPE" == task-scroll ]]; then\n            domain_tasks=(:core-domain:test --tests app.daiyu.android.domain.BottomFollowMotionTest)', setup)
        self.assertIn('-I scripts/cooperation/checks_only.init.gradle "${robolectric_init[@]}"', workflow)


if __name__ == '__main__':
    unittest.main()
