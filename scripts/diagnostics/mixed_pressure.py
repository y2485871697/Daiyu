"""Numeric allowlist: never publish instrumentation output, even on failure."""
import json
import os
from pathlib import Path
import re
import sys


def validated(rows):
    if not rows or len(rows[0]) != 4 or rows[0][:2] != [1,35] or not 0 < rows[0][2] <= 768*2**20:
        return False
    waves = [0,1,2,3,*range(16,257,16)]
    if len(rows) != len(waves)+3:
        return False
    cap = rows[0][2]
    if rows[0][3] != max(0,cap-512*2**20):
        return False
    for i, w in enumerate(waves,1):
        record = rows[i]
        n = (20 if w else 0) + sum(1 for j in range(1,min(246,w)) for k in range(20) if (j-1)%7 == k%7)
        if len(record) != 12 or record[:5] != [2,w,20*w,n,80*w]:
            return False
        _,_,_,_,_,draws,overlap,current,peak,gc,blocked,_ = record
        if not (0 < current <= peak <= cap and overlap <= 20*w and blocked <= gc):
            return False
        if i > 1 and any(record[j] < rows[i-1][j] for j in (5,6,8,9,10,11)):
            return False
    if not (draws and overlap and len(rows[-2]) == 12 and len(rows[-1]) == 12):
        return False
    kind,p95,p99,maximum,read,wait,held,hits,cold,prior,initial,write = rows[-2]
    return (kind == 3 and 0 < p95 <= p99 <= maximum and min(read,wait,held) > 0 and hits+cold <= 5100
            and min(prior,initial,write)>0 and prior+initial+write+rows[-1][6] <= held
            and min(rows[-1][6:])>0 and sum(rows[-1][7:])<=write
            and 0<=rows[-1][5]<=5120*8*2**20
            and rows[-1][:2] == [4,20] and 0 < rows[-1][2] <= cap and rows[-1][3] > 0)


def goals(rows):
    # Performance gates are not a substitute for the runner's integrity checks.
    if not validated(rows):
        raise ValueError('incomplete')
    _,p95,p99,_,read,wait,held,*_ = rows[-2]
    _,_,writes,_,_,_,_,current,peak,gc,blocking,_ = rows[-3]
    reserve = rows[0][3]
    metrics = (peak-reserve, current-reserve, p95, p99, wait, held, read, gc, blocking)
    def score(high, tail, p, q, queue, lock, history, total, blocked):
        limits = (high*2**20,tail*2**20,p*1000,q*1000,queue*writes*1000,lock*writes*1000,history*1000,total,blocked)
        return [int(x<=y) for x,y in zip(metrics,limits)]
    return [score(460,410,1000,1500,500,50,600,2500,300),score(420,370,500,800,200,25,300,1000,50)]


