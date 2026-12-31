"""检查 Markdown 逐字显示的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
BASE = APP / "ui/screens/chat/conversation"


class MarkdownTypingContract(unittest.TestCase):
    def test_producer_uses_immediate_main_without_replacing_its_frame_clock_or_job(self):
        producer = self.typing.split(
            'val frame = produceState(motion.frame(target), target,',
            1)[1].split('    val typingPending', 1)[0].split(') {\n', 1)[1]
        self.assertIn('import kotlinx.coroutines.Dispatchers\n', self.typing)
        self.assertIn('import kotlinx.coroutines.withContext\n', self.typing)
        self.assertTrue(producer.lstrip().startswith('withContext(Dispatchers.Main.immediate) {'))
        self.assertTrue(producer.rstrip().endswith('\n        }\n    }'))
        self.assertIn('val current = target ?: return@withContext', producer)
        self.assertIn('if (!canAdvance) { motion.pause(current); return@withContext }', producer)
        self.assertEqual(1, producer.count('withContext('))
        self.assertEqual(1, producer.count('withFrameNanos { frameNanos ->'))
        self.assertEqual(1, producer.count('motion.advance('))
        self.assertIn('val controlWakeups = launch(start = CoroutineStart.UNDISPATCHED)', producer)
        for forbidden in ('return@produceState', 'async(', 'CoroutineScope(', 'Job(',
                          'SupervisorJob(', 'minusKey(', 'newSingleThreadContext(', 'NonCancellable',
                          'MonotonicFrameClock', 'BroadcastFrameClock', 'Choreographer',
                          'Dispatchers.Unconfined', 'Dispatchers.Default', 'delay(', 'yield('):
            self.assertNotIn(forbidden, producer)

    @classmethod
    def setUpClass(cls):
        cls.parser = (APP / "MarkdownParser.kt").read_text()
        cls.projection = (BASE / "MarkdownProjection.kt").read_text()
        cls.cache = (BASE / "MarkdownProjectionCache.kt").read_text()
        cls.ui = (BASE / "MessageMarkdown.kt").read_text()
        cls.typing = (BASE / "MarkdownTyping.kt").read_text()
        cls.reveal = (BASE / "MarkdownReveal.kt").read_text()
        cls.chat = (BASE / "ChatMessageList.kt").read_text()

    def test_admission_diagnostics_observe_without_advancing_or_relaxing_waits(self):
        device = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        case = (device / 'ChatMessageSpacingTest.kt').read_text()
        trace = case.split('private fun traceFirstGrowth(', 1)[1].split('    private fun ', 1)[0]
        for token in ('java.util.ArrayDeque<String>(32)', 'var remaining = 31',
                      'sample("preTraversal", frameTimeNanos)', 'if (--remaining > 0)',
                      'sample("failure", null)', 'frames.toList().asReversed()',
                      'paintSlots.traceAdmission { ui.mainClock.currentTime }',
                      'admissionDump = admission.finish()', 'original.addSuppressed(AssertionError('):
            self.assertIn(token, trace)
        probe = (device / 'MarkdownPaintSlotsProbe.kt').read_text()
        observer = probe.split('internal inner class AdmissionTrace(', 1)[1].split('    private val compositions', 1)[0]
        for token in ('LongArray(256 * 12)', 'Dispatchers.Main.immediate',
                      'snapshotFlow { sample() }.collect { record(1, it) }',
                      'publication.readySignal.collect', 'Snapshot.withoutReadObservation { sample() }',
                      'pending.size', 'installing.size', 'publication.readySignal.value',
                      'closed = true', 'scope.cancel()', 'count - 48'):
            self.assertIn(token, observer)
        for forbidden in ('advanceTime', 'waitForIdle', 'runOnIdle', 'Thread.sleep', '.setPending(',
                          '.applied(', '.reserve(', 'mutableStateOf', 'mutableStateMapOf'):
            self.assertNotIn(forbidden, observer)
        original = case.split('fun testSameItemStreamingGrowthFollowsUntilTouchAndExplicitBottomRestoresIt()', 1)[1].split('    fun ', 1)[0]
        for token in ('mainThread { screen = screen.copy', 'ui.waitUntil(5_000)',
                      'assertCompactTail("流式增高末尾")', 'assertCompactTail("触摸后末尾")',
                      'performTouchInput { click(center) }', 'ChatScrollRequest(2)'):
            self.assertIn(token, original)

    def test_exact_runtime_phase_updates_even_when_rows_are_reused(self):
        host = (APP / "MainActivity.kt").read_text().split("private fun publishChat(rowsChanged: Boolean", 1)[1].split("private fun requestScroll", 1)[0]
        self.assertIn("ChatTurnMapper.withStreamingOwner(if (!remapTurns) chatState.turns.takeIf { chatState.conversationKey == selected?.id?.value }.orEmpty() else", host)
        self.assertIn("val state = controlOwner?.let { controller.runState(it) }", host)
        self.assertIn("controlOwner, phase = state?.phase ?: ExecutionPhase.IDLE, pauseRequested = state?.pauseRequested == true,", host)
        self.assertIn("stopRequested = controlOwner?.let(controller::runStopping) == true", host)
        mapper = (BASE / "ChatTurnMapper.kt").read_text().split("fun withStreamingOwner", 1)[1].split("/**", 1)[0]
        self.assertIn("val displayed = RunningTerminalTargets.project(turns, owner, terminalTargets, waitTimings, previousTurns)", mapper)
        for token in ["displayed.indexOfLast", "ownerMessageId == live.id.value", "live.conversationId.value, live.runId.value, turn.id", "listKey(turn.segmentIndex)", "val streaming = if (!stopRequested && (phase == null || phase == ExecutionPhase.STREAMING)) last else -1", "turn.copy(isStreaming = index == streaming, workProcess = work, stopRequested = stopped,", "cleanupUnconfirmed = warn)"]:
            self.assertIn(token, mapper)

    def test_turn_settlement_uses_all_ordered_reasoning_paths(self):
        assistant = self.chat.split('internal fun AssistantTurn(', 1)[1].split(
            'private fun AssistantTextContent(', 1)[0]
        self.assertIn('ordered.steps.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported }', assistant)
        self.assertIn('handoff.ready(reportedReasoning)', assistant)
        self.assertIn('visualScope?.handoff(turn.listKey, reportedReasoning)', assistant)
        self.assertNotIn('handoff.ready(turn.reportedReasoning)', assistant)

    def test_paint_debt_reuses_notifications_and_rechecks_current_controls_before_a_frame(self):
        producer = self.typing.split('val frame = produceState(', 1)[1].split('    val typingPending', 1)[0]
        setup, loop = producer.split('while (shown < end) {', 1)
        self.assertIn('if (shown < end) {', setup)
        self.assertEqual(1, producer.count('snapshotFlow {'))
        self.assertEqual(1, producer.count('val controlWakeups = launch('))
        self.assertEqual(1, producer.count('}.collect { publication.wake() }'))
        self.assertIn('import kotlinx.coroutines.channels.Channel\n', self.typing)
        self.assertIn('import kotlinx.coroutines.launch\n', self.typing)
        self.assertIn('import kotlinx.coroutines.CoroutineStart\n', self.typing)
        self.assertNotIn('publication.readySignal', producer)
        self.assertEqual(1, producer.count('launch('))
        for forbidden in ('snapshotFlow', 'merge(', 'produceIn(', '.combine(', '.first'):
            self.assertNotIn(forbidden, loop)
        self.assertIn('try {\n                    while (shown < end) {', setup + 'while (shown < end) {')
        self.assertNotIn('.combine(', producer)
        self.assertNotIn('.first {', producer)
        for wake in ('Triple(currentAwaitPaintAdmission',
                     'markdownTypingCanAdvance(currentCanAdvance, currentPlayback)', 'textClearance?.held == true'):
            self.assertIn(wake, setup)
        waiting, callback = loop.split('withFrameNanos { frameNanos ->', 1)
        callback = callback.split('\n                        }', 1)[0]
        # Timing diagnostics may surround the suspend point, but must not change its gate.
        compact_waiting = ' '.join(waiting.split())
        gate = ('while (markdownTypingCanAdvance(currentCanAdvance, currentPlayback) && '
                '(if (textClearance?.held == true) streamSnapshot else currentAwaitPaintAdmission && !publication.ready)) {')
        self.assertEqual(1, compact_waiting.count(gate))
        self.assertEqual(1, compact_waiting.count('publication.awaitWakeup()'))
        wait_body = compact_waiting.split(gate, 1)[1].split('waitFinished = true', 1)[0]
        self.assertRegex(wait_body, r'^ (?:if \(waitStarted == 0L && trace\.active\) \{ [^{}]+ \} )?publication\.awaitWakeup\(\) \} $')
        for forbidden in ('motion.advance(', 'motion.pause(', 'motion.hold(', 'value =', 'withFrameNanos'):
            self.assertNotIn(forbidden, waiting)
        compact = ' '.join(callback.split())
        self.assertTrue(compact.startswith('val before = shown shown = when { !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> { motion.pause(current) motion.visible(current) } textClearance?.held == true -> { motion.hold(current, frameNanos) motion.visible(current) } currentAwaitPaintAdmission && !publication.ready -> motion.visible(current) else -> motion.advance(current, frameNanos, end, streamSnapshot) {'))
        self.assertTrue(compact.endswith('if (currentAwaitPaintAdmission) publication.reserve(current, before, shown) value = MarkdownTypingFrame(current, shown)'))
        self.assertIn('} finally {\n                    controlWakeups.cancel()\n                }', producer)
        self.assertEqual(1, producer.count('controlWakeups.cancel()'))
        publication = self.typing.split("internal class MarkdownPaintPublication(", 1)[1].split("\ninternal val LocalMarkdownPaintPublication", 1)[0]
        self.assertIn("private val readyState = MutableStateFlow(true)", publication)
        self.assertIn("val readySignal = readyState.asStateFlow()", publication)
        self.assertIn("val isReady = pending.isEmpty() && installing.isEmpty()", publication)
        self.assertIn("private val publicationReady = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { "
                      "pending.isEmpty() && installing.isEmpty() }", ' '.join(publication.split()))
        self.assertIn("val ready: Boolean get() = publicationReady.value", publication)
        self.assertIn("private val wakeups = Channel<Unit>(Channel.CONFLATED)", publication)
        self.assertIn("fun wake() { wakeups.trySend(Unit) }", publication)
        self.assertIn("suspend fun awaitWakeup() { wakeups.receive() }", publication)
        self.assertIn("readyState.value = isReady\n        if (isReady) wake()", publication)
        self.assertNotIn("wakeups.close", publication)
        self.assertNotIn("wakeups.cancel", publication)
        pending = publication.split("fun setPending(owner: Any, value: Boolean) {", 1)[1].split("\n    }", 1)[0]
        self.assertIn("if (value) pending[owner] = Unit else pending.remove(owner)", pending)
        self.assertIn("refreshReady()", pending)
        self.assertLess(pending.index("pending.remove(owner)"), pending.index("refreshReady()"))
        for forbidden in ("launch", "snapshotFlow", "withFrameNanos", "motion."):
            self.assertNotIn(forbidden, pending)

    def test_frontier_reservation_precedes_publish_and_requires_exact_installation(self):
        publication = self.typing.split("internal class MarkdownPaintPublication(", 1)[1].split("\ninternal val LocalMarkdownPaintPublication", 1)[0]
        self.assertIn("private val installing = mutableStateMapOf<String, Int>()", publication)
        self.assertIn("if (installingTarget === target) return", publication)
        self.assertIn("if (installingTarget !== target || installing[id] != visible) return", publication)
        callback = self.typing.split("withFrameNanos { frameNanos ->", 1)[1].split("\n                        }", 1)[0]
        reserve = "if (currentAwaitPaintAdmission) publication.reserve(current, before, shown)"
        self.assertIn(reserve, callback)
        self.assertLess(callback.index("motion.advance("), callback.index(reserve))
        self.assertLess(callback.index(reserve), callback.index("value = MarkdownTypingFrame(current, shown)"))
        self.assertIn("private val inkIdle = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { activeInk.isEmpty() }", publication)
        self.assertIn("fun settledAtVisibleFrontier(): Boolean = !active || inkIdle.value && ready", publication)
        self.assertIn("fun settled(target: MarkdownTypingTarget?): Boolean = settledAtVisibleFrontier() &&", publication)
        self.assertIn("target != null && target.parts.all { it.length == 0 || published[it.source.id] == it.source }", publication)
        markdown = (BASE / "MessageMarkdown.kt").read_text()
        renderer = markdown.split("internal fun RevealedMessageMarkdown(", 1)[1].split("private class MarkdownBodyGeometry", 1)[0]
        self.assertEqual(2, renderer.count("onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) }"))
        projected = markdown.split("internal fun ProjectedMessageMarkdown(", 1)[1].split("internal fun rememberMarkdownBodySnapshot(", 1)[0]
        self.assertIn("if (blocks != null && body.text == text && body.window == sourceWindow) onCurrentBodyInstalled()", projected)
        self.assertLess(projected.index("ParsedMessageMarkdown("), projected.index("onCurrentBodyInstalled()"))
        self.assertIn("val visible = reveal.limit(partId)\n    SideEffect { reveal.applied(partId, visible) }", renderer)

    def test_full_sources_still_project_once_not_per_frame(self):
        section = self.chat.split('private fun AssistantTurnSection(', 1)[1].split('private fun AssistantTextContent(', 1)[0]
        projection = 'rememberReplyBodyProjection(bodySources, streamingPart != null)'
        self.assertEqual(1, section.count('rememberReplyBodyProjection('))
        self.assertIn('val projection = preparedBody?.projection ?: ' + projection, section)
        self.assertLess(section.index(projection), section.index('rememberMarkdownReveal(bodySources,'))
        gate = section.split('val preparedBody = if (', 1)[1].split(') archiveBody else null', 1)[0]
        for token in ('archiveBody != null && settledHistory && streamingPart == null',
                      'ordered.leading === sourceWorkflow.leading', 'ordered.body === sourceWorkflow.body',
                      'LocalMarkdownParser.current === defaultMarkdownParser'):
            self.assertIn(token, gate)
        self.assertIn('val sources = preparedBody?.projection?.sources ?: remember(bodySources)', section)
        self.assertIn('val sourceWindows = preparedBody?.projection?.windows ?: remember(bodySources)', section)
        self.assertIn("rememberMarkdownReveal(bodySources, projection, streaming = turn.isStreaming,", self.chat)
        self.assertIn("onVisibleAdvance = onVisibleAdvance, enabled = ordered.leading.isNotEmpty() || reasoningReady, blockedSources = blockedSources,", self.chat)
        self.assertIn("live = !turn.workflowPrefixSealed && (turn.status == RunStatus.RUNNING || ordered.pending.isNotEmpty())", self.chat)
        callback = self.typing.split("withFrameNanos { frameNanos ->", 1)[1].split("\n                        }", 1)[0]
        self.assertIn('shown = when { !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> { motion.pause(current) motion.visible(current) } textClearance?.held == true -> { motion.hold(current, frameNanos) motion.visible(current) } currentAwaitPaintAdmission && !publication.ready -> motion.visible(current) else -> motion.advance(current, frameNanos, end, streamSnapshot) {', " ".join(callback.split()))
        self.assertEqual(1, callback.count("motion.advance("))
        self.assertEqual(1, callback.count("motion.pause("))
        self.assertEqual(1, callback.count("motion.hold("))
        paint_wait = callback.split("currentAwaitPaintAdmission && !publication.ready ->", 1)[1].split("else ->", 1)[0]
        self.assertEqual("motion.visible(current)", paint_wait.strip())
        self.assertIn("value = MarkdownTypingFrame(current, shown)", callback)
        self.assertLess(callback.index("motion.advance("), callback.index("value = MarkdownTypingFrame("))
        self.assertNotIn("shown = withFrameNanos", self.typing)
        hold = self.reveal.split("fun hold(expected: MarkdownTypingTarget, frameNanos: Long) {", 1)[1].split("\n    }", 1)[0]
        self.assertIn("if (target !== expected) return", hold)
        self.assertIn("if (lastFrame != 0L) lastFrame = frameNanos", hold)
        self.assertIn("arrivalFrame = 0L", hold)
        for forbidden in ("position =", "rate =", "desiredRate =", "resuming =", "receiptNanos =", "receiptRate =", "receivedEnd ="):
            self.assertNotIn(forbidden, hold)
        self.assertIn("awaitPaintAdmission: Boolean = false", self.typing)
        self.assertIn("val currentAwaitPaintAdmission by rememberUpdatedState(awaitPaintAdmission)", self.typing)
        self.assertIn('presentationLane = "body:${turn.listKey}", awaitPaintAdmission = true', self.chat)
        self.assertIn("val clearance = LocalStreamingTextClearance.current\n"
                      "    val textClearance by rememberUpdatedState(clearance)", self.typing)
        self.assertIn("target, canAdvance, advanceLimit", self.typing)
        self.assertIn("val currentCanAdvance by rememberUpdatedState(canAdvance)", self.typing)
        self.assertIn("val currentPlayback by rememberUpdatedState(playback)", self.typing)
        self.assertIn("canAdvance && playback?.paused != true", self.typing)
        for source in [self.typing, self.reveal]:
            for forbidden in ["MarkdownParser.parse", "MarkdownText.render(", "substring(0,", "Thread.sleep", "delay("]:
                self.assertNotIn(forbidden, source)
        self.assertIn("while (shown < end)", self.typing)

    def test_only_complete_fixed_mounts_skip_the_live_clock_and_feedback(self):
        section = self.chat.split('private fun AssistantTurnSection(', 1)[1].split('private fun AssistantTextContent(', 1)[0]
        gate = section.split('val fixedProse = if (', 1)[1].split(') archiveProse else null', 1)[0]
        for token in ('showSettledHistory && generationComplete', 'reasoningReady && !observedLive',
                      '!requireWorkflowClose', '!turn.isStreaming', '!turn.stopRequested', '!turn.workflowPrefixSealed',
                      'turn.status == RunStatus.COMPLETED', 'visualScope?.historicalBaseline == true',
                      'initialBaseline == bodySources', 'visualScope.reopenedBody(turn.listKey).isEmpty()',
                      'LocalReplyPlayback.current == null', '!LocalReplyCursorDetached.current',
                      'LocalStreamingTextClearance.current == null'):
            self.assertIn(token, gate)
        branch = section.split('if (fixedProse != null) remember(', 1)[1].split('} else rememberMarkdownReveal(', 1)[0]
        self.assertIn('fixedProse.bind(ChatGeometryTrace.newId())', branch)
        binding = (BASE / 'ArchiveProse.kt').read_text().split('fun bind(owner:', 1)[1].split('companion object', 1)[0]
        for token in ('MarkdownTypingState(', 'withFrameNanos', 'rememberMarkdownReveal(', 'onDocumentAdvance',
                      'ReplyCharacterTicks(', 'publication.presented(', '.baselineDraw(', 'publication.drawn(',
                      'MarkdownPaintPublication(', 'MarkdownReveal(', 'MarkdownTypingTarget(', 'MarkdownTypingFrame(',
                      'MarkdownRevealBudgets(', 'Channel(', 'MutableStateFlow(', 'setPending('):
            self.assertNotIn(token, binding + branch)
        ink = (BASE / 'MarkdownInk.kt').read_text().split('internal fun rememberPartInk(', 1)[1]
        self.assertIn('internal sealed interface MarkdownPresentation', self.typing)
        self.assertIn('!installed || !published', binding)
        self.assertIn('owner !== ink', binding)
        self.assertIn('archiveMount?.paintedLeaf(this, offset, whole)', (BASE / 'MarkdownInk.kt').read_text())
        fixed = ink.index('if (reveal is ArchiveProse.Mount) return remember(reveal, id)')
        for token in ('MarkdownTextBoundaries(', 'ReplyCharacterTicks(', 'android.os.Handler(', 'setTypingPending('):
            self.assertLess(fixed, ink.index(token))

    def test_mount_baseline_and_part_identity_are_not_text_guesses(self):
        for token in [
            "val retainedLane = remember(playback?.control, presentationLane, identity, resetEpoch) {\n"
            "        presentationLane?.let { slot -> playback?.control?.lane(slot, identity, resetEpoch) { initialBaseline ?: sources } }\n"
            "    }",
            "val baseline = remember(identity, resetEpoch, retainedLane) { retainedLane?.baseline ?: (initialBaseline ?: sources).toList() }",
            "MarkdownTypingSource(it.itemId, it.text, it.markdownWindow)",
            "rememberMarkdownProjection(baselineTexts,",
            "val motion = remember(identity, resetEpoch, retainedLane) { retainedLane?.motion ?: MarkdownTypingState(baseline) }",
        ]:
            self.assertIn(token, self.typing)
        control = (BASE / "ReplyPresentationControl.kt").read_text()
        for token in [
            "private data class LaneKey(val slot: Any, val parser: MarkdownParserIdentity, val epoch: Long)",
            "private val lanes = mutableMapOf<LaneKey, ReplyTypingLane>()",
            "fun lane(slot: Any, parser: MarkdownParserIdentity, epoch: Long, baseline: () -> List<MarkdownTypingSource>): ReplyTypingLane =\n"
            "        lanes.getOrPut(LaneKey(slot, parser, epoch)) { ReplyTypingLane(baseline().toList()) }",
            "internal class ReplyTypingLane(val baseline: List<MarkdownTypingSource>) {",
            "    val inks = mutableStateMapOf<String, MarkdownInk>()\n"
            "    val answerPaint = mutableMapOf<String, AnswerPaint>()\n"
            "    val motion = MarkdownTypingState(baseline)\n"
            "}",
        ]:
            self.assertIn(token, control)
        workflow = (BASE / "AssistantWorkflowContent.kt").read_text()
        fallback = workflow.split('    val body = work?.segments.orEmpty().mapIndexedNotNull', 1)[1].split(
            '\ninternal fun MessageContentUi.workflowKey', 1)[0]
        self.assertIn('} + finalContent.ifEmpty {', fallback)
        self.assertIn('segment.narrationId ?: "workflow-narration:$index"', fallback)
        self.assertIn('pending = body', fallback)
        self.assertIn('is MessageContentUi.Text -> "text:$itemId"', workflow)
        assistant = self.chat.split('private fun AssistantTextContent(', 1)[1].split(
            '\n@Composable\ninternal fun UserMessageText', 1)[0]
        self.assertIn('val textBody = rememberAssistantTextBody(emptySet(), bodySources, projection, reveal, generationComplete,\n        streamAnswer = true, reportNarrationDraw = leadingText.isNotEmpty(), streamingPart = streamingPart, traceRow = turn.listKey)', assistant)
        text_body = self.chat.split('internal fun rememberAssistantTextBody(', 1)[1].split('private fun AssistantWorkflow(', 1)[0]
        for token in ('rememberUpdatedState(projection)', 'rememberUpdatedState(reveal)',
                      'RevealedMessageMarkdown(displayed, accepted?.blocksAt(index),',
                      'displayed == text.text, deferBlockReveal = true,'):
            self.assertIn(token, text_body)
        self.assertEqual(1, assistant.count('val textBody = rememberAssistantTextBody('))
        self.assertEqual(2, assistant.count('textBody = textBody'))
        self.assertIn('MessageContent(ordered.leading, imageLoader, markdown = true, imageOffset = imageOffset, textBody = textBody)', assistant)
        self.assertIn('WorkflowNarrationContent(steps, plainText, textSources,', self.chat)
        self.assertIn("ProjectedMessageMarkdown(text, blocks, presented, reveal.limit(partId), generationComplete, sourceWindow = sourceWindow,\n            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })", self.ui)
        content = (BASE / "MessageContent.kt").read_text()
        self.assertIn('key(block.workflowKey(index))', content)
        self.assertIn("textBody: @Composable (MessageContentUi.Text, Modifier)", content)
        self.assertIn('val textModifier = Modifier.testTag("message-content-text:$index")', content)
        self.assertIn("if (owner == null) textBody(block, textModifier)", content)
        self.assertIn("textBody(block, textModifier)\n                                    GeneratedImageCard(owner, block.itemId, mediaInteractive)", content)
        self.assertIn("UserMessageText(text.text, modifier)", self.chat)

    def test_projection_ready_and_reveal_settled_are_separate_current_turn_gates(self):
        self.assertIn("SideEffect { onContentReady(contentReady) }", self.chat)
        self.assertIn("else reveal.settled &&", self.chat)
        self.assertIn("val revealSettled = textSettled && reasoningReady", self.chat)
        self.assertIn("if (stoppedAtVisible) generationComplete && reveal.settledAtVisibleFrontier()", self.chat)
        self.assertIn("SideEffect { onRevealSettled(revealSettled) }", self.chat)
        self.assertIn("projectionReady(it) && revealSettled(it)", self.chat)
        self.assertIn("completedVisibleTurns(visibleKeys, currentAssistants, ::projectionReady, ::revealSettled)", self.chat)
        completed = (APP / "ui/screens/chat/conversation/CompletedVisibleTurns.kt").read_text()
        self.assertIn("ready(it) && revealed(it)", completed)
        self.assertIn("onContentReady(false); onRevealSettled(false)", self.chat)
        self.assertIn("target.parts.map { it.source } == sources", self.typing)
        self.assertIn("baselineLength != null", self.typing)
        self.assertIn("target.parts == parts", self.typing)

    def test_message_actions_wait_for_the_exact_body_and_all_reconnect_reveals(self):
        assistant = self.chat.split("internal fun AssistantTurn(", 1)[1].split(
            "private fun AssistantTextContent(", 1)[0]
        self.assertIn("val responseVisible = remember(ReplySnapshotKey(turn)) { turn.hasVisibleResponse() }", assistant)
        self.assertIn(
            "val actionResponseVisible = if (actionTurn === turn) responseVisible\n"
            "        else remember(actionSnapshot) { actionTurn.hasVisibleResponse() }",
            assistant,
        )
        self.assertIn(
            "    val actionsVisible = showActions && when {\n"
            "        actionRunning || actionTurn.stopRequested -> false\n"
            "        stoppedFooter -> actionResponseVisible\n"
            "        else -> actionResponseVisible && generationComplete && revealSettled\n",
            assistant)
        self.assertIn(
            "        if (actionsVisible || reserveHistoryActionSlot) ReplyActionSlot(actions) { actions ->\n"
            "            MessageActionBar(actionTurn.actionKey, actions, timestamp = actionTurn.timestamp,\n",
            assistant)
        self.assertIn('val reserveHistoryActionSlot = actionSlotOwner && showSettledHistory && generationComplete', assistant)
        self.assertIn('layout(footer.width, footer.height) { /* Do not place the unreleased controls. */ }', assistant)
        self.assertIn('interactionEnabled = actionsVisible', assistant)
        reconnect = (BASE / "ReconnectedAssistantTurn.kt").read_text()
        self.assertIn("val actionsReady = turn.status != RunStatus.RUNNING && !turn.stopRequested", reconnect)
        self.assertIn("parts.parts.all", reconnect)
        self.assertIn('val allReady = parts.parts.all { ready[it.turn.listKey] == it }', reconnect)
        self.assertIn('val allSettled = parts.parts.all { settled[it.turn.listKey] == it }', reconnect)
        self.assertIn('allReady && allSettled)', reconnect)
        self.assertIn("showActions = index == parts.parts.lastIndex && actionsReady, actionTurn = turn", reconnect)

    def test_received_frontier_and_stale_target_guards_are_present(self):
        for token in ["if (target !== expected)", "val end = maxOf(previous, expected.boundary(limit))", "(rate * seconds / width).coerceIn(0.0, 1.0)",
                      "if (lastAdvanceFrame == frameNanos) return previous", "val phase = position % 1.0 + step", "val next = expected.next(previous)", "if (parts == null || baselineLength == null) return target",
                      "previous[index].id == next[index].id", "next[index].text.startsWith(previous[index].text)"]:
            self.assertIn(token, self.reveal)

    def test_full_annotation_is_remembered_independently_of_visible_prefix(self):
        inline = self.ui.split("private fun rememberInlineBody(", 1)[1].split("private fun MarkdownBlocks", 1)[0]
        self.assertIn("remember(content, linkColor, openLink)", inline)
        self.assertIn("val body = rememberInlineBody(content, openLink)", inline)
        self.assertIn("MarkdownInlinePrefix(rememberInlineBody(cell, openLink), null, lengths[column]", self.ui)
        self.assertIn("boundaries.end(limit)", inline)
        self.assertIn("val visible = remember(body, end)", inline)
        self.assertIn("body.subSequence(0, end)", inline)
        self.assertLess(inline.index("boundaries.end(limit)"), inline.index("val visible = remember(body, end)"))
        self.assertNotIn("remember(content, linkColor, openLink, visibleCharacters)", inline)
        for token in ["BreakIterator.getCharacterInstance(Locale.ROOT)", "characters.following(limit)", "isHighSurrogate()", "isLowSurrogate()"]:
            self.assertIn(token, self.reveal)

    def test_table_width_sampling_is_bounded_and_font_scaled_without_intrinsic(self):
        table = self.ui.split("private fun MarkdownTable(", 1)[1].split("private fun headingSize", 1)[0]
        self.assertNotIn("renderInline", table)
        self.assertNotIn("IntrinsicSize", self.ui)
        for token in ["MarkdownText.tableColumnWidthEms(table.widthHeader ?: table.header)", "style.fontSize.toDp()", "remember(columnEms, em)",
                      "table.header.size > 32", "val tableScroll = rememberScrollState()", "markdownTableScroll(tableScroll)",
                      "ShortTableColumns(tableScroll, outerWidth, TablePaint(gridStroke, gridColor, headerBackground))", "Row(modifier.drawWithCache", "rememberMarkdownVisibility(visibility, offsets[column], lengths[column])"]:
            self.assertIn(token, table)
        hints = (APP / "MarkdownText.kt").read_text().split("internal fun tableCellWidthEm", 1)[1].split("internal fun renderInline", 1)[0]
        self.assertIn("var charactersLeft = 32", hints)
        self.assertIn("var nodesLeft = 128", hints)
        self.assertNotIn("SpannableStringBuilder", hints)

    def test_segment_reuse_does_not_introduce_a_second_cache_budget(self):
        self.assertIn("fun getBlocks(source: String", self.cache)
        self.assertIn("entries.entries.lastOrNull", self.cache)
        self.assertIn("it.value.projection.parser === parser", self.cache)
        self.assertEqual(1, self.cache.count("LinkedHashMap<"))
        self.assertIn("cache.getBlocks(source, parser)", self.projection)
        self.assertIn("currentCoroutineContext().ensureActive()\n    cache.put(projection)", self.projection)

    def test_real_default_parser_checks_its_active_coroutine_without_identity_wrapping(self):
        for token in ["internal val defaultMarkdownParser:", "parser === defaultMarkdownParser",
                      "MarkdownParser.parse(source) { context.ensureActive() }", "Dispatchers.Default.limitedParallelism(1)"]:
            self.assertIn(token, self.projection)
        self.assertIn("{ defaultMarkdownParser }", self.ui)
        for token in ["private var remaining = 1024", "private fun isRule(line: String, cancel: ParseCheck)",
                      "stripAtxClosingHashes(cancel.slice(line, title.groups[2]?.range?.first ?: line.length), cancel)", "separators.all { cancel.step();", "repeat(after - i) { offset -> cancel.step();"]:
            self.assertIn(token, self.parser)

    def test_link_prepass_reuses_the_budgeted_destination_scan_and_safety_boundary(self):
        self.assertNotIn("parenthesisEnds", self.parser)
        self.assertIn("val destination = destinations[i]", self.parser)
        self.assertEqual(1, self.parser.count("linkDestination(source, p + 1, work, cancel)"))
        for token in ["if (work.exhausted) return listOf(mappedText(source, cancel))", "destinations[open] = destination",
                      "p = destination.second", "MarkdownText.isSafeLink(destination.first)", "else append(i, destination.second)"]:
            self.assertIn(token, self.parser)

    def test_window_identity_reaches_request_cache_typing_and_leaf(self):
        for token in ('MarkdownProjectionRequest(sources, requestedWindows)',
                      'markdownWindowsAppend(it.windows, requestedWindows)', 'sourceWindow = sourceWindow'):
            self.assertIn(token, self.ui)
        for token in ('windowMarkdownBlocks(window, parser)', 'windowBlocks[window]',
                      'markdownWindowsAppend(it.windows, snapshot.windows)'):
            self.assertIn(token, self.projection)
        self.assertIn('projection?.windows.orEmpty() == sources.map { it.window }', self.typing)
        self.assertIn('source.window == window && state.value', self.typing)
        self.assertIn('windows: List<MarkdownSourceWindow?>', self.cache)
        self.assertIn('projection.windows.filterNotNull()', self.cache)
        self.assertIn('sourceWindow = accepted?.windows?.getOrNull(index) ?: text.markdownWindow', self.chat)

    def test_reconnect_window_keeps_original_streaming_phase_in_its_identity(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MarkdownSource.kt').read_text()
        windows = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownWindowProjection.kt').read_text()
        reconnect = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReconnectParts.kt').read_text()
        self.assertIn('val streaming: Boolean = false', source)
        self.assertIn('.copy(streaming = false)', reconnect)
        self.assertEqual(1, reconnect.count('val streamRunning = turn.status == RunStatus.RUNNING'))
        self.assertIn('item.reported.text.length, streamRunning)', reconnect)
        self.assertIn('val streaming = window.streaming || parser === streamingMarkdownParser', windows)
        self.assertIn('val parser: MarkdownParserIdentity, val streaming: Boolean', windows)
        self.assertIn('MarkdownDocuments.get(window.source, parser, streaming)', windows)
        self.assertIn('MarkdownDocuments.put(window.source, parser, streaming, parsed)', windows)
        self.assertIn('before.streaming == after.streaming', self.projection)

    def test_executable_regression_sources_exist_without_claiming_they_ran(self):
        test = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageMarkdownTest.kt").read_text()
        for name in ["testStreamingRevealUsesCachedAstAndFollowsReceivedUnicodeText", "testNewMixedTextUsesTurnMountBaselineAndLiveRemountDoesNotReplay",
                     "testCompletedReadWaitsForCurrentReceivedTextPublicationWithCachedProjection", "testTableWidthHintsFollowFontScaleWithoutTruncatingLongCellContent"]:
            self.assertIn(name, test)
        unit = (ROOT / "app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownRevealTest.kt").read_text()
        for name in ["lateTerminalTargetsDrainToTheirExactEnd", "saturatedReceiptsNeverAdvanceMoreThanOneCharacterPerFrame", "lowReceiptRateKeepsFractionalProgressAcrossRefreshRates", "everyPrefixIsSurrogateAndCombiningBoundarySafe", "replacementsAndReordersNeverBorrowProgress"]:
            self.assertIn(name, unit)


    def test_raw_receipts_drive_rate_before_parser_admission(self):
        self.assertIn("remember(motion, sources, typingPaused, cursorDetached)", self.typing)
        self.assertIn("val presentationActive = LocalChatPresentationActive.current", self.typing)
        self.assertIn("val typingPaused = playback?.paused == true || !presentationActive", self.typing)
        self.assertIn("val canAdvance = enabled && sourcesCompatible && !typingPaused", self.typing)
        self.assertIn("staticCompositionLocalOf<() -> Long> { System::nanoTime }", self.typing)
        self.assertIn("val receiptClock = LocalMarkdownReceiptClock.current", self.typing)
        self.assertIn("motion.receive(sources, receiptClock(), paused = typingPaused)", self.typing)
        self.assertLess(self.typing.index("motion.receive(sources,"), self.typing.index("receivedMotion.update(parts,"))
        self.assertIn("receiptRate = added / seconds", self.reveal)
        self.assertIn("if (observesReceipts) desiredRate = receiptRate.takeIf { it > 0.0 } ?: rate", self.reveal)
        self.assertIn("desiredRate = arrived / arrivalSeconds", self.reveal)
        self.assertNotIn("desiredRate = (end - position)", self.reveal)


if __name__ == "__main__":
    unittest.main()
