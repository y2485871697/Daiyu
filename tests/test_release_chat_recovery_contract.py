"""Release regression wiring; Android behavior remains an explicit cloud gate."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation'
class ReleaseChatRecoveryContract(unittest.TestCase):
    def test_sustained_answer_wait_is_sampled_without_restarting_on_text_chunks(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        probe = source.split('// The ordered workflow can hold live prose', 1)[1].split('val hasDisplayBody', 1)[0]
        for stage in ('pending_reasoning', 'pending_request_boundary', 'pending_disclosure'):
            self.assertIn(f'"{stage}"', probe)
        self.assertIn('LaunchedEffect(turn.listKey, revealResetEpoch, blockedStage)', probe)
        self.assertIn('kotlinx.coroutines.delay(2_000)', probe)
        self.assertIn('"withheld_chars" to waitingParts.sumOf', probe)
        self.assertIn('LocalChatPresentationActive.current', probe)

    def test_completed_prefix_stays_in_its_parsed_coordinate_space(self):
        source = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('val acceptsProjection = projection?.let { isMarkdownAppend(it.sources.take(requested.size), requested) &&\n        markdownWindowsAppend(it.windows.take(requested.size), requestedWindows) } == true', source)
        self.assertIn('val prefixProjection = remember(projection, requested.size, acceptsProjection)', source)
        self.assertIn('projection?.takeIf { acceptsProjection }?.let { parsed ->', source)
        self.assertIn('if (requested.size >= parsed.sources.size) parsed', source)
        self.assertIn('else MarkdownProjection(parsed.sources.take(requested.size), parsed.blocks, parsed.parser, parsed.displayText,\n                parsed.windows.take(requested.size), parsed.windowBlocks, parsed.windowDisplayText)', source)
        self.assertNotIn('text.all { it in parsed.blocks }', source)
        self.assertIn('projection?.sources == sources.map { it.text }', source)
        test = (DEVICE / 'ChatResumeScrollTest.kt').read_text()
        self.assertIn('.assertCountEquals(18)', test)
        self.assertIn('releaseThird.count', test)
    def test_text_reparse_does_not_remove_stable_keyed_successors(self):
        source = (CHAT / 'MessageContent.kt').read_text()
        self.assertNotIn('textReady:', source)
        self.assertIn('precedingReady = reasoningReady(block.reported)', source)
        self.assertIn('key(block.workflowKey(index))', source)
        workflow = (CHAT / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('is MessageContentUi.Text -> "text:$itemId"', workflow)
        self.assertIn('is MessageContentUi.Reasoning -> "reasoning:${reported.itemId}"', workflow)
        self.assertIn('is MessageContentUi.Tool -> "tool:${step.renderKey}"', workflow)
        image = source.split('private fun rememberMessageImageResult(', 1)[1].split('private fun rememberMessageVideoResult(', 1)[0]
        before_cache = image.split('val initial = loader.cached(', 1)[0].split('{', 1)[1]
        self.assertEqual(' '.join(before_cache.split()), 'val ownerMatches = image.expectedOwner == image.reference.owner '
            'if (loader == null || !ownerMatches) return missingInlineMedia(ownerMatches)')
        self.assertLess(image.index('return key(image, loader)'), image.index('produceState<MessageImageLoadResult>'))
        self.assertIn('loader.verifiedInlineImage(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)', image)
        test = (DEVICE / 'MessageMarkdownTest.kt').read_text()
        self.assertIn('"text updates must not restart the keyed image load", 1, requests.size', test)
        self.assertIn('testReorderedMixedTextKeepsEachPublishedBodyWithItsItemIdentity', test)
    def test_reasoning_sessions_rebaseline_only_at_visibility_boundaries(self):
        source = (CHAT / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('val revealGate = parentExpanded && !manuallyCollapsed && (!stopped || currentOverride == true)', source)
        self.assertIn('val settledBeforeEntry = completedOffscreen || completedAtEntry', source)
        self.assertIn('val revealEnabled = !settledBeforeEntry && arrived && revealGate && !staticExpansion && hasReportedReasoningText(text) &&\n'
                      '                (isThinking || observedLive || firstPresentation || currentOverride == true)', source)
        self.assertIn('val reveal = key(revealGate, staticExpansion)', source)
        self.assertIn('key(firstPresentation || hasDisplayText || queuedEmptyBaseline && arrived)', source)
        self.assertIn('streaming = isThinking && revealEnabled && !paused', source)
        self.assertIn('enabled = revealEnabled && !paused', source)
        self.assertIn('allowBaselinePrefix = false', source)
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('allowPrefix = matchesBaseline && allowBaselinePrefix', typing)
        self.assertIn('allowBaselinePrefix || isMarkdownAppend(baselineTexts, it.sources)', typing)
        self.assertIn('!markdownTypingAppends(baseline, sources)', typing)
        self.assertIn('testHistoricalExpandAndUpdateAreSilent', (DEVICE / 'ReportedReasoningTypingTest.kt').read_text())
        self.assertIn('testSameLiveItemReplacementIsSilentAndLaterAppendStillTypes', (DEVICE / 'ReportedReasoningTypingTest.kt').read_text())
        self.assertIn('testColdFirstSummaryAndHiddenAppendReopenUseSilentBaselines', (DEVICE / 'ReportedReasoningTypingTest.kt').read_text())
        self.assertLess(source.index('val summaryDisplays'), source.index('WorkflowAnimatedDetail(visibility, disclosure,'))
        self.assertNotIn('withFrameNanos', source)
        self.assertIn('delay(100L)', source)
        test = (DEVICE / 'ReportedReasoningTypingTest.kt').read_text()
        self.assertIn('testMixedInnerCollapseAndReopenDoNotReplayButLaterAppendStillTypes', test)
        self.assertIn('assertEquals(paused, advances)', test)
        self.assertIn('await { visibleText().contains(next) }', test)
    def test_dialog_regressions_use_real_entry_and_joint_native_frames(self):
        device = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
        geometry = (device / 'WorkspaceNameDialogsActivityTest.kt').read_text()
        self.assertIn('awaitDialogEnter(node("prompt-input"))', geometry)
        self.assertIn('val (cancel, confirm) = awaitStableWindowFrame(view)', geometry)
        self.assertIn('else cancelNode.boundsInRoot to confirmNode.boundsInRoot', geometry)
        self.assertIn('assertEquals(cancel.top, confirm.top, 1f)', geometry)
        self.assertIn('assertTrue(cancel.right < confirm.left)', geometry)
        shortcut = (device / 'ComposerShortcutActivityTest.kt').read_text().split('fun testPastedReferenceAndShortcutUseVisibleCoordinates()', 1)[1].split('fun testCancel', 1)[0]
        self.assertIn('awaitDialogTouchReady(entry)', shortcut)
        self.assertEqual(1, shortcut.count('entry.performClick()'))
        self.assertIn('ComposerReferences(raw).text.isEmpty()', shortcut)
        self.assertIn('assertEquals("", projection.text)', shortcut)
        self.assertIn('assertEquals(0, fixture.opens.get())', shortcut)
    def test_answer_waits_for_outer_closure_and_stays_released(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('val sourceWorkflow = workflowContent ?: rememberAssistantWorkflowContent(turn)', source)
        self.assertIn('val reportedReasoning = remember(ordered.steps) {\n        ordered.steps.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported }', source)
        self.assertIn('val reasoningReady = turn.workflowPrefixSealed || turn.reasoningStopped || handoff.ready(reportedReasoning)', source)
        self.assertIn('var answerReleased by rememberSaveable(turn.listKey, ordered.work != null)', source)
        self.assertIn('mutableStateOf(ordered.work == null && reasoningReady && ordered.body.isNotEmpty())', source)
        self.assertIn('val answerPending = ordered.body.isNotEmpty()', source)
        self.assertNotIn('workReasoning.isEmpty()', source)
        handoff = source.split('onDisclosureHandoffReady = { ready ->', 1)[1].split('onExpandedChange', 1)[0]
        self.assertIn('if (ready)', handoff)
        self.assertLess(handoff.index('skipLane(it, ReplyLaneSkip.WORKFLOW_HANDOFF)'), handoff.index('onAnswerReleased()'))
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('reasoningReady && fullyClosed && !contentMounted', work)
        self.assertIn('onDispose { contentMounted = false }', work)
        self.assertIn('val finished = finishing && reasoningReady', work)
        self.assertNotIn('work.running || currentOverride == true || fullyClosed', work)
        self.assertIn('val canReleaseWithoutWorkflow = ordered.work == null && reasoningReady', source)
        self.assertIn('onAnswerReleased = { if (reasoningReady && answerPending) onAnswerReleased() }', source)
        self.assertIn('if (ordered.body.isNotEmpty() && bodyVisible)', source)
        self.assertIn('MessageContent(ordered.body, imageLoader, markdown = true,', source)
        self.assertNotIn('answerReleased = false', source)
        ordered = (CHAT / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('if (finalText.isBlank()) emptyList() else listOf(MessageContentUi.Text("final", finalText))', ordered)
        self.assertIn('if (work?.running == true) AssistantWorkflowContent(work, steps, emptyList(), pending = body, leading = leadingContent)', ordered)
        self.assertIn('else AssistantWorkflowContent(work, steps, body, leading = leadingContent)', ordered)
        self.assertIn('val lastStep = indexOfLast { it.isStep() }', ordered)
        self.assertIn('index > lastStep -> if (running) AssistantContentRole.PENDING else AssistantContentRole.BODY', ordered)
        self.assertIn('return orderedWorkflowContent(content, content.assistantContentRoles(running), workProcess, running, preserveTemplate = true)', ordered)
        self.assertIn('AssistantContentRole.PENDING -> pending += item', ordered)
        self.assertIn('sections += AssistantWorkflowContent(work, steps, body, pending = pending, leading = leading)', ordered)
        self.assertIn('if (!requestComplete || pending.isEmpty()) this else copy(body = body + pending, pending = emptyList(),', ordered)
        self.assertIn('sections = sections.map { it.admitAnswerTail(requestComplete) }', ordered)
        self.assertIn('sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)', source)
        android = (DEVICE / 'ReasoningWorkflowTest.kt').read_text()
        for name in ('testTerminalAutoCollapseAndManualReopenDoNotBlockTheAnswer',
                     'testAnswerWaitsForRequestBoundaryAndOuterExitButNotTurnEnd',
                     'testToolOnlyAnswerWaitsForOuterExitInBothContentPaths'):
            self.assertIn('fun ' + name, android)
        self.assertIn('testConfirmedRequestAnswerUsesReceivedPrefixBeforeTurnEndAfterWorkflowDisposal', android)
        cases = android.split('fun testAnswerWaitsForRequestBoundaryAndOuterExitButNotTurnEnd', 1)[1].split(
            'fun testStopImmediatelyRemoves', 1)[0]
        self.assertIn('ui.mainClock.autoAdvance = false', cases)
        self.assertIn('ui.mainClock.advanceTimeBy(48)', cases)
        self.assertLess(cases.index('ui.onNodeWithText("answer").assertDoesNotExist()'), cases.index('source.copy(reportedReasoning = source.reportedReasoning.map { it.frozen() })'))
        self.assertIn('assertEquals(RunStatus.RUNNING, source.status)', cases)
        self.assertIn('for (mixed in listOf(false, true))', cases)
        self.assertIn('androidx.compose.runtime.key(id)', cases)
        self.assertGreaterEqual(cases.count('ui.onNodeWithText("answer").assertDoesNotExist()'), 6)
        self.assertIn('hasTestTag("tool-step:$id") or hasText("answer")', cases)
        self.assertIn('assertFalse("Answer cannot mount before the tool exit ($id)", hasTool && hasAnswer)', cases)
if __name__ == '__main__':
    unittest.main()
