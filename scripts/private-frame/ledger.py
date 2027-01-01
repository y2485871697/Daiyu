"""Verify ordered frame values and independent action receipts from one run.

No logcat fallback, gap filling, reordering or duplicate suppression. This gate
is in addition to (not a replacement for) workload, draw and trace checks.
"""
import re
import zlib


_NUMBER = re.compile(rb'[a-z][a-z0-9_]{0,80}=-?[0-9]{1,20}')


def _require(ok, reason):
    if not ok:
        raise ValueError(reason)


def _record(data):
    fields = data.split(b' ')
    _require(0 < len(data) <= 3500 and all(_NUMBER.fullmatch(f) for f in fields), 'numeric wire')
    row = {k.decode('ascii'): int(v) for k, v in (f.split(b'=') for f in fields)}
    _require(len(row) == len(fields), 'duplicate field')
    return row


def verify_actions(stats, echoes):
    """Verify the entire runner stats stream against the separate drain log."""
    _require(len(stats) == 26 and stats[:1] == ['runner=1'] and
             stats[-3:] == ['runner=0', 'test_ok=1', 'runner=-1'], 'runner receipts')
    _require(len(echoes) == 22, 'action count')
    for i, line in enumerate(stats[1:-3]):
        name = 'iso_cost' if i % 2 == 0 else 'iso_step'
        _require(line.startswith(f'{name}={i // 2 + 1} ') and len(line) <= 1024, 'action sequence')
        fields = line.split(' ')
        _require(all(re.fullmatch(r'iso_[a-z][a-z0-9_]{0,75}=-?[0-9]{1,20}', f) for f in fields),
                 'action field')
        _require(len({f.split('=')[0] for f in fields}) == len(fields), 'duplicate action field')
        _require(echoes[i] == ' '.join('echo_' + f for f in fields), 'action disagreement')
    return len(echoes)


def transport(wire):
    """Accept a complete sequence including the final LF, never a filtered subset."""
    _require(wire.endswith(b'\n'), 'incomplete wire')
    lines = wire[:-1].split(b'\n')
    trailer = _record(lines.pop())
    _require(list(trailer) == ['dy_rows', 'dy_bytes', 'dy_crc'] and
             trailer['dy_rows'] == len(lines), 'record count')
    crc = size = 0
    records = []
    for i, line in enumerate(lines, 1):
        row = _record(line)
        _require(row.pop('dy_seq', None) == i and not any(k.startswith('dy_') for k in row), 'sequence')
        crc = zlib.crc32(line + b'\n', crc)
        size += len(line) + 1
        records.append(row)
    _require(size == trailer['dy_bytes'] and crc == trailer['dy_crc'], 'wire integrity')
    return records


def _path(scope, ui, frame, duration):
    # Disjoint union of executed invalidations, NOT a second contribution to frame time.
    ns = scope.get('jt', -1)
    n = scope.get('jn', -1)
    buckets = {int(k[1:]): v for k, v in scope.items() if re.fullmatch(r'j[0-9]+', k)}
    tags = scope.get('jm', -1)
    _require(0 <= ns <= duration and 0 <= scope.get('jx', -1) <= n <= scope.get('cr', -1) and
             0 <= tags < 2 ** 32 and 0 <= scope.get('jo', -1) < 2 ** 32 and
             all(k < 32 and tags & (1 << k) and v > 0 for k, v in buckets.items()) and
             sum(buckets.values()) == ns and (ns > 0) == (n > 0) == (tags > 0), 'scope union')
    _require(('jls' in scope) == (n > 0), 'longest chain')
    for prefix in ('jl', 'jk'):
        if prefix + 's' not in scope:
            _require(not any(k.startswith(prefix) for k in scope), 'partial chain')
            continue
        _require(all(prefix + k in scope for k in 'sghmiebz'), 'chain fields')
        source, invalid, enter, body, stop = (scope[prefix + k] for k in 'siebz')
        _require(0 <= source < 32 and tags & (1 << source) and invalid <= enter and
                 0 <= enter <= body < stop <= duration and stop - body <= ns, 'chain bounds')
    slots = [ui.get(k, -1) for k in ('q0', 'q1', 'q2', 'q3', 'qo')]
    _require(min(slots) >= 0 and sum(slots) == ui.get('qr') == frame.get('un137', 0), 'row membership')
    _require(all(0 <= v < duration and ui.get('m' + k[1:], 0) > 0
                 for k, v in ui.items() if re.fullmatch(r'y[0-9]+', k)), 'work offset')


