"""Isolated synthetic probe only. Never substitute app/expected frames for presentation."""
import csv
import json
from pathlib import Path
import sys
from perfetto.trace_processor import TraceProcessor

root = Path(sys.argv[1])
with (root / 'visual-diagnostics/motion/phases.csv').open() as src:
    phases = list(csv.DictReader(src))
with TraceProcessor(trace=str(root / 'motion.perfetto-trace')) as tp:
    # System.nanoTime() uses CLOCK_MONOTONIC, while trace ts uses BOOTTIME.
    offsets = [r.delta for r in tp.query('SELECT ts - clock_value AS delta FROM clock_snapshot WHERE clock_id=3')]
    if not offsets or max(offsets) - min(offsets) > 1_000_000:
        raise ValueError('Missing or unstable monotonic/trace alignment')
    offset = sorted(offsets)[len(offsets) // 2]
    rows = list(tp.query('''
        WITH actual AS (
          SELECT f.*, p.name AS proc FROM actual_frame_timeline_slice f
          JOIN process p USING(upid)
        ), displays AS (
          SELECT display_frame_token, min(ts+dur) AS presented
          FROM actual WHERE proc GLOB '*surfaceflinger' AND dur > 0
          AND present_type IN ('On-time Present','Late Present','Early Present')
          GROUP BY display_frame_token HAVING count(*)=1
        )
        SELECT a.ts AS start, a.display_frame_token AS token, a.surface_frame_token AS surface,
               a.present_type AS kind, a.jank_type AS jank, d.presented AS present
        FROM actual a LEFT JOIN displays d USING(display_frame_token)
        WHERE a.proc='app.daiyu.android' AND a.layer_name LIKE '%MainActivity%'
        ORDER BY a.ts
    '''))
    with (root / 'timeline.csv').open('w') as out:
        log = csv.writer(out)
        log.writerow(['start_ns', 'display_token', 'surface_token', 'type', 'jank', 'sf_present_ns'])
        for r in rows:
            log.writerow([r.start-offset, r.token, r.surface, r.kind, r.jank,
                          r.present-offset if r.present is not None else ''])
# Report boundary gaps separately: grouping solely by frame start misses a
# long layout that straddles UP. Neither metric identifies the pixels changed.
visible = sorted((r.start, r.present) for r in rows if r.present is not None and r.present >= r.start
                 and r.kind in ('On-time Present', 'Late Present', 'Early Present'))
results = {}
for first, last in zip(phases, phases[1:]):
    start, end = (int(p['start_ns']) + offset for p in (first, last))
    selected = [r for r in rows if start <= r.start < end]
    observed = [r for r in selected if r.present is not None and r.present >= r.start
                and r.kind in ('On-time Present', 'Late Present', 'Early Present')]
    timestamps = sorted(set(r.present for r in observed))
    prior = max((ts for begin, ts in visible if begin < start), default=None)
    first_present = timestamps[0] if timestamps else None
    results[first['phase']] = dict(surface_rows=len(selected), presented=len(timestamps),
        first_matched_ms=(first_present-start)/1e6 if first_present is not None else None,
        handoff_gap_ms=(first_present-prior)/1e6 if first['phase'].endswith('_up') and
            prior is not None and first_present is not None and first_present >= prior else None,
        unmatched_or_dropped=len(selected)-len(observed), late=sum(r.kind=='Late Present' for r in observed),
        max_present_gap_ms=max(((b-a)/1e6 for a,b in zip(timestamps,timestamps[1:])), default=None))
(root / 'timeline.json').write_text(json.dumps(dict(clock_offset_ns=offset, phases=results), indent=2))
modes = ['', 'retained_'] if 'retained_attach' in results else ['']
for mode in modes:
    for i in range(3):
        for phase in ('older', 'newer', 'enter', 'cancel', 'back'):
            name = f'{mode}{phase}{i}'
            if not results.get(name, {}).get('presented'):
                raise ValueError(f'No matched SurfaceFlinger data: {name}')
            if phase in ('cancel', 'back') and results.get(name + '_up', {}).get('handoff_gap_ms') is None:
                raise ValueError(f'No matched SurfaceFlinger handoff: {name}_up')
