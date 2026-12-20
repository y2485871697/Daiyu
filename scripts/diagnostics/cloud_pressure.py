"""Synthetic host checks only. Do not ingest device traces, UI text or arbitrary test output."""
import hashlib
import json
import os
from pathlib import Path
import re
from statistics import median
import sys
import xml.etree.ElementTree as ET

CHAT = 'app.daiyu.android.ui.screens.chat.conversation.'
STORE = 'app.daiyu.android.storage.'
DB = STORE + 'ConversationMessageDecodeReuseSQLiteTest'
ROT = STORE + 'RuntimeCheckpointReuseTest'
APPEND = STORE + 'CheckpointAppendTest'
PROJ = CHAT + 'CloudProjectionStressTest'
CARD = CHAT + 'CloudCardStressTest'
CASES = {
    DB: ('stressOneCheckpointWriter', 'stressFourCheckpointWriters', 'stressEightCheckpointWriters'),
    ROT: ('stressEqualBucketRotationAndMixedBudget',),
    APPEND: ('compareSameProcessMixedCheckpointAppends', 'suffixMatchesIndependentEncodingAndMismatchesDoNotMutateProofs',
             'boundaryOffsetsPaddingAndAliasedProofsAreSafe'),
    STORE + 'CheckpointAppendSQLiteTest': ('priorProofIsRetiredOnlyOnExactMatchAndRollbackKeepsDurableVersion',),
    PROJ: ('markdownWithNewAndReusedCaches', 'smallAndLargeHistoryWindows'),
    CARD: ('pairLiveHandoffWithMismatchedControl', 'rotateFiveLiveCaches'),
    CHAT + 'AssistantWorkflowCompositionTest': (
        'finalAnswerAppendsRetainWorkflowButStepChangesStillInvalidateIt',
        'mixedFinalAnswerAppendsRetainWorkflowButStepChangesStillInvalidateIt',
        'equalToolSnapshotsRetainTheirRowWhileReasoningAppends'),
    CHAT + 'MarkdownRevealInvalidationTest': (
        'onlyThePartWhoseVisibleLimitChangesInvalidatesItsLeaf',
        'longWorkflowAnimationFramesDoNotRescanCompletedSources'),
    CHAT + 'ToolPresentationCacheTest': ('refreshPreparesLiveTerminalBlocksBeforeExpansionAndNeverPinsStaleResults',),
}
LABELS = {
    'prose_cold': '长文和 500 个代码块 · 新缓存', 'prose_hit': '长文 · 缓存命中',
    'tables_cold': '100 张四列表格 · 新缓存', 'tables_hit': '100 张表格 · 缓存命中',
    'history_50': '50 条消息映射', 'history_1000': '1000 条消息映射',
    'card_live': '同一实时块 · 接收与映射', 'card_control': '错位对照 · 接收与映射',
    'card_rotate': '5 会话轮转 · 单次尾部更新',
}
WIDTHS = (1, 4, 8)
ROTATIONS = {'1': 1152, '4': 4608, '8': 9216, 'mixed': 12208}
ROUNDS = 3
SCHEMA = 'cloud-pressure-v1'


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def natural(n):
    return type(n) is int and 0 <= n <= 2**63 - 1


PROBES = {
    'service': '原始完整读取', 'history': '历史列读取、解码及首次校验',
    'protocol': '协议列核对与读取', 'blocks': '消息块核对与读取',
    'owner': '所有者及回执复核', 'sequence': '历史序列校验',
    'sql_protocol': '配对：SQL 逐段核对协议', 'sql_blocks': '配对：SQL 逐段核对消息块',
    'adjacent_history': '配对：相邻大历史整列核对、解码及首次校验',
    'reference_history': '配对：原始历史列解码及首次校验',
    'history_stream': '对照：历史列只读字符流', 'history_json': '对照：历史列读至 JSON 对象',
    'receipt': '对照：独立完整回执校验', 'envelope': '对照：协议项 JSON 解析',
    'scalar_count': '配对：原逐字符计量', 'run_count': '配对：分组计量同一结果与协议',
    'materialized_metadata': '配对：完整解析图片字段再分块验证',
    'proven_envelope': '配对：协议项核对后共享结果', 'metadata': '对照：图片元数据验证',
}


