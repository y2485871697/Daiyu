"""Offline only. Match application main-window frames against main-thread ART waits."""
import argparse
from collections import Counter
from datetime import datetime, timedelta
import json
from pathlib import Path
import re
from statistics import median


LINE = re.compile(r'^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})\s+(\d+)\s+(\d+)\s+[VDIWEF]\s+[^:]+:\s+(.*)$')
WAIT = re.compile(r'WaitForGcToComplete blocked Alloc on [\w ]+ for (\d+(?:\.\d+)?)(us|ms|s)\b')


def snapshot(gfx):
    # The first block is cumulative for this process, not the subsequent per-window blocks.
    pid = re.search(r'^\*\* Graphics info for pid (\d+) \[app\.daiyu\.android\]', gfx, re.M)
    if not pid:
        raise ValueError('wrong_process')
    def field(label):
        match = re.search('^' + label + r': (\d+)', gfx, re.M)
        if not match:
            raise ValueError('missing_snapshot_field')
        return int(match[1])
    return int(pid[1]), field('Stats since'), field('Uptime') * 1_000_000


def main_waits(lines, pid, anchor):
    # threadtime has no year or time zone. Use the dated, local capture, including across New Year.
    if anchor.utcoffset() is None:
        raise ValueError('missing_timezone')
    events = set()
    for line in lines:
        match = LINE.match(line)
        if not match or int(match[2]) != pid or int(match[3]) != pid:
            continue
        wait = WAIT.match(match[4])
        if not wait:
            continue
        day = next((d for d in (anchor, anchor - timedelta(days=1)) if d.strftime('%m-%d') == match[1][:5]), None)
        if day is None:
            continue
        t = datetime.strptime(match[1][6:], '%H:%M:%S.%f').time()
        end = round(datetime.combine(day.date(), t, anchor.tzinfo).timestamp() * 1000)
        length = float(wait[1]) * {'us': .001, 'ms': 1, 's': 1000}[wait[2]]
        if length > 0:
            events.add((end - length, end))
    return sorted(events)


def union_ms(intervals, start, end):
    # Never double-count intervals that touch/overlap after millisecond timestamp rounding.
    total = 0
    for a, b in intervals:
        if a >= end:
            break
        total += max(0, min(b, end) - max(start, a))
        start = max(start, b)
    return total


def correlate(rows, lines, gfx, anchor):
    pid, since, until = snapshot(gfx)
    offsets, frames = [], []
    drops = first = batches = 0
    for row in rows:
        if row.get('kind') == 'chat_geometry' and type(row.get('time_ms')) is int and type(row.get('at_ns')) is int:
            if since <= row['at_ns'] < until:
                offsets.append(row['time_ms'] - row['at_ns'] / 1e6)
        if row.get('window') != 'main' or 'frame_count' not in row:
            continue
        base = row['start_vsync_ns']
        if not since <= base < until:
            continue
        if len(row['frames']) != row['frame_count'] or row['callback_drops'] < 0:
            raise ValueError('invalid_frame_batch')
        batches += 1
        drops += row['callback_drops']
        first += row['first_draw_frames']
        route = row['page'].split('/')[0]
        scene = 'sidebar' if route == 'chat-sidebar' else 'other' if route != 'chat' else (
            'scroll' if '/chat-scroll=' in row['page'] else 'chat')
        for values in row['frames']:
            offset, duration = values[:2]
            if offset < 0 or duration <= 0:
                raise ValueError('invalid_frame_clock')
            ns = base + offset * 1000
            if ns < until:
                frames.append((ns, duration, scene))
    if len(offsets) < 8 or not frames:
        raise ValueError('missing_clock_or_frames')
    clock = median(offsets)
    if sum(abs(v - clock) <= 2 for v in offsets) < .95 * len(offsets):
        raise ValueError('unstable_wall_clock')
    if abs(until / 1e6 + clock - anchor.timestamp() * 1000) > 5000:
        raise ValueError('wrong_capture_time')
    frames.sort()
    if any(a[0] == b[0] for a, b in zip(frames, frames[1:])):
        raise ValueError('duplicate_vsync')
    # End at the last observed intended vsync, not the uptime of a later unrelated sample.
    lo, hi = (v[0] / 1e6 + clock for v in (frames[0], frames[-1]))
    waits = main_waits(lines, pid, anchor)
    observed = [(a, b) for a, b in waits if lo <= b <= hi]
    observed_overlap = union_ms(waits, lo, hi)
    counters, peaks = Counter(), []
    for ns, us, scene in frames:
        if us < 50_000:
            continue
        counters[scene] += 1
        start = ns / 1e6 + clock
        hits = [union_ms(waits, start + error, start + error + us / 1000) for error in (0, -2, 2)]
        peaks.append(dict(vsync_ns=ns, scene=scene, total_ms=us / 1000,
                          observed_overlap_ms=round(hits[0], 3) if observed else None,
                          stable_10ms=min(hits) >= 10 if observed else None))
    return dict(anchors=len(offsets), batches=batches, frames=len(frames), first_draw_frames=first,
                callback_drops=drops, start_ms=round(lo), end_ms=round(hi),
                ge50=len(peaks), ge100=sum(p['total_ms'] >= 100 for p in peaks), ge50_by_scene=dict(counters),
                main_alloc_waits_ending_in_window=len(observed) if observed else None,
                observed_wait_union_ms=round(observed_overlap, 3) if observed else None,
                ge50_overlap_10ms=sum(p['observed_overlap_ms'] >= 10 for p in peaks) if observed else None,
                ge100_overlap_10ms=sum(p['total_ms'] >= 100 and p['observed_overlap_ms'] >= 10
                                      for p in peaks) if observed else None,
                stable_ge50_overlap_10ms=sum(p['stable_10ms'] for p in peaks) if observed else None,
                long_frames=peaks)


def batches(directory):
    for path in sorted(directory.glob('frames-[0-9].jsonl')):
        with path.open(encoding='utf-8') as f:
            for line in f:
                yield json.loads(line)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ('page_frames', 'threadtime', 'gfxinfo', 'time_file'):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    stamp = datetime.strptime(args.time_file.read_text().splitlines()[0], '%Y-%m-%d %H:%M:%S %z')
    with args.threadtime.open(encoding='utf-8', errors='replace') as log:
        result = correlate(batches(args.page_frames), log, args.gfxinfo.read_text(), stamp)
    print(json.dumps(result, indent=2))
