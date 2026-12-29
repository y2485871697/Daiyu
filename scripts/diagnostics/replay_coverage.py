"""Cross-check the default synthetic DB replay's independent streams, not its UI score."""
import json
from pathlib import Path
import sys


def require(value, reason):
    if not value:
        raise ValueError(reason)


def check(stages, motion, meta, lanes, workflow):
    def group(name):
        return [r for r in stages if r['stage'] == name]

    def once(stage):
        rows = group(stage)
        require(len(rows) == 1, 'missing_or_duplicate_' + stage)
        return rows[0]

    def events(name, rows=motion):
        return [r for r in rows if r['kind'] == name]

    require(lanes in (5, 10, 15, 20) and (workflow or lanes == 5), 'invalid_lane_count')
    require(meta['synthetic_data'] is True and meta['production_delivery'] is False and
            meta['collector_overflow_count'] == 0 and meta['framework_dropped_reports'] == 0, 'frame_collection_incomplete')
    env = meta['environment']
    require(env['rich'] is True and env['lanes'] == lanes and env['workflow'] is workflow, 'unexpected_environment')
    count = once('end')['count']
    require(count >= lanes and once('begin')['count'] == lanes and once('persisted')['count'] == lanes, 'incomplete_run')
    visits = [(i, i % lanes) for i in range(count)]
    switches = list(range(1, count + 1))
    require([s['count'] for s in group('switch')] == switches, 'switch_coverage')
    phases = [r for r in events('switch_stage') if r['phase'] in ('click', 'first_draw')]
    require([(r['switch'], r['phase']) for r in phases] ==
            [(n, p) for n in switches for p in ('click', 'first_draw')], 'first_draw_coverage')
    require(all(0 <= r['ms'] < 12_000 for r in phases if r['phase'] == 'first_draw'), 'first_draw_deadline')
    draws = events('switch_draw')
    clocks = ('start_ns', 'draw_ns', 'end_ns')
    def stamps(rows):
        return [tuple(r[k] for k in clocks) for r in rows]
    require(len(draws) == count and stamps(draws) == stamps(events('switch_draw', env['motion'])) and
            all(start <= draw <= end for start, draw, end in stamps(draws)) and
            all(a['end_ns'] <= b['start_ns'] for a, b in zip(draws, draws[1:])), 'draw_interval_coverage')
    if workflow:
        paint = group('workflow_paint')
        require(paint == env['workflow_paint'], 'workflow_header_mismatch')
        for rows in (paint, events('workflow_wait')):
            require([(r['visit'], r['lane']) for r in rows] == visits, 'workflow_visit_coverage')
        require([r['lane'] for r in group('workflow_source')] == list(range(lanes)), 'source_coverage')
    usage = group('visit_heap')
    require([(r['visit'], r['lane']) for r in usage] == visits, 'heap_visit_coverage')
    require(all(r['samples'] > 2 and 0 < r['min_bytes'] <= r['max_bytes'] for r in usage), 'heap_range_missing')
    # Zero observed collection edges is valid. It must not create a fictitious
    # post-collection minimum (or be confused with an uninstrumented visit).
    gc_fields = ('gc_low_bytes', 'gc_last_bytes', 'gc_last_committed')
    for row in usage:
        windows = row['gc_windows']
        require(type(windows) is int and 0 <= windows < row['samples'], 'invalid_collection_count')
        if windows:
            require(row['min_bytes'] <= row['gc_low_bytes'] <= row['gc_last_bytes'] <= row['max_bytes'] and
                    row['gc_last_bytes'] <= row['gc_last_committed'], 'invalid_collection_range')
        else:
            require(not any(k in row for k in gc_fields), 'unobserved_collection_sample')
    live = once('live_heap')
    require(live['count'] > 2 and live['used'] > 0, 'live_heap_missing')
    require(env['resend']['live_peak'] == live['used'] and env['resend']['live_samples'] == live['count'], 'heap_header_mismatch')
    edges = [once(name) for name in ('begin', 'end', 'before_report', 'after_report', 'owners_drained', 'persisted', 'fixture_closed')]
    require(all(a['ns'] < b['ns'] for a, b in zip(edges, edges[1:])), 'heap_phase_order')
    require(all(r['used'] > 0 and r['committed'] > 0 and r['native_allocated'] >= 0 for r in edges), 'heap_phase_missing')
    # The report is frozen before drain. A declared trace must arrive independently,
    # exactly once, including the final verification of every stopped owner.
    if env.get('drain_trace') is True:
        stop, wait, read, whole = [once(s) for s in ('stop_requests', 'drain_wait', 'persist_read', 'stop_through_read_heap')]
        require(once('after_report')['ns'] < stop['ns'] <= once('owners_drained')['ns'] <= wait['ns'] <
                once('persisted')['ns'] <= read['ns'] < once('fixture_closed')['ns'], 'drain_phase_order')
        require([r['verified_rows'] for r in (stop, wait, read)] == [0, 0, lanes], 'drain_row_coverage')
        require(all(r['samples'] >= 2 and 0 < r['min_bytes'] <= r['max_bytes'] == r['used']
                    for r in (stop, wait, read)), 'drain_phase_missing')
        require(whole['drain_samples'] >= 2 and whole['drain_peak'] > 0 and
                whole['used'] == max(whole['drain_peak'], stop['used'], wait['used'], read['used']), 'drain_heap_mismatch')
    # The live sampler stops before serialization, owner drain and persistence.
    # Include every observed Java-heap sample, not just the mandatory boundaries.
    # Committed heap, native allocations and cumulative allocations are not usage.
    samples = [row for row in stages if 'used' in row]
    require(all(type(row['used']) is int and row['used'] > 0 for row in samples), 'invalid_stage_heap')
    high = max(samples, key=lambda row: row['used'])
    live_peak = max(live['used'], max(r['max_bytes'] for r in usage))
    peak = max(live_peak, high['used'])
    print('synthetic_replay_coverage', lanes, count, 'live_sampled_peak_bytes', live_peak,
          'phase_used_bytes', [r['used'] for r in edges], 'stage_peak', high['stage'],
          'stage_peak_bytes', high['used'], 'whole_sampled_peak_bytes', peak)
    budget = 350 * 1024 * 1024
    require(live_peak <= budget, 'live_heap_over_budget')
    require(peak <= budget, 'stage_heap_over_budget')


