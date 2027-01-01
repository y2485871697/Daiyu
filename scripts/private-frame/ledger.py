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


# rkN is local to the actual selected renderer pair, never a list of object IDs.
_INPUTS = ('page_state', 'actions', 'media', 'loader', 'assistant', 'entrance',
           'gallery', 'pending_galleries', 'request', 'playing', 'preparing',
           'draft', 'generation', 'live')


def _rebinds(ui, pre, version, keys):
    # No reattribution from the overlapping wait interval. rbN is ordered like
    # m108, not keyed by page, conversation, frame or object identity.
    masks = [k for k in ui if k.startswith('rb')]
    _require(not any(k.startswith(('rb', 'rk')) for k in pre), 'pre-input rebound')
    extended = [k for k in ui if k.startswith('rk')]
    _require(extended == ([f'rk{n}' for n in range(len(masks))] if keys else []), 'rebound input count')
    if not version:
        _require(not masks, 'undeclared rebound')
        return
    _require(len(masks) == ui.get('m108', 0) and bool(masks) == ('y108' in ui), 'rebound count')
    live = frozen = 0
    for n, key in enumerate(masks):
        v = ui[key]
        _require(key == f'rb{n}' and 0 <= v < 2048 and
                 (not v & 2 or v & 1) and (not v & 248 or v & 4) and
                 (not v & 1536 or v & 256) and (not v & 1024 or v & 512) and
                 (n == 0 or v & 1), 'rebound flags')
        if keys:
            value = ui[f'rk{n}']
            changed, known = value & 0x3fff, (value >> 14) & 0x3fff
            _require(0 <= value < 1 << 30 and not changed & ~known and
                     (not value or value & (1 << 28)) and
                     (not known or known & 0x3800 == 0x3800) and
                     (not v & 4 or (known & 0x600 == 0x600 and
                                    bool(v & 128) == bool(changed & 0x600))), 'rebound input flags')
        if v & 256:
            if v & 512:
                live += 1
            else:
                frozen += 1
    _require(live <= ui.get('m109', 0) and frozen <= ui.get('m110', 0), 'unwitnessed rebound read')


def _verify(records):
    cursor = 0

    def take(key):
        nonlocal cursor
        _require(cursor < len(records) and next(iter(records[cursor]), None) == key, 'expected ' + key)
        row = records[cursor]
        _require(key == 'pf_version' or 'pf_rebind' not in row, 'misplaced rebound version')
        _require(key == 'pf_version' or 'pf_keys' not in row, 'misplaced input version')
        _require(key == 'pf_i' or 'pf_lead' not in row, 'misplaced drag boundary')
        _require(key == 'pm_i' or not any(k.startswith(('rb', 'rk')) for k in row), 'misplaced rebound')
        cursor += 1
        return row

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
    rebind = header.get('pf_rebind', 0)
    _require('pf_rebind' not in header or (rebind == 1 and path), 'rebound version')
    keys = header.get('pf_keys', 0)
    _require('pf_keys' not in header or (keys == 1 and rebind), 'input version')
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
        _rebinds(detail, pre, rebind, keys)
        frame = take('pf_i')
        _require(frame['pf_i'] == index and frame.get('pf_status') == 0, 'frame index')
        if 'pf_lead' in frame or (rebind and frame.get('pf_b') == 1):
            rel = frame.get('pf_rel', 1)
            _require(frame.get('pf_b') == 1 and frame.get('pf_lead') in (0, 1) and rel <= 0 and
                     (rel == -100000 or frame['pf_lead'] == int(rel > -100000)), 'drag boundary')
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