def previous_overlap(previous, frame, pre):
    """Return paired UI overlap (ns) or None; never bridge a gap in the emitted rows."""
    start = frame['pf_in']
    carry = frame.get('pf_c', -2)
    parts = [v for k, v in pre.items() if re.fullmatch(r'v[0-9]+', k)]
    _require(carry >= -1 and 'pf_tn' in frame, 'previous UI flags')
    if carry == -1 or not start:
        _require('vc' not in pre and 'vx' not in pre and not parts and carry <= 0, 'unexpected carry')
        if carry == -1:
            _require(frame.get('pf_prev') == -1 and 'pf_gap' not in frame, 'unknown predecessor')
            return None
        observed = 0
    else:
        observed = pre.get('vc', -1)
        gap = pre.get('vx', -1)
        _require(0 <= gap <= observed <= start and observed // 1000 == carry and
                 all(v > 0 for v in parts) and sum(parts) + gap == observed, 'carry partition')
    if previous is None or previous['pf_i'] + 1 != frame['pf_i']:
        return None
    delta = frame['pf_tn'] - previous['pf_tn']
    _require(delta > 0 and frame.get('pf_gap') == delta // 1000 and
             frame.get('pf_prev') == previous['pf_ttl'] // 1000, 'predecessor identity')
    # Relative to this vsync. Exclude the previous input wait and the entire render tail.
    left = max(0, previous['pf_in'] - delta)
    right = min(start, previous['pf_en'] - delta)
    _require(observed == max(0, right - left), 'previous UI intersection')
    return observed


def verify(wire):
    """Check the actual ledger. Return counts only, not a score."""
    return _verify(transport(wire))


def _verify(records):
    cursor = 0

    def take(key):
        nonlocal cursor
        _require(cursor < len(records) and next(iter(records[cursor]), None) == key, 'expected ' + key)
        cursor += 1
        return records[cursor - 1]

    def at(key):
        return cursor < len(records) and next(iter(records[cursor]), None) == key

    scope = take('pc_version')
    _require(scope['pc_version'] == 1 and scope.get('pc_installed') == 1 and
             all(scope.get(k) == 0 for k in ('pc_capacity', 'pc_boot_lost', 'pc_lost', 'pc_errors')), 'scope coverage')
    path = scope.get('pc_path', 0)
    _require(path in (0, 1), 'path version')
    clock = take('pf_synced')
    _require(clock['pf_synced'] == 1 and clock.get('pf_malformed') == 0, 'clock')
    header = take('pf_version')
    _require(header['pf_version'] == 3 and header.get('pf_lost') == 0 and
             header.get('pf_compose_errors') == 0, 'span coverage')
    frames = slow = calls = 0
    last = -1
    previous = None
    while at('pc_i'):
        scope = take('pc_i')
        index = scope['pc_i']
        _require(index > last and 'pc_overflow' not in scope, 'scope index')
        last = index
        detail = take('pm_i')
        before = detail.get('pm_ui') == 0
        pre = detail if before else {}
        if before:
            _require(detail['pm_i'] == index and 'pm_overflow' not in detail, 'pre-input detail')
            detail = take('pm_i')
        _require(detail['pm_i'] == index and detail.get('pm_ui') == 1 and 'pm_overflow' not in detail, 'UI detail')
        frame = take('pf_i')
        _require(frame['pf_i'] == index and frame.get('pf_status') == 0, 'frame index')
        start, end, total = (frame.get(k, -1) for k in ('pf_in', 'pf_en', 'pf_ttl'))
        _require(0 <= start < end <= total and before == (start > 0), 'frame bounds')
        _require(frame.get('pf_s') == int(total > 32_000_000), 'slow flag')
        if path:
            _path(scope, detail, frame, end - start)
            previous_overlap(previous, frame, pre)
            previous = frame
        frames += 1
        slow += frame['pf_s']
    while at('pr_id'):
        take('pr_id')
        calls += 1
    _require(take('pr_count')['pr_count'] == calls, 'call count')
    summary = take('pf_count')
    _require(cursor == len(records) and frames > 0 and summary['pf_count'] == frames and
             summary.get('pf_slow') == slow and summary.get('pf_invalid') == summary.get('pf_missing') == 0,
             'frame coverage')
    return len(records), frames, calls


def slow_chains(wire, stats, echoes):
    """On-device only. No frame payloads, identifiers or timestamps leave this reducer."""
    verify_actions(stats, echoes)
    records = transport(wire)
    _verify(records)
    _require(records[0].get('pc_path') == 1, 'need overlap path')
    earlier = records[2].get('pf_earlier', 0)
    _require(earlier in (0, 1), 'earlier version')
    # PrivateFrameLedger.code: Area 25+ starts at 60. New events are n(111+ordinal).
    # Exclusive UI us, row writes, then applied non-tail items (if instrumented).
    costs = ('u22', 'u23', 'u24', 'u26', 'u72', 'u90', 'un122')
    if earlier:
        costs += ('un152', 'un153', 'un154')
    slots = ('q0', 'q1', 'q2', 'q3', 'qo')
    result = {}
    previous = None
    length = 0

    def account(bucket, part, frame, detail):
        for source, keys in ((frame, costs), (detail, slots)):
            for key in keys:
                value = source.get(key, 0)
                _require(value >= 0, 'negative cost')
                label = part + key
                bucket[label] = bucket.get(label, 0) + value

    for i, row in enumerate(records):
        if next(iter(row)) != 'pf_i':
            continue
        # Only verified, in-order records. The UI detail is always immediately
        # before the frame; do not look up an arbitrary earlier matching index.
        detail = records[i - 1]
        window = row.get('pf_w', -1)
        _require(window >= 0, 'missing window')
        bucket = result.setdefault(window, dict(frames=0, slow=0, chains=0, longest=0, paired=0, missing=0))
        bucket['frames'] += 1
        adjacent = (previous is not None and previous['pf_w'] == window and
                    previous['pf_i'] + 1 == row['pf_i'] and row['pf_c'] >= 0)
        if not adjacent or not row['pf_s']:
            length = 0
        if row['pf_s']:
            if not length:
                bucket['chains'] += 1
                account(bucket, 'start_', row, detail)
                if adjacent:
                    bucket['paired'] += 1
                    account(bucket, 'prior_', previous, prior_detail)
                else:
                    bucket['missing'] += 1
            length += 1
            bucket['slow'] += 1
            bucket['longest'] = max(length, bucket['longest'])
        previous, prior_detail = row, detail
    return result
