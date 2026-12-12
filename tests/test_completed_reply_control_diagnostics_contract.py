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