def check_motion_work(meta, frames):
    """Verify selection against raw rows; this is not a performance verdict."""
    env = meta['environment']
    require(meta['synthetic_data'] is True and meta['business_acceptance'] is False and
            meta['production_delivery'] is False and env['lanes'] == 5 and env['rich'] is True and
            env['workflow'] is True and env['expanded'] is False and env['send_pressure'] is False and
            env.get('archive_load') is None and env.get('visit_plan') is None, 'unexpected_motion_work_scope')
    work = env.get('slow_frame_work')
    require(work and work['schema'] in ('daiyu.synthetic.motion_work.v1', 'daiyu.synthetic.motion_work.v2') and
            work['heap_acceptance'] is False and work['span_count'] > 0, 'motion_work_missing')
    has_gaps = work['schema'] == 'daiyu.synthetic.motion_work.v2'
    gaps = []
    if has_gaps:
        gaps = work['workflow_capture_gaps_ns']
        waves = [(r['start_ns'], r['end_ns']) for r in env['motion'] if r['kind'] == 'workflow_live']
        require(isinstance(gaps, list) and 0 < len(gaps) == len(waves) <= 16, 'missing_workflow_capture_gaps')
        last_end = 0
        for gap, (wave_start, wave_end) in zip(gaps, waves):
            require(isinstance(gap, list) and len(gap) == 2 and all(type(t) is int for t in gap) and
                    wave_start <= gap[0] < gap[1] <= wave_end and last_end <= gap[0], 'invalid_workflow_capture_gap')
            last_end = gap[1]
    require(len(frames) == meta['frame_count'] and all(r['type'] == 'frame' and r['index'] == i
            for i, r in enumerate(frames)), 'motion_work_raw_rows')
    start_metric = meta['metric_names'].index('intended_vsync_timestamp_ns')
    total_metric = meta['metric_names'].index('total_duration_ns')
    clock_metrics = [meta['metric_names'].index(key + '_ns') for key in
                     ('unknown_delay', 'input_handling', 'animation', 'layout_measure', 'draw')] if has_gaps else []
    slow = [(i, r['metrics'][start_metric], r['metrics'][total_metric]) for i, r in enumerate(frames)
            if r['metrics'][total_metric] > 32_000_000]
    expected = {}
    missing_release = 0
    for motion, row in enumerate(env['motion']):
        kind, start, end = row['kind'], row['start_ns'], row['end_ns']
        release = kind in ('child_swipe', 'release')
        if release:
            if row.get('release_evidence_missing') is True:
                require('drag_ns' not in row and 'release_ns' not in row, 'ambiguous_release_evidence')
                missing_release += 1
                continue
            down, up = row['drag_ns'], row['release_ns']
            require(start <= down < up < end, 'invalid_release_evidence')
        candidates = {}
        for index, vsync, total in slow:
            if vsync < 0 or vsync >= end:
                continue
            if release:
                band = ('after_release' if vsync >= up else 'crosses_release' if vsync + total >= up
                        else 'drag' if vsync >= down else None)
                boundary = up
            elif kind in ('settings_enter', 'child_enter'):
                band = 'entry' if vsync + total >= start else None
                boundary = start
            else:
                band = ('window' if vsync >= start and kind in
                        ('drawer_enter', 'drawer_exit', 'switch_draw', 'long_older', 'long_newer') else None)
                boundary = start
            if band is not None and (band not in candidates or total > candidates[band][0]):
                candidates[band] = (total, index, vsync < boundary)
        expected.update({(motion, band): (i, before) for band, (_, i, before) in candidates.items()})
    actual = {}
    captured = 0
    for row in work['peaks']:
        key = (row['motion_index'], row['band'])
        require(key not in actual, 'duplicate_motion_work_peak')
        actual[key] = (row['frame_index'], row['starts_before_boundary'])
        status = row['work_status']
        statuses = ('captured', 'trace_truncated', 'ui_bounds_unavailable', 'outside_capture')
        require(status in statuses or (has_gaps and status == 'workflow_gap'), 'invalid_motion_work_status')
        if has_gaps and status in ('captured', 'trace_truncated', 'workflow_gap'):
            frame_index = row['frame_index']
            require(type(frame_index) is int and 0 <= frame_index < len(frames), 'invalid_motion_work_frame')
            metrics = frames[frame_index]['metrics']
            intended, total = metrics[start_metric], metrics[total_metric]
            timing = [metrics[i] for i in clock_metrics]
            first = intended + timing[0]
            end = intended + sum(timing)
            require(all(t >= 0 for t in timing) and intended >= 0 and first < end <= intended + total and
                    first == row['estimated_input_ns'] and end == row['estimated_draw_end_ns'], 'motion_work_ui_bounds')
            def touches_gap(a, b):
                return a < b and any(a < y and x < b for x, y in gaps)
            before_gap, ui_gap = touches_gap(intended, first), touches_gap(first, end)
            require((before_gap or ui_gap) == (status == 'workflow_gap'), 'motion_work_gap_status')
            before, ui = row['before_ui_overlap'], row['in_ui_overlap']
            require((not before_gap or before is None) and (not ui_gap or ui is None), 'workflow_gap_reported_as_work')
            if status == 'trace_truncated':
                require(before is None or ui is None, 'truncated_motion_work_has_no_missing_slice')
        if status == 'captured':
            require(all(isinstance(row[k], dict) for k in ('before_ui_overlap', 'in_ui_overlap')),
                    'missing_motion_work_slices')
            captured += 1
    print('synthetic_motion_work', 'peaks', len(actual), 'captured', captured, 'release_missing', missing_release,
          'omitted_spans', work['omitted_spans'], 'workflow_gaps', len(gaps), 'heap_acceptance', False)
    require(actual == expected, 'motion_work_peak_mismatch')
    require(captured > 0, 'motion_work_not_observed')


def main(folder, lanes, workflow, frame_work='false'):
    root = Path(folder)
    def read(name):
        with (root / name).open(encoding='utf-8') as stream:
            return [json.loads(line) for line in stream]
    report, = [f for f in root.glob('*.jsonl') if f.name not in ('stages.jsonl', 'motion.jsonl')]
    with report.open(encoding='utf-8') as f:
        meta = json.loads(next(f))
        require(frame_work in ('true', 'false'), 'unexpected_motion_work_flag')
        if frame_work == 'true':
            check_motion_work(meta, [json.loads(line) for line in f])
    require(workflow in ('true', 'false'), 'unexpected_workflow_flag')
    check(read('stages.jsonl'), read('motion.jsonl'), meta, int(lanes), workflow == 'true')


if __name__ == '__main__':
    main(*sys.argv[1:])
