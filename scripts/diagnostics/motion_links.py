"""Independent window, rendering and presentation evidence, keyed only by VSync id."""
from collections import defaultdict
import csv


def index(rows, column):
    result = defaultdict(list)
    for row in rows:
        key = int(row[column] or -1)
        if key > 0:
            result[key].append(row)
    return result


def links(frames, reports, timeline, spans):
    windows = index(frames, 'surface_token')
    reported = index(reports, 'surface_token')
    surfaces = index(timeline, 'surface_token')
    draws = index((s for s in spans if s['thread'] == 'render' and s['family'] == 'DrawFrame'), 'draw_token')
    for w in frames:
        key = int(w['surface_token'] or -1)
        unambiguous = len(windows[key]) == 1
        sf = listener = render_start = render_end = None
        if unambiguous and len(reported[key]) == 1:
            ts = int(reported[key][0]['present_ns'])
            if ts >= int(w['vsync_ns']) > 0:
                listener = ts
        if unambiguous and len(surfaces[key]) == 1:
            r = surfaces[key][0]
            if (r['type'] in ('On-time Present', 'Late Present', 'Early Present') and
                    int(r['sf_candidates']) == 1 and r['sf_present_ns'] and
                    int(r['sf_present_ns']) >= int(r['start_ns']) > 0 and
                    int(r['sf_present_ns']) >= int(w['vsync_ns']) > 0):
                sf = int(r['sf_present_ns'])
        if unambiguous and len(draws[key]) == 1:
            d = draws[key][0]
            render_start, render_end = int(d['start_ns']), int(d['end_ns'])
        # Do not merge reports or use one to fill in the other. A listener may
        # omit frames; a DrawFrame span may have fallen below the export filter.
        yield dict(surface_token=key, vsync_ns=w['vsync_ns'], total_ns=w['total'],
                   windows=len(windows[key]), draw_spans=len(draws[key]), surface_rows=len(surfaces[key]),
                   reports=len(reported[key]), render_start_ns=render_start, render_end_ns=render_end,
                   sf_present_ns=sf, listener_present_ns=listener)


def in_phase_presentations(rows, start_ns, end_ns):
    """An exact window/display pair, both observed while the finger is down.

    Cross-boundary frames are still in the raw exports; don't let an unrelated
    token or a presentation after release satisfy a missing drag segment.
    """
    return sorted({r['sf_present_ns'] for r in rows if r['sf_present_ns'] is not None
                   and start_ns <= int(r['vsync_ns']) <= r['sf_present_ns'] < end_ns})


def drag_phases(visits, control=None):
    """Use exactly the two warmups and 64 DOWN/UP intervals, never their settle gaps."""
    if len(visits) != 66:
        raise ValueError('incomplete drag replay')
    phases = []
    total = 0
    end = 0
    for n, v in enumerate(visits):
        start, up = int(v['start']), int(v['up'])
        if (v['ordinal'] != n or v['warmup'] is not (n < 2) or v['verified'] is not True or
                start <= end or up <= start):
            raise ValueError(f'invalid drag segment: {n}')
        end = up
        if n < 2:
            continue
        total += up - start
        phases.extend((dict(phase=f'drag{n}', start_ns=start), dict(phase=f'after{n}', start_ns=up)))
    if total < 30_000_000_000:
        raise ValueError('less than 30s of actual finger travel')
    if control is not None:
        begin, stop = int(control['start_ns']), int(control['end_ns'])
        if begin <= end or stop - begin < 30_000_000_000 or control['hardware'] is not True:
            raise ValueError('invalid independent drawing control')
        phases.extend((dict(phase='control', start_ns=begin), dict(phase='done', start_ns=stop)))
    return phases


def export(root, frames, *, allow_missing_listener=False):
    def read(path):
        with path.open() as src:
            return list(csv.DictReader(src))
    source = root / 'visual-diagnostics/motion/surface-reports.csv'
    if not source.is_file() and not allow_missing_listener:  # Old immutable APK without the listener.
        return []
    rows = list(links(frames, read(source) if source.is_file() else [], read(root / 'timeline.csv'), read(root / 'render-spans.csv')))
    if rows:
        with (root / 'window-links.csv').open('w', newline='') as out:
            writer = csv.DictWriter(out, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    return rows
