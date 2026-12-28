from scripts.diagnostics.mixed_pressure import parse, goals
from pathlib import Path
import os
import subprocess
import unittest


class CloudMixedTest(unittest.TestCase):
    def sample(self):
        rows = [[1,35,603979776,67108864]]
        n = 0
        for w in range(257):
            if w in (0,1,2,3) or w%16 == 0:
                rows.append([2,w,20*w,n,80*w,w,w,20000,40000,w,0,w*200])
            if w == 0:
                n += 20
            elif w <= 245:
                n += 2 if w%7 == 0 else 3
        self.assertEqual(n,720)
        rows.extend([[3,100,110,120,200,350,500,25,4500,90,80,110],[4,20,16000,9000,5,5000000000,70,20,20,20,20,20]])
        return ['INSTRUMENTATION_STATUS: test=testTwentyMixed','private'] + [
            'INSTRUMENTATION_STATUS: mixed20='+','.join(map(str,row)) for row in rows
        ] + ['INSTRUMENTATION_STATUS_CODE: 0','INSTRUMENTATION_CODE: -1']

    def check(self, lines, state):
        out = []
        self.assertEqual(parse(lines,lambda rows,s:out.append((list(rows),s))),state=='passed')
        self.assertEqual(out[-1][1],state)
        self.assertNotIn('private',repr(out))

    def test_only_complete_numeric_protocol(self):
        lines = self.sample()
        self.check(lines,'passed')
        self.check(lines+['OutOfMemoryError private'],'oom')
        self.check(lines[:-1],'incomplete')
        self.check(lines+lines,'incomplete')
        self.check(lines+['INSTRUMENTATION_STATUS: mixed20=private'],'incomplete')
        for a,b in [('4,20,','4,19,'),('67108864','0'),('4500,90','5100,90'),('70,20,20','70,55,20'),('5000000000','99999999999'),('80,110','800,110'),('9000,5','0,5'),('40000','618663760'),('5120,720','5120,719'),('20480','20479'),('1,35,','1,34,'),
                    ('100,110,120','100,90,120'),('20000,40000','50000,40000'),('testTwentyMixed','other')]:
            self.check([l.replace(a,b) for l in lines],'incomplete')

    def test_goals_are_separate_from_correctness_and_use_unrounded_totals(self):
        samples=[]
        self.assertTrue(parse(self.sample(),lambda rows,s:samples.append((list(rows),s))))
        rows=samples[-1][0]
        rows[-3][7:11]=[474*2**20,524*2**20,2500,300]
        rows[-2][1:7]=[1000000,1500000,1600000,600000,5120*500000,5120*50000]
        self.assertEqual([[1]*9,[0]*9],goals(rows))
        rows[-2][5]+=1
        self.assertEqual([1,1,1,1,0,1,1,1,1],goals(rows)[0])
        with self.assertRaises(ValueError): goals(rows[:-1])

    def test_optional_phases_are_bounded_numeric_and_do_not_change_scores(self):
        prefix = 'INSTRUMENTATION_STATUS: dbphases='
        lines = [prefix + str(w) + ',1' * 9 for w in (1,16,240,256)]
        phases = []
        results = []
        self.assertTrue(parse(self.sample() + lines, lambda rows,s: results.append(rows), phases))
        self.assertEqual(len(phases), 4)
        self.assertEqual(len(results[-1]), 23)
        for bad in [prefix+'private', lines[1], lines[0]+',2', lines[0][:-1]]:
            self.assertFalse(parse(self.sample() + [bad], lambda *_: None, []))

    def test_allocation_replay_requires_complete_bounded_numeric_rows(self):
        prefix = 'INSTRUMENTATION_STATUS: dballoc='
        data = [prefix + f'{i},{1 if i<4 else 20},0,111,222,333,1,3,0,0' for i in range(14)]
        def run(rows, passed):
            recorded = []
            saved = []
            lines = self.sample()
            self.assertEqual(parse(lines[:-2]+rows+lines[-2:], lambda r,s: saved.append((list(r),s)),
                                   [], recorded), passed)
            self.assertNotIn('private', repr(recorded))
            if passed:
                self.assertEqual(len(recorded), 14)
                self.assertEqual(goals(saved[-1][0]), [[1]*9]*2)
        run(data, True)
        run([prefix+'0,1,1,0,0,0,0,0,0,0']+data[1:], True)
        for bad in [[], data[:-1], data[::-1], data+data[:1], data+[prefix+'private']]:
            run(bad, False)
        for bad in ['0,1,1,1,0,0,0,0,0,0', '0,1,2,0,0,0,0,0,0,0', '0,20,0,0,0,0,0,0,0,0',
                    '0,1,0,0,0,0,0,0,0,private', '0,1,0,0,0,0,0,0,0,12345678901234567']:
            run([prefix+bad]+data[1:], False)

    def test_startup_is_numeric_complete_and_separate_from_scored_peak(self):
        prefix = 'INSTRUMENTATION_STATUS: dbstartup='
        data = [prefix + f'{i},10,39999,{20*i},{20*i-1},2,27000,{i},0' for i in range(1,17)]
        def run(rows):
            recorded = []
            lines = self.sample()
            passed = parse(lines[:-2]+rows+lines[-2:], lambda *_: None, startup=recorded)
            self.assertNotIn('private', repr(recorded))
            return passed
        self.assertTrue(run(data))
        self.assertTrue(run([prefix+'1,0,0,0,0,0,27000,1,0']+data[1:]))
        for bad in [[], data[:-1], data[::-1], data+data[:1], data+[prefix+'private']]:
            self.assertFalse(run(bad))
        for bad in ['1,1,40001,20,0,0,1,1,0','1,1,3,21,20,0,1,1,0','1,1,3,20,20,21,1,1,0',
                    '1,1,3,20,20,2,1,1,2','1,0,3,20,20,2,1,1,1','1,9001,3,20,20,2,1,1,1']:
            self.assertFalse(run([prefix+bad]+data[1:]))

    def test_only_complete_post_score_proof_costs(self):
        prefix = 'INSTRUMENTATION_STATUS: dbproof='
        lines = self.sample()
        good = prefix+'120,123,456,789'
        proof = []
        self.assertTrue(parse(lines[:-3]+[good]+lines[-3:], lambda *_: None, proof=proof))
        self.assertEqual(proof, [120,123,456,789])
        for bad in [[], [good,good], [prefix+'private'], [prefix+'120,1,2,0'], [prefix+'1,2,3,4']]:
            self.assertFalse(parse(lines[:-3]+bad+lines[-3:], lambda *_: None, proof=[]))
        self.assertFalse(parse(lines+[good], lambda *_: None, proof=[]))

    def test_pages_accept_only_one_post_score_numeric_record(self):
        lines = self.sample()
        prefix = 'INSTRUMENTATION_STATUS: dbpages='
        good = prefix+'-4096,4096,60,11,22,33,44,55,66'
        result = []
        self.assertTrue(parse(lines[:-3]+[good]+lines[-3:], lambda *_: None, pages=result))
        self.assertEqual(result, [-4096,4096,60,11,22,33,44,55,66])
        for bad in [[], [good,good], [prefix+'private'], [good+',9'], [good.replace(',60,', ',6,')],
                    [good.replace(',4096,', ',1,')], [good.replace(',11,', ',0,')]]:
            self.assertFalse(parse(lines[:-3]+bad+lines[-3:], lambda *_: None, pages=[]))
        self.assertFalse(parse(lines+[good], lambda *_: None, pages=[]))

    def test_write_rounds_require_all_six_permutations(self):
        lines = self.sample()
        prefix = 'INSTRUMENTATION_STATUS: dbwrites='
        good = prefix+','.join(map(str,range(1,19)))
        result = []
        self.assertTrue(parse(lines[:-2]+[good]+lines[-2:], lambda *_: None, writes=result))
        self.assertEqual(result, list(range(1,19)))
        for bad in [[], [good,good], [prefix+'private'], [good+',9'], [good[:-3]], [good[:-2]+'0']]:
            self.assertFalse(parse(lines[:-2]+bad+lines[-2:], lambda *_: None, writes=[]))

    def test_history_windows_cover_all_rows_and_reject_extra_data(self):
        lines = self.sample()
        def check(seq):
            out = []
            result = parse(lines[:-2]+seq+lines[-2:], lambda *_:None,history=out)
            self.assertNotIn('private', repr(out))
            return result
        prefix = 'INSTRUMENTATION_STATUS: dbhistory='
        data = []
        reads = 20
        for w in range(1,17):
            data.append(prefix+f'{w},{w},0,{reads*6},{reads},{reads},350,10,5')
            reads += 2 if w%7 == 0 else 3
        self.assertTrue(check(data))
        for bad in [[],data[:-1],data[::-1],data+[data[0]],data+[prefix+'private']]:
            self.assertFalse(check(bad))
        for bad in ['1,1,0,120,20,19,350,10,5','1,1,0,120,20,20,9,10,5',
                    '1,1,0,120,20,20,10,10,11','1,1,0,121,20,19,350,10,5']:
            self.assertFalse(check([prefix+bad]+data[1:]))

    def test_slab_counters_are_numeric_monotone_and_not_scores(self):
        prefix = 'INSTRUMENTATION_STATUS: dbslabs='
        lines = self.sample()
        seq = [prefix+str(w)+',1,2,3,4,5,6,7,8' for w in range(1,17)]
        def check(data):
            slabs = []
            ok = parse(lines[:-2]+data+lines[-2:], lambda *_: None, slabs=slabs)
            self.assertNotIn('private', repr(slabs))
            return ok
        self.assertTrue(check(seq))
        for invalid in ([], seq[:-1], seq[::-1], seq+[seq[-1]], seq+[prefix+'private'],
                        [seq[0]+',9']+seq[1:], seq[:-1]+[seq[-1][:-1]+'0'],
                        [seq[0].replace(',5,', ',13000,')]+seq[1:]):
            self.assertFalse(check(invalid))

    def test_paired_prefix_control_has_six_complete_passes(self):
        lines = self.sample()
        prefix = 'INSTRUMENTATION_STATUS: dbpaired='
        good = prefix + ','.join(map(str,range(1,37)))
        values = []
        self.assertTrue(parse(lines[:-2]+[good]+lines[-2:], lambda *_: None, paired=values))
        self.assertEqual(list(range(1,37)), values)
        for bad in [[], [good,good], [prefix+'private'], [good+',9'], [good[:-3]], [good[:-2]+'0']]:
            self.assertFalse(parse(lines[:-2]+bad+lines[-2:], lambda *_: None, paired=[]))
        self.assertFalse(parse(lines[:-3]+[good]+lines[-3:], lambda *_: None, paired=[]))

    def test_comparison_windows_are_nested_and_numeric(self):
        prefix = 'INSTRUMENTATION_STATUS: dbcompare='
        lines = self.sample()
        def attempt(data):
            record = []
            success = parse(lines[:-2]+[prefix+v for v in data]+lines[-2:], lambda *_: None, compare=record)
            self.assertNotIn('private', repr(record))
            return success
        good = '5120,70,6,7,7,1,2,3,4'
        self.assertTrue(attempt([good]))
        self.assertTrue(attempt(['0,23,0,0,0,1,2,3,4']))
        for bad in [[], [good,good], ['private'], [good+',1'], [good[:-1]+'0'], [good.replace('5120','0')],
                    [good.replace('5120','5121')], [good.replace('70','71')], [good.replace(',6,',',7,')]]:
            self.assertFalse(attempt(bad))

    def test_mixed_tail_requires_actual_maximum_and_disjoint_subsets(self):
        prefix = 'INSTRUMENTATION_STATUS: dbtail='
        def sample(w):
            return [w,0,120999,50000,10000,20000,40000,999]+[5000]*5+[70000]+[10000]*5+[0]
        data = [sample(w) for w in (1,8,240,247)]
        def check(records, score='100,110,120', early=False):
            lines = [l.replace('100,110,120', score) for l in self.sample()]
            i = -3 if early else -2
            saved=[]
            extra=[prefix+','.join(map(str,r)) for r in records]
            ok=parse(lines[:i]+extra+lines[i:],lambda *_:None,tail=saved)
            self.assertNotIn('private', repr(saved))
            if ok: self.assertEqual(saved, records)
            return ok
        self.assertTrue(check(data))
        self.assertFalse(check(data,early=True))
        self.assertFalse(check(data,'100,110,121'))
        for bad in ([],data[:-1],data[::-1],data+data[:1],data+[['private']]):
            self.assertFalse(check(bad))
        for slot,index,value in ((0,0,2),(0,1,1),(0,2,120998),(1,19,3),(3,19,1),
                                 (0,8,30000),(0,13,81000),(0,14,31000),(2,3,'private')):
            changed=[r.copy() for r in data]
            changed[slot][index]=value
            self.assertFalse(check(changed))
        large=[r.copy() for r in data]
        large[1][1:4]=[1,1000000000,999929001]
        self.assertTrue(check(large,'100,110,1000000'))
        large[1][1]=52
        self.assertFalse(check(large,'100,110,1000000'))
        self.assertTrue(check(large,'100,1000000,1000000'))
        large[1][1]=301
        self.assertFalse(check(large,'1000000,1000000,1000000'))

    def test_hold_subsets_must_match_the_exact_same_tail(self):
        lines = self.sample()
        def emit(name, row): return 'INSTRUMENTATION_STATUS: '+name+'='+','.join(map(str,row))
        waves = (1, 8, 240, 247)
        tail = [emit('dbtail', [w,0,120999,50000,10000,20000,40000,999]+[5000]*5+[70000]+[10000]*5+[0]) for w in waves]
        holds = [[w,120999,7,10000,45000,15000]+[1000,1000,1000,1000,2000,1000,2000,1000,2000]
                 +[8000,2000,3000,1000,4000,4000,4000,2000,7000] for w in waves]
        def valid(rows, before=False):
            out=[]
            data=[emit('dbhold', row) for row in rows]
            ok=parse(lines[:-2]+(data+tail if before else tail+data)+lines[-2:],lambda *_:None,tail=[],holds=out)
            self.assertNotIn('private',repr(out))
            if ok: self.assertEqual(out, rows)
            return ok
        self.assertTrue(valid(holds))
        self.assertFalse(valid(holds, True))
        for bad in ([], holds[:-1], holds[::-1], holds+holds[:1], holds+[['private']]):
            self.assertFalse(valid(bad))
        for index, value in ((0,2),(1,121000),(2,20),(3,9999),(3,71000),(4,50001),(5,20001),
                             (4,40000),(6,15000),(7,999),(12,4000),(15,15000),(18,0),(20,5000),(23,'private')):
            changed=[r.copy() for r in holds]
            changed[0][index]=value
            self.assertFalse(valid(changed))

    def test_cap_and_rejected_samples_are_explicit(self):
        self.check([l.replace('603979776,67108864','536870912,0') for l in self.sample()],'passed')
        src = Path('app/src/androidTest/kotlin/app/daiyu/android/MixedTwentyPressure.kt').read_text()
        self.assertIn('before != after',src)
        self.assertIn('invalid.incrementAndGet()',src)
        self.assertIn('reachabilityFence(reserve)',src)
        self.assertNotIn('System.gc()',src)

    def test_only_cloud_emulator_and_bound_compile(self):
        script = Path('scripts/diagnostics/mixed_pressure.sh')
        # Match the runner's Git Bash, not System32's optional WSL launcher.
        bash = Path(os.environ['ProgramFiles']) / 'Git/bin/bash.exe' if os.name == 'nt' else 'bash'
        text = script.read_text(encoding='utf-8')
        subprocess.run([bash, '-n'], input=text.encode('utf-8'), check=True)
        self.assertLess(text.index('ro.kernel.qemu'), text.index('adb install'))
        self.assertIn('mixed20 cloud-only',text)
        self.assertNotIn('tee ', text)
        flow = Path('.github/workflows/cloud-pressure.yml').read_text().split('  mixed:\n')[1]
        for token in ['verify_smoke_source.py','verify_certificate','sha256sum -c','api-level: 35','heap-size: 512M','mixed20.json','mixed20-2.json','mixed20-3.json','MIXED_ROUNDS: ${{ inputs.mixed_rounds }}']:
            self.assertIn(token, flow)
