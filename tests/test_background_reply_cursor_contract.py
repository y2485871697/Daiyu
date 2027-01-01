"""Background uses the retained cursor; Android recording ports verify actual delivery."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class BackgroundReplyCursorContract(unittest.TestCase):
    def test_background_reply_handoff_keeps_diagnostics_without_attaching_frame_metrics(self):
        root = CHAT.parents[3]
        frames = (root / 'diagnostics' / 'WindowFramePerformance.kt').read_text()
        trace = (root / 'diagnostics' / 'ChatGeometryTrace.kt').read_text()
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        sink = frames.split('internal fun backgroundReplyTraceSink()', 1)[1].split('private fun recordReplyLifecycle', 1)[0]
        self.assertIn('if (resumed || closed) null else log.captureEpoch()', sink)
        self.assertIn('capture_phase', sink)
        self.assertNotIn('attach(', sink)
        self.assertIn('geometryScheduler.postDelayed(geometryFlush', frames)
        self.assertIn('background_reply_lifecycle', frames)
        self.assertIn('fallback ?: sink', trace)
        self.assertIn('ChatGeometryTrace.replyHandoff(fallback', body)

    def test_handoff_compares_body_cursor_with_projected_text_not_markdown_source(self):
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        self.assertIn('val bodyDisplayChars = leadingInk.sumOf { it.text.length } + answerInk.sumOf { it.text.length }', body)
        handoff = body.split('fun traceHandoff(phase: String)', 1)[1].split('traceHandoff("acquire")', 1)[0]
        self.assertEqual(handoff.count('it.ink.position.toInt().coerceAtMost(it.text.length)'), 2)
        self.assertIn('"body_display_chars" to bodyDisplayChars', handoff)
        self.assertIn('"body_remaining_chars" to (bodyDisplayChars - bodyCursor)', handoff)
        self.assertIn('traceHandoff("release")', body)

    def test_detached_viewport_trace_reports_gate_transitions_not_text(self):
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        diagnostic = body.split('fun viewportDiagnostic(', 1)[1].split('        try {', 1)[0]
        for token in ('!RuntimeDiagnostics.enabled', '!currentViewportDetached()', 'viewportGate == code',
                      'viewportGate = code', 'size = remaining.toLong()'):
            self.assertIn(token, diagnostic)
        for status in ('INACTIVE', 'PAUSED', 'NO_PENDING', 'WAITING_WORKFLOW', 'WAITING_SOURCE', 'ADVANCING', 'CAUGHT_UP'):
            self.assertIn('HC.VIEWPORT_REPLY_' + status, body)
        self.assertIn('pending.text.length - pending.ink.position.toInt()', body)

    def test_background_cursor_is_latest_exact_owner_and_cancellable_without_window_frames(self):
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        for token in ['snapshotFlow', 'collectLatest', 'currentRead(key) != turn', 'currentRead(key) == turn',
                      '!currentPlayback.paused', '!playback.control.stopped', 'playback.control.pending(turn)',
                      'next.forEach { it.ink.detached = false }', 'delay(16)',
                      'backgroundInkPart(lane, shown', 'pending.kind.pulses(turn.status)', 'ReplyCharacterTicks',
                      'settleBackgroundBody(turn, bodyLane)', 'currentLivePart(it)']:
            self.assertIn(token, body)
        for token in ['Vibrator', 'Thread.sleep', 'while (isActive)', 'engine.backgroundOutput']:
            self.assertNotIn(token, body)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        for token in ['readBackgroundReply = suppliedActions.readBackgroundReply',
                      'onBackgroundTextAdvance = suppliedActions.onBackgroundTextAdvance',
                      'readBackgroundReply = { key -> latest.value.readBackgroundReply(key) }']:
            self.assertIn(token, screen)
        self.assertIn('(!scrollResumed || !pageInputOwned || !pageActive || !presentationActive) && !currentRetainingRows', (CHAT / 'ChatMessageList.kt').read_text())
        main = (APP / 'MainActivity.kt').read_text().split('private fun backgroundCursor(', 1)[1].split('onInteractiveModeChange', 1)[0]
        self.assertNotIn('store.read().backgroundOn', main)
        self.assertIn('HC.BACKGROUND_CURSOR', body)
        for token in ['voiceForeground && retainedPage', 'editorGeneration != renderedEditorGeneration', 'shownTail.listKey != key', 'active.id.value != shownTail.ownerMessageId', 'val revision = playbackRevision',
                      'hapticsHost?.backgroundAdvance(renderedConversation, reasoning)']:
            self.assertIn(token, main)

    def test_background_workflow_advances_retained_order_without_faking_a_window_receipt(self):
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        for token in ('playback.control.lane(admission, identity, epoch)',
                      'var pending = leadingInk.firstOrNull', 'motion.advance(narrationTarget, now, end)',
                      'pending != null || item.reported.activeSinceNanos != null',
                      'visualScope.advanceBackgroundEntry(displayKey, content.steps, through)',
                      'workflowIndex == content.steps.size && released',
                      'if (pending == null && !waitForWorkflow) pending = answerInk.firstOrNull'):
            self.assertIn(token, body)
        for receipt in ('confirmTerminalDraw(', 'toolPainted(', 'onVisibleToolCard(', 'onReplyAdmissionReady('):
            self.assertNotIn(receipt, body)
        scope = (CHAT / 'WorkflowNarration.kt').read_text()
        self.assertIn('motions(ownerKey, steps, running = true).suppressBackground(prefix)', scope)
        self.assertIn('key !in paintedToolCards && key !in backgroundTools', scope)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('presentationRetention?.find(state.conversationKey, reply?.listKey)', screen)
        main = (APP / 'MainActivity.kt').read_text()
        self.assertIn('presentationRetention = controller.replyPresentationRetention', main)
        self.assertIn('controller.detachTextSendUi(it.ticket)', main)

    def test_detached_history_view_uses_the_full_retained_workflow_clock(self):
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        call = chat.split('BackgroundReplyBody(tailAssistant.listKey', 1)[1].split('requestComplete =', 1)[0]
        for token in ('background = activityBackground', 'actions.readBackgroundReply(key)',
                      'currentAssistants[key]?.takeIf', 'viewportDetached = { detachedBody.value }',
                      'actions.onVisibleTextAdvance(key)', 'actions.onBackgroundTextAdvance(key, reasoning)'):
            self.assertIn(token, call)
        self.assertNotIn('DetachedReplyBody(', chat)
        self.assertIn('LocalReplyCursorDetached provides', chat)
        self.assertIn('if (detachedAtAcquire) withFrameNanos { it }', (CHAT / 'BackgroundReplyBody.kt').read_text())
        self.assertIn('else { delay(16); System.nanoTime() }', (CHAT / 'BackgroundReplyBody.kt').read_text())
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('motion.finish(current, minOf(current.total, advanceLimit))', typing)
        self.assertIn('if (cursorDetached && !streamSnapshot) motion.target', typing)
        self.assertIn('"viewport_detached" to detachedAtAcquire', (CHAT / 'BackgroundReplyBody.kt').read_text())

    def test_mounted_tail_cannot_replace_narration_while_background_owns_the_cursor(self):
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertNotIn('::detachedReplyOwnsCursor', chat)
        self.assertIn('val tailOwner = tailAssistant?.listKey', chat)
        background = chat.split('val activityBackground = {', 1)[1].split('val backgroundForRow', 1)[0]
        self.assertIn('(!scrollResumed || !pageInputOwned || !pageActive || !presentationActive) && !currentRetainingRows && '
                      'tailOwner?.let { actions.readBackgroundReply(it) } != null', ' '.join(background.split()))
        self.assertIn('val backgroundForRow by rememberUpdatedState(activityBackground)', chat)
        owner = chat.split('val rowDetached by remember(detachedBody)', 1)[1].split('fun detachedReplyOwnsCursor()', 1)[0]
        self.assertIn('derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy())', owner)
        self.assertIn('detachedBody.value || backgroundForRow()', owner)
        self.assertIn('fun detachedReplyOwnsCursor() = rowDetached', chat)
        self.assertIn('revealResetEpoch, background = activityBackground,', chat)
        body = (CHAT / 'BackgroundReplyBody.kt').read_text()
        self.assertIn('fun currentBackground() = currentViewportDetached() || activityBackground()', body)
        self.assertIn('if (away) viewportOwner else activityBackground()', body)
        self.assertIn('LocalReplyCursorDetached provides (playback != null && turn.listKey == tailOwner && detachedReplyOwnsCursor())', chat)
        typing = (CHAT / 'MarkdownTyping.kt').read_text()
        self.assertIn('if (!cursorDetached) motion.receive', typing)
        self.assertIn('if (cursorDetached && !streamSnapshot) motion.target', typing)
        workflow = (CHAT / 'WorkflowNarration.kt').read_text()
        self.assertIn('if (!cursorDetached && baselineOnly && admission != null) playback?.control?.skipLane(admission, ReplyLaneSkip.NARRATION_BASELINE)', workflow)
        self.assertIn('releaseReason = "narration_target_replaced"', (CHAT / 'BackgroundReplyBody.kt').read_text())

    def test_pacing_suppresses_network_debt_but_keeps_existing_motor_policy(self):
        engine = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/haptics/HapticEngine.kt').read_text()
        for token in ['if (host.pacedOutput == enabled) return',
                      'it.owner === owner && it.background && it.toolId == null',
                      'if (host.pacedOutput || !allowed(host, reasoning) || backgroundVisible(host.conversation)) return',
                      'if (!host.pacedOutput) { skipped?.invoke(TickSkip.NOT_PACED); return null }',
                      'if (foreground && host.visible && host.resumed) { skipped?.invoke(TickSkip.FOREGROUND); return null }',
                      'if (!allowed(host, reasoning)) { skipped?.invoke(TickSkip.NOT_ALLOWED); return null }']:
            self.assertIn(token, engine)
        binding = (APP / 'haptics/HapticsHostBinding.kt').read_text()
        for token in ['feedback.pacedOutput(value)', 'current?.session?.pacedOutput(value)', 'it.session.pacedOutput(pacedOutput)']:
            self.assertIn(token, binding)
        control = (CHAT / 'ReplyPresentationControl.kt').read_text()
        self.assertIn('terminalDrawReceipt = turn', control)
        self.assertIn('!hasTerminalDrawReceipt(turn) &&', control)
        motor_gate = control.split('private fun terminalInkPending', 1)[1].split('fun matches', 1)[0]
        self.assertIn('!revision.equivalent(settledTurn, turn) || hasUnspentInk()', motor_gate)
        self.assertNotIn('pendingLanes', motor_gate)
        self.assertNotIn('admissionWasVisible', (CHAT / 'ChatMessageList.kt').read_text())

    def test_replacement_anchor_cannot_be_the_removed_tail_or_steal_a_gesture(self):
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        anchor = chat.split('val replacementAnchor =', 1)[1].split('val replacementClearancePx', 1)[0]
        for token in ['replacementSpace.retainedBefore(anchoredReplacement.replaceFromKey)',
                      'retained.any { it.listKey == row.key }', 'retained.lastOrNull()',
                      'listState.isScrollInProgress', 'replacementSpace.anchorKey, currentTurns, currentHistoryPrefix',
                      'restoreReadingAnchor(listMotion, scrollIntent, composedOrigin, currentScrollSerial, scrollResumed && pageActive,']:
            self.assertIn(token, anchor)
        self.assertLess(anchor.index('withFrameNanos'), anchor.index('restoreReadingAnchor('))
        self.assertLess(chat.index('val composedOrigin = remember('), chat.index('LaunchedEffect(anchoredReplacement?.key,'))
        restore = (CHAT / 'ChatAnchorMotion.kt').read_text().split('fun restoreReadingAnchor(', 1)[1].split('fun correctReadingAnchor(', 1)[0]
        for token in ('!active || scrolling || !origin.matches(intent, serial)', 'if (retained != key) return',
                      'rows.indexOfFirst { it.listKey == key }', 'visibleItemsInfo.none { it.key == key }',
                      'track.scrollToItem(anchor + prefix, -offset)'):
            self.assertIn(token, restore)
        origin = (CHAT / 'ChatScrollIntent.kt').read_text().split('class ScrollOrigin(', 1)[1].split('\n}', 1)[0]
        self.assertIn('epoch == intent.epoch.value && gesture == intent.gesture.value && serial == request', origin)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        for token in ['testRegeneratingTallAnswerRestoresARetainedQuestionInsteadOfAnEmptyPlaceholderViewport',
                      'performScrollToIndex(1)', 'phase("native-draw")',
                      'ui.mainClock.autoAdvance = false',
                      'question.bottom > list.top && question.top < list.bottom',
                      'assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))', 'assertEquals(0, fixture.opens.get())']:
            self.assertIn(token, tests)
