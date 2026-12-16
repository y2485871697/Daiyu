"""Summarize one single-method sidebar replay artifact without extracting logcat."""
import argparse
import csv
import io
import json
import math
import re
import statistics
import zipfile
from collections import Counter, defaultdict


CLASS = 'app.daiyu.android.SidebarSwitchReplayTest'
ORDER_METHOD = 'testDeferredDrawOrder'
ARMS = ('NATURAL', 'LATE_WINDOW', 'LATE_INDEX')
RUNNING_METHOD = 'testRunningSidebarSwitch'
HANDOFF_METHOD = 'testRunningHandoffPairs'
DEFERRED = {'testShortHistory': 0, 'testDeferredHistory': 48, ORDER_METHOD: 48, RUNNING_METHOD: 0, HANDOFF_METHOD: 0}
ENDPOINTS = ('click', 'accepted', 'published', 'recent', 'list_draw', 'first_draw', 'owner_draw')
INTERVALS = (
    ('accepted', 'recent'), ('recent', 'list_draw'), ('accepted', 'list_draw'),
    ('accepted', 'first_draw'), ('recent', 'placed'), ('placed', 'ready'),
    ('ready', 'list_draw'), ('recent', 'index'), ('recent', 'expanded'),
)
# Preparation may fan out. Never add overlapping durations, even for the same attempt.
SPANS = {
    'history_read': ('recent_read_begin', 'recent_read'),
    'tool_presentation': ('tool_presentation_begin', 'tool_presentation_ready'),
    'thumbnails': ('thumbnails_begin', 'thumbnails_ready'),
    'markdown': ('markdown_begin', 'tool_receipts_begin'),
    'publish': ('publish_begin', 'published'),
}
LINE = re.compile(r'DaiyuChatSwitch: mount=(\d+) switch=(\d+) phase=(\w+) ms=(\d+)\b(.*)')


def require(ok, code):
    if not ok:
        raise ValueError(code)


def stats(values, expected):
    values = sorted(values)
    result = dict(n=len(values), missing=expected - len(values))
    if values:
        result.update(p50=round(statistics.median(values), 3),
                      p95=round(values[math.ceil(.95 * len(values)) - 1], 3),
                      max=round(values[-1], 3))
    return result


def trace(lines):
    groups = defaultdict(list)
    for line in lines:
        match = LINE.search(line)
        if match:
            mount, token, phase, ms, detail = match.groups()
            # Do not copy log text, stacks, tool names or paths to the report.
            attempt = re.search(r'\battempt=(\d+)\b', detail)
            groups[mount, int(token)].append((phase, int(ms), int(attempt[1]) if attempt else None))
    require(len({mount for mount, _ in groups}) <= 1, 'multiple_activity_mounts')
    return {token: events for (_, token), events in groups.items()}