def twenty_reads(output):
    def series(key, pattern, count=36):
        rows = []
        for line in output.splitlines():
            if line.startswith(key):
                m = re.fullmatch(pattern, line)
                require(m, 'invalid twenty reader record')
                row = list(map(int, m.groups()))
                require(all(natural(x) for x in row), 'invalid twenty reader number')
                if count > 1:
                    require(row.pop(0) == len(rows)+1, 'reader order')
                rows.append(row)
        require(len(rows) == count, 'reader coverage')
        return rows
    require([l for l in output.splitlines() if l.startswith('CONTEXT_TWENTY')] == ['CONTEXT_TWENTY width=20 rows=6'], 'reader width')
    reads = series('CONTEXT_NATURAL ', r'CONTEXT_NATURAL round=(\d+) cap=(\d+) before=(\d+) sampled=(\d+) held=(\d+) ms=(\d+) shared_chars=(\d+)')
    alloc = series('CONTEXT_ALLOC', r'CONTEXT_ALLOC round=(\d+) reader_bytes=(\d+)')
    gc = series('CONTEXT_GC', r'CONTEXT_GC round=(\d+) cycles=(\d+)')
    checks = series('CONTEXT_VERIFY', r'CONTEXT_VERIFY round=(\d+) reader_gc=(\d+) verify_gc=(\d+) verify_bytes=(\d+) verify_ns=(\d+) after=(\d+)')
    [[end]] = series('CONTEXT_NATURAL_END', r'CONTEXT_NATURAL_END used=(\d+)', 1)
    require(0 < end <= 512*2**20, 'invalid final heap')
    for i, (cap, before, peak, held, ms, chars) in enumerate(reads):
        require(cap == 512*2**20 and 0 < min(before,held) <= max(before,held) <= peak <= cap and ms > 0 and
                chars == reads[0][-1] > 240000000 and alloc[i][0] > 0, 'invalid twenty reader window')
        during, checking, allocated, elapsed, after = checks[i]
        require(during + checking == gc[i][0] and allocated > 0 and elapsed > 0 and 0 < after <= cap,
                'invalid verification window')
    peaks = [r[2] for r in reads]
    times = sorted(r[4] for r in reads)
    text = ['\n## 20 会话同时读取 · 独立 512 MiB JVM，连续 36 轮，无主动 GC',
            '每轮 20 线程同闸起跑，各读 6 条带大截图的历史，全部返回后一起核对。合成内容有重复，5 ms 采样可能漏峰。',
            f'最高采样 {max(peaks)/2**20:.1f} MiB，超过 350 MiB 共 {sum(x>350*2**20 for x in peaks)}/36 轮，末轮核对结束后 {end/2**20:.1f} MiB。',
            f'每轮读取耗时中位数 {median(times):.1f} ms，读取 P95 {times[34]} ms，20 线程累计分配中位数 {median(a[0] for a in alloc)/2**20:.1f} MiB。',
            f'返回后核对线程分配中位数 {median(c[2] for c in checks)/2**20:.1f} MiB，核对中位数 {median(c[3] for c in checks)/1e6:.1f} ms。',
            '读期采样止于所有读取返回；核对会访问完整正文和协议。GC 是分时段的 JVM 全局计数，不代表由该线程触发。',
            '', '|轮|开始 MiB|读期采样最高 MiB|返回 MiB|读取 ms|读线程分配 MiB|读期 GC|核对 GC|核对线程分配 MiB|核对 ms|核对后 MiB|',
            '|---|---|---|---|---|---|---|---|---|---|---|']
    for i, (_, before, peak, held, ms, _) in enumerate(reads):
        during, checking, allocated, elapsed, after = checks[i]
        text.append(f'|{i+1}|{before/2**20:.1f}|{peak/2**20:.1f}|{held/2**20:.1f}|{ms}|{alloc[i][0]/2**20:.1f}|'
                    f'{during}|{checking}|{allocated/2**20:.1f}|{elapsed/1e6:.1f}|{after/2**20:.1f}|')
    return '\n'.join(text)


