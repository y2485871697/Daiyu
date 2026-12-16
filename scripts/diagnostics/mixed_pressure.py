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
    if not (draws and overlap and len(rows[-2]) == 12 and len(rows[-1]) == 5):
        return False
    kind,p95,p99,maximum,read,wait,held,hits,cold,prior,initial,write = rows[-2]
    return (kind == 3 and 0 < p95 <= p99 <= maximum and min(read,wait,held) > 0 and hits+cold <= 5100
            and min(prior,initial,write)>0 and prior+initial+write <= held
            and rows[-1][:2] == [4,20] and 0 < rows[-1][2] <= cap and rows[-1][3] > 0)


def parse(lines, save):
    rows = []
    ok = tests = finished = oom = failed = 0
    for line in lines:
        line = line.rstrip('\r\n')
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
    passed = ok == tests == finished == 1 and not (failed or oom) and validated(rows)
    if not passed:
        print("runner flags", ok, tests, finished, oom, failed, int(validated(rows)))
    save(rows, 'passed' if passed else 'oom' if oom else 'incomplete')
    return passed


if __name__ == '__main__':
    dst = Path('mixed20.json')
    def save(rows,state):
        record = dict(source_sha=os.environ['SOURCE_SHA'], build=int(os.environ['SOURCE_RUN_ID']),
                      run=int(os.environ['GITHUB_RUN_ID']), attempt=int(os.environ['GITHUB_RUN_ATTEMPT']),
                      state=state, counters=rows)
        tmp = dst.with_suffix('.part')
        tmp.write_text(json.dumps(record)+'\n')
        tmp.replace(dst)
        print(state, rows[-1] if rows else [])
    if not parse(sys.stdin,save):
        raise SystemExit(1)