def summarize(data, frames, logs, method):
    visits = data['visits']
    require(type(data['geometry_drops']) is int and data['geometry_drops'] >= 0, 'invalid_drop_count')
    planned = 40 if method == HANDOFF_METHOD else 30
    intervals = INTERVALS
    if method == HANDOFF_METHOD:
        intervals += (('ready', 'handoff'), ('handoff', 'list_draw'))
    require(len(visits) <= planned + 2, 'extra_visits')
    seen = set()
    last = 0
    samples = []
    counts = Counter(dict.fromkeys((
        'verified', 'log_pairs', 'not_published', 'cancelled', 'no_first_draw',
        'missing_first_draw', 'retry_events', 'at_least_200ms', 'post_publish_longer',
        'index_by_list_draw', 'expansion_by_list_draw', 'first_flagged', 'visits_with_regular_frames'), 0))
    stages = defaultdict(list)
    durations = []
    for ordinal, row in enumerate(visits):
        require(row['ordinal'] == ordinal and row['warmup'] is (ordinal < 2), 'unexpected_order')
        token = row.get('switch')
        if token is not None:
            require(type(token) is int and token > 0 and token not in seen, 'ambiguous_switch')
            seen.add(token)
        verified = row.get('verified') is True
        if verified:
            require(token and row.get('open') is True and 'not_published' not in row and
                    row['rows'] == 2 and row['deferred'] == DEFERRED[method], 'wrong_fixture')
            if method in (RUNNING_METHOD, HANDOFF_METHOD):
                require(row.get('running') is (ordinal % 2 == 0) and row.get('draw_number') == 1,
                        'wrong_running_target')
            times = [row[k] for k in ENDPOINTS]
            require(all(type(t) is int for t in times) and times == sorted(times) and times[0] > last,
                    'incoherent_clock')
            last = times[-1]
        if ordinal < 2:
            continue
        events = logs.get(token, [])
        phases = [p for p, _, _ in events]
        counts['verified'] += verified
        counts['log_pairs'] += ('click' in phases and 'first_draw' in phases)
        counts['not_published'] += 'not_published' in phases or 'not_published' in row
        counts['cancelled'] += 'cancelled' in phases
        counts['no_first_draw'] += 'no_first_draw' in phases
        counts['missing_first_draw'] += 'first_draw' not in row
        counts['retry_events'] += phases.count('revision_retry')
        require(not verified or not {'cancelled', 'no_first_draw', 'not_published'}.intersection(phases),
                'contradictory_endpoints')
        require(phases.count('click') <= 1 and phases.count('first_draw') <= 1, 'duplicate_trace')
        if not verified:
            continue
        start, end = row['accepted'], row['list_draw']
        sample = {'ordinal': ordinal}
        for a, b in intervals:
            if a in row and b in row and row[a] <= row[b]:
                sample[f'{a}_to_{b}'] = (row[b] - row[a]) / 1e6
        counts['at_least_200ms'] += end - start >= 200_000_000
        counts['post_publish_longer'] += end - row['recent'] > row['recent'] - start
        counts['index_by_list_draw'] += row.get('index', end + 1) <= end
        counts['expansion_by_list_draw'] += row.get('expanded', end + 1) <= end
        # Only use logged stage pairs from the publishing attempt; attempt 2+ can be absent.
        published = [i for p, _, i in events if p == 'published' and i is not None]
        if len(published) == 1:
            attempt = [(p, t) for p, t, i in events if i == published[0]]
            for key, (a, b) in SPANS.items():
                left = [t for p, t in attempt if p == a]
                right = [t for p, t in attempt if p == b]
                if len(left) == len(right) == 1 and left[0] <= right[0]:
                    sample[key] = right[0] - left[0]
        projection = [t for p, t, _ in events if p == 'visible_projection_ready']
        if len(projection) == 1:
            sample['visible_projection_ready'] = projection[0]
        for key, value in sample.items():
            if key != 'ordinal':
                stages[key].append(value)
        matched = [f for f in frames if start <= f['vsync_ns'] <= end and f['total_ns'] > 0]
        counts['first_flagged'] += sum(f['first'] == 1 for f in matched)
        regular = [f for f in matched if f['first'] == 0]
        counts['visits_with_regular_frames'] += bool(regular)
        durations.extend(f['total_ns'] for f in regular)
        sample['regular_frames'] = len(regular)
        sample['ge50ms'] = sum(f['total_ns'] >= 50_000_000 for f in regular)
        if regular:
            sample['max_frame_ms'] = max(f['total_ns'] for f in regular) / 1e6
            for stage in ('delay', 'animation', 'layout', 'draw', 'gpu'):
                values = [f[stage + '_ns'] for f in regular if f.get(stage + '_ns', -1) >= 0]
                if values:
                    sample['max_' + stage + '_ms'] = max(values) / 1e6
        samples.append(sample)
    measured = max(0, len(visits) - 2)
    keys = [a + '_to_' + b for a, b in intervals] + list(SPANS) + ['visible_projection_ready']
    # Peak of each individual phase per visit, not the components of one
    # arbitrarily selected frame. Exclude missing/unsupported metrics, never sum peaks.
    def peaks(group, n):
        return {k: stats([s[k] for s in group if k in s], n) for k in
                ('max_frame_ms', 'max_delay_ms', 'max_animation_ms', 'max_layout_ms', 'max_draw_ms', 'max_gpu_ms')}

    by_target = {}
    if method in (RUNNING_METHOD, HANDOFF_METHOD):
        for parity, label in enumerate(('running', 'settled')):
            group = [s for s in samples if s['ordinal'] % 2 == parity]
            n = len(visits[2 + parity::2])
            by_target[label] = dict(attempted=n, verified=len(group), peaks_ms=peaks(group, n),
                                    ms={k: stats([s[k] for s in group if k in s], n) for k in keys},
                                    frames=sum(s['regular_frames'] for s in group),
                                    ge50ms=sum(s['ge50ms'] for s in group))
    return dict(method=method, attempted=measured, not_attempted=planned - measured,
                peaks_ms=peaks(samples, measured), by_target=by_target,
                warmups=min(2, len(visits)), counts=dict(counts),
                verified_series=(len(visits) == planned + 2 and all(v.get('verified') is True for v in visits)),
                ms={k: stats(stages[k], measured) for k in keys},
                frames=dict(regular=len(durations), ge50ms=sum(t >= 50_000_000 for t in durations),
                            max_ms=max(durations) / 1e6 if durations else None,
                            capture_drops=sum(f['drops'] for f in frames), geometry_drops=data['geometry_drops']),
                samples=samples)


