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
            'mount=9 switch=6 phase=main_stall stage=page_handoff ms=6001 workStage=2 workGroup=8 '
            'indexCalls=3 indexMounts=2 indexTurns=12 indexMax=4 mdBody=7 mdFirst=19 mdChanged=9 mdSame=3 stack=PRIVATE',
            'mount=9 switch=6 phase=main_stall ms=7100 workStage=3 workGroup=9 mdFirst=PRIVATE',
        ]
        out = subprocess.run([sys.executable, '-c', parser], input='\n'.join(cases), text=True,
                             check=True, capture_output=True).stdout
        self.assertNotIn('PRIVATE', out)
        a, b, c, d, e = map(json.loads, out.splitlines())
        self.assertEqual(a, dict(kind='switch_stage', switch=6, phase='main_stall', stage='list_readiness',
                                 ms=1251, mainQueueWaitMs=751, position='FRAME', posStarts=2, posAborts=1, stallKind='text'))
        self.assertEqual(b, dict(kind='switch_stage', switch=6, phase='main_stall', stage='page_handoff', ms=2001))
        self.assertEqual(c, dict(kind='switch_stage', switch=6, phase='landing_cost', ms=2900, posFrameMaxUs=137, posCorrectN=4))
        self.assertEqual(d, dict(kind='switch_stage', phase='main_stall', switch=6, stage='page_handoff', ms=6001,
                                 workStage=2, workGroup=8, indexCalls=3, indexMounts=2, indexTurns=12, indexMax=4,
                                 mdBody=7, mdFirst=19, mdChanged=9, mdSame=3))
        self.assertEqual(e, dict(kind='switch_stage', phase='main_stall', switch=6, ms=7100))
        self.assertIn('stallKind(main.looper.thread.stackTrace, main.looper.thread.state)', TRACE)
        self.assertNotIn('stack=$stack', TRACE)
        self.assertIn('LIMIT_MS = 12_000L', TRACE)

    def test_short_table_samples_allow_only_counters_and_never_report_text(self):
        import json, re, subprocess, sys
        root = Path(__file__).resolve().parents[1]
        script = (root / 'scripts/diagnostics/storage_sessions.sh').read_text()
        parser = script.split("| python3 -c '\n", 1)[1].split("\n' >> db-replay/motion.jsonl", 1)[0]
        fields = """mdNativeN mdNativeUs mdNativeMaxUs mdTailN mdTailUs mdGuardN mdGuardUs stEdgeUs stEdgeMaxUs
stN stRows stCells stTail stGuard stCan stFull stWin stNoView stNoForce stNoInk stGroup stHidden
stWidthHeader stTiny stWidth stNotPlain stPartial stPast stEndPlay stEndGuard stEndLive stEndInk
stPrefix stLook stBounds stMismatch stSelect stPause stStop stMount stMeasured stAbove stNear
stGuardBelow stGuardAbove stSlot stSpent stDeferred stBelow stUnknown stEdgeN stEdgeCells""".split()
        self.assertEqual(len(set(fields)), len(fields))
        self.assertEqual(set(re.findall(r'\("(st[A-Z][A-Za-z]*)"\)', WORK)),
                         {x for x in fields if x.startswith('st') and x not in ('stEdgeUs', 'stEdgeMaxUs')})
        values = {name: n for n, name in enumerate(fields, 1)}
        line = 'mount=1 switch=6 phase=main_stall stage=list_readiness ms=1251 '
        data = [line + ' '.join(f'{name}={v}' for name, v in values.items()) + ' stRaw=8 stack=private stN=0',
                line + 'stN=private stMount=-1 stGuardBelow=1.0 mdNativeUs=99999999999999999999 text=private']
        output = subprocess.run([sys.executable, '-c', parser], input='\n'.join(data), text=True,
                                capture_output=True, check=True).stdout
        expected = dict(kind='switch_stage', phase='main_stall', stage='list_readiness', switch=6, ms=1251)
        self.assertEqual([dict(expected, **values), expected], list(map(json.loads, output.splitlines())))
        chat = SRC / 'ui/screens/chat/conversation'
        table = (chat / 'MessageMarkdown.kt').read_text()
        viewport = (chat / 'MarkdownTableViewport.kt').read_text()
        self.assertIn('if (!shown.value) return', table.split('private fun MarkdownTableRow(', 1)[1].split('ShortEvent.MOUNT', 1)[0])
        self.assertIn('y + h <= -margin && guard.whollyAboveViewport(here, edges[i + 1], list, top))) continue', viewport)
        guard_sample = viewport.index('shortTrace.short(ShortEvent.GUARD_BELOW)')
        self.assertLess(viewport.index('nativeRows.admit(i, mask)'), guard_sample)
        self.assertLess(viewport.index('} else placeNative(i, emptyList())'), guard_sample)
        self.assertIn('shortTrace?.edges(heights.size, System.nanoTime() - wall)', viewport)
        self.assertIn('detail?.nativeText(end - start', (SRC / 'diagnostics/ScrollTextTiming.kt').read_text())

    def test_additional_slots_belong_to_synthetic_work_only(self):
        self.assertIn('if (work?.detail != null) work.sampleStage() else -1', TRACE)
        self.assertIn('stackSamples < 8 && slot >= 0 && sampleCounts[slot] < 2', TRACE)
        self.assertEqual(1, TRACE.count('main.looper.thread.stackTrace'))
        self.assertIn('APPLICATION_ID == "app.daiyu.android.synthetic") Detail(closed) else null', WORK)
        self.assertIn('landing = landingWork?.detail', LIST)
        timing = (SRC / 'diagnostics/ScrollTextTiming.kt').read_text().split('fun <T> timedMeasure(', 1)[1].split('fun <T> timed(', 1)[0]
        self.assertIn('if (capture == null && detail?.collecting() != true) return work()', timing)
        self.assertEqual(1, timing.count('val change = describeInput()'))
        self.assertIn('detail?.measure(change)', timing)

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
