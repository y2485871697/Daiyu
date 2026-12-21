"""Pure reader tests with invented inputs only. No device or replay artifacts."""
from copy import deepcopy
import importlib.util
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('coverage_reader', ROOT / 'scripts/diagnostics/replay_coverage.py')
reader = importlib.util.module_from_spec(spec)
spec.loader.exec_module(reader)


class ReplayCoverageTest(unittest.TestCase):
    def setUp(self):
        self.boundary = ('begin', 'end', 'before_report', 'after_report', 'owners_drained', 'persisted', 'fixture_closed')
        self.stages = [dict(stage=s, ns=n + 1, count=20, used=80, committed=120, native_allocated=1)
                       for n, s in enumerate(self.boundary)]
        self.stages.append(dict(stage='live_heap', used=200, count=500))
        self.motion = []
        for i in range(20):
            self.stages.extend([dict(stage='switch', count=i + 1),
                                dict(stage='visit_heap', lane=i, visit=i, samples=24, min_bytes=80, max_bytes=190, gc_windows=0),
                                dict(stage='workflow_paint', lane=i, visit=i), dict(stage='workflow_source', lane=i)])
            self.motion.extend([dict(kind='switch_draw', start_ns=i * 10, draw_ns=i * 10 + 1, end_ns=i * 10 + 2),
                                dict(kind='workflow_wait', lane=i, visit=i),
                                dict(kind='switch_stage', switch=i + 1, phase='click', ms=0),
                                dict(kind='switch_stage', switch=i + 1, phase='first_draw', ms=5)])
        self.env = dict(lanes=20, rich=True, workflow=True, resend=dict(live_peak=200, live_samples=500),
                        motion=deepcopy(self.motion[::4]),
                        workflow_paint=deepcopy([s for s in self.stages if s['stage'] == 'workflow_paint']))
        self.header = dict(environment=self.env, synthetic_data=True, production_delivery=False,
                           collector_overflow_count=0, framework_dropped_reports=0)

    def check(self):
        reader.check(self.stages, self.motion, self.header, 20, True)

    def test_all_readers_agree(self):
        self.check()

    def test_missing_prefix_not_reconstructed_from_raw_report(self):
        del self.motion[:16]
        with self.assertRaisesRegex(ValueError, 'first_draw_coverage'):
            self.check()

    def test_duplicate_visit_is_not_an_extra_sample(self):
        self.motion[1]['visit'] = 1
        with self.assertRaisesRegex(ValueError, 'workflow_visit_coverage'):
            self.check()

    def test_mismatched_clocks_or_paint_are_not_substitutes(self):
        self.env['motion'][0]['draw_ns'] = 9
        with self.assertRaisesRegex(ValueError, 'draw_interval_coverage'):
            self.check()
        self.env['motion'][0]['draw_ns'] = 1
        self.env['workflow_paint'][0]['lane'] = 1
        with self.assertRaisesRegex(ValueError, 'workflow_header_mismatch'):
            self.check()

    def test_missing_boundary_and_over_budget_visit_fail(self):
        next(s for s in self.stages if s['stage'] == 'visit_heap')['max_bytes'] = 350 * 1024 * 1024 + 1
        with self.assertRaisesRegex(ValueError, 'live_heap_over_budget'):
            self.check()
        del self.stages[2]
        with self.assertRaisesRegex(ValueError, 'missing_or_duplicate_before_report'):
            self.check()

    def test_collection_samples_must_belong_to_a_real_window(self):
        row = next(s for s in self.stages if s['stage'] == 'visit_heap')
        row.update(gc_low_bytes=90, gc_last_bytes=100, gc_last_committed=150)
        with self.assertRaisesRegex(ValueError, 'unobserved_collection_sample'):
            self.check()
        row['gc_windows'] = 2
        self.check()
        row['gc_last_committed'] = 99
        with self.assertRaisesRegex(ValueError, 'invalid_collection_range'):
            self.check()

    def test_runner_verdict_uses_unfiltered_report_and_exact_target_before_exit(self):
        script = (ROOT / 'scripts/diagnostics/storage_sessions.sh').read_text()
        self.assertIn('target=app.daiyu.android.StorageSessionPressureTest#testParallelStorageSessions', script)
        self.assertIn('-e class "$target"', script)
        verdict = script.index('if ! python3 -B scripts/acceptance/instrumentation_result.py --output "$report"')
        gate = script.index('test "$outcome" = 0', verdict)
        self.assertIn('--expected-tests 1 --expected-target "$target"; then', script[verdict:gate])
        self.assertIn('replay_failure=instrumentation_rejected\n  outcome=1\nfi', script[verdict:gate])
        self.assertIn('adb pull ', script[verdict:gate])

    def test_late_first_draw_still_fails(self):
        self.motion[3]['ms'] = 12000
        with self.assertRaisesRegex(ValueError, 'first_draw_deadline'):
            self.check()