def compare_order(data, frames, logs):
    """One clock and one process. Keep arms separate, pair by block and direction."""
    visits = data['visits']
    require(len(visits) <= 96, 'extra_order_visits')
    groups = {arm: [] for arm in ARMS}
    seen = set()
    last = 0
    for i, v in enumerate(visits):
        arm = ARMS[(i // 6 + i // 2 % 3) % 3]
        require(v['ordinal'] == i and v['arm'] == arm and v['warmup'] is (i < 6), 'wrong_rotation')
        if 'switch' in v:
            require(v['switch'] not in seen, 'reused_switch')
            seen.add(v['switch'])
        if v.get('verified') is True:
            times = [v[k] for k in ('recent', 'index_request', 'index_start', 'index',
                                    'window_request', 'window_start', 'expanded')]
            require(all(type(t) is int for t in times) and times == sorted(times) and v['click'] > last,
                    'incoherent_reader_clock')
            require(v['expanded_rows'] == 50 and v['remaining'] == 0 and v['draw_number'] == 1,
                    'incomplete_window_or_not_first_draw')
            if arm == 'LATE_INDEX':
                require(v['index_start'] >= v['owner_draw'], 'early_index')
            if arm != 'NATURAL':
                require(v['window_start'] >= v['owner_draw'], 'early_window')
            if 'after_expanded_draw' in v:
                require(v['after_expanded_draw'] >= max(v['expanded'], v['list_draw']), 'early_post_draw')
                if 'filled_draw' in v:
                    require(v['filled_draw'] >= v['after_expanded_draw'], 'fill_before_post_draw')
            if 'filled_draw' in v:
                require(v['filled_draw'] >= max(v['expanded'], v['list_draw']), 'early_filled_draw')
            last = max(v['owner_draw'], v['expanded'], v.get('after_expanded_draw', 0), v.get('filled_draw', 0))
        groups[arm].append(dict(v, ordinal=len(groups[arm])))

    results = {}
    for arm, group in groups.items():
        r = summarize(dict(data, visits=group), frames, logs, ORDER_METHOD)
        measured = [v for v in group[2:] if v.get('verified') is True]
        counts = r['counts']
        # A reader scheduled after the draw never actually waited at the gate.
        if arm != 'NATURAL':
            key = 'index' if arm == 'LATE_INDEX' else 'window'
            counts['requested_before_owner_draw'] = sum(v[key + '_request'] < v['owner_draw'] for v in measured)
        for key, threshold in (('gap_px', 1), ('pending', 0)):
            values = [v[key] for v in measured if type(v.get(key)) is int and v[key] >= 0]
            counts[key + '_missing'] = r['attempted'] - len(values)
            counts[key + '_above_threshold'] = sum(n > threshold for n in values)
        counts['first_indexed'] = sum(v.get('first_indexed') is True for v in measured)
        counts['first_indexed_missing'] = r['attempted'] - sum(type(v.get('first_indexed')) is bool for v in measured)
        counts['installed_expansion'] = sum(v.get('installed_turns', 0) > 2 for v in measured)
        for a, b in (('accepted', 'filled_draw'), ('list_draw', 'filled_draw'),
                     ('expanded', 'after_expanded_draw'),
                     ('index_request', 'index_start'), ('window_request', 'window_start')):
            r['ms'][a + '_to_' + b] = stats([(v[b] - v[a]) / 1e6 for v in measured if b in v], r['attempted'])
        for sample in r['samples']:
            v = group[sample['ordinal']]
            sample['switch'] = v['switch']
            if 'filled_draw' in v:
                sample['accepted_to_filled_draw'] = (v['filled_draw'] - v['accepted']) / 1e6
        # Drop counters cover the whole capture, not a per-arm subset.
        for name in ('capture_drops', 'geometry_drops'):
            del r['frames'][name]
        results[arm] = r

    # Index by planned ordinal, not position among survivors (a visit may be incomplete).
    def by_ordinal(arm):
        return {s['ordinal']: s for s in results[arm]['samples']}
    paired = {}
    for right, left in (('LATE_WINDOW', 'NATURAL'), ('LATE_INDEX', 'LATE_WINDOW'), ('LATE_INDEX', 'NATURAL')):
        x, y = by_ordinal(right), by_ordinal(left)
        differences = {}
        for key in ('accepted_to_list_draw', 'placed_to_ready', 'ready_to_list_draw', 'accepted_to_filled_draw'):
            values = [x[i][key] - y[i][key] for i in x.keys() & y.keys() if key in x[i] and key in y[i]]
            differences[key] = dict(stats(values, 30), faster=sum(v < 0 for v in values))
        paired[right + '_minus_' + left] = differences
    return dict(method=ORDER_METHOD, arms=results, paired_ms=paired,
                verified_series=all(r['verified_series'] for r in results.values()),
                frames=dict(regular=sum(r['frames']['regular'] for r in results.values()),
                            capture_drops=sum(f['drops'] for f in frames), geometry_drops=data['geometry_drops']))


def compare_handoff(data, frames, logs):
    """Intention to treat: keep slower fallbacks, unmatched trials and missing frames visible."""
    visits = data['visits']
    require(len(visits) <= 84, 'extra_handoff_visits')
    groups = {'FRAME': [], 'CURRENT': []}
    seen, last = set(), 0
    for i, v in enumerate(visits):
        arm = ('FRAME', 'CURRENT')[(i // 4 + i // 2) % 2]
        require(v['ordinal'] == i and v['arm'] == arm and v['warmup'] is (i < 4), 'wrong_handoff_rotation')
        if 'switch' in v:
            require(v['switch'] not in seen, 'reused_switch')
            seen.add(v['switch'])
        if v.get('verified') is True:
            times = [v[k] for k in ('recent', 'placed', 'ready', 'handoff', 'list_draw')]
            require(all(type(t) is int for t in times) and times == sorted(times) and v['click'] > last,
                    'incoherent_handoff_clock')
            require(type(v['direct']) is bool and not (arm == 'FRAME' and v['direct']), 'bad_control')
            require(v['streaming'] is (i % 2 == 0) and v['pending'] == 0 and
                    type(v['gap_px']) is int and v['gap_px'] >= 0 and (i % 2 or v['gap_px'] <= 1),
                    'wrong_first_viewport')
            last = max(v['owner_draw'], v['accepted'] + 300_000_000 - 1)
        # Every complete four-visit block contributes B,A in each arm, in that order.
        groups[arm].append(dict(v, ordinal=len(groups[arm]), warmup=i < 4))

    results = {}
    for arm, group in groups.items():
        r = summarize(dict(data, visits=group), frames, logs, HANDOFF_METHOD)
        for sample in r['samples']:
            v = group[sample['ordinal']]
            for key in ('switch', 'direct', 'gap_px', 'pending', 'pending_running'):
                if key in v:
                    sample[key] = v[key]
            # Do not mistake a shorter selection interval for a lower long-frame count.
            fixed = [f['total_ns'] for f in frames if not f['first'] and f['total_ns'] > 0
                     and 0 <= f['vsync_ns'] - v['accepted'] < 300_000_000]
            if fixed:
                sample.update(fixed_peak_ms=max(fixed) / 1e6, fixed_frames=len(fixed),
                              fixed_ge50=sum(t >= 50_000_000 for t in fixed),
                              fixed_ge100=sum(t >= 100_000_000 for t in fixed))
        for parity, target in enumerate(('running', 'settled')):
            part = [s for s in r['samples'] if s['ordinal'] % 2 == parity]
            r['by_target'][target].update(direct=sum(s['direct'] for s in part),
                fixed_peak_ms=stats([s['fixed_peak_ms'] for s in part if 'fixed_peak_ms' in s], 20),
                **{k: sum(s[k] for s in part if k in s) for k in ('fixed_frames', 'fixed_ge50', 'fixed_ge100')})
        for k in ('capture_drops', 'geometry_drops'):
            del r['frames'][k]
        results[arm] = r

    x, y = ({s['ordinal']: s for s in results[a]['samples']} for a in ('CURRENT', 'FRAME'))
    paired = {}
    for parity, target in enumerate(('running', 'settled')):
        paired[target] = {}
        for key in ('accepted_to_list_draw', 'ready_to_handoff', 'handoff_to_list_draw',
                    'visible_projection_ready', 'max_frame_ms', 'fixed_peak_ms'):
            delta = [x[i][key] - y[i][key] for i in x.keys() & y.keys()
                     if i % 2 == parity and key in x[i] and key in y[i]]
            paired[target][key] = dict(stats(delta, 20), faster=sum(d < 0 for d in delta))
    return dict(method=HANDOFF_METHOD, arms=results, current_minus_frame_ms=paired,
                verified_series=all(r['verified_series'] for r in results.values()),
                frames=dict(regular=sum(r['frames']['regular'] for r in results.values()),
                            capture_drops=sum(f['drops'] for f in frames), geometry_drops=data['geometry_drops']))


def report(archive):
    names = archive.namelist()
    require(len(names) == len(set(names)), 'duplicate_entries')

    def read(name, limit=4 << 20):
        require(archive.getinfo(name).file_size <= limit, 'oversized_input')
        return archive.read(name)

    result = json.loads(read('diagnostic-result.json'))
    source = json.loads(read('diagnostic-source.json'))
    method = result['requested_method']
    sha = source['source_sha']
    require(method in DEFERRED and source['method'] == method and source['expected_tests'] == 1 and
            source['class_name'] == result['requested_class'] == CLASS and source['target'] == CLASS + '#' + method and
            result['requested_source_sha'] == sha and re.fullmatch('[0-9a-f]{40}', sha) and
            source['tools_sha'] == result['tools_sha'] and source['api'] == result['api'] and
            source['api'] in ('26', '37.2') and
            source['run_id'] == result['check_run'] and source['attempt'] == result['check_attempt'] and
            str(result['source_attempt']) == '1', 'not_one_replay')
    apk = json.loads(read('apk-source.json'))
    require(set(apk) == {f'代鱼-0.2.0-{sha[:8]}.apk', 'tests/platform-test.apk'} and
            all(re.fullmatch('[0-9a-f]{64}', v) for v in apk.values()), 'bad_apk_pair')
    base = f'visual-diagnostics/sidebar-switch/{method}/'
    data = json.loads(read(base + 'visits.json'))
    require(str(data['api']) == source['api'].split('.')[0], 'wrong_api')
    table = read(base + 'frames.tsv').decode('ascii')
    rows = [{k: int(v) for k, v in row.items()} for row in csv.DictReader(io.StringIO(table), delimiter='\t')]
    require(len(rows) < 16384 and all(r['drops'] >= 0 and r['first'] in (0, 1) for r in rows),
            'invalid_frame_receipt')
    # Use just one snapshot: adding the exit and pre-exit buffers double-counts attempts.
    log = next((p for p in ('logcat.txt', 'logcat-exit.txt') if p in names), None)
    logs = trace(read(log, 64 << 20).decode(errors='replace').splitlines()) if log else {}
    compare = {ORDER_METHOD: compare_order, HANDOFF_METHOD: compare_handoff}.get(method)
    summary = compare(data, rows, logs) if compare else summarize(data, rows, logs, method)
    have_frames = (all(r['frames']['regular'] for r in summary['arms'].values()) if compare
                   else summary['frames']['regular'])
    passed = (result['job_status'] == 'success' and result['smoke_exit_code'] == '0' and
              json.loads(read('instrumentation-result.json')) == dict(valid=True, tests_passed=1))
    require(str(result['source_run_id']).isdecimal() and str(source['run_id']).isdecimal(), 'invalid_run_id')
    summary.update(source_sha=sha, api=source['api'], build_run=result['source_run_id'],
                   check_run=source['run_id'], apk=apk, test_passed=passed,
                   complete=bool(passed and summary['verified_series'] and have_frames))
    return summary


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('artifact')
    args = parser.parse_args()
    with zipfile.ZipFile(args.artifact) as z:
        summary = report(z)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    raise SystemExit(0 if summary['complete'] else 1)