# Process counters, never individual UI wait times. Slots 0..3 are disjoint
# waves 1 / 2-16 / 17-240 / 241-256. The remaining slots replay serially:
# control, fixture, full encoding, packing, bind+length, bind+proof,
# cold/second history, receipt restore, recovered checkpoint read.
# Columns: slot, attempts, rejected, us, allocated/freed bytes, GC count/ms,
# blocking GC count/ms. Rejected deltas contribute to neither time nor bytes.
def parse(lines, save, phases=None, allocations=None, startup=None, proof=None, pages=None, writes=None, compare=None, paired=None, history=None, tail=None, holds=None, slabs=None):
    rows = []
    ok = tests = finished = oom = failed = 0
    for line in lines:
        line = line.rstrip('\r\n')
        # Four disjoint windows. Each row: wave of maximum, count >= 1 s,
        # maximum ns, gate / preparation / monitor / held / remainder, five
        # nested own intervals, overlapping peer holds + same five subsets,
        # active readers at call entry. Overlap is not additive or causal.
        if line.startswith('INSTRUMENTATION_STATUS: dbtail=') and tail is not None:
            payload = line.split('=', 1)[1]
            if (len(tail) >= 4 or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){19}', payload)):
                failed = 1
                continue
            v = list(map(int, payload.split(',')))
            lo, hi = ((1, 1), (2, 16), (17, 240), (241, 256))[len(tail)]
            w, seconds, duration = v[:3]
            readers = 20 if w == 1 else 0 if w > 246 else 2 if (w-2)%7 == 6 else 3
            if (not lo <= w <= hi or seconds > (hi-lo+1)*20 or (seconds > 0) != (duration >= 10**9)
                    or not 0 < duration//1000 <= rows[-2][3] or v[19] > readers
                    or sum(v[3:8]) != duration or v[6] == 0 or sum(v[8:13]) > v[6]
                    or v[13]+v[6] > duration or sum(v[14:19]) > v[13]):
                failed = 1
                continue
            tail.append(v)
        # Same winning call as dbtail, not independently selected extrema.
        # Peer count, longest clipped hold, clipped queue and monitor overlaps.
        # Then own / peer: setup, four through-UPDATE slices, three nested
        # verification slices, publication+cleanup after transaction return.
        if line.startswith('INSTRUMENTATION_STATUS: dbhold=') and holds is not None:
            payload = line.split('=', 1)[1]
            if (tail is None or len(tail) != 4 or len(holds) >= 4 or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){23}', payload)):
                failed = 1
                continue
            t = tail[len(holds)]
            v = list(map(int, payload.split(',')))
            def fits(offset, start, held):
                return (sum(v[offset+1:offset+5]) == t[start+2]
                        and sum(v[offset+5:offset+8]) <= t[start+3]
                        and v[offset] + v[offset+8] + sum(t[start:start+5]) <= held)
            if (v[:2] != [t[0], t[2]] or v[2] > 19 or not v[3] <= t[13] <= v[2]*v[3]
                    or (v[2] > 0) != (t[13] > 0) or v[4] > t[3] or v[5] > t[5]
                    or v[4]+v[5] > t[13] or t[13]-v[4]-v[5] > t[4]+t[7]
                    or not fits(6, 8, t[6]) or not fits(15, 14, t[13])):
                failed = 1
                continue
            holds.append(v)
        if line.startswith('INSTRUMENTATION_STATUS: dbslabs=') and slabs is not None:
            # wave, strict streaming B, reused column B, evicted B, larger-loan B,
            # single-column fallbacks, fresh payload/column/scratch B. Not additive.
            payload = line.split('=', 1)[1]
            if (len(slabs) >= 16 or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){8}', payload)):
                failed = 1
                continue
            v = list(map(int, payload.split(',')))
            if (v[0] != len(slabs)+1 or (slabs and any(x<y for x,y in zip(v, slabs[-1])))
                    or v[5] > 3*6*rows[-3][3]):
                failed = 1
                continue
            slabs.append(v)
        if line.startswith('INSTRUMENTATION_STATUS: dbhistory=') and history is not None:
            payload = line.split('=', 1)[1]
            if (len(history) >= 16 or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){8}', payload)):
                failed = 1
                continue
            v = list(map(int, payload.split(',')))
            w, allocated, freed, receipts, running, cold, requested, fresh, restored = v
            reads = 20 + sum(1 for j in range(len(history)) for k in range(20) if j%7 == k%7)
            if (w != len(history)+1 or (history and any(x<y for x,y in zip(v, history[-1])))
                    or receipts > reads*6 or running > reads or receipts+running+cold != reads*8
                    or fresh > requested or restored > requested):
                failed = 1
                continue
            history.append(v)
        if line.startswith('INSTRUMENTATION_STATUS: dbpaired=') and paired is not None:
            payload = line.split('=', 1)[1]
            if (paired or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[1-9][0-9]{0,15}(,[1-9][0-9]{0,15}){35}', payload)):
                failed = 1
                continue
            paired.extend(map(int, payload.split(',')))
        if line.startswith('INSTRUMENTATION_STATUS: dbcompare=') and compare is not None:
            payload = line.split('=', 1)[1]
            if (compare or len(rows) != 23 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){4}(,[1-9][0-9]{0,15}){4}', payload)):
                failed = 1
                continue
            values = list(map(int, payload.split(',')))
            if (values[0] > 5120 or values[1] > rows[-1][6] or sum(values[2:5]) > rows[-1][-1]
                    or (not values[0] and any(values[2:5]))):
                failed = 1
                continue
            compare.extend(values)
        if line.startswith('INSTRUMENTATION_STATUS: dbwrites=') and writes is not None:
            payload = line.split('=', 1)[1]
            if writes or len(rows) != 23 or not re.fullmatch(r'[1-9][0-9]{0,15}(,[1-9][0-9]{0,15}){17}', payload):
                failed = 1
                continue
            writes.extend(map(int, payload.split(',')))
        if line.startswith('INSTRUMENTATION_STATUS: dbpages=') and pages is not None:
            payload = line.split('=', 1)[1]
            if (pages or len(rows) != 22 or not re.fullmatch(
                    r'-?[0-9]{1,10},(512|1024|2048|4096|8192|16384|32768|65536),60(,[1-9][0-9]{0,15}){6}', payload)):
                failed = 1
                continue
            pages.extend(map(int, payload.split(',')))
        if line.startswith('INSTRUMENTATION_STATUS: dbproof=') and proof is not None:
            payload = line.split('=', 1)[1]
            if proof or len(rows) != 22 or not re.fullmatch(r'120(,[1-9][0-9]{0,15}){3}', payload):
                failed = 1
                continue
            proof.extend(map(int, payload.split(',')))
        if line.startswith('INSTRUMENTATION_STATUS: dbstartup=') and startup is not None:
            payload = line.split('=', 1)[1]
            if (len(rows) != 23 or len(startup) >= 16 or not validated(rows)
                    or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){8}', payload)):
                failed = 1
                continue
            row = list(map(int, payload.split(',')))
            w, count, high, built, saved, readers, end, gc, blocked = row
            # Work counters are sampled separately, so a write can finish between reads.
            if (w != len(startup)+1 or not 0 < end <= rows[0][2] or not blocked <= gc <= rows[-3][9]
                    or (startup and (gc < startup[-1][7] or blocked < startup[-1][8]))
                    or (not count and any(row[2:6])) or (count and not (
                        0 < high <= rows[-3][8] and (w-1)*20 <= min(built,saved) <= max(built,saved) <= w*20
                        and readers <= (20 if w == 1 else 3)))):
                failed = 1
                continue
            startup.append(row)
        if line.startswith('INSTRUMENTATION_STATUS: dballoc=') and allocations is not None:
            payload = line.split('=', 1)[1]
            i = len(allocations)
            if i >= 14 or len(rows) != 23 or not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){9}', payload):
                failed = 1
                continue
            row = list(map(int, payload.split(',')))
            if (row[:2] != [i, 1 if i < 4 else 20] or row[2] > row[1]
                    or (row[2] == row[1] and any(row[3:]))):
                failed = 1
                continue
            allocations.append(row)
        if line.startswith('INSTRUMENTATION_STATUS: dbphases=') and phases is not None:
            payload = line.split('=', 1)[1]
            if not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){9}', payload) or len(phases) >= 4:
                failed = 1
                continue
            row = list(map(int, payload.split(',')))
            if row[0] != (1,16,240,256)[len(phases)] or (phases and any(x<y for x,y in zip(row, phases[-1]))):
                failed = 1
                continue
            phases.append(row)
        if line.startswith('INSTRUMENTATION_STATUS: mixed20='):
            payload = line.split('=',1)[1]
            if not re.fullmatch(r'[0-9]{1,16}(,[0-9]{1,16}){2,11}',payload) or len(rows) >= 23:
                failed = 1
                continue
            rows.append(list(map(int,payload.split(','))))
            save(rows, 'running')
        if 'OutOfMemoryError' in line:
            oom = 1
        if line.startswith('INSTRUMENTATION_STATUS_CODE: -') or 'FAILURES!!!' in line or 'INSTRUMENTATION_FAILED' in line:
            failed = 1
        ok += line == 'INSTRUMENTATION_STATUS_CODE: 0'
        tests += line == 'INSTRUMENTATION_STATUS: test=testTwentyMixed' and not tests
        finished += line == 'INSTRUMENTATION_CODE: -1'
    if allocations is not None and len(allocations) != 14:
        failed = 1
    if startup is not None and (len(startup) != 16 or not validated(rows)
                                or sum(row[1] for row in startup) > rows[-1][3]):
        failed = 1
    if proof is not None and not proof:
        failed = 1
    if pages is not None and not pages:
        failed = 1
    if writes is not None and not writes:
        failed = 1
    if compare is not None and not compare:
        failed = 1
    if paired is not None and not paired:
        failed = 1
    if tail is not None:
        if len(tail) != 4 or not validated(rows) or max(v[2] for v in tail)//1000 != rows[-2][3]:
            failed = 1
        else:
            slow = sum(v[1] for v in tail)
            # Match the original sorted positions 4863 and 5068 exactly.
            if ((slow >= 257) != (rows[-2][1] >= 10**6) or (slow >= 52) != (rows[-2][2] >= 10**6)):
                failed = 1
    if holds is not None and len(holds) != 4:
        failed = 1
    if slabs is not None and (len(slabs) != 16 or (history is not None and
            any(s[4] + h[7] > h[6] for s, h in zip(slabs, history)))):
        failed = 1
    if history is not None and len(history) != 16:
        failed = 1
    passed = ok == tests == finished == 1 and not (failed or oom) and validated(rows)
    if not passed:
        print("runner flags", ok, tests, finished, oom, failed, int(validated(rows)))
    save(rows, 'passed' if passed else 'oom' if oom else 'incomplete')
    return passed


