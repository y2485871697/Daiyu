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


def trials():
    data = visits(96)
    rotations = (('NATURAL', 'LATE_WINDOW', 'LATE_INDEX'), ('LATE_WINDOW', 'LATE_INDEX', 'NATURAL'),
                 ('LATE_INDEX', 'NATURAL', 'LATE_WINDOW'))
    for i, v in enumerate(data['visits']):
        arm = rotations[(i // 6) % 3][(i % 6) // 2]
        v.update(arm=arm, warmup=i < 6, deferred=48, draw_number=1, expanded_rows=50, remaining=0,
                 pending=0, gap_px=30 if arm == 'LATE_INDEX' else 0)
        if arm == 'LATE_INDEX':
            for key in ('list_draw', 'first_draw', 'owner_draw'):
                v[key] += 400_000_000
        v['index_request'] = v['recent'] + 1
        v['index_start'] = v['owner_draw'] + 1 if arm == 'LATE_INDEX' else v['index_request'] + 1
        v['index'] = v['index_start'] + 1
        v['window_request'] = v['index'] + 1
        v['window_start'] = v['owner_draw'] + 1 if arm == 'LATE_WINDOW' else v['window_request'] + 1
        v['expanded'] = v['window_start'] + 1
        v['filled_draw'] = max(v['expanded'], v['list_draw'])
    return data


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
        z.writestr('apk-source.json', json.dumps({'代鱼-0.3.0-aaaaaaaa.apk': '1' * 64, 'tests/platform-test.apk': '2' * 64}))
        z.writestr('instrumentation-result.json', json.dumps(dict(valid=passed, tests_passed=int(passed))))
        z.writestr(base + 'visits.json', json.dumps(data))
        z.writestr(base + 'frames.tsv', 'vsync_ns\ttotal_ns\tfirst\tdrops\n3001000000\t50000000\t0\t1\n'
                   '3201000000\t70000000\t1\t0\n3201000001\t99000000\t0\t0\n' +
                   (''.join(f'{r["accepted"]}\t30000000\t0\t0\n' for r in data['visits'])
                    if method in ('testDeferredDrawOrder', 'testRunningHandoffPairs') else ''))
        for log in ('logcat.txt', 'logcat-exit.txt'):
            z.writestr(log, '\n'.join(lines('click ms=0', 'first_draw ms=211',
                                               'visible_projection_ready ms=255 stack=PRIVATE')))
    with zipfile.ZipFile(stream) as z:
        return report(z)


def handoffs():
    data = visits(84)
    for i, v in enumerate(data['visits']):
        baseline = (i % 8) in (0, 1, 6, 7)
        v.update(arm='FRAME' if baseline else 'CURRENT', warmup=i < 4, running=i % 2 == 0,
                 streaming=i % 2 == 0, pending=0, gap_px=11 if i % 2 else 0, draw_number=1,
                 direct=not baseline, placed=v['recent'] + 1, ready=v['recent'] + 2,
                 handoff=v['recent'] + (50_000_003 if baseline else 3))
        if not baseline:
            v['list_draw'] -= 50_000_000
    return data


class HandoffTests(unittest.TestCase):
    def test_matches_target_within_block_and_keeps_fallbacks_and_missing_metrics(self):
        data = handoffs()
        data['visits'][4]['direct'] = False
        data['visits'][6]['verified'] = False
        r = archive(data, method='testRunningHandoffPairs')
        self.assertFalse(r['complete'])
        diffs = r['current_minus_frame_ms']
        self.assertEqual(diffs['running']['ready_to_handoff']['n'], 19)
        self.assertEqual(diffs['settled']['accepted_to_list_draw']['faster'], 20)
        self.assertEqual(diffs['running']['visible_projection_ready']['missing'], 20)
        self.assertEqual(r['arms']['CURRENT']['by_target']['running']['direct'], 19)
        self.assertEqual(diffs['running']['fixed_peak_ms']['n'], 19)

    def test_fixed_window_includes_post_draw_not_next_visit_or_endpoint(self):
        from sidebar_switch_replay import compare_handoff
        data = handoffs()
        start = data['visits'][4]['accepted']
        frames = [dict(vsync_ns=start + offset, total_ns=value, first=0, drops=0)
                  for offset, value in ((299_999_999, 110_000_000), (300_000_000, 200_000_000))]
        r = compare_handoff(data, frames, {})
        sample = r['arms']['CURRENT']['samples'][0]
        self.assertNotIn('max_frame_ms', sample)
        self.assertEqual((sample['fixed_peak_ms'], sample['fixed_ge100']), (110, 1))
        self.assertEqual(r['current_minus_frame_ms']['running']['fixed_peak_ms']['missing'], 20)

    def test_rejects_mixed_control_geometry_or_cross_arm_clocks(self):
        self.assertTrue(archive(handoffs(), method='testRunningHandoffPairs')['complete'])
        for row, patch, reason in [(4, dict(arm='FRAME'), 'wrong_handoff_rotation'),
                                   (6, dict(direct=True), 'bad_control'), (4, dict(gap_px=4), 'wrong_first_viewport'),
                                   (4, dict(handoff=0), 'incoherent_handoff_clock'),
                                   (6, dict(switch=5), 'reused_switch')]:
            data = handoffs()
            data['visits'][row].update(patch)
            with self.assertRaisesRegex(ValueError, reason):
                archive(data, method='testRunningHandoffPairs')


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

    def test_live_and_settled_draws_have_distinct_denominators_and_no_imputed_gpu(self):
        data = visits()
        for i, row in enumerate(data['visits']):
            row.update(running=i % 2 == 0, draw_number=1)
        r = archive(data, method='testRunningSidebarSwitch')
        live, settled = (r['by_target'][k] for k in ('running', 'settled'))
        self.assertEqual((live['verified'], settled['verified']), (15, 15))
        self.assertEqual((live['frames'], settled['frames']), (1, 0))
        self.assertEqual(live['peaks_ms']['max_frame_ms']['p50'], 50)
        self.assertEqual(live['peaks_ms']['max_gpu_ms'], dict(n=0, missing=15))
        self.assertEqual(settled['peaks_ms']['max_frame_ms'], dict(n=0, missing=15))
        data['visits'][2]['running'] = False
        with self.assertRaisesRegex(ValueError, 'wrong_running_target'):
            archive(data, method='testRunningSidebarSwitch')

    def test_per_visit_stage_peaks_exclude_first_and_unsupported_values(self):
        data = visits(3)
        start = data['visits'][2]['accepted']
        frames = [dict(vsync_ns=start+i, total_ns=60_000_000, first=int(i == 2), drops=0,
                       gpu_ns=-1, draw_ns=draw*1_000_000, delay_ns=(9-i)*1_000_000)
                  for i, draw in enumerate([3, 6, 33])]
        peaks = summarize(data, frames, {}, 'testShortHistory')['peaks_ms']
        self.assertEqual(peaks['max_gpu_ms'], dict(n=0, missing=1))
        self.assertEqual((peaks['max_draw_ms']['max'], peaks['max_delay_ms']['max']), (6, 9))

    def test_median_and_nearest_rank(self):
        self.assertEqual(stats(range(1, 31), 31), dict(n=30, missing=1, p50=15.5, p95=29, max=30))


class DrawOrderTests(unittest.TestCase):
    def test_installed_expansion_and_first_indexed_row_do_not_impute_later_draw(self):
        data = trials()
        v = data['visits'][6]
        v.update(installed_turns=50, first_indexed=True)
        del v['filled_draw']
        arm = archive(data, method='testDeferredDrawOrder')['arms'][v['arm']]
        self.assertEqual((arm['counts']['installed_expansion'], arm['counts']['first_indexed']), (1, 1))
        self.assertEqual(arm['counts']['first_indexed_missing'], 29)
        self.assertEqual(arm['ms']['expanded_to_after_expanded_draw'], dict(n=0, missing=30))
        self.assertEqual(arm['ms']['accepted_to_filled_draw']['missing'], 1)
        v['after_expanded_draw'] = v['expanded'] - 1
        with self.assertRaisesRegex(ValueError, 'early_post_draw'):
            archive(data, method='testDeferredDrawOrder')

    def test_three_arms_in_one_capture(self):
        r = archive(trials(), method='testDeferredDrawOrder')
        self.assertTrue(r['complete'])
        self.assertEqual(r['frames'], dict(regular=90, capture_drops=1, geometry_drops=0))
        for key in ('NATURAL', 'LATE_WINDOW', 'LATE_INDEX'):
            arm = r['arms'][key]
            self.assertEqual((arm['warmups'], arm['attempted']), (2, 30))
            self.assertEqual(arm['counts']['expansion_by_list_draw'], 30 if key == 'NATURAL' else 0)
            self.assertEqual(arm['counts']['index_by_list_draw'], 0 if key == 'LATE_INDEX' else 30)
            self.assertNotIn('capture_drops', arm['frames'])
        self.assertEqual(r['arms']['LATE_INDEX']['counts']['gap_px_above_threshold'], 30)
        self.assertEqual(r['paired_ms']['LATE_INDEX_minus_LATE_WINDOW']['accepted_to_list_draw']['p50'], 400)

    def test_incomplete_pair_keeps_its_slot_and_does_not_impute_fill(self):
        data = trials()
        data['visits'][6].pop('filled_draw')
        data['visits'][6]['gap_px'] = None
        data['visits'][7]['verified'] = False
        # Ordinals 6/8 are the same target. Reducing the window arm increases index minus window.
        data['visits'][6]['list_draw'] -= 20_000_000
        data['visits'][9]['list_draw'] -= 500_000_000  # missing peer at 7; never pair with the next block
        r = archive(data, method='testDeferredDrawOrder')
        self.assertFalse(r['complete'])
        diff = r['paired_ms']['LATE_INDEX_minus_LATE_WINDOW']
        self.assertEqual(diff['accepted_to_list_draw']['n'], 29)
        self.assertEqual(diff['accepted_to_list_draw']['max'], 420)
        self.assertEqual(diff['accepted_to_list_draw']['faster'], 0)
        self.assertEqual(diff['accepted_to_filled_draw']['missing'], 2)
        self.assertEqual(r['arms']['LATE_WINDOW']['counts']['gap_px_missing'], 2)

    def test_reject_mixed_tokens_arms_early_reads_and_missing_expansion(self):
        for i, key, value in ((6, 'switch', 9), (6, 'arm', 'NATURAL'), (7, 'warmup', True),
                              (6, 'window_start', 7_015_000_000), (8, 'index_start', 9_015_000_000),
                              (10, 'remaining', 48), (6, 'draw_number', 2), (8, 'filled_draw', 1)):
            data = trials()
            data['visits'][i][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                archive(data, method='testDeferredDrawOrder')

    def test_reader_that_was_already_late_is_not_counted_as_paused(self):
        data = trials()
        v = data['visits'][6]
        v['window_request'] = v['owner_draw']
        r = archive(data, method='testDeferredDrawOrder')
        self.assertEqual(r['arms']['LATE_WINDOW']['counts']['requested_before_owner_draw'], 29)
