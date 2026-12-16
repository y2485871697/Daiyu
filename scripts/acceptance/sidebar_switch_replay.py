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
DEFERRED = {'testShortHistory': 0, 'testDeferredHistory': 48}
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
    require(len(visits) <= 32, 'extra_visits')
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
        for a, b in INTERVALS:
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
        samples.append(sample)
    measured = max(0, len(visits) - 2)
    keys = [a + '_to_' + b for a, b in INTERVALS] + list(SPANS) + ['visible_projection_ready']
    return dict(method=method, attempted=measured, not_attempted=30 - measured,
                warmups=min(2, len(visits)), counts=dict(counts),
                verified_series=(len(visits) == 32 and all(v.get('verified') is True for v in visits)),
                ms={k: stats(stages[k], measured) for k in keys},
                frames=dict(regular=len(durations), ge50ms=sum(t >= 50_000_000 for t in durations),
                            max_ms=max(durations) / 1e6 if durations else None,
                            capture_drops=sum(f['drops'] for f in frames), geometry_drops=data['geometry_drops']),
                samples=samples)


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
    summary = summarize(data, rows, logs, method)
    passed = (result['job_status'] == 'success' and result['smoke_exit_code'] == '0' and
              json.loads(read('instrumentation-result.json')) == dict(valid=True, tests_passed=1))
    require(str(result['source_run_id']).isdecimal() and str(source['run_id']).isdecimal(), 'invalid_run_id')
    summary.update(source_sha=sha, api=source['api'], build_run=result['source_run_id'],
                   check_run=source['run_id'], apk=apk, test_passed=passed,
                   complete=bool(passed and summary['verified_series'] and summary['frames']['regular']))
    return summary


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('artifact')
    args = parser.parse_args()
    with zipfile.ZipFile(args.artifact) as z:
        summary = report(z)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    raise SystemExit(0 if summary['complete'] else 1)
