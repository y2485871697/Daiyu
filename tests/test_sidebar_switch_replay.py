import io
import json
import sys
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts/acceptance'))
from sidebar_switch_replay import CLASS, ENDPOINTS, report, stats, summarize, trace
sys.path.pop(0)


def visits(n=32):
    rows = []
    for i in range(n):
        ns = (i + 1) * 1_000_000_000
        times = (0, 1, 10, 12, 101 if i < 2 else 201, 211, 212)
        row = {k: ns + t * 1_000_000 for k, t in zip(ENDPOINTS, times)}
        row.update(ordinal=i, warmup=i < 2, switch=i + 1, verified=True, open=True, rows=2, deferred=0)
        rows.append(row)
    return dict(visits=rows, api=37, geometry_drops=0)


def lines(*events):
    return [f'I DaiyuChatSwitch: mount=7 switch=3 phase={s}' for s in events]


def archive(data, *, passed=True, method='testShortHistory', sha='a' * 40, api='37.2'):
    stream = io.BytesIO()
    source = dict(method=method, class_name=CLASS, expected_tests=1, target=CLASS + '#' + method,
                  source_sha=sha, tools_sha='b' * 40, api=api, run_id='28', attempt='1')
    result = dict(requested_method=method, requested_class=CLASS, requested_source_sha='a' * 40,
                  tools_sha='b' * 40, api=api, check_run='28', check_attempt='1', source_run_id='20',
                  source_attempt=1, job_status='success' if passed else 'failure', smoke_exit_code='0')
    base = 'visual-diagnostics/sidebar-switch/' + method + '/'
    with zipfile.ZipFile(stream, 'w') as z:
        z.writestr('diagnostic-source.json', json.dumps(source))
        z.writestr('diagnostic-result.json', json.dumps(result))
        z.writestr('apk-source.json', json.dumps({'代鱼-0.2.0-aaaaaaaa.apk': '1' * 64, 'tests/platform-test.apk': '2' * 64}))
        z.writestr('instrumentation-result.json', json.dumps(dict(valid=passed, tests_passed=int(passed))))
        z.writestr(base + 'visits.json', json.dumps(data))
        z.writestr(base + 'frames.tsv', 'vsync_ns\ttotal_ns\tfirst\tdrops\n3001000000\t50000000\t0\t1\n'
                   '3201000000\t70000000\t1\t0\n3201000001\t99000000\t0\t0\n')
        for log in ('logcat.txt', 'logcat-exit.txt'):
            z.writestr(log, '\n'.join(lines('click ms=0', 'first_draw ms=211',
                                               'visible_projection_ready ms=255 stack=PRIVATE')))
    with zipfile.ZipFile(stream) as z:
        return report(z)


class SidebarReplayTests(unittest.TestCase):
    def test_real_endpoints_distinguish_window_first_flag_and_late_projection(self):
        summary = archive(visits())
        self.assertTrue(summary['complete'])
        self.assertEqual(summary['ms']['accepted_to_list_draw'], dict(n=30, missing=0, p50=200, p95=200, max=200))
        self.assertEqual(summary['ms']['accepted_to_first_draw']['p50'], 210)
        self.assertEqual(summary['counts']['at_least_200ms'], 30)
        self.assertEqual(summary['counts']['first_flagged'], 1)
        self.assertEqual(summary['frames'], dict(regular=1, ge50ms=1, max_ms=50, capture_drops=1, geometry_drops=0))
        self.assertEqual(summary['ms']['visible_projection_ready'], dict(n=1, missing=29, p50=255, p95=255, max=255))
        self.assertNotIn('PRIVATE', json.dumps(summary))

    def test_attempts_and_log_gaps_do_not_create_segments(self):
        log = trace(lines('click ms=0', 'recent_read_begin ms=1 attempt=0', 'revision_retry ms=12 attempt=0',
                          'recent_read ms=22 attempt=1', 'publish_begin ms=26 attempt=1',
                          'published ms=31 attempt=1', 'first_draw ms=211'))
        result = summarize(visits(), [], log, 'testShortHistory')
        self.assertEqual(result['counts']['retry_events'], 1)
        self.assertEqual(result['ms']['history_read'], dict(n=0, missing=30))
        self.assertEqual(result['ms']['publish']['p50'], 5)
        self.assertEqual(result['ms']['visible_projection_ready'], dict(n=0, missing=30))
        self.assertEqual(result['ms']['accepted_to_first_draw']['n'], 30)
        self.assertIsNone(result['frames']['max_ms'])

    def test_incomplete_sample_retains_failure_denominator(self):
        data = visits(3)
        data['visits'][-1] = dict(ordinal=2, warmup=False, switch=3, not_published=42)
        summary = summarize(data, [], trace(lines('cancelled ms=9')), 'testShortHistory')
        self.assertFalse(summary['verified_series'])
        self.assertEqual(summary['counts']['missing_first_draw'], 1)
        self.assertEqual(summary['counts']['cancelled'], 1)
        self.assertEqual(summary['counts']['not_published'], 1)
        self.assertEqual(summary['not_attempted'], 29)
        self.assertFalse(archive(data)['complete'])
        self.assertFalse(archive(visits(), passed=False)['complete'])

    def test_wrong_shape_duplicates_reversal_or_mixed_identity_rejected(self):
        for key, value in (('open', False), ('ordinal', 1), ('switch', 2), ('warmup', True),
                           ('list_draw', 2), ('deferred', 48)):
            data = visits()
            data['visits'][2][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                archive(data)
        with self.assertRaises(ValueError):
            trace(lines('click ms=0') + ['DaiyuChatSwitch: mount=8 switch=3 phase=first_draw ms=3'])
        for invalid in (dict(method='testDeferredHistory'), dict(sha='c' * 40), dict(api='26')):
            with self.assertRaises(ValueError):
                archive(visits(), **invalid)

    def test_deferred_index_and_expansion_can_follow_first_draw(self):
        data = visits()
        for v in data['visits']:
            v.update(deferred=48, index=v['recent'] + 1000000, expanded=v['owner_draw'] + 1000000)
        result = archive(data, method='testDeferredHistory')
        self.assertEqual(result['counts']['index_by_list_draw'], 30)
        self.assertEqual(result['counts']['expansion_by_list_draw'], 0)
        self.assertEqual(result['ms']['recent_to_expanded']['n'], 30)
        self.assertEqual(result['frames']['ge50ms'], 1)

    def test_median_and_nearest_rank(self):
        self.assertEqual(stats(range(1, 31), 31), dict(n=30, missing=1, p50=15.5, p95=29, max=30))
