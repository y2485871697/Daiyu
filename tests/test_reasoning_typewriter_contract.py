"""Source wiring guards; actual frame behavior also has Android regression coverage."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'

class ReasoningTypewriterContract(unittest.TestCase):
    def test_reasoning_uses_same_reveal_and_formatted_leaf(self):
        source = (CHAT / 'ReportedReasoningCard.kt').read_text()
        for token in ['val reveal = key(revealGate, staticExpansion)', 'rememberMarkdownReveal(', 'MarkdownTypingSource(summary.itemId, text, sourceWindow)',
                      'RevealedMessageMarkdown(', 'display.reveal, summary.itemId',
                      'awaitPaintAdmission = true', 'streamSnapshot = true',
                      'resetEpoch = revealResetEpoch', 'onVisibleAdvance = onVisibleAdvance']:
            self.assertIn(token, source)
        self.assertIn('val staticExpansion = !isThinking && currentOverride == true', source)
        static = source.split('if (drawnDetail.staticExpansion) {', 1)[1].split('else RevealedMessageMarkdown(', 1)[0]
        self.assertIn('ProjectedMessageMarkdown(', static)
        self.assertIn('LocalStreamingTextClearance provides null', static)
        timer = source.split('internal fun rememberReasoningElapsed(', 1)[1].split('internal fun hasReportedReasoningText', 1)[0]
        self.assertIn('delay(100L)', timer)
        self.assertNotIn('withFrameNanos', timer)
        for forbidden in ['TouchHaptics', 'Vibrator', 'HapticsRuntime']:
            self.assertNotIn(forbidden, source)

    def test_unified_and_fallback_hosts_forward_feedback_and_resume(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()

        def section(text, start, end):
            self.assertIn(start, text)
            tail = text.partition(start)[2]
            self.assertIn(end, tail)
            return tail.partition(end)[0]

        outer = section(source, 'WorkProcessCard(work, ownerKey,', 'content = { expanded ->')
        self.assertIn('revealResetEpoch = revealResetEpoch', outer)
        self.assertIn('onVisibleAdvance = onVisibleAdvance', outer)
        reasoning = section(source, 'reasoningBody = { reported, connector ->', '}, entryBody = ')
        self.assertIn('ReasoningStepRow(ownerKey, reported, connector,', reasoning)
        self.assertIn('revealResetEpoch = revealResetEpoch', reasoning)
        self.assertIn('onVisibleAdvance = { if (expanded) onVisibleAdvance() }', reasoning)
        self.assertIn('onHandoffReady = { if (it) handoff.complete(reported) }', reasoning)
        fallback = section((CHAT / 'WorkProcessCard.kt').read_text(),
                           'ReasoningStepRow(ownerKey, reported,', 'if (!stopped && segment.reasoning')
        self.assertIn('revealResetEpoch = revealResetEpoch', fallback)
        self.assertIn('onVisibleAdvance = { if (expanded) onVisibleAdvance() }', fallback)
        row = (CHAT / 'ReportedReasoningCard.kt').read_text().partition('internal fun ReasoningStepRow(')[2]
        self.assertTrue(row)
        self.assertIn('revealResetEpoch = revealResetEpoch', row)
        self.assertIn('parentExpanded = parentExpanded', row)
        self.assertIn('onVisibleAdvance = onVisibleAdvance', row)
        self.assertIn('onHandoffReady = onHandoffReady', row)

    def test_child_disclosure_resets_baseline_and_parent_identity_survives_exit(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('key(ownerKey, summary.itemId)', card)
        self.assertIn('streaming = isThinking', card)
        self.assertIn('key(ownerKey, "reasoning", reported.itemId)', work)
        self.assertNotIn('key(ownerKey, "reasoning", reported.itemId, expanded)', work)
        self.assertIn('onVisibleAdvance = { if (expanded) onVisibleAdvance() }', work)
        self.assertIn('revealResetEpoch = revealResetEpoch', work)
        content = (CHAT / 'MessageContent.kt').read_text()
        self.assertIn('key(block.workflowKey(index))', content)
        self.assertIn('key(block.step.renderKey)', content)
        self.assertIn('reasoningState.SaveableStateProvider("ordered-content")', work)
        self.assertIn('MessageContent(steps,', (CHAT / 'ChatMessageList.kt').read_text())

    def test_live_empty_item_observes_first_output_before_visibility(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('val summaryDisplays = reported.map', card)
        setup = card.split('val summaryDisplays = reported.map', 1)[1].split('val chevronRotation', 1)[0]
        self.assertIn('summary.text.takeIf(::hasReportedReasoningText).orEmpty()', setup)
        self.assertIn('rememberMarkdownReveal(', setup)
        self.assertIn('val expanded = hasSummary && disclosureExpanded', card)
        self.assertNotIn('key(ownerKey, summary.itemId, isThinking)', card)

    def test_terminal_state_is_independent_of_first_display_backlog(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        for token in ('val displayThinking = isThinking',
                      'reasoningDisplayLabel(displayThinking, displayPaused)', 'visualScope?.claimReasoning(replyKey, summary.itemId)',
                      'ticket.take() && revealGate && !stopped', 'paceTerminal = firstPresentation',
                      'initialBaseline = if (firstPresentation || queuedEmptyBaseline) emptyList() else null',
                      'enabled = revealEnabled && !paused', 'leadingIndicator?.invoke(displayThinking)',
                      'val complete = (generationComplete || reported.activeSinceNanos == null) && !displayThinking'):
            self.assertIn(token, card)
        self.assertNotIn('queuedForArrival', card)
        self.assertIn('val displayThinking = isThinking || (observedLive && !stopped && !paused', card)
        self.assertIn('queuedEmptyBaseline', card)
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('completion.value && publication.settled(target)', typing)
        self.assertIn('published[it.source.id] == it.source', typing)
        self.assertNotIn('clearance?.paintPending', typing)
        start = typing.index('internal class MarkdownPaintPublication(')
        gate = ' '.join(typing[start:typing.index('internal data class MarkdownTypingFrame(', start)].split())
        # A batch can have no pending paint yet still be installing the current target.
        self.assertIn('private val publicationReady = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) '
                      '{ pending.isEmpty() && installing.isEmpty() }', gate)
        self.assertIn('val ready: Boolean get() = publicationReady.value', gate)
        self.assertIn('val isReady = pending.isEmpty() && installing.isEmpty() '
                      'readyState.value = isReady if (isReady) wake()', gate)
        self.assertIn('if (ready && published[source.id] == source && drawn[source.id] != source) '
                      'drawn[source.id] = source', gate)
        self.assertIn('if (sourceReady && blocks != null) reveal.presented(partId)', (CHAT / 'MessageMarkdown.kt').read_text())
        self.assertIn('firstPresentation || hasDisplayText || queuedEmptyBaseline && arrived', card)
        scope = (CHAT / 'WorkflowNarration.kt').read_text()
        self.assertIn('reasoningClaims.add(owner to itemId) && !baseline', scope)
        self.assertIn('ReasoningHandoff(if (baseline) initial else emptyList())', scope)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        driver = (CHAT / 'ChatFollowDriver.kt').read_text()
        self.assertIn('override fun ready(tail: ChatTurnUi.Assistant) = readiness.resumePlacementReady(tail)', chat)
        resume = driver.split('val resumeReady =', 1)[1].split('Triple(canFollow()', 1)[0]
        self.assertNotIn('settled(', resume)
        self.assertIn('ready(tail)', resume)
        placement = (CHAT / 'ChatReturnReadiness.kt').read_text().split('fun resumePlacementReady(', 1)[1].split('fun ownsReceivedLayout(', 1)[0]
        self.assertNotIn('revealSettled(', placement)
        self.assertIn('val runningWorkflow = tail.status == RunStatus.RUNNING && !tail.stopRequested &&', placement)
        self.assertIn('!tail.workflowPrefixSealed && tail.listKey == workflowOwner && tail.workProcess?.running != false', placement)
        self.assertIn('if (tail.isStreaming || runningWorkflow) resumeSectionsLaidOut(tail) else projectionReady(tail)', placement)
        self.assertIn('val alignment = align(visit, tail)', driver)
        self.assertIn('readiness.align(visit, tail, ownsSidebar(), viewport.textClearance)', chat)
        policy = (CHAT / 'ChatReturnReadiness.kt').read_text()
        self.assertIn('shouldAlignFollow(sidebar, pending, paced = { pacing.pacedFollowing }', policy)
        self.assertIn('sidebar || pending && !paced() || received()', policy)

    def test_body_adapter_and_reasoning_share_one_clock(self):
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('return rememberMarkdownReveal(sources, prefixProjection, turn.isStreaming, turn.status != RunStatus.RUNNING && prefix.size == turn.content.size,', ' '.join(typing.split()))
        self.assertIn('receivedMotion.update(parts, baselineLength, streaming, targetTerminal, live, paceTerminal, reopenedPrefix = reopenedPrefix)', typing)
        self.assertEqual(1, typing.count('withFrameNanos { frameNanos ->'))
        self.assertIn('val clearance = LocalStreamingTextClearance.current\n'
                      '    val textClearance by rememberUpdatedState(clearance)', typing)
        self.assertIn('shown = when { !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> { motion.pause(current) motion.visible(current) } textClearance?.held == true -> { motion.hold(current, frameNanos) motion.visible(current) } currentAwaitPaintAdmission && !publication.ready -> motion.visible(current) else -> motion.advance(current, frameNanos, end, streamSnapshot) {', ' '.join(typing.split()))
        self.assertIn('val currentPlayback by rememberUpdatedState(playback)', typing)
        self.assertIn('canAdvance && playback?.paused != true', typing)
        self.assertEqual(1, typing.count('motion.hold(current, frameNanos)'))
        self.assertIn('rememberUpdatedState(onVisibleAdvance)', typing)

    def test_closing_retains_the_painted_body_until_the_real_exit_finishes(self):
        card = (CHAT / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('remember(ownerKey, stopped, detailItems, backgroundCompletion) { ReasoningDetailPublication() }', card)
        self.assertIn('val detailItems = reported.map { it.itemId }', card)
        self.assertIn('remember(ownerKey, stopped, detailItems, backgroundCompletion) { MutableTransitionState(expanded) }', card)
        self.assertIn('if (expanded || filled) currentDetail else detailPublication.body ?: currentDetail', card)
        self.assertIn('expanded || visibility.currentState || !visibility.isIdle', card)
        self.assertIn('drawnDetail.summaries.filter', card)
        self.assertIn('if (drawnDetail.staticExpansion)', card)
        self.assertIn('val reveal = key(revealGate, staticExpansion)', card)
        regression = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        for name in ('testLiveReasoningHeaderCollapseRetainsInk', 'testLiveReasoningBodyCollapseRetainsInk',
                     'testCompletedReasoningHeaderCollapseRetainsInk', 'testCompletedReasoningBodyCollapseRetainsInk'):
            self.assertIn('fun ' + name, regression)
        self.assertIn('captureToImage().toPixelMap()', regression)
        self.assertIn('Closing must keep already painted first-line pixels', regression)
        self.assertIn('Collapse must not send a request', regression)

if __name__ == '__main__':
    unittest.main()
