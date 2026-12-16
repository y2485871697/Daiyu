import json
from datetime import datetime
import unittest

from scripts.acceptance.frame_gc_overlap import correlate, main_waits, union_ms


DATE = datetime.fromisoformat('2026-01-01T00:00:00+08:00')
GFX = 'Uptime: 5000 Realtime: 5200\n** Graphics info for pid 51 [app.daiyu.android] **\nStats since: 1000000000ns'
WAIT = '12-31 23:59:59.990 51 51 I app: WaitForGcToComplete blocked Alloc on Background for 55.0ms'


def fixture():
    observed = round(DATE.timestamp() * 1000)
    markers = [dict(kind='chat_geometry', at_ns=(4900 + i) * 1000000, time_ms=observed - 100 + i)
               for i in range(10)]
    group = dict(window='main', page='chat/chat-scroll=scroll/private', frame_count=3,
                 first_draw_frames=0, callback_drops=2, start_vsync_ns=4900000000,
                 frames=[[0, 100000], [40000, 50000], [95000, 16000]])
    return markers + [dict(group, window='dialog'), dict(kind='main_slow_stack'), group]


class FrameGCOverlapTest(unittest.TestCase):
    def test_filters_workers_unrelated_processes_and_nested_text(self):
        lines = [WAIT.replace('51 51', '51 52'), WAIT.replace('51 51', '72 72'),
                 WAIT.replace('blocked Alloc', 'blocked Worker'), WAIT.replace('app: ', 'app: unrelated ')]
        r = correlate(fixture(), lines, GFX, DATE)
        self.assertIsNone(r['main_alloc_waits_ending_in_window'])
        self.assertIsNone(r['ge50_overlap_10ms'])
        self.assertIsNone(r['long_frames'][0]['observed_overlap_ms'])

    def test_changing_year_dedup_overlap_and_no_private_labels(self):
        r = correlate(fixture(), [WAIT, WAIT], GFX, DATE)
        self.assertEqual((r['frames'], r['callback_drops'], r['ge50'], r['ge100']), (3, 2, 2, 1))
        self.assertEqual((r['ge50_overlap_10ms'], r['ge100_overlap_10ms'], r['stable_ge50_overlap_10ms']), (2, 1, 2))
        self.assertEqual(r['main_alloc_waits_ending_in_window'], 1)
        self.assertEqual(r['observed_wait_union_ms'], 55)
        self.assertEqual(r['ge50_by_scene'], {'scroll': 2})
        self.assertNotIn('private', json.dumps(r))
        self.assertEqual(union_ms([(1, 4), (2, 5), (6, 9)], 2, 8), 5)

    def test_microseconds_and_sensitivity_at_threshold(self):
        x = main_waits([WAIT.replace('55.0ms', '55000us')], 51, DATE)
        self.assertEqual(x, main_waits([WAIT.replace('55.0ms', '0.055s')], 51, DATE))
        r = correlate(fixture(), [WAIT.replace('59.990', '59.950')], GFX, DATE)
        self.assertEqual((r['ge50_overlap_10ms'], r['stable_ge50_overlap_10ms']), (2, 1))
        self.assertEqual(r['observed_wait_union_ms'], 50)

    def test_rejects_bad_clocks_duplicates_and_mixed_captures(self):
        rows = fixture()
        with self.assertRaisesRegex(ValueError, 'duplicate_vsync'):
            correlate(rows + [rows[-1]], [WAIT], GFX, DATE)
        with self.assertRaisesRegex(ValueError, 'wrong_capture_time'):
            correlate(rows, [WAIT], GFX, DATE.replace(hour=2))
        with self.assertRaisesRegex(ValueError, 'missing_clock'):
            correlate(rows[7:], [WAIT], GFX, DATE)
        rows[1]['time_ms'] += 7000
        with self.assertRaisesRegex(ValueError, 'unstable_wall_clock'):
            correlate(rows, [WAIT], GFX, DATE)
