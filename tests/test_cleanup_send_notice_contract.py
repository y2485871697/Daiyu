"""Run-lifetime, editor and separate layout-root regression contracts."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class CleanupSendNoticeTest(unittest.TestCase):
    def test_only_same_conversation_terminal_run_blocks_and_unknown_stays_fenced(self):
        source = (APP / 'ChatController.kt').read_text()
        gate = source.split('private fun RunResources.cleanupSignal()', 1)[1].split('private fun traceComposer', 1)[0]
        self.assertIn('mainRuns[owner]?.cleanupSignal() ?: return null', gate)
        self.assertIn('if (!fenced && presented.status == RunStatus.RUNNING) return null', gate)
        self.assertIn('unknown?.reason == "terminal_command_drain_unconfirmed" -> Signal.COMMAND_DRAIN_UNKNOWN', gate)
        self.assertIn('unknown != null -> Signal.DEVICE_CLEANUP_UNKNOWN', gate)
        self.assertNotIn('mainRuns.remove', gate)
        self.assertIn('if(!lifetime.deviceCleanup.drained) return', source)
        self.assertIn('ticket.blockedByCleanup = cleanupSendNotice(owner.conversationId)', source)
        self.assertIn('add(Signal.FENCED); add(reason)', source)

    def test_explain_before_draft_exit_ime_or_dispatch(self):
        ui = (CHAT / 'ChatComposer.kt').read_text()
        click = ui.split('ChatIconButton(primaryIcon, primaryLabel, {', 1)[1].split('}, Modifier.size', 1)[0]
        block = click.index('else if (cleanupBlocked) actions.onCleanupSendBlocked()')
        for action in ('textExit.submit(', 'requestChatImeHide(', 'hideChatInputIme(', 'actions.onSend('):
            self.assertLess(block, click.index(action))
        self.assertIn('!mainContextCompressing && !cleanupSendBlocked', (CHAT / 'ChatScreenModels.kt').read_text())
        self.assertIn('latest.value.onCleanupSendBlocked()', (CHAT / 'ChatScreen.kt').read_text())
        activity = (APP / 'MainActivity.kt').read_text()
        self.assertIn('cleanupSendBlocked = controller.cleanupSendNotice(selected?.id) != null', activity)
        self.assertIn('pending.ticket.blockedByCleanup ?:', activity)

    def test_no_cross_window_position_conversion(self):
        source = (CHAT / 'ReplySegments.kt').read_text().split('val list = session.viewport()', 1)[1]
        order = [source.index(token) for token in ('!here.isAttached', '!list.isAttached',
                 'list.findRootCoordinates() !== here.findRootCoordinates() ||',
                 'list.localPositionOf(here, Offset.Zero)', 'val child = build()', 'child.placeRelative(0, 0)')]
        self.assertEqual(order, sorted(order))