def checkpoint_soak(output, extended=False, width=8):
    require(width == 8 or (width == 20 and extended), 'unsupported writer width')
    expected = width * (256 if extended else 64)
    body, summary, windows = [], [], []
    for line in output.splitlines():
        if line.startswith('CP_BODY'):
            m = re.fullmatch(r'CP_BODY round=(\d+) old=(\d+) proof=(\d+) old_ns=(\d+) proof_ns=(\d+)', line)
            require(m, 'invalid body probe')
            n, *values = map(int, m.groups())
            require(n == len(body)+1 and all(natural(v) and v > 0 for v in values), 'invalid body counters')
            body.append(values)
        if line.startswith('CP_WINDOW'):
            m = re.fullmatch(r'CP_WINDOW index=(\d+) used=(\d+) p95=(\d+)', line)
            require(m, 'invalid checkpoint window')
            n, used, tail = map(int, m.groups())
            require(n == len(windows)+1 and 0 < used <= 512*2**20 and natural(tail) and tail > 0, 'window counters')
            windows.append((used, tail))
        if line.startswith('CP_SOAK'):
            m = re.fullmatch(rf'CP_SOAK count={expected} pending=0 mismatch=0 recovered={width} p95=(\d+) later=(\d+) max=(\d+) wait=(\d+) held=(\d+) write=(\d+)', line)
            require(m, 'incomplete checkpoint soak')
            summary.append(list(map(int, m.groups())))
    require(len(body) == 6 and len(summary) == 1, 'missing checkpoint soak')
    p95, later, peak, wait, held, write = summary[0]
    require(all(natural(v) and v > 0 for v in summary[0]) and max(p95, later) <= peak and write <= held, 'invalid soak counters')
    dual = []
    for line in output.splitlines():
        if line.startswith('CP_DUAL'):
            m = re.fullmatch(r'CP_DUAL n=(\d+) split=(\d+) paired=(\d+) old=(\d+) new=(\d+)', line)
            require(m, 'invalid paired SQL control')
            n, *values = map(int, m.groups())
            require(n == len(dual)+1 and all(natural(i) and i > 0 for i in values), 'paired SQL counters')
            dual.append(values)
    require(len(dual) == 6, 'incomplete paired SQL control')
    require(all(row[3] < row[2] for row in dual), 'no paired allocation improvement')
    single, paired, old_alloc, new_alloc = map(median, zip(*dual))
    parts = [l for l in output.splitlines() if l.startswith('CP_PARTS')]
    require(len(parts) == 1 and re.fullmatch(r'CP_PARTS us=[0-9]+(,[0-9]+){4}', parts[0]), 'write phases')
    intervals = list(map(int, parts[0].split('=')[1].split(',')))
    require(all(v > 0 for v in intervals) and sum(intervals) <= write, 'write phase times')
    times = ' / '.join(f'{v/(1000*expected):.3f}' for v in intervals)
    old, proof, old_ns, proof_ns = map(median, zip(*body))
    require(len(windows) == (16 if extended else 0) and all(t <= peak for _, t in windows), 'window coverage')
    detail = ''
    wide = [l for l in output.splitlines() if l.startswith('CP_TWENTY')]
    require(len(wide) == int(width == 20), 'writer coverage')
    if wide:
        m = re.fullmatch(r'CP_TWENTY writers=20 waves=256 p50=(\d+) p99=(\d+) first=(\d+) worst=(\d+) hits=(\d+) misses=(\d+) encode=(\d+) prior=(\d+) row=(\d+)', wide[0])
        require(m, 'invalid writer record')
        p50,p99,first,worst,hits,misses,encode,prior,row = map(int,m.groups())
        require(0 < p50 <= p95 <= p99 <= peak and 0 < first <= peak and p95 <= worst <= peak and
                hits+misses == 5100 and min(encode,prior,row)>0 and encode+prior+row+write <= held, 'invalid writer counters')
        detail = (f'保存 P50 {p50/1000:.2f} ms，P99 {p99/1000:.2f} ms，首波最大 {first/1000:.2f} ms，最慢会话 P95 {worst/1000:.2f} ms。\n'
                  f'旧检查点证据命中 {hits}/5100；平均编码 / 旧检查点核验或交接 / 初读 {encode/5120000:.2f} / {prior/5120000:.2f} / {row/5120000:.2f} ms。\n')
    table = ''
    if extended:
        table = f'\n\n每 16 波记录一次返回后的已用堆（非采样峰值，非存活集）。\n\n|窗口|已用堆 MiB|{width*16} 次保存 P95 ms|\n|---|---|---|\n'
        table += '\n'.join(f'|{n}|{b/2**20:.1f}|{p/1000:.2f}|' for n, (b,p) in enumerate(windows,1))
    return (f'\n## {"八" if width == 8 else "20"}写者连续 {expected//width} 波（独立 512 MiB JVM，无主动 GC）\n'
            f'{expected} 次提交，排队剩余 0，证据不匹配 0；注入失败后 {width} 路重新恢复。\n{detail}'
            f'保存 P95 {p95/1000:.2f} ms，去首波 P95 {later/1000:.2f} ms，最大 {peak/1000:.2f} ms。\n'
            f'平均等待 {wait/(1000*expected):.2f} ms，持锁 {held/(1000*expected):.2f} ms，其中写入复核 {write/(1000*expected):.2f} ms。\n'
            f'写入子段均值：检查点 SQL / 消息再读校验 / 列编码 / 消息 SQL / 全组复核 {times} ms。\n'
            f'同一行历史与正文复核（含历史解码，六轮中位数）：分开 / 合并与流式比对 {single/1e6:.3f} / {paired/1e6:.3f} ms，{old_alloc/2**20:.3f} / {new_alloc/2**20:.3f} MiB。\n'
            f'单文本列解码独立配对（六轮中位数，非整个保存）：完整解析 / 逐字符核对 {old/2**20:.3f} / {proof/2**20:.3f} MiB，'
            f'{old_ns/1e6:.3f} / {proof_ns/1e6:.3f} ms。' + table)