if __name__ == '__main__':
    index = int(os.environ.get('DB_ROUND', '1'))
    if index not in (1, 2, 3):
        raise SystemExit(2)
    dst = Path('mixed20.json' if index == 1 else f'mixed20-{index}.json')
    startup = []
    proof = []
    pages = []
    writes = []
    compare = []
    paired = []
    history = []
    slabs = []
    tail = []
    holds = []
    phases = []
    allocations = []
    def save(rows,state):
        record = dict(source_sha=os.environ['SOURCE_SHA'], build=int(os.environ['SOURCE_RUN_ID']),
                      run=int(os.environ['GITHUB_RUN_ID']), attempt=int(os.environ['GITHUB_RUN_ATTEMPT']),
                      state=state, counters=rows, db_round=index)
        if state == 'passed':
            record['goals'] = goals(rows)
            record['db_alloc_v1'] = allocations
            record['db_startup_v1'] = startup
            record['db_proof_ns_v1'] = proof
            record['db_pages_ns_v1'] = pages
            record['db_writes_ns_v1'] = writes
            record['db_compare_v1'] = compare
            record['db_paired_ns_v1'] = paired
            record['db_history_v1'] = history
            record['db_slabs_v1'] = slabs
            record['db_tail_ns_v1'] = tail
            record['db_hold_ns_v1'] = holds
            if len(phases) == 4 and phases[-1][1:3] == rows[-2][5:7]:
                record['db_phases_us'] = phases
        tmp = dst.with_suffix('.part')
        tmp.write_text(json.dumps(record)+'\n')
        tmp.replace(dst)
        print(state, rows[-1] if rows else [])
    if not parse(sys.stdin,save,phases,allocations,startup,proof,pages,writes,compare,paired,history,tail,holds,slabs):
        raise SystemExit(1)
