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


def main(folder, lanes, workflow):
    root = Path(folder)
    def read(name):
        with (root / name).open(encoding='utf-8') as stream:
            return [json.loads(line) for line in stream]
    report, = [f for f in root.glob('*.jsonl') if f.name not in ('stages.jsonl', 'motion.jsonl')]
    with report.open(encoding='utf-8') as f:
        meta = json.loads(next(f))
    require(workflow in ('true', 'false'), 'unexpected_workflow_flag')
    check(read('stages.jsonl'), read('motion.jsonl'), meta, int(lanes), workflow == 'true')


if __name__ == '__main__':
    main(*sys.argv[1:])
