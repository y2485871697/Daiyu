from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts/diagnostics'))
from motion_links import links, drag_phases, in_phase_presentations


class MotionLinksTest(unittest.TestCase):
    def setUp(self):
        self.w = dict(surface_token='5', vsync_ns='50', total='35')
        self.report = dict(surface_token='5', present_ns='112')
        self.sf = dict(surface_token='5', sf_present_ns='111', sf_candidates='1', type='Late Present', start_ns='64')
        self.rt = dict(draw_token='5', thread='render', family='DrawFrame', start_ns='65', end_ns='100')

    def test_drag_requires_the_same_window_and_presented_frame_in_segment(self):
        def observed(frames, timeline):
            return in_phase_presentations(links(frames, [self.report], timeline, [self.rt]), 50, 112)
        self.assertEqual([111], observed([self.w], [self.sf]))
        self.assertEqual([], observed([self.w], [dict(self.sf, type='Dropped Frame'),
                                                 dict(self.sf, surface_token='9')]))
        self.assertEqual([], observed([self.w], [self.sf, self.sf]))
        self.assertEqual([], observed([self.w], [dict(self.sf, sf_present_ns='112')]))
        self.assertEqual([], observed([dict(self.w, vsync_ns='49')], [self.sf]))
        row, = links([dict(self.w, vsync_ns='120')], [], [self.sf], [])
        self.assertIsNone(row['sf_present_ns'])

    def test_drag_never_counts_warmup_gaps_or_control(self):
        rows = [dict(ordinal=i, warmup=i < 2, verified=True,
                     start=i * 10**9 + 1, up=i * 10**9 + 500_000_001) for i in range(66)]
        control = dict(start_ns=67 * 10**9, end_ns=97 * 10**9, hardware=True)
        phases = drag_phases(rows, control)
        self.assertEqual(130, len(phases))
        self.assertEqual(['drag2', 'after2', 'drag3'], [p['phase'] for p in phases[:3]])
        self.assertEqual(['drag65', 'after65', 'control', 'done'], [p['phase'] for p in phases[-4:]])
        for invalid in [rows[:-1], [dict(r, up=r['up'] - 100_000_000) for r in rows],
                        rows[:-1] + [dict(rows[-1], start=1)], rows[:-1] + [dict(rows[-1], verified=False)],
                        rows[:-1] + [dict(rows[-1], warmup=True)]]:
            with self.assertRaises(ValueError):
                drag_phases(invalid, control)
        with self.assertRaises(ValueError):
            drag_phases(rows, dict(control, start_ns=64 * 10**9))

    def test_missing_display_does_not_remove_independent_listener_or_hwui(self):
        row, = links([self.w], [self.report], [dict(self.sf, sf_candidates='0')], [self.rt])
        self.assertIsNone(row['sf_present_ns'])
        self.assertEqual(112, row['listener_present_ns'])
        self.assertEqual((65, 100), (row['render_start_ns'], row['render_end_ns']))

    def test_repeated_tokens_never_join(self):
        data = [[self.w], [self.report], [self.sf], [self.rt]]
        for i, field in enumerate((None, 'listener_present_ns', 'sf_present_ns', 'render_end_ns')):
            inputs = data.copy()
            inputs[i] = inputs[i] * 2
            for row in links(*inputs):
                for key in ('listener_present_ns', 'sf_present_ns', 'render_end_ns'):
                    self.assertEqual(field in (None, key), row[key] is None)

    def test_absent_invalid_dropped_or_nearby_is_not_a_match(self):
        for sf in (dict(self.sf, type='Dropped Frame'), dict(self.sf, sf_candidates='2'),
                   dict(self.sf, sf_present_ns='43'), dict(self.sf, surface_token='6')):
            for invalid in ('-1', '0', '49'):
                row, = links([self.w], [dict(self.report, present_ns=invalid)], [sf], [dict(self.rt, draw_token='6')])
                for key in ('listener_present_ns', 'sf_present_ns', 'render_start_ns'):
                    self.assertIsNone(row[key])

    def test_no_report_does_not_substitute_a_surface_or_window(self):
        row, = links([self.w], [], [self.sf], [])
        self.assertIsNone(row['listener_present_ns'])
        self.assertIsNone(row['render_end_ns'])
        self.assertEqual(111, row['sf_present_ns'])
