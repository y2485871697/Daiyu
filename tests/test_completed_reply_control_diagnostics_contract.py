"""Source wiring for the sustained completed-reply / Pause mismatch diagnostic."""
from pathlib import Path
import unittest


class CompletedReplyControlDiagnosticsContractTest(unittest.TestCase):
    def test_only_logs_a_sustained_mismatch_on_the_presented_completed_reply(self):
        root = Path(__file__).resolve().parents[1]
        chat = (root / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatScreen.kt').read_text()
        probe = chat.split('val terminalReplyHoldingPause', 1)[1].split('    SideEffect {', 1)[0]
        for condition in ('presentationActive && composerPhase == ComposerPhase.RUNNING',
                          'reply?.status == app.daiyu.android.domain.RunStatus.COMPLETED',
                          'LaunchedEffect(presentation, terminalReplyHoldingPause)',
                          'if (!terminalReplyHoldingPause) return@LaunchedEffect', 'delay(2_000)',
                          'val terminal = latestReply ?: return@LaunchedEffect',
                          'presentation.needsComposerControls(terminal)', 'runtime=${runtime.name}',
                          'presentation.pending(terminal)', 'presentation.hasTerminalDrawReceipt(terminal)'):
            self.assertIn(condition, probe)
        self.assertNotIn('terminal.text', probe)
        self.assertNotIn('terminal.id', probe)
        self.assertNotIn('presentation.finish()', probe)

    def test_terminal_probe_outlives_recovery_draws_and_observes_before_press(self):
        root = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
        chat = root / 'ui/screens/chat/conversation'
        listing = (chat / 'ChatMessageList.kt').read_text()
        probe = listing.split('val terminalProbe by', 1)[1].split('// The retained foreground row', 1)[0]
        for gate in ('ChatGeometryTrace.active', 'pageActive && scrollResumed && presentationActive',
                     'RunStatus.COMPLETED', 'needsComposerControls(tailAssistant)', 'resumeFollowEpoch'):
            self.assertIn(gate, probe)
        self.assertIn('kotlinx.coroutines.delay(interval)', probe)
        self.assertNotIn('withFrameNanos', probe)
        self.assertLess(listing.index('terminalProbe("before_press")'), listing.index('disclosureViewport.pointerDown(followBottom)'))
        control = (chat / 'ReplyPresentationControl.kt').read_text()
        body = control.split('fun traceTerminalBody(', 1)[1].split('fun lane(', 1)[0]
        for field in ('admitted_chars', 'cursor_chars', 'layout_chars', 'last_drawn_chars', 'ink_detached', 'can_step'):
            self.assertIn(f'"{field}"', body)
        for mutation in ('scrollBy(', 'scrollToItem(', 'ink.advance(', 'acknowledgeDraw(', 'inkFor(', 'getOrPut(', 'confirmTerminalDraw('):
            self.assertNotIn(mutation, probe + body)
        recorder = (root / 'diagnostics/FramePerformanceLog.kt').read_text()
        retained = recorder.split('val workflowMotionEvents = setOf(', 1)[1]
        for event in ('reply_terminal_viewport', 'reply_terminal_body', 'reply_detached_state', 'background_reply_lifecycle'):
            self.assertIn(f'"{event}"', retained)
        self.assertIn('"background_reply_handoff" && !row.optBoolean("running")', recorder)

    def test_reports_current_terminal_row_gates_without_changing_control_admission(self):
        root = Path(__file__).resolve().parents[1]
        chat = root / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        listing = (chat / 'ChatMessageList.kt').read_text()
        gate = listing.split('val currentTurn = currentAssistants[turn.listKey] == turn', 1)[1].split('turnExtras(ReplySnapshotKey(turn))', 1)[0]
        self.assertIn('presentationActive && currentTurn && turn.status == RunStatus.COMPLETED', gate)
        self.assertIn('it.needsComposerControls(turn)', gate)
        self.assertIn('playback?.control?.confirmTerminalDraw(turn)', gate)
        control = (chat / 'ReplyPresentationControl.kt').read_text()
        observation = control.split('private var terminalGateObservation', 1)[1].split('private var backgroundControlReceipt', 1)[0]
        self.assertNotIn('mutableStateOf', observation)
        self.assertIn('terminalGateObservation?.takeIf { it.first == turn }', observation)

    def test_replay_draws_correlate_across_remounts_and_lane_removal_records_the_cause(self):
        root = Path(__file__).resolve().parents[1]
        chat = root / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        listing = (chat / 'ChatMessageList.kt').read_text()
        self.assertIn('traceRow = turn.listKey', listing)
        self.assertIn('traceRow = ownerKey', listing)
        self.assertIn('val drawSource = replyDrawSourceId(traceRow', listing)
        self.assertIn('"draw_source" to drawSource', listing)
        self.assertIn('RuntimeDiagnostics.recordReplyBodyDraw(drawSource', listing)
        control = (chat / 'ReplyPresentationControl.kt').read_text()
        self.assertIn('"reason" to reason.name', control)
        self.assertIn('fun replyDrawSourceId(row: String?, lane: String, item: String): Long?', control)
        reasoning = (chat / 'ReportedReasoningCard.kt').read_text()
        self.assertIn('"draw_source" to replyDrawSourceId(replyKey, "reasoning", summary.itemId)', reasoning)
        self.assertIn('if (staticExpansion) ReplyLaneSkip.REASONING_STATIC else ReplyLaneSkip.REASONING_HIDDEN', reasoning)

    def test_workflow_repeat_trace_counts_started_animations_not_composition(self):
        root = Path(__file__).resolve().parents[1]
        chat = root / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        motion = (chat / 'WorkflowNodeMotion.kt').read_text()
        for token in ('size > 256', 'if (previous?.reported == true) return', 'motionOwnerChanged=',
                      'WorkflowMotionReplayTrace.started(diagnosticOwner, edge, "connector", owner)',
                      'WorkflowMotionReplayTrace.started(diagnosticOwner, key, "appearance", owner)',
                      'WorkflowMotionReplayTrace.started(diagnosticOwner, key, if (failed) "failure" else "completion", owner)'):
            self.assertIn(token, motion)
        logline = motion.split('android.util.Log.w("DaiyuWorkflowMotion",', 1)[1].split('\n    }', 1)[0]
        self.assertNotIn('$owner', logline)
        self.assertNotIn('$item', logline)
        self.assertIn('LocalWorkflowMotionOwner provides ownerKey', (chat / 'WorkProcessCard.kt').read_text())
