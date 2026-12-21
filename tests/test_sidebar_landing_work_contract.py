"""Passive, selection-scoped diagnostics; no new renderer, frame or readiness signal."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
TRACE = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
WORK = (SRC / 'diagnostics/SidebarLandingWork.kt').read_text()
LIST = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()


class SidebarLandingWorkContract(unittest.TestCase):
    def test_only_the_requested_replay_generation_gets_counters(self):
        self.assertIn('landing = ScrollTextTiming.replay?.let { SidebarLandingWork(it, closed) }', TRACE)
        bind = TRACE.split('fun bindWork(', 1)[1].split('fun published(', 1)[0]
        for gate in ('landing ?: return report', 'drawnOwner != owner', 'shownGeneration != generation', 'closed.get()'):
            self.assertLess(bind.index(gate), bind.index('SidebarLandingWork.Progress(work, report)'))
        self.assertIn('bindWork(switchDrawOwner, pageGeneration, report) ?: report', (SRC / 'MainActivity.kt').read_text())
        self.assertIn('= report(phase, snapshot)', WORK)
        self.assertIn('if (closed.get()) 0L else System.nanoTime()', WORK)
        self.assertIn('ScrollTextTiming.replay !== replay', WORK)

    def test_brackets_existing_work_not_a_second_measure(self):
        for before, operation, after in (
            ('switchMeasure?.begin()', 'chatScrollTrace("daiyu.chat.tail.measure")', 'switchMeasure?.end(measureStart, body.height)'),
            ('landingWork?.listMeasure?.begin()', 'chatScrollTrace("daiyu.chat.list.measure")', 'landingWork?.listMeasure?.end(listStart, list.height)'),
            ('composition?.begin()', 'ReconnectedAssistantTurn(turn,', 'composition?.end(composeStart)'),
        ):
            section = LIST.split(before, 1)[1].split(after, 1)[0]
            self.assertEqual(section.count(operation), 1)
            if 'measure' in operation:
                self.assertEqual(section.count('.measure('), 1)
        self.assertIn('if (isTailRow) landingWork?.tailMeasure else landingWork?.earlierMeasure', LIST)

    def test_unexpanded_replay_keeps_default_motion_and_local_measure_counters(self):
        repo = Path(__file__).resolve().parents[1]
        run = (repo / '.github/workflows/build.yml').read_text().split('  database-replay:', 1)[1].split('  candidate:', 1)[0]
        self.assertIn("disable-animations: ${{ env.DB_RICH != 'true' }}", run)
        script = (repo / 'scripts/diagnostics/storage_sessions.sh').read_text()
        self.assertIn('settings get global animator_duration_scale', script)
        self.assertNotIn('settings put', script)
        self.assertIn('check(main { android.animation.ValueAnimator.areAnimatorsEnabled() })',
                      (repo / 'app/src/performanceTest/kotlin/app/daiyu/android/StorageSessionPressureTest.kt').read_text())
        self.assertIn('BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && replayDraw != null', TRACE)
        self.assertIn('SidebarLandingWork(null, closed)', TRACE)
        self.assertIn('if (replay == null || baseline == null) return', WORK)
        for name in ('list', 'place', 'tail', 'prior', 'tailCompose', 'priorCompose'):
            self.assertIn(f'.fields("{name}")', WORK)
            for suffix in ('N', 'Us', 'MaxUs'):
                self.assertIn(name + suffix, script)

    def test_actual_watchdog_filter_handles_both_orders_without_stack_or_text(self):
        import json, subprocess, sys
        script = (Path(__file__).resolve().parents[1] / 'scripts/diagnostics/storage_sessions.sh').read_text()
        parser = script.split("| python3 -c '\n", 1)[1].split("\n' >> db-replay/motion.jsonl", 1)[0]
        cases = [
            'mount=9 switch=6 phase=main_stall stage=list_readiness ms=1251 mainQueueWaitMs=751 '
            'position=FRAME posStarts=2 posAborts=1 stallKind=text stack=PRIVATE ms=99999',
            'mount=9 switch=6 phase=main_stall ms=2001 stage=page_handoff stallKind=PRIVATE position=PRIVATE',
            'mount=9 switch=6 phase=landing_cost ms=2900 posFrameMaxUs=137 posCorrectN=4 text=PRIVATE',
            'mount=9 switch=6 phase=PRIVATE ms=2000',
            'mount=9 switch=6 phase=main_stall stage=list_readiness ms=PRIVATE',
            'mount=9 switch=6 phase=read stage=click ms=1',
        ]
        out = subprocess.run([sys.executable, '-c', parser], input='\n'.join(cases), text=True,
                             check=True, capture_output=True).stdout
        self.assertNotIn('PRIVATE', out)
        a, b, c = map(json.loads, out.splitlines())
        self.assertEqual(a, dict(kind='switch_stage', switch=6, phase='main_stall', stage='list_readiness',
                                 ms=1251, mainQueueWaitMs=751, position='FRAME', posStarts=2, posAborts=1, stallKind='text'))
        self.assertEqual(b, dict(kind='switch_stage', switch=6, phase='main_stall', stage='page_handoff', ms=2001))
        self.assertEqual(c, dict(kind='switch_stage', switch=6, phase='landing_cost', ms=2900, posFrameMaxUs=137, posCorrectN=4))
        self.assertIn('stallKind(main.looper.thread.stackTrace, main.looper.thread.state)', TRACE)
        self.assertNotIn('stack=$stack', TRACE)
        self.assertIn('LIMIT_MS = 12_000L', TRACE)

    def test_bounded_numeric_samples_emitted_only_after_real_draw(self):
        self.assertIn('marks.size >= 10 && stage != "draw"', WORK)
        self.assertIn('landing?.mark(if (bit(4)) "pending" else "position", snapshot.missing)', TRACE)
        draw = TRACE.split('fun firstDraw(', 1)[1].split('fun observeWindowSubmission(', 1)[0]
        steps = ['report(System.nanoTime(), closed.get())', 'finish("first_draw"', 'if (firstDrawObserved) landing?.let',
                 'work.mark("draw")', 'log("landing_work", work.describe())']
        positions = [draw.index(step) for step in steps]
        self.assertEqual(positions, sorted(positions))
        for token in ('item.key', 'turn.', 'invalidate(', 'withFrameNanos', 'mutableStateOf', 'scrollTo', 'delay('):
            self.assertNotIn(token, WORK)
