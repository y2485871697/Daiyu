"""Run-lifetime, editor and separate layout-root regression contracts."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class CleanupSendNoticeTest(unittest.TestCase):
    def test_separate_owners_and_fail_closed_physical_release(self):
        source = (APP / 'ChatController.kt').read_text()
        cleanup = source.split('private fun cleanupRun(', 1)[1].split('internal fun canRetryQuestionCleanup', 1)[0]
        order = [cleanup.index(k) for k in ('if(!lifetime.cleanupConfirmed || lifetime.busy) return',
            'if(lifetime.result==null) return', 'drainingRuns.putIfAbsent(', 'mainRuns.remove(',
            'lifetime.tools.closeWithResult', 'if(ownsCleanup(lifetime))', 'if(!lifetime.deviceCleanup.drained) return',
            'screenToolImages.finishRun(', 'drainingRuns.remove(lifetime.initial.runId)', 'pruneExecutionLeases()')]
        self.assertEqual(order, sorted(order))
        self.assertIn('if (run in drainingRuns ||', source)
        self.assertIn('drainingRuns.isNotEmpty()', source.split('private fun closeStorageWhenIdle()',1)[1].split('if(!childrenClosed)',1)[0])
        gate = source.split('internal fun parallelTextAvailable(',1)[1].split('internal fun messageMutationsAvailable',1)[0]
        self.assertNotIn('drainingRuns', gate)
        self.assertIn('activeFor(conversation) == null', gate)
        self.assertIn('if (!available) return false', source)

    def test_no_cleanup_surface_and_only_terminal_writes_conflict(self):
        for path in [CHAT / 'ChatComposer.kt', CHAT / 'ChatScreen.kt', CHAT / 'ChatScreenModels.kt',
                     APP / 'MainActivity.kt', APP / 'ChatController.kt']:
            for key in ('cleanupSendBlocked', 'cleanupSendNotice', 'onCleanupSendBlocked', 'blockedByCleanup'):
                self.assertNotIn(key, path.read_text())
        command = (APP / 'integration/tools/RunCommandTools.kt').read_text()
        self.assertIn('terminalBusy() -> ExecutionReceipt.NotExecuted', command)
        self.assertIn('if (terminalBusy()) return ExecutionReceipt.NotExecuted', command)
        # The delivery tool has its own write gate after the read-only registrations.
        start = command.index('ToolDefinition("terminal_read"')
        end = command.index('}) + workspaceReadTools()', start)
        read = command[start:end]
        self.assertIn('ToolEffect.READ_ONLY', read)
        self.assertIn('expected.transport.read(id, offset, limit)', read)
        self.assertNotIn('terminalBusy()', read)
        delivery = command[command.index('DeliverFilesTool(', end):command.index('}) + if (imageReceipt', end)]
        self.assertIn('terminalBusy()', delivery)
        observer = command.split('fun observeClose(',1)[1]
        self.assertLess(observer.index('awaitTermination(30000)'), observer.index('drainPending = false'))
        self.assertIn('if (terminalBusy()) return@write', (APP / 'integration/tools/RunOrdinaryJobTools.kt').read_text())

    def test_no_cross_window_position_conversion(self):
        source = (CHAT / 'ReplySegments.kt').read_text().split('val list = session.viewport()', 1)[1]
        order = [source.index(token) for token in ('!here.isAttached', '!list.isAttached',
                 'list.findRootCoordinates() !== here.findRootCoordinates() ||',
                 'list.localPositionOf(here, Offset.Zero)')]
        self.assertEqual(order, sorted(order))
        for size in ('child.height', 'known.height'):
            branch = source.split(f'inPlacementRange(session, coordinates, {size}, margin)) {{', 1)[1].split('\n                }', 1)[0]
            self.assertIn('child.placeRelative(0, 0)', branch)
            if size == 'known.height':
                self.assertLess(branch.index('val child = build()'), branch.index('child.placeRelative(0, 0)'))
