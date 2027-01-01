"""Integration wiring; real stream scheduler JVM cases live in MarkdownProjectionTest."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'

class MarkdownStreamProgressContract(unittest.TestCase):
    def test_streaming_and_terminal_share_reveal_state_but_not_parser_cache_entries(self):
        base = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation"
        ui = (base / "MessageMarkdown.kt").read_text()
        typing = (base / "MarkdownTyping.kt").read_text()
        projection = (base / "MarkdownProjection.kt").read_text()
        self.assertIn("streaming && configuredParser === defaultMarkdownParser", ui)
        self.assertIn("internal val streamingMarkdownParser:", projection)
        self.assertIn("parser === streamingMarkdownParser", projection)
        self.assertIn("target.parts == parts", typing)
        self.assertIn("baselineLength != null", typing)
        self.assertIn("remember(identity, resetEpoch, retainedLane) { retainedLane?.motion ?: MarkdownTypingState(baseline) }", typing)

    def test_stream_queue_finishes_running_parse_and_conflates_pending_appends(self):
        source = (BASE / 'MarkdownProjection.kt').read_text()
        for token in ['Channel.CONFLATED', 'worker?.cancelAndJoin()',
                      'markdownWindowsAppend(it.windows, snapshot.windows)',
                      'projectMarkdown(next.sources, parser, cache, published, next.windows)', 'publish(projection)', 'published = projection']:
            self.assertIn(token, source)
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        self.assertIn('collectMarkdownRequests(snapshotFlow { requested }, parser)', ui)
        self.assertNotIn('(cached, sources, parserIdentity)', ui)

    def test_render_and_typing_use_the_completed_snapshot_but_readiness_stays_exact(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        for token in ['val contentReady = hasNoBodyText || (projection?.sources == sources',
                      '(turn.status != RunStatus.RUNNING || requestComplete) && ordered.pending.isEmpty() && contentReady',
                      'AssistantTextContent(ReplySnapshotKey(turn), NavigationInput(ordered), bodyVisible, { answerReleased = true }, bodySources, projection, reveal, generationComplete']:
            self.assertIn(token, chat)
        self.assertIn('val sourceWorkflow = workflowContent ?: rememberAssistantWorkflowContent(turn)', chat)
        assistant = chat.split('private fun AssistantTextContent(', 1)[1].split(
            '\n@Composable\ninternal fun UserMessageText', 1)[0]
        for token in [
            'val textBody = rememberAssistantTextBody(emptySet(), bodySources, projection, reveal, generationComplete,',
            'streamAnswer = true, reportNarrationDraw = leadingText.isNotEmpty(), streamingPart = streamingPart, traceRow = turn.listKey)',
            'work?.takeIf { workflowVisible }?.let {',
            'AssistantWorkflow(it, ordered.steps, turn.listKey,',
            'MessageContent(ordered.body, imageLoader, markdown = true',
        ]:
            self.assertIn(token, assistant)
        leaf = chat.split('internal fun rememberAssistantTextBody(', 1)[1].split('private fun AssistantWorkflow(', 1)[0]
        for token in ['rememberUpdatedState(projection)', 'rememberUpdatedState(reveal)',
                      'rememberUpdatedState(generationComplete)', 'accepted?.blocksAt(index)',
                      'displayed == text.text, deferBlockReveal = true,']:
            self.assertIn(token, leaf)
        workflow = chat.split('private fun AssistantWorkflow(', 1)[1]
        self.assertIn('WorkProcessCard(work, ownerKey,', workflow)
        self.assertIn('MessageContent(steps, imageLoader, markdown = true', workflow)
        self.assertIn(
            'MessageContent(ordered.leading, imageLoader, markdown = true, imageOffset = imageOffset, textBody = textBody)',
            assistant,
        )
        self.assertEqual(2, assistant.count('textBody = textBody'))
        self.assertNotIn('MessageContent(turn.content', assistant)
        self.assertNotIn('ReportedReasoningCard(', assistant)
        typing = (BASE / 'MarkdownTyping.kt').read_text()
        self.assertIn('MarkdownTypingSource(id, parsed.sources[index], parsed.windows.getOrNull(index))', typing)
        self.assertIn('partIds.take(parsed.sources.size).mapIndexed', typing)
        self.assertIn('parsed.displayTextAt(index)', typing)
        self.assertIn('projection?.sources == sources.map { it.text }', typing)
        reasoning = (BASE / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('displayed, projection?.blocksAt(0)', reasoning)
        self.assertIn('generationComplete && projection != null && displayed == summary.text', reasoning)

    def test_resume_follow_accepts_displayed_streaming_prefix_without_relaxing_exact_readiness(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        # Placement of a running prefix and correction of a measured, settled
        # tail have distinct gates. Check the call sites, not a duplicate count.
        code = ' '.join(chat.split())
        self.assertIn('val currentActivityWait by rememberUpdatedState(awaitingActivityPage)', code)
        self.assertIn('override val waiting get() = currentActivityWait?.invoke() == true', code)
        self.assertIn('override val workflowOwner get() = currentWorkflowTailOwner', code)
        self.assertIn('override fun ready(tail: ChatTurnUi.Assistant) = readiness.resumePlacementReady(tail)', code)
        readiness = ' '.join((BASE / 'ChatReturnReadiness.kt').read_text().split())
        driver = ' '.join((BASE / 'ChatFollowDriver.kt').read_text().split())
        correction = ' '.join((BASE / 'ChatFollowCorrection.kt').read_text().split())
        self.assertIn('fun resumePlacementReady(tail: ChatTurnUi.Assistant): Boolean { '
                      'if (waiting) return false '
                      'val runningWorkflow = tail.status == RunStatus.RUNNING && !tail.stopRequested && '
                      '!tail.workflowPrefixSealed && tail.listKey == workflowOwner && '
                      'tail.workProcess?.running != false return if (tail.isStreaming || runningWorkflow) '
                      'resumeSectionsLaidOut(tail) else projectionReady(tail) }', readiness)
        self.assertIn('val resumeReady = !pending || tail == null || '
                      'layout.visibleItemsInfo.none { it.key == tail.listKey } || ready(tail)', driver)
        self.assertEqual(2, driver.count('ready(tail)'))
        self.assertIn('if (pending && tail != null && layout.visibleItemsInfo.any { it.key == tail.listKey } && '
                      '!ready(tail)) { viewport.followDiagnostic = "wait-resume-format" '
                      'motion.reset() return@collect }', driver)
        self.assertIn('if (!protectMeasuredTail && pending && tail != null && !tail.isStreaming && '
                      'layout.visibleItemsInfo.any { it.key == tail.listKey } && '
                      '(!projected(tail) || !settled(tail))) return', correction)
        self.assertIn('onContentDisplayed(hasDisplayBody || contentReady)', chat)
        self.assertIn('onContentDisplayed(false)', chat)
        typing = (BASE / 'MarkdownTyping.kt').read_text()
        self.assertIn('remember(baselineProjection, baseline, matchesBaseline, allowBaselinePrefix)', typing)
        self.assertIn('markdownTypingBaselineLength(baselineProjection, baselineTexts,', typing)
        self.assertIn('allowPrefix = matchesBaseline && allowBaselinePrefix', typing)
        self.assertIn('it.sources == baseline || (allowPrefix && isMarkdownAppend(it.sources, baseline))', typing)
        self.assertIn('exactProjection && baselineLength != null && target != null &&', typing)
        self.assertIn('parsed.sources.indices.sumOf', typing)

    def test_real_regressions_cover_bounded_progress_replacement_and_ui_publication(self):
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownProjectionTest.kt').read_text()
        for token in ['streamingAppendsPublishTheRunningSnapshotAndOnlyTheLatestPendingOne',
                      'repeat(200)', 'assertEquals(2, seen.size)',
                      'replacementCancelsTheOldSnapshotWithoutPublishingItsLateCompletion']:
            self.assertIn(token, unit)
        android = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageMarkdownTest.kt').read_text()
        self.assertIn('testStreamingAppendsDisplayCompletedSnapshotsWhileNewerParsesRemainBlocked', android)
        self.assertIn('assertEquals(1L, releaseThird.count)', android)
        self.assertIn('assertFalse(ready.get()); assertFalse(settled.get())', android)
