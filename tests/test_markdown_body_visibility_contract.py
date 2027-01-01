"""Wiring for clamped body reveal; behavior is exercised by JVM and Android tests."""
from pathlib import Path
import unittest

BASE = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class MarkdownBodyVisibilityContract(unittest.TestCase):
    def test_guard_release_shares_one_native_text_and_its_actual_layout(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun TextLayoutResult.markdownPrefixHeight()', 1)[0]
        shared = leaf.split('val nativeResult = remember { mutableStateOf<TextLayoutResult?>(null) }', 1)[1]
        self.assertEqual(1, shared.count('BasicText('))
        self.assertIn('val result by nativeResult', shared)
        self.assertIn('MarkdownTextFrame(nativeResult).apply', shared)
        self.assertIn('nativeInput = text', shared)
        self.assertIn('nativeInput = displayedText', shared)
        self.assertIn('key(style, softWrap, density.density, density.fontScale, direction, selectionEpoch) { '
                      'BasicText(nativeInput, nativeModifier.traceSelectionLeaf(nativeInput, paintOffset, '
                      'if (clearance == null) "ink" else "clearance", if (clearance == null) nativeResult else null)'
                      '.then(drawCursor?.receipt?.placement ?: Modifier), '
                      'style, softWrap = softWrap, onTextLayout = { nativeResult.value = it })',
                      ' '.join(shared.split()))

    def test_empty_ink_registry_recovery_does_not_depend_on_tracing_or_remount_the_body(self):
        trace = (BASE / 'ChatTextSelectionTrace.kt').read_text()
        recovery = (BASE / 'InkSelectionRecovery.kt').read_text()
        leaf = (BASE / 'MessageMarkdown.kt').read_text()
        self.assertIn('val selectionEpoch = LocalSelectionSignal.current?.recovery?.epoch', leaf)
        self.assertIn('if ((!tracing && signal == null)', trace)
        self.assertLess(trace.index('signal.recovery.afterHold(press)'), trace.index('if (tracing &&'))
        for guard in ('observedUp && duration >= timeout', '!multiplePointers && !moved && !consumedMoveBeforeTimeout',
                      '!downConsumed', 'signal.focused', 'signal.recovery.cancelPending()'):
            self.assertIn(guard, trace)
        for guard in ('press.hadSelection', 'press.rebound', 'press.detached', 'press.cancelled',
                      'press.upConsumed != true', 'state.getSelectableTexts().isNotEmpty()', 'getWordBoundary(',
                      'withFrameNanos', 'state.select(', '=== target'):
            self.assertIn(guard, recovery)
        self.assertNotIn('.consume()', recovery)
        self.assertNotIn('Clipboard', recovery)
        self.assertNotIn('ChatGeometryTrace.active', recovery)

    def test_native_text_recording_layer_stays_inside_unchanged_real_draw_gate(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun markdownLineSpace', 1)[0]
        boundary = '}.graphicsLayer()'
        self.assertIn(boundary, leaf)
        draw = leaf.split('}.onGloballyPositioned { coordinates ->', 1)[1].split('}.drawWithContent {', 1)[1].split(boundary, 1)[0]
        self.assertLess(draw.index('drawMarkdownInk(actual,'), draw.index('frame.drawn = actual'))
        self.assertNotIn('whollyAbove', draw)
        self.assertNotIn('drawText(', leaf)
        self.assertNotIn('CompositingStrategy.Offscreen', leaf)

    def test_admission_refresh_emits_geometry_changes_not_each_prefix_layout(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun markdownLineSpace', 1)[0]
        refresh = leaf.split('val admission = rememberUpdatedState(', 1)[1].split('SideEffect', 1)[0]
        self.assertIn('val available = clearance.availableHeight(frame.coordinates)', refresh)
        self.assertIn('MarkdownAdmissionSample(frame.layout?.let(::inkHeight), available, playback?.paused == true,', refresh)
        self.assertNotIn('MarkdownAdmissionSample(frame.layout,', refresh)
        self.assertIn('admit = { space -> frame.coordinates?.takeIf { it.isAttached }?.let { admitAt(it, space) } }', refresh)
        self.assertIn('report = { publication?.setPending(owner, !it) }', refresh)
        self.assertNotIn('snapshotFlow', leaf)
        observer = ui.split('private class MarkdownAdmissionNode(', 1)[1].split('private fun TextLayoutResult?.measureInputChange', 1)[0]
        self.assertIn('override fun onObservedReadsChanged() = schedule()', observer)
        self.assertIn('if (!queued) {', observer)
        self.assertIn('observation.view.postOnAnimation(onFrame)', observer)
        self.assertIn('if (isAttached) ReplayFrameProbe.timed(ReplayFrameProbe.Area.ADMISSION) { refresh() }', observer)
        self.assertIn('override fun onDetach() = reset()', observer)
        self.assertIn('observation.view.removeCallbacks(onFrame)', observer)
        self.assertIn('observeReads {', observer)
        self.assertIn('previous?.inkHeight != sample.inkHeight || previous?.available != sample.available ||', observer)
        self.assertIn('previous?.paused != sample.paused) inputs.admit(sample.available)', observer)
        self.assertIn('previous?.published != sample.published) inputs.report(sample.published)', observer)
        self.assertIn('}.graphicsLayer().then(MarkdownAdmissionObserver(LocalView.current, admission))', leaf)
        self.assertIn('frame.coordinates?.let(::placed)', leaf)
        callback = leaf.split('}.onPlaced { coordinates ->', 1)[1].split('}.onGloballyPositioned { coordinates ->', 1)[0]
        self.assertIn('Snapshot.withoutReadObservation { placed(coordinates) }', callback)
        global_callback = leaf.split('}.onGloballyPositioned { coordinates ->', 1)[1].split('}.drawWithContent {', 1)[0]
        self.assertIn('Snapshot.withoutReadObservation { placed(coordinates) }', global_callback)
        self.assertNotIn('frame.drawn =', global_callback)

    def test_only_observer_admission_reuses_its_own_publication_sample(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        refresh = ui.split('private fun refresh() {', 1)[1].split('private val plainWrapStyle', 1)[0]
        self.assertEqual(1, refresh.count('inputs.read()'))
        self.assertEqual(1, refresh.count('inputs.report('))
        self.assertIn('inputs.admit(sample.available) else null', refresh)
        self.assertIn('if (admitted != null || previous?.published != sample.published) inputs.report(sample.published)', refresh)
        leaf = ui.split('fun admitAt(', 1)[1].split('fun placed(', 1)[0]
        self.assertIn('if (sampled == null) publication?.setPending(owner, !published(available))', leaf)
        row = ui.split('private class SpentRow(', 1)[1].split('override fun bind(column:', 1)[0]
        admit = row.split('admit = { space ->', 1)[1].split('report =', 1)[0]
        self.assertIn('!parked && coordinates?.isAttached == true', admit)
        self.assertIn('placedSpace = space', admit)
        self.assertNotIn('published(', admit)
        self.assertNotIn('setPending(', admit)
        self.assertIn('publication?.setPending(this, !published(space))', row)
        self.assertIn('if (!parked) publication?.setPending(this, !it)', row)
        self.assertIn('publication?.setPending(this@SpentRow, !published(drawingSpace))', row)
        prefix = ui.split('internal fun TextLayoutResult.canPaintPrefixOf(', 1)[1].split('@Composable', 1)[0]
        self.assertLess(prefix.index('return previous.text == current.text'), prefix.index('current.text.text.startsWith('))

    def test_draw_observes_render_inputs_but_not_post_draw_feedback(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun markdownLineSpace', 1)[0]
        draw = leaf.split('}.onGloballyPositioned { coordinates ->', 1)[1].split('}.drawWithContent {', 1)[1].split('}.graphicsLayer()', 1)[0]
        inputs, feedback = draw.split('drawMarkdownInk(actual, ink, inkOffset, inkControl?.stopped == true, drawCursor,\n                    trailingHiddenChars = if (actual.layoutInput.text == text) trailingHiddenChars else 0, origin = origin)', 1)
        # Only the read-only geometry probe may escape observation before painting.
        start = inputs.index('if (ink != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active) {')
        end = inputs.index('\n            }', start)
        self.assertEqual(' '.join(inputs[start:end].split()),
                         'if (ink != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active) { '
                         'androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { '
                         'if (ink.dynamicPlayback && ink.feedbackFrontier < ink.position) { '
                         'app.daiyu.android.diagnostics.ChatGeometryTrace.sample("reply_pending_leaf", '
                         '"goal" to ink.position.toInt(), "offset" to inkOffset, '
                         '"candidate" to candidateText.length, "native" to frame.rendered?.layoutInput?.text?.length, '
                         '"selected" to selected?.layoutInput?.text?.length, "paint" to completePaint, '
                         '"available" to available.toInt(), "height" to frame.layout?.let(::inkHeight)) } }')
        self.assertNotIn('withoutReadObservation', inputs[:start] + inputs[end:])
        for token in ('minOf(frame.availableHeight, clearance.availableHeight(frame.coordinates))',
                      'val frozen = playback?.paused == true',
                      'val selected = if (frozen) frame.drawn else frame.committed',
                      'val actual = frame.rendered?.takeIf',
                      'frame.layout?.let { actual.canPaintPrefixOf(it) } == true',
                      'inkHeight(actual) <= available + .01f',
                      '!frozen || actual.layoutInput.text == frame.drawn?.layoutInput?.text'):
            self.assertIn(token, inputs)
        self.assertEqual(' '.join(feedback.split()),
                         'androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { '
                         'frame.drawn = actual prepareNextLine() frame.paintedHere = true '
                         'if (paintOffset != null) painted[paintOffset] = actual } } '
                         'androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { '
                         'publication?.setPending(owner, !published(available)) }')
        self.assertIn('report = { publication?.setPending(owner, !it) }', leaf)
        self.assertIn('SideEffect { publication?.setPending(owner, !published()) }', leaf)
        self.assertIn('publication?.setPending(owner, false)', leaf)

    def test_native_input_observes_constraints_not_candidate_and_hint_reads_do_not_subscribe_measure(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun markdownLineSpace', 1)[0]
        frame = ui.split('private class MarkdownTextFrame(nativeResult: State<TextLayoutResult?>) {', 1)[1].split('@Composable', 1)[0]
        self.assertIn('var measureConstraints by mutableStateOf<Constraints?>(null)', frame)
        native = leaf.split('val displayedText by remember(', 1)[1].split('val candidateText =', 1)[0]
        self.assertIn('frame.measureConstraints?.let { constraints ->', native)
        self.assertIn('constraints = constraints.copy(minHeight = 0)', native)
        self.assertNotIn('frame.layout', native)
        fit = (BASE / 'MarkdownVisibility.kt').read_text().split('internal class MarkdownCandidateFit', 1)[1]
        self.assertIn('derivedStateOf(structuralEqualityPolicy(), measureHeight)', fit)
        self.assertIn('attached && required.value?.let { it <= available + .01f } == true', fit)
        height, admission = native.split('derivedStateOf {', 1)
        self.assertIn('val candidate = MarkdownCandidateFit {', height)
        self.assertIn('inkHeight(prepared)', height)
        self.assertNotIn('availableHeight', height)
        self.assertNotIn('frame.coordinates', height)
        self.assertNotIn('measurer.measure', admission)
        self.assertIn('if (candidate.fits(available, coordinates != null)) latestCandidateText else fallback', admission)
        fallback = native.index('val fallback = frame.committed?.layoutInput?.text')
        early = native.index('if (fallback == null || fallback === latestCandidateText) return@derivedStateOf latestCandidateText')
        self.assertLess(fallback, early)
        self.assertLess(early, native.index('clearance.availableHeight(coordinates)'))
        self.assertLess(native.index('candidate.fits(available, coordinates != null)'), native.index('else fallback'))
        self.assertIn('frame.drawn?.layoutInput?.text ?: AnnotatedString("")', native)
        measure = leaf.split('nativeInput = displayedText\n        nativeModifier = modifier.layout { measurable, constraints ->', 1)[1].split('}.onPlaced { coordinates ->', 1)[0]
        self.assertIn(
            'val previous = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { frame.layout } '
            'if (previous == null || previous.multiParagraph !== candidate.multiParagraph || '
            'previous.layoutInput != candidate.layoutInput || previous.size != candidate.size) '
            'frame.layout = candidate frame.measureConstraints = textConstraints',
            ' '.join(measure.split()))
        self.assertIn('val drawn = Snapshot.withoutReadObservation { frame.drawn }', measure)
        draw = leaf.split('}.onGloballyPositioned { coordinates ->', 1)[1].split('}.drawWithContent {', 1)[1]
        self.assertIn('drawMarkdownInk(actual, ink, inkOffset, inkControl?.stopped == true, drawCursor,\n                    trailingHiddenChars = if (actual.layoutInput.text == text) trailingHiddenChars else 0, origin = origin)\n                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {\n                    frame.drawn = actual\n                    prepareNextLine()', draw)
        self.assertIn('inkHeight(actual) <= available + .01f', draw)
        self.assertIn('publication?.setPending(owner, !published(available))', draw)

    def test_body_and_thought_both_defer_frame_reads_to_markdown_leaves(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        reasoning = (BASE / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('displayed == text.text, deferBlockReveal = true,', chat)
        self.assertIn('deferBlockReveal = true', reasoning)
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        self.assertIn('visibility = reveal.visibility(partId)', ui)
        self.assertIn(
            'else ProjectedMessageMarkdown(text, blocks, presented, reveal.limit(partId), generationComplete, sourceWindow = sourceWindow,\n'
            '            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })',
            ui,
        )

    def test_text_leaf_pairs_each_accepted_source_with_its_own_ast(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        for token in ('rememberAssistantTextBody(emptySet(), bodySources, projection, reveal, generationComplete,',
                      'rememberAssistantTextBody(plainNarration, textSources, narration.projection, narration.reveal, generationComplete, reportNarrationDraw = true, traceRow = ownerKey)',
                      'currentSources.value.indexOfFirst { it.id == text.itemId }',
                      'accepted?.sources?.getOrNull(index)?.takeIf { text.text.startsWith(it) }',
                      'RevealedMessageMarkdown(displayed, accepted?.blocksAt(index)',
                      'generationComplete = (if (streamAnswer) text.itemId != currentStreamingPart.value else currentComplete.value)'):
            self.assertIn(token, chat)

    def test_running_body_shares_the_ink_and_word_layout_path(self):
        leaf = (BASE / 'ChatMessageList.kt').read_text().split('internal fun rememberAssistantTextBody(', 1)[1].split('private fun AssistantWorkflow', 1)[0]
        self.assertNotIn('StreamingAnswer(', leaf)
        self.assertEqual(1, leaf.count('RevealedMessageMarkdown(displayed, accepted?.blocksAt(index)'))
        self.assertIn('currentReveal.value, text.itemId, drawReceipt,', leaf)
        self.assertIn('Box(Modifier.padding(horizontal = 4.dp), propagateMinConstraints = true) { body() }', leaf)
        self.assertIn('} else body()', leaf)
        self.assertIn('bodyPaintFeedback = streamAnswer', leaf)
        inline = (BASE / 'MessageMarkdown.kt').read_text()
        self.assertIn('paintOffset + body.length > ink.baselineEnd', inline)
        self.assertIn('StreamingWordWrap()', inline)

    def test_hidden_answer_and_typewriter_share_the_same_release_gate(self):
        chat = (BASE / 'ChatMessageList.kt').read_text()
        typing = (BASE / 'MarkdownTyping.kt').read_text()
        for token in ('val bodyVisible = showSettledHistory || answerReleased || canReleaseWithoutWorkflow ||',
                      'visualScope?.bodyWasReleased(turn.listKey) == true',
                      'if (bodyVisible) emptySet() else ordered.body.filterIsInstance<MessageContentUi.Text>()',
                      'blockedSources = blockedSources', 'ordered.body.isNotEmpty() && bodyVisible'):
            self.assertIn(token, chat)
        for token in ('takeWhile { it.source.id !in blockedSources }', 'target, canAdvance, advanceLimit',
                      'val canAdvance = enabled && sourcesCompatible',
                      'var shown = motion.visible(current)', 'if (end < current.total) motion.pause(current)'):
            self.assertIn(token, typing)

    def test_live_ownership_and_exact_terminal_are_independent_of_streaming_speed(self):
        typing = (BASE / 'MarkdownTyping.kt').read_text()
        motion = (BASE / 'MarkdownReveal.kt').read_text()
        self.assertIn('live: Boolean = streaming', typing)
        self.assertIn('val targetTerminal = terminal && exactProjection', typing)
        self.assertIn('receivedMotion.update(parts, baselineLength, streaming, targetTerminal, live, paceTerminal, reopenedPrefix = reopenedPrefix)', typing)
        self.assertIn('previous == null -> baselineLength.coerceAtMost(total)', motion)
        self.assertNotIn('closed && !paceTerminal', motion)

    def test_received_answer_obeys_layout_admission_without_a_synthetic_rate(self):
        motion = (BASE / 'MarkdownReveal.kt').read_text()
        self.assertIn('val end = maxOf(previous, expected.boundary(limit))', motion)
        self.assertIn('(rate * seconds / width).coerceIn(0.0, 1.0)', motion)
        self.assertIn('desiredRate = rate', motion)
        self.assertIn('lastFrame = 0L', motion)
        self.assertIn('resuming = true', motion)
        before, direct = motion.split('if (streamSnapshot) {', 1)
        body, paced = direct.split('return end', 1)
        self.assertIn('val end = maxOf(previous, expected.boundary(limit))', before)
        self.assertIn('if (lastAdvanceFrame == frameNanos) return previous', before)
        self.assertIn('position = end.toDouble()', body)
        self.assertNotIn('expected.terminal', body)
        self.assertNotIn('expected.paceTerminal', body)
        self.assertNotIn('position = end.toDouble()', paced)
        self.assertIn('lastAdvanceFrame = frameNanos', motion)
        self.assertIn('onAdvance()', motion)
        self.assertIn('val next = expected.next(previous)', motion)
        self.assertIn('val phase = position % 1.0 + step', motion)
        self.assertNotIn('val speed = 70.0', motion)
        self.assertNotIn('250_000_000.0', motion)
        device = (Path(__file__).resolve().parents[1] / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        for token in ('testPureFinalBodyFollowsReceivedOutputWhenCompletionArrives',
                      'testCompletedHistoryDoesNotReplayTypewriterOrFeedback',
                      'No answer text may overlap the closing workflow'):
            self.assertIn(token, device)

    def test_container_passes_state_without_subscribing_to_the_frame(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        blocks = ui.split('private fun MarkdownBlocks(', 1)[1].split('private fun MarkdownBlockBody(', 1)[0]
        self.assertNotIn('visibility.value', blocks)
        self.assertIn('rememberMarkdownVisibility(visibility, offset, length)', blocks)
        self.assertIn('MarkdownBlockBody(block, openLink, budget, generationComplete, paintOffset + offset, inlineWidth)', blocks)
        leaf = ui.split('private fun MarkdownBlockBody(', 1)[1].split('private fun MarkdownListItem(', 1)[0]
        self.assertIn('derivedStateOf { visibility.value > 0 }', leaf)
        self.assertIn('MarkdownBlocks(block.blocks, openLink, visibility, generationComplete, paintOffset)', leaf)
        self.assertIn('MarkdownInlineText(block.content, openLink, visibility = visibility,', leaf)
        self.assertEqual(2, leaf.count('paintOffset = paintOffset, inlineWidth = inlineWidth)'))
        self.assertIn('MarkdownBlocks(blocks, openLink, visible, generationComplete, inlineWidth = width, prepared = plan)', ui)
        self.assertIn('MarkdownBlocks(item.blocks, openLink, visibility, generationComplete, paintOffset)', ui)

    def test_browsing_history_skips_speculative_tail_measurement_not_the_visible_text(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        leaf = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun TextLayoutResult.markdownPrefixHeight()', 1)[0]
        self.assertIn('val followIntent = LocalChatBottomFollowIntent.current', leaf)
        self.assertEqual(1, leaf.count('followIntent.value'))
        measure = leaf.split('nativeInput = displayedText\n        nativeModifier = modifier.layout', 1)[1].split('}.onPlaced { coordinates ->', 1)[0]
        self.assertLess(measure.index('frame.layout = candidate'), measure.index('followIntent.value'))
        self.assertLess(measure.index('followIntent.value'), measure.index('lineMeasurer.measureMarkdownNextLine'))
        self.assertIn('nextLineText?.takeIf { followIntent.value && playback?.paused != true }?.let', measure)
        self.assertIn('} ?: 0', measure.split('frame.nextAdvance = future?.let', 1)[1])
        self.assertIn('frame.nextAdvance == 0', measure)
        self.assertIn('if (frame.nextAdvance == 0) owner.update(0)', measure)
        self.assertLess(measure.index('if (frame.nextAdvance == 0) owner.update(0)'),
                        measure.index('it.canPaintPrefixOf(candidate)'))

    def test_next_received_line_is_only_a_space_hint_not_native_or_paint_input(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        clearance = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun TextLayoutResult.canPaintPrefixOf', 1)[0]
        for token in ('val candidateText = if (playback?.paused == true) displayedText else text',
                      'nativeInput = displayedText',
                      'frame.layout = candidate', 'ScrollTextTiming.timed(Part.NEXT_LINE) { lineMeasurer.measureMarkdownNextLine(candidate, it) }',
                      '(inkHeight(it) - inkHeight(candidate)).coerceAtLeast(0)',
                      'if (playback?.paused != true) {', 'owner.update(0)',
                      'nativeInput = displayedText\n        nativeModifier = modifier.layout',
                      'inkHeight(actual) <= available + .01f',
                      'actual.layoutInput.text == latestCandidateText'):
            self.assertIn(token, clearance)
        publication = clearance.split('fun published(available: Float? = null): Boolean =', 1)[1].split('fun admitAt(', 1)[0]
        self.assertIn('latestCandidateText.isEmpty()', publication)
        self.assertNotIn('text.isEmpty()', publication)
        self.assertNotIn('== text', publication)
        self.assertNotIn('frame.layout = future', clearance)
        self.assertNotIn('BasicText(nextLineText', clearance)
        self.assertNotIn('getLineBottom(', clearance.split('internal fun TextLayoutResult.markdownPrefixHeight', 1)[0])
        self.assertIn('hasMoreText -> layout.markdownPrefixHeight()', clearance)
        future = clearance.split('val future = nextLineText?', 1)[1].split('val drawn = Snapshot.withoutReadObservation { frame.drawn }', 1)[0]
        self.assertIn('lineMeasurer.measureMarkdownNextLine(candidate, it)', future)
        self.assertIn('(inkHeight(it) - inkHeight(candidate)).coerceAtLeast(0)', future)
        helper = ui.split('internal fun TextMeasurer.measureMarkdownNextLine(', 1)[1].split('internal fun markdownLineSpace(', 1)[0]
        for token in ('val input = candidate.layoutInput',
                      'if (!text.text.startsWith(input.text.text)) return null',
                      'constraints = input.constraints.copy(minHeight = 0)',
                      'density = input.density, layoutDirection = input.layoutDirection, fontFamilyResolver = input.fontFamilyResolver',
                      "val nextLine = if (input.text.text.endsWith('\\n')) candidate.lineCount - 1 else candidate.lineCount",
                      'val probe = measurePrefix(text, maxLines = nextLine + 1)',
                      'if (probe.lineCount <= nextLine) return null',
                      'val start = probe.getLineStart(nextLine)',
                      'var end = probe.getLineEnd(nextLine)',
                      'val prefixEnd = maxOf(input.text.length, end)',
                      'return measurePrefix(text.subSequence(0, prefixEnd)).takeIf { it.lineCount > nextLine }'):
            self.assertIn(token, helper)
        self.assertNotIn('probe.size.height', helper)
        self.assertNotIn('visibleEnd = true', helper)
        self.assertNotIn('trimEnd(', helper)
        caches = ui.split('private class ClearanceMeasurements(', 1)[1].split('private class MarkdownTextFrame', 1)[0]
        self.assertIn('fun nextLine() = future ?: TextMeasurer(resolver, density, direction, cacheSize = 2)', caches)
        self.assertIn('fun candidate() = prepared ?: TextMeasurer(resolver, density, direction, cacheSize = 1)', caches)
        self.assertIn('remember(resolver, density, direction) { ClearanceMeasurements(resolver, density, direction) }', clearance)
        self.assertEqual(2, clearance.count('measurements.candidate()'))
        self.assertEqual(1, clearance.count('measurements.nextLine()'))
        self.assertLess(future.index('followIntent.value'), future.index('val lineMeasurer = measurements.nextLine()'))
        self.assertNotIn('rememberTextMeasurer(', clearance)
        self.assertNotIn('val bottomPadding =', clearance)
        self.assertIn('val drawn = Snapshot.withoutReadObservation { frame.drawn }', clearance)
        self.assertIn('?.takeIf { it.canPaintPrefixOf(candidate) && it.layoutInput.text.isNotEmpty() }', clearance)
        self.assertIn('frame.nextAdvance = future?.let {', clearance)
        self.assertIn('if (drawn == null || inkHeight(candidate) > inkHeight(drawn)) owner.update(0)', clearance)
        self.assertIn('fun prepareNextLine()', clearance)
        prepare = clearance.split('fun prepareNextLine()', 1)[1].split('fun admitAt(', 1)[0]
        self.assertIn('if (playback?.paused == true) return', prepare)
        self.assertIn('it.canPaintPrefixOf(candidate)', prepare)
        self.assertIn('if (candidate == null || drawn == null || inkHeight(candidate) > inkHeight(drawn))', prepare)
        self.assertIn('owner.update(markdownLineSpace(frame.nextAdvance,', prepare)
        self.assertIn('clearance.bodyEndInLeaf(frame.coordinates), inkHeight(drawn).toFloat()', prepare)
        self.assertNotIn('candidate.layoutInput.text != drawn.layoutInput.text', prepare)
        display = clearance.split('val displayedText by remember(', 1)[1].split('val candidateText =', 1)[0]
        fit = (BASE / 'MarkdownVisibility.kt').read_text().split('internal class MarkdownCandidateFit', 1)[1]
        self.assertIn('available == Float.POSITIVE_INFINITY || attached && required.value?.let { it <= available + .01f } == true',
                      ' '.join(fit.split()))
        self.assertIn('val candidate = MarkdownCandidateFit { frame.measureConstraints?.let { constraints ->',
                      ' '.join(display.split()))
        self.assertLess(display.index('clearance.availableHeight(coordinates)'), display.index('candidate.fits('))
        self.assertIn('if (candidate.fits(available, coordinates != null)) latestCandidateText else fallback', display)
        measure = clearance.split('nativeInput = displayedText\n        nativeModifier = modifier.layout', 1)[1].split('frame.measureConstraints =', 1)[0]
        self.assertIn('Snapshot.withoutReadObservation { frame.layout }', measure)
        self.assertIn('previous.multiParagraph !== candidate.multiParagraph', measure)
        self.assertIn('previous.layoutInput != candidate.layoutInput || previous.size != candidate.size', measure)
        self.assertNotIn('drawn?.getLineBottom(', prepare)
        placed = clearance.split('fun admitAt(', 1)[1].split('val admission =', 1)[0]
        self.assertIn('prepareNextLine()', placed)
        draw = clearance.split('}.onGloballyPositioned { coordinates ->', 1)[1].split('}.drawWithContent {', 1)[1]
        self.assertLess(draw.index('frame.drawn = actual'), draw.index('prepareNextLine()'))
        tail = (BASE / 'StreamingTextClearance.kt').read_text()
        body_end = tail.split('fun bodyEndInLeaf(', 1)[1].split('fun whollyAboveViewport', 1)[0]
        self.assertIn('val current = viewportGeometry ?: return null', body_end)
        self.assertIn('- current.offset + current.height -', body_end)
        self.assertNotIn('contentHeight', body_end)
        line_space = ui.split('internal fun markdownLineSpace(', 1)[1].split('internal fun TextLayoutResult.canPaintPrefixOf', 1)[0]
        self.assertIn('if (bodyEnd == null || drawnBottom == null) 0', line_space)
        self.assertIn('if (bodyEnd == null || drawnBottom == null) 0 else nextAdvance', line_space)
        self.assertNotIn('bodyEnd - drawnBottom', line_space)


    def test_spent_table_row_keeps_independent_native_receipts_and_one_guard(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        gate = ui.split('val spentRows = if (', 1)[1].split('else null', 1)[0]
        for token in ('windowed && guard != null', 'spentPrefix || beforeBaseline',
                      'LocalReplayThought.current == null', 'pastTable(paintOffset, end)'):
            self.assertIn(token, gate)
        row = ui.split('private class SpentRow(', 1)[1].split('private fun headingSize', 1)[0]
        self.assertEqual(1, row.count('MarkdownAdmissionObserver('))
        self.assertIn('drawn[i] !== layout || height > space + .01f', row)
        self.assertIn('actual.size.height > drawingSpace + .01f', row)
        self.assertIn('actual.completePaintBottom(drawingSpace, limit)', row)
        self.assertIn('BasicText(input, leaf.traceSelectionLeaf(', row)
        dispose = row.split('DisposableEffect(this) {', 1)[1].split('onDispose {', 1)[1].split('}', 1)[0]
        self.assertLess(dispose.index('publication?.setPending(this@SpentRow, false)'),
                        dispose.index('seat?.unbind(this@SpentRow)'))
        self.assertNotIn('MarkdownInkDrawCursor(', row)
        self.assertNotIn('MarkdownTextFrame(', row)
        complete = row.split('ScrollDrawTiming.timed(ScrollDrawTiming.Kind.COMPLETE_INK)', 1)[1]
        self.assertLess(complete.index('drawContent()'), complete.index('ink.spentCellDraw('))
        self.assertLess(complete.index('ink.spentCellDraw('), complete.index('painted[offset] = actual'))
        receipt = (BASE / 'MarkdownInk.kt').read_text().split('fun spentCellDraw(', 1)[1].split('private fun recordFirstGlyph', 1)[0]
        self.assertLess(receipt.index('if (!pastSpentRange('), receipt.index('paintPosition('))
        self.assertNotIn('tickFrontier =', receipt)
        self.assertNotIn('lastDrawnProgress =', receipt)

    def test_table_cell_budget_and_visible_semantics_are_preserved(self):
        ui = (BASE / 'MessageMarkdown.kt').read_text()
        row = ui.split('private fun MarkdownTableRow(', 1)[1].split('private fun headingSize', 1)[0]
        self.assertIn('derivedStateOf { visibility.value > offsets[0] }', row)
        self.assertIn('rememberMarkdownVisibility(visibility, offsets[column], lengths[column])', row)
        self.assertIn('visibility = budget, paintOffset = paintOffset + offsets[column])', row)
        inline = ui.split('private fun MarkdownInlineText(', 1)[1].split('private fun MarkdownBlocks(', 1)[0]
        self.assertIn('ClearanceText(visible, paintOffset, modifier, style,', inline)
        self.assertIn('if (end < body.length) body else null', inline)
        self.assertNotIn('body.subSequence(0, boundaries.next(end))', inline)
        self.assertIn('nextLineText = nextLineText', inline)
        self.assertNotIn('nextLineText = body.takeIf', inline)
        self.assertIn('derivedStateOf { visibility.value > 0 }', inline)
        self.assertIn('if (!shown) { Box(modifier); return }', inline)
        width_scope, prefix = inline.split('private fun MarkdownInlinePrefix(', 1)
        self.assertNotIn('val limit = visibility?.value', width_scope)
        self.assertIn('if (ink != null && needsWordLayout) {\n        if (inlineWidth != null)', width_scope)
        self.assertIn('PlannedMarkdownInline(ink, inlineWidth, body', width_scope)
        self.assertIn('PlannedMarkdownInline(ink, constraints.maxWidth, body', width_scope)
        self.assertIn('Box(modifier, propagateMinConstraints = true) {\n            MarkdownInlinePrefix(body, visibility', width_scope)
        self.assertIn('MarkdownInlinePrefix(planned, visibility, visibleCharacters, paintOffset, Modifier, style)', width_scope)
        self.assertIn('val limit = visibility?.value ?: visibleCharacters', prefix)
        clearance = ui.split('internal fun ClearanceText(', 1)[1].split('internal fun TextLayoutResult.canPaintPrefixOf', 1)[0]
        self.assertIn("val latestCandidateText by rememberUpdatedState(text)", clearance)
        native_input = clearance.split('val displayedText by remember(', 1)[1].split('val candidateText =', 1)[0]
        for token in ('derivedStateOf {',
                      'if (playback?.paused == true) frame.drawn?.layoutInput?.text ?: AnnotatedString("")',
                      'frame.coordinates?.takeIf { it.isAttached }',
                      'measurer.measure(latestCandidateText, style, softWrap = softWrap,',
                      'frame.measureConstraints?.let { constraints ->',
                      'constraints = constraints.copy(minHeight = 0)',
                      'inkHeight(prepared)',
                      'if (candidate.fits(available, coordinates != null)) latestCandidateText else fallback',
                      'val fallback = frame.committed?.layoutInput?.text',
                      'if (fallback == null || fallback === latestCandidateText) return@derivedStateOf latestCandidateText',
                      'else fallback'):
            self.assertIn(token, native_input)
        fit = (BASE / 'MarkdownVisibility.kt').read_text().split('internal class MarkdownCandidateFit', 1)[1]
        self.assertIn('attached && required.value?.let { it <= available + .01f } == true', fit)
        for forbidden in ('frame.committed =', 'frame.drawn =', 'frame.rendered =',
                          'publication?.setPending', 'painted[paintOffset] ='):
            self.assertNotIn(forbidden, native_input)
        self.assertIn('BasicText(nativeInput', clearance)
        placed = clearance.split('fun admitAt(coordinates: LayoutCoordinates, sampled: Float?)', 1)[1].split('val admission =', 1)[0]
        self.assertIn('val available = sampled ?: clearance.availableHeight(coordinates)', placed)
        self.assertIn('if (frame.availableHeight != available) frame.availableHeight = available', placed)
        self.assertIn('fun placed(coordinates: LayoutCoordinates) = admitAt(coordinates, null)', placed)
        self.assertIn('val available = minOf(frame.availableHeight, clearance.availableHeight(frame.coordinates))', clearance)
        self.assertIn('inkHeight(candidate) <= available + .01f -> candidate', placed)
        self.assertIn('inkHeight(actual) <= (available ?: clearance.availableHeight(frame.coordinates)) + .01f', clearance)
        self.assertIn('publication?.setPending(owner, false)', clearance)
        self.assertNotIn('drawText(', clearance)
        self.assertIn('TracedMarkdownSelection(blocks) {', ui)
        self.assertIn('SelectionContainer(state = state, modifier = Modifier.traceChatTextSelection(',
                      (BASE / 'ChatTextSelectionTrace.kt').read_text())
        helper = (BASE / 'MarkdownVisibility.kt').read_text()
        self.assertIn('derivedStateOf(structuralEqualityPolicy()) { (parent.value - start).coerceIn(0, length) }', helper)

    def test_selection_trace_is_passive_and_reads_registry_only_after_a_long_press(self):
        trace = (BASE / 'ChatTextSelectionTrace.kt').read_text()
        leaf = (BASE / 'MessageMarkdown.kt').read_text().split('internal fun ClearanceText(', 1)[1].split(
            'internal fun TextLayoutResult.markdownPrefixHeight()', 1)[0]
        self.assertEqual(3, leaf.count('.traceSelectionLeaf('))
        for token in ('if (offset == null) this', 'pass == PointerEventPass.Initial',
                      'pass == PointerEventPass.Main', '"after_table"', '"selected_after"', '"equal_inputs"',
                      'observedUp && duration >= timeout', '!multiplePointers && !movedBeforeTimeout',
                      'if (!inspectRegistry) return result', 'signal.state.getSelectableTexts()'):
            self.assertIn(token, trace)
        for forbidden in ('.consume()', '.selectAll()', '.select(', '.clear()', 'target.text', 'input.text'):
            self.assertNotIn(forbidden, trace)

    def test_scroll_regressions_exercise_both_paths_with_live_reveal_and_real_pointer_input(self):
        cases = Path(__file__).resolve().parents[1] / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/StreamingScrollTest.kt'
        source = cases.read_text()
        for token in ('verifyScroll(false)', 'verifyScroll(true)', 'ChatMessageList(',
                      'down(Offset(', 'moveTo(Offset(', 'performTouchInput { up() }',
                      'advances.get() > beforeAdvances', 'beforeWalks, walks.get()',
                      'beforeParses, parses.get()', 'readingAnchorY() > beforeScroll + 1f', 'readingAnchorY() >= afterDrag - 1f'):
            self.assertIn(token, source)

    def test_scroll_fixture_does_not_collapse_the_clickable_thought_body_before_dragging(self):
        cases = Path(__file__).resolve().parents[1] / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/StreamingScrollTest.kt'
        source = cases.read_text()
        self.assertNotIn('click(center)', source)
        self.assertEqual(2, source.count('down(Offset('))
        self.assertLess(source.index('down(Offset('), source.index('text = appended'))