def history_profile(output):
    samples = {}
    for line in output.splitlines():
        if not line.startswith('HISTORY_PROBE'):
            continue
        match = re.fullmatch(r'HISTORY_PROBE round=([123]) rows=6 phase=([a-z_]+) bytes=([0-9]+) ns=([0-9]+)', line)
        require(match, 'invalid history probe')
        i, key, size, ns = match.groups()
        pair = (key, int(i))
        require(key in PROBES and pair not in samples, 'unexpected or duplicate history probe')
        values = (int(size), int(ns))
        require(all(natural(v) and v > 0 for v in values), 'invalid history counters')
        samples[pair] = values
    require(len(samples) == 3 * len(PROBES), 'incomplete history probes')
    lines = ['\n### 同进程单线程分段对照（连续读取结束后）',
             '固定首个合成会话的 6 行，预热一次后测三轮。原始读取走完整服务；分段重放复用参考行的元数据。',
             '独立对照彼此有包含关系，不可相加。仅计当前线程 JVM 累计分配，不是堆峰值。各列中位数独立计算。', '',
             '|步骤|三轮分配 MiB|分配中位 MiB|耗时中位 ms|', '|---|---|---|---|']
    for key, label in PROBES.items():
        sizes, times = zip(*(samples[key, i] for i in range(1, 4)))
        series = ' / '.join(f'{v/2**20:.3f}' for v in sizes)
        lines.append(f'|{label}|{series}|{median(sizes)/2**20:.3f}|{median(times)/1e6:.3f}|')
    return lines


