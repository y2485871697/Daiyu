"""Static parity checks; the actual counters, clocks and frame receipts require the phone."""
from pathlib import Path
import unittest, re
ROOT = Path(__file__).resolve().parents[1] / 'app/src'
T = ROOT / 'performanceTest/kotlin/app/daiyu/android'
M = ROOT / 'main/kotlin/app/daiyu/android'
class ReplayFlowWindowContract(unittest.TestCase):
    def test_phase_order_and_owners(self):
        test = (T / 'StorageSessionPressureTest.kt').read_text()
        tokens = ['markFlow("entered")','markFlow("before_stop")','controller.stop(owners.last())',
                  'sessions.last().drained.count == 0L','markFlow("drained")', 'val replacement =',
                  'markFlow("replaced")','Thread.sleep(15_000L)', 'markFlow("after_resend")',
                  'frames?.write(', 'markFlow("before_drain")','until("stop_drain")',
                  'markFlow("final")','sample("persisted", owners.size)','probe?.verify(plan)']
        pos = [test.index(k) for k in tokens]
        self.assertEqual(pos,sorted(pos))
        self.assertIn('ReplayFlowWindow.capture(flow, point, sessions)', test)
        self.assertNotIn('sessions.add(replacement)', test)
        self.assertIn('sessions.all { checkNotNull(it.stream).completed.get() >= 2 }', (T/'WorkflowPaintProbe.kt').read_text())
    def test_passive_counter_and_real_content(self):
        src = (T/'ReplayFlowWindow.kt').read_text()
        for item in ['Thread.sleep', 'invalidate(', 'postFrameCallback', 'setContent', 'terminalParts', 'verify(']:
            self.assertNotIn(item,src)
        for item in ['!focus()', 'ChatGeometryTrace.replayOwnerId(key) != id', 'if (maxSeen[i] > 0)', 'stream.checkpointClock.snapshot()']:
            self.assertIn(item,src)
        paint = (M / 'ui/screens/chat/conversation/ExpandedWorkflowPaint.kt').read_text()
        self.assertLess(paint.index('drawContent()'),paint.index('bounds.height >='))
        self.assertLess(paint.index('bounds.height >='),paint.index('replayWorkflow?.content'))
        motion = (T/'ComplexMotionReplay.kt').read_text()
        self.assertIn('if (kind == "long_older" || kind == "long_newer") workflow else null',motion)
        self.assertIn('strokes < 4 || (strokes < 16',motion)
        self.assertIn('Thread.sleep(15_000L)', motion)
    def test_shared_proof_is_not_a_shared_verdict(self):
        proof = (M / 'storage/ProjectedHistoryPrefix.kt').read_text()
        self.assertEqual(2, proof.count('leaves.matches(row.blocks, row.protocolItems, row.reportedReasoning)'))
        self.assertIn('if (items.size != end - start) return false',proof)
        self.assertIn('(old[i].get() ?: return false) !== items[i - start]',proof)
        self.assertIn('segments[it].matches(row.historySegments[it])',proof)
        self.assertIn('cost <= 256 * 1024',proof)
        self.assertIn('retained <= cost',proof)
        test = (T / 'ProjectedHistoryCheck.kt').read_text()
        self.assertEqual(['child','parent'],re.findall(r'(\w+)\[0\] = original.copy\(\)\s+check\(!eligible\(\)\)',test))
