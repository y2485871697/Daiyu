"""Isolated synthetic probe only. Never substitute app/expected frames for presentation."""
from collections import Counter
import csv
import json
from pathlib import Path
import sys
from perfetto.trace_processor import TraceProcessor

root = Path(sys.argv[1])
with (root / 'visual-diagnostics/motion/phases.csv').open() as src:
    phases = list(csv.DictReader(src))
with (root / 'visual-diagnostics/motion/frames.csv').open() as src:
    frames = list(csv.DictReader(src))
# Do not match by nearest timestamp: blocked UI threads can skip multiple VSyncs.
windows = {int(f['surface_token']): f for f in frames if int(f.get('surface_token', -1)) > 0}
window_counts = Counter(int(f.get('surface_token', -1)) for f in frames)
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
          SELECT display_frame_token, count(*) AS candidates,
                 CASE WHEN count(*)=1 THEN min(ts+dur) END AS presented
          FROM actual WHERE proc GLOB '*surfaceflinger' AND dur > 0
          AND present_type IN ('On-time Present','Late Present','Early Present')
          GROUP BY display_frame_token
        )
        SELECT a.ts AS start, a.display_frame_token AS token, a.surface_frame_token AS surface,
               a.present_type AS kind, a.jank_type AS jank, d.presented AS present,
               coalesce(d.candidates,0) AS matches
        FROM actual a LEFT JOIN displays d USING(display_frame_token)
        WHERE a.proc='app.daiyu.android' AND a.layer_name LIKE '%MainActivity%'
        ORDER BY a.ts
    '''))
    # Separate observations. Do not guess a frame token from a nearby slice or
    # sum nested durations. Export only fixed slice families, never raw labels.
    with (root / 'render-spans.csv').open('w') as out:
        log = csv.writer(out)
        log.writerow(['start_ns', 'end_ns', 'thread', 'depth', 'family'])
        for span in tp.query("""
            SELECT s.ts AS begin_ns, s.dur AS length_ns, s.depth AS level,
                   CASE WHEN t.tid=p.pid THEN 'main' ELSE 'render' END AS lane,
                   CASE WHEN s.name GLOB 'DrawFrame*' THEN 'DrawFrame'
                        WHEN s.name GLOB 'Choreographer#doFrame*' THEN 'doFrame'
                        WHEN s.name GLOB '*dequeueBuffer*' THEN 'dequeue'
                        WHEN s.name GLOB '*queueBuffer*' THEN 'queue'
                        WHEN s.name GLOB '*eglSwapBuffers*' THEN 'swap'
                        WHEN s.name GLOB '*[Ff]ence*' THEN 'fence'
                        WHEN s.name GLOB '*[Uu]pload*' THEN 'upload'
                        WHEN s.name GLOB '*[Ff]lush*' THEN 'flush'
                        WHEN s.name GLOB '*[Ss]ync*' THEN 'sync'
                        ELSE 'other' END AS family
            FROM slice s JOIN thread_track tr ON tr.id=s.track_id
            JOIN thread t ON t.utid=tr.utid JOIN process p ON p.upid=t.upid
            WHERE p.name='app.daiyu.android' AND (t.tid=p.pid OR t.name='RenderThread')
            AND s.dur >= 1000000 ORDER BY s.ts
        """):
            log.writerow([span.begin_ns-offset, span.begin_ns-offset+span.length_ns,
                          span.lane, span.level, span.family])
    surfaces = Counter(r.surface for r in rows)
    fields = ['vsync_ns', 'total', 'delay', 'animation', 'layout', 'draw', 'sync', 'commands', 'swap', 'gpu']
    with (root / 'timeline.csv').open('w') as out:
        log = csv.writer(out)
        log.writerow(['start_ns', 'display_token', 'surface_token', 'type', 'jank', 'sf_present_ns',
                      'sf_candidates', 'surface_rows', 'window_rows', *fields])
        for r in rows:
            window = windows.get(r.surface, {}) if surfaces[r.surface] == window_counts[r.surface] == 1 else {}
            log.writerow([r.start-offset, r.token, r.surface, r.kind, r.jank,
                          r.present-offset if r.present is not None else '', r.matches,
                          surfaces[r.surface], window_counts[r.surface], *(window.get(k, '') for k in fields)])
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
    # Count by actual presentation time too. Include frames already in flight
    # at the marker, exclude presentations in a later phase. Unknown intervals
    # between matched samples are not proof that no image was displayed.
    during = sorted({ts for _, ts in visible if start <= ts < end})
    crossing = sorted({ts for begin, ts in visible if begin < start <= ts < end})
    gaps = [(b-a, a, b) for a, b in zip(during, during[1:])]
    longest = max(gaps, default=None)
    results[first['phase']] = dict(
        first_present_after_marker_ms=(during[0]-start)/1e6 if during else None,
        crossing_present_ms=[(ts-start)/1e6 for ts in crossing],
        largest_observed_interval_ms=[(ts-start)/1e6 for ts in longest[1:]] if longest else None,
        unique_window_links=sum(r.surface in windows and surfaces[r.surface] == window_counts[r.surface] == 1
                                for r in selected),
        missing_display=sum(r.matches == 0 for r in selected),
        ambiguous_display=sum(r.matches > 1 for r in selected),
        surface_rows=len(selected), presented=len(timestamps),
        first_matched_ms=(first_present-start)/1e6 if first_present is not None else None,
        handoff_gap_ms=(first_present-prior)/1e6 if first['phase'].endswith('_up') and
            prior is not None and first_present is not None and first_present >= prior else None,
        unmatched_or_dropped=len(selected)-len(observed), late=sum(r.kind=='Late Present' for r in observed),
        max_present_gap_ms=max(((b-a)/1e6 for a,b in zip(timestamps,timestamps[1:])), default=None))
(root / 'timeline.json').write_text(json.dumps(dict(clock_offset_ns=offset, phases=results), indent=2))
if frames and 'surface_token' in frames[0] and not any(r['unique_window_links'] for r in results.values()):
    raise ValueError('No unambiguous window/SurfaceFrame token link')
modes = ['', 'retained_'] if 'retained_attach' in results else ['']
for mode in modes:
    for i in range(3):
        for phase in ('older', 'newer', 'enter', 'cancel', 'back'):
            name = f'{mode}{phase}{i}'
            if not results.get(name, {}).get('presented'):
                raise ValueError(f'No matched SurfaceFlinger data: {name}')
            if phase in ('cancel', 'back') and results.get(name + '_up', {}).get('handoff_gap_ms') is None:
                raise ValueError(f'No matched SurfaceFlinger handoff: {name}_up')