def percentiles(values):
    """Nearest ranks; the distribution is for one operation, never pooled across scenarios."""
    nums = sorted(values)
    return {f'p{p}_ns': nums[(len(nums) * p - 1) // 100] for p in (50, 95, 99)} | {'max_ns': nums[-1]}


TIMES = ('cp_held_us_total', 'cp_encode_us_total', 'cp_prior_us_total', 'cp_row_us_total', 'cp_write_us_total')


PHASES = ('cp_wait_us_total',) + TIMES
FIRST = tuple('first_' + k for k in PHASES)
WAVE_MAX = tuple(f'wave_{i}_max_us' for i in range(1, 7))
WAVE_TAIL = tuple(f'wave_{i}_tail_count' for i in range(1, 7))


def storage(key, text):
    fields = ('writers', 'cp_proven_total', 'cp_absent_total', 'cp_mismatch_total', 'cp_retire_hit_total')
    if key == 'CP_BURST':
        fields += ('cp_admitted_total', 'cp_pending', 'cp_wait_us_total', 'recovered', 'p50_us', 'p95_us',
                   'max_us', 'cp_bound_blocks_bytes_total', 'cp_history_read_bytes_total', 'first_max_us', 'later_p95_us', 'later_max_us', 'first_admitted') + TIMES + WAVE_MAX + WAVE_TAIL + FIRST
    else:
        fields += ('largest_kib', 'writes', 'new_payload_bytes', 'output_bytes')
    raw = json.loads(text)
    require(all(natural(raw.get(k)) for k in fields), 'missing or invalid storage counters')
    row = {k: raw[k] for k in fields}
    width = row['writers']
    require(width in WIDTHS and row['cp_mismatch_total'] == 0, 'storage integrity')
    if key == 'CP_BURST':
        require(row['cp_admitted_total'] == width * 6 and row['recovered'] == width and row['cp_pending'] == 0,
                'incomplete SQLite burst')
        require(0 < row['p50_us'] <= row['p95_us'] <= row['max_us'], 'invalid SQLite distribution')
        require(all(row[k] > 0 for k in TIMES) and sum(row[k] for k in TIMES[1:]) <= row[TIMES[0]], 'invalid monitor times')
        require(row['first_admitted'] == width and all(row['first_' + k] <= row[k] for k in PHASES),
                'invalid first wave counters')
        for part in (True, False):
            split = [row['first_' + k] if part else row[k] - row['first_' + k] for k in TIMES]
            require(split[0] > 0 and sum(split[1:]) <= split[0], 'invalid wave times')
        peaks = [row[k] for k in WAVE_MAX]
        tails = [row[k] for k in WAVE_TAIL]
        require(0 < min(peaks) and peaks[0] == row['first_max_us'] and max(peaks) == row['max_us'] and
                0 < row['later_p95_us'] <= row['later_max_us'] == max(peaks[1:]), 'invalid wave maxima')
        require(all(count <= width and (count > 0) == (peak >= row['p95_us']) for count, peak in zip(tails, peaks)) and
                sum(tails) >= width*6 - (95 * width * 6 - 1)//100, 'invalid tail coverage')
        return str(width), row
    group = 'mixed' if width == 4 and row['largest_kib'] == 7296 else str(width)
    require((group == 'mixed' or row['largest_kib'] == 1152) and row['writes'] == width * 8 and
            row['new_payload_bytes'] <= row['output_bytes'] == ROTATIONS[group] * 1024 * 8 and
            row['cp_proven_total'] + row['cp_absent_total'] == width * 7, 'invalid rotation')
    return group, row


def collect(directory):
    log = (directory / 'gradle.log').read_text()
    outcomes = re.findall(r'^> Task :app:testDebugUnitTest(.*)$', log, re.M)
    require(set(outcomes) == {''} and 'Test JVM: task=:app:testDebugUnitTest version=21' in log,
            'expected a fresh test task on JDK 21')
    seen, ops, bursts, rotations, appends = set(), {}, {}, {}, []
    for path in directory.glob('TEST-*.xml'):
        suite = ET.parse(path).getroot()
        cls = suite.get('name')
        require(cls in CASES and cls not in seen, 'unexpected suite')
        seen.add(cls)
        cases = suite.findall('testcase')
        require(int(suite.attrib['tests']) == len(cases) == len(CASES[cls]) and
                {c.get('name') for c in cases} == set(CASES[cls]) and
                all(int(suite.attrib[k]) == 0 for k in ('skipped', 'errors', 'failures')) and
                all(c.get('classname') == cls and not list(c) for c in cases), 'failed, skipped or wrong cases: ' + cls)
        for line in (suite.findtext('system-out') or '').splitlines():
            key, _, rest = line.partition(' ')
            if key == 'CLOUD_NS':
                label, _, csv = rest.partition(' ')
                require(label in LABELS and label not in ops and cls == (CARD if label.startswith('card_') else PROJ),
                        'unexpected operation')
                require(re.fullmatch(r'[1-9][0-9]{0,12}(,[1-9][0-9]{0,12}){99}', csv), 'invalid operation samples')
                ops[label] = percentiles([int(n) for n in csv.split(',')])
            elif key == 'CP_APPEND':
                m = re.fullmatch(r'n=(\d+) old=(\d+) next=(\d+) full=(\d+) new_full=(\d+) old_ns=(\d+) new_ns=(\d+) hits=1', rest)
                require(m and cls == APPEND, 'invalid checkpoint append probe')
                n, old, new, full, new_full, before, after = map(int, m.groups())
                require(n == len(appends)+1 and all(natural(v) and v > 0 for v in (old, new, full, before, after))
                        and 0 <= new_full <= ROTATIONS['mixed']*1024 - 7296*1024
                        and 7296*1024 <= full <= ROTATIONS['mixed']*1024
                        and new_full <= new < old and full <= old, 'bad append counters')
                appends.append(dict(old_bytes=old, new_bytes=new, old_array=full, new_array=new_full,
                                    old_ns=before, new_ns=after))
            elif key in ('CP_BURST', 'CP_ROTATION'):
                expected, result = (DB, bursts) if key == 'CP_BURST' else (ROT, rotations)
                group, row = storage(key, rest)
                require(cls == expected and group not in result, 'duplicate or misplaced storage row')
                result[group] = row
    require(seen == CASES.keys() and ops.keys() == LABELS.keys() and bursts.keys() == set(map(str, WIDTHS)) and
            rotations.keys() == ROTATIONS.keys(), 'incomplete coverage')
    require(len(appends) == 6, 'incomplete checkpoint appends')
    return dict(operations=ops, sqlite=bursts, buffers=rotations, appends=appends)


def workload_id():
    root = Path('app/src/test/kotlin')
    # Include the actual fixtures, not the production source under test.
    digest = hashlib.sha256(json.dumps(CASES, sort_keys=True).encode())
    for name in sorted(CASES.keys() - {CARD}):  # both cloud classes live in one file
        digest.update((root / (name.replace('.', '/') + '.kt')).read_bytes())
    digest.update((root / 'app/daiyu/android/storage/CloudHistoryAllocation.kt').read_bytes())
    return digest.hexdigest()


def environment():
    cpu = next(line.split(':', 1)[1].strip() for line in Path('/proc/cpuinfo').read_text().splitlines()
               if line.startswith('model name'))
    jdk = (Path(os.environ['JAVA_HOME_21_X64']) / 'release').read_text()
    return dict(cpu=cpu, cores=os.cpu_count(), image=os.environ.get('ImageOS', 'ubuntu-26.04'), arch=os.environ['RUNNER_ARCH'],
                java=re.search(r'(?m)^JAVA_VERSION="([^"]+)"', jdk)[1])


def med(record, group, label, metric):
    values = [r[group][label][metric] for r in record['rounds']]
    require(len(values) == ROUNDS and all(natural(x) for x in values), 'invalid replicate values')
    return median(values)


def require_same_workload(now, previous):
    # Only fixed field names in diagnostics; never echo an artifact's values or keys.
    mismatch = [k for k in ('schema', 'workload_id') if k not in now or now[k] != previous.get(k)]
    left, right = now.get('environment'), previous.get('environment')
    if not isinstance(left, dict) or not isinstance(right, dict) or not left or left != right:
        keys = ('cpu', 'cores', 'image', 'arch', 'java')
        changed = [k for k in keys if isinstance(left, dict) and isinstance(right, dict) and left.get(k) != right.get(k)]
        mismatch.append('environment' + (':' + ','.join(changed) if changed else ''))
    require(not mismatch, 'incompatible reference: ' + ';'.join(mismatch))


def check_baseline(now, previous, expected_run):
    require(re.fullmatch('[1-9][0-9]{0,19}', expected_run) and previous['run_id'] == expected_run and
            re.fullmatch('[a-f0-9]{40}', previous['source_sha']) and previous['run_id'] != now['run_id'],
            'wrong reference run')
    require_same_workload(now, previous)


def report(now, prior=None):
    def current(*args):
        return med(now, *args)

    def delta(*args):
        if not prior:
            return '—'
        before = med(prior, *args)
        return f'{(current(*args) / before - 1) * 100:+.1f}%' if before else '—'

    def ms(ns):
        return f'{ns / 1e6:.4f}' if ns >= 100 else '<0.0001'

    lines = ['# 代鱼 · 云端合成压力巡检', '', f"提交 `{now['source_sha']}` · 运行 {now['run_id']} / {now['attempt']}",
             f"每轮 {sum(map(len, CASES.values()))} 项测试，{ROUNDS} 个独立测试 JVM，无跳过。",
             ('对照提交 `' + prior['source_sha'] + '` · 运行 ' + prior['run_id']) if prior else '本次建立基线，不报告跨版本提升。',
             '', '**这不是手机帧率。** 表中耗时是主机操作墙钟时间；不含真实触屏、显示、GPU 或厂商调度。',
             '各轮分别计算分位，再取三轮中位数。末列是与指定同配置基线的相对变化；仅供复核，不按耗时判失败。',
             '', '## 消息、卡片与 Markdown（毫秒）', '',
             '单项每轮预热 10 次，实测 100 次。新缓存指投影缓存为空，不是进程冷启动。按 P95 降序列出，不可相加。', '',
             '|场景|P50|P95|P99|三轮 P95 范围|P95 变化|', '|---|---:|---:|---:|---:|---:|']
    for op in sorted(LABELS, key=lambda x: current('operations', x, 'p95_ns'), reverse=True):
        spans = [r['operations'][op]['p95_ns'] for r in now['rounds']]
        values = [ms(current('operations', op, f'p{q}_ns')) for q in (50, 95, 99)]
        lines.append('|'.join(['', LABELS[op], *values, f'{ms(min(spans))}–{ms(max(spans))}',
                               delta('operations', op, 'p95_ns'), '']))
    lines += ['', '同一代码中交替测试工具块匹配与故意错位；不含预处理时间。每轮 100 对结果逐一等价，消费侧分别重建 0 / 100 次。',
              '5 会话为交替更新而非 5 个真实模型。Compose 校验正文追加不重复提交未变工作流、变化仍生效及文本局部失效，不计上屏帧。',
              '', '## 原生 SQLite 并发检查点（毫秒）', '',
              '每个写入者同步起跑 6 轮，正文前缀 112 万字符。入口等待为本轮累计等待除以进入次数，不可再加到保存耗时。单写者 P95 等于最大值。', '',
              '|写入者|每轮提交|保存 P50|保存 P95|平均入口等待|三轮 P95 范围|P95 变化|', '|---:|---:|---:|---:|---:|---:|---:|']
    for w in WIDTHS:
        width = str(w)
        p50, p95, wait = (current('sqlite', width, k) / 1000 for k in ('p50_us', 'p95_us', 'cp_wait_us_total'))
        spans = [r['sqlite'][width]['p95_us'] / 1000 for r in now['rounds']]
        change = delta('sqlite', width, 'p95_us')
        lines.append(f'|{w}|{6*w}|{p50:.2f}|{p95:.2f}|{wait/(6*w):.2f}|{min(spans):.2f}–{max(spans):.2f}|{change}|')
    lines += ['', '每个 JVM 原六波保存全部计入上表。下表分列首波最慢和后五波 P95，按三轮取中位数。尾部次数为三轮内达到各轮整体 P95 的样本总数（含并列）。', '',
              '|写入者|首波最慢 ms|后五波 P95 ms|后五波最慢 ms|第 1 至 6 波尾部次数|', '|---:|---:|---:|---:|---|']
    for w in WIDTHS:
        values = [f"{current('sqlite', str(w), k)/1000:.2f}" for k in ('first_max_us', 'later_p95_us', 'later_max_us')]
        counts = [str(sum(r['sqlite'][str(w)][k] for r in now['rounds'])) for k in WAVE_TAIL]
        lines.append('|' + str(w) + '|' + '|'.join(values) + '|' + ' / '.join(counts) + '|')
    lines += ['', '锁内耗时按每次进入取平均（毫秒），分别取三轮中位数。持锁含下列子项及事务收尾，不含入口等待。', '',
              '|写入者|持锁|编码|旧检查点核验或交接|消息初读|检查点与消息写入及复核|', '|---:|---:|---:|---:|---:|---:|']
    for w in WIDTHS:
        cells = [f"{current('sqlite', str(w), k)/(6000*w):.3f}" for k in TIMES]
        lines.append('|' + str(w) + '|' + '|'.join(cells) + '|')
    lines += ['', '第二波放行前读取一次累计值。后五波先逐轮扣除首波，再除以实际进入次数；各列分别取三个 JVM 的中位数。单位 ms，非 P95。', '',
              '|写入者|区间|平均等待|平均持锁|编码|旧记录或交接|消息初读|写入及复核|其余锁内|',
              '|---:|---|---:|---:|---:|---:|---:|---:|---:|']
    for w in WIDTHS:
        for first, label in ((True, '首波'), (False, '后五波')):
            values = []
            for run in now['rounds']:
                row = run['sqlite'][str(w)]
                split = [row['first_' + k] if first else row[k] - row['first_' + k] for k in PHASES]
                values.append(split + [split[1] - sum(split[2:])])
            count = w if first else w * 5
            times = [f'{median(col)/(1000*count):.3f}' for col in zip(*values)]
            lines.append(f'|{w}|{label}|' + '|'.join(times) + '|')
    lines += ['', '每轮均验证写入、故障回滚、重获存储租约后的恢复。这里只测后台保存，不能换算为主线程等待。', '',
              '## 固定顺序轮转（MiB）', '', '每组各轮转 8 次。新数组是累计分配的输出数组，不是峰值内存、GC 或磁盘写入量。', '',
              '|组别|总输出|新数组|校验证据命中/机会|新数组变化|', '|---|---:|---:|---:|---:|']
    for group in ROTATIONS:
        total, alloc, hits = (current('buffers', group, k) for k in ('output_bytes', 'new_payload_bytes', 'cp_proven_total'))
        width = 4 if group == 'mixed' else int(group)
        name = '4 路混合' if group == 'mixed' else f'{width} 路等长'
        change = delta('buffers', group, 'new_payload_bytes')
        lines.append(f'|{name}|{total/2**20:.3f}|{alloc/2**20:.3f}|{hits}/{width*7}|{change}|')
    lines += ['', '## 同进程配对：四路混合长度快照追加', '',
              '与上方原有固定轮转分开。按历史在前、增量在后的存储顺序，四路每轮合计 11.922 MiB。',
              '各 JVM 预热两轮，交替先后六轮；下表为每轮四次编码及缓存交接合计的中位数。',
              '旧路径和新路径每次比对完整输出。累计分配是同线程 JVM 计量，不是堆峰值或整笔事务时间。',
              '此处模拟已核实的旧版本；另用原生 SQLite 验证等长异文、故障回滚及重获租约恢复。', '',
              '|独立 JVM|原分配 MiB|新分配 MiB|原新建输出 MiB|现新建输出 MiB|原耗时 ms|现耗时 ms|',
              '|---|---:|---:|---:|---:|---:|---:|']
    for i, run in enumerate(now['rounds'], 1):
        fields = ('old_bytes', 'new_bytes', 'old_array', 'new_array', 'old_ns', 'new_ns')
        vals = [median(row[k] for row in run['appends']) / (1e6 if k.endswith('_ns') else 2**20) for k in fields]
        lines.append(f'|{i}|' + '|'.join(f'{v:.3f}' for v in vals) + '|')
    return '\n'.join(lines) + '\n'


def main():
    if sys.argv[1:] == ['filters']:
        for cls, methods in CASES.items():
            for method in methods:
                print(cls + '.' + method)
        return
    root, out = map(Path, sys.argv[1:3])
    data = dict(schema=SCHEMA, source_sha=os.environ['GITHUB_SHA'], run_id=os.environ['GITHUB_RUN_ID'],
                attempt=int(os.environ['GITHUB_RUN_ATTEMPT']), workload_id=workload_id(), environment=environment(),
                rounds=[collect(root / str(n)) for n in range(1, ROUNDS + 1)])
    prior = None
    reference = os.environ.get('BASELINE_RUN_ID')
    if reference:
        path = root / 'base/report.json'
        require(path.stat().st_size <= 128 * 1024, 'oversize report')
        prior = json.loads(path.read_text())
        check_baseline(data, prior, reference)
        data['reference'] = dict(run_id=reference, source_sha=prior['source_sha'])
    text = report(data, prior)
    out.mkdir(parents=True, exist_ok=True)
    (out / 'report.json').write_text(json.dumps(data, indent=2, sort_keys=True) + '\n')
    (out / 'report.md').write_text(text)
    print(text)


if __name__ == '__main__':
    main()