def return_starts(wire, stats, echoes, windows):
    """Handset only. Supply both ordered nav_phase=3 receipts from this visit
    as {nav_index: (action_frames, slow_frames)}. Never infer commits from band 2.
    """
    verify_actions(stats, echoes)
    records = transport(wire)
    _verify(records)
    _require(records[0].get('pc_path') == 1, 'need overlap path')
    _require(isinstance(windows, dict) and len(windows) == 2, 'return windows')
    for window, receipt in windows.items():
        _require(type(window) is int and window >= 0 and isinstance(receipt, (tuple, list)) and
                 len(receipt) == 2 and all(type(n) is int for n in receipt) and
                 receipt[0] > 0 and 0 <= receipt[1] <= receipt[0], 'window receipt')
    declared = records[2].get('pf_rebind') == 1
    extended = records[2].get('pf_keys') == 1
    groups = {}
    past_early = set()
    previous = None
    for i, frame in enumerate(records):
        if next(iter(frame)) != 'pf_i':
            continue
        window = frame.get('pf_w', -1)
        _require(window >= 0, 'missing window')
        if window in windows:
            band = frame.get('pf_b', -1)
            _require(1 <= band <= 6, 'return band')
            if window in groups:
                last = groups[window][-1][0]
                # Long straddlers may interleave with shorter frames on the
                # same side of UP. Do not sort or invent an absent predecessor.
                _require(last is previous and last['pf_tn'] < frame['pf_tn'] and
                         (last['pf_b'] < 3 or band >= 3) and
                         (last['pf_b'] != 6 or band == 6), 'return order')
            # Band 5 can precede a shorter band 3/4, but a frame that starts
            # after the first 100 ms cannot be followed by an early start.
            if band == 4:
                past_early.add(window)
            _require(band != 3 or window not in past_early, 'return order')
            detail = records[i - 1]
            pre = records[i - 2] if frame['pf_in'] else {}
            overlap = previous_overlap(previous, frame, pre)
            groups.setdefault(window, []).append((frame, detail, overlap))
        previous = frame
    _require(list(groups) == list(windows), 'missing or reordered return window')

    def summary(items):
        # The first two frames need not be slow. Include them either way.
        costs = sorted(f['pf_ttl'] for f, _, _ in items)
        n = len(costs)
        slow = sum(cost > 32_000_000 for cost in costs)
        p95 = costs[(95 * n - 1) // 100] if n else 0
        paired = [v for _, _, v in items if v is not None]
        # _verify requires 0 <= pf_in < pf_en <= pf_ttl for every app
        # frame. A measured zero wait is a sample, not absent evidence.
        out = dict(frames=n, slow=slow, budget=n // 20, duration_ns=sum(costs),
                   p95_ns=p95, p95_missing=int(not n), p95_over_32ms=int(p95 > 32_000_000),
                   ui_ns=sum(f['pf_en'] - f['pf_in'] for f, _, _ in items),
                   ui_samples=n, ui_missing=0,
                   wait_ns=sum(f['pf_in'] for f, _, _ in items),
                   wait_samples=n, wait_missing=0,
                   wait_evidence=sum(f['pf_in'] > 0 for f, _, _ in items),
                   previous_overlap_ns=sum(paired), previous_overlap_missing=n - len(paired),
                   previous_overlap_samples=len(paired))
        # Empty buckets have zero counts, not evidence of an observed fast frame.
        for column, keys in ((1, ('m71', 'm105', 'm106', 'm107', 'm108', 'm109', 'm110',
                                 'qr', 'q0', 'q1', 'q2', 'q3', 'qo')),
                             (0, ('u22', 'u23', 'u24', 'u31', 'u37', 'u72', 'u74', 'u76', 'u94', 'un122'))):
            for key in keys:
                values = [e[column].get(key, 0) for e in items]
                _require(all(v >= 0 for v in values), 'negative bucket')
                out[key] = sum(values)
        if declared:
            masks = [ui[f'rb{i}'] for _, ui, _ in items for i in range(ui.get('m108', 0))]
            out['rebind_masks'] = len(masks)
            out['rebind_bits'] = {bit: sum(bool(v & bit) for v in masks)
                                  for bit in (1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024)}
            out['active_rises'] = sum(v & 28 == 20 for v in masks)
            out['active_falls'] = sum(v & 28 == 12 for v in masks)
        if extended:
            values = [ui[f'rk{i}'] for _, ui, _ in items for i in range(ui.get('m108', 0))]
            out['created_here'] = sum(bool(x & (1 << 29)) for x in values)
            out['creation_missing'] = sum(not x & (1 << 28) for x in values)
            out['inputs'] = {
                name: dict(changed=sum(bool(x & (1 << bit)) for x in values),
                           missing=sum(not x & (1 << (bit + 14)) for x in values))
                for bit, name in enumerate(_INPUTS)
            }
        return out

    result = {}
    for window, entries in groups.items():
        action = [e for e in entries if e[0]['pf_b'] != 1]
        post = [e for e in action if e[0]['pf_b'] >= 3]
        total = summary(action)
        _require((total['frames'], total['slow']) == tuple(windows[window]), 'return receipt mismatch')
        drag = [e for e in entries if e[0]['pf_b'] == 1]
        # Kotlin truncates offsets towards zero. The older -100000 us bin
        # is ambiguous; it cannot be treated as precisely -100000000 ns.
        pre, uncertain = [], 0
        for e in drag:
            f = e[0]
            if 'pf_lead' in f:
                _require(f['pf_lead'] in (0, 1), 'drag boundary')
                inside = f['pf_lead'] == 1
            elif 'pf_rel' not in f or f['pf_rel'] == -100000:
                uncertain += 1
                continue
            else:
                inside = -100000 < f['pf_rel'] <= 0
            if inside:
                pre.append(e)
        bands = {b: summary([e for e in action if e[0]['pf_b'] == b]) for b in range(2, 7)}
        total.update(drag_frames=len(drag), drag_slow=sum(e[0]['pf_s'] for e in drag),
                     drag_last100=summary(pre), drag_boundary_unknown=uncertain,
                     cross_up=bands[2], post_release=summary(post),
                     first_action=summary(action[:1]), second_action=summary(action[1:2]),
                     after_first_action=summary(action[1:]),
                     first_after_up=summary(post[:1]), second_after_up=summary(post[1:2]),
                     motion_straddle=bands[5], after_motion=bands[6], bands=bands)
        result[window] = total
    return result
