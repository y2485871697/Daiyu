from scripts.diagnostics.mixed_pressure import parse, goals
from pathlib import Path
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

    def test_cap_and_rejected_samples_are_explicit(self):
        self.check([l.replace('603979776,67108864','536870912,0') for l in self.sample()],'passed')
        src = Path('app/src/androidTest/kotlin/app/daiyu/android/MixedTwentyPressure.kt').read_text()
        self.assertIn('before != after',src)
        self.assertIn('invalid.incrementAndGet()',src)
        self.assertIn('reachabilityFence(reserve)',src)
        self.assertNotIn('System.gc()',src)

    def test_only_cloud_emulator_and_bound_compile(self):
        script = Path('scripts/diagnostics/mixed_pressure.sh')
        subprocess.run(['bash','-n',script],check=True)
        text = script.read_text()
        self.assertLess(text.index('ro.kernel.qemu'), text.index('adb install'))
        self.assertIn('mixed20 cloud-only',text)
        self.assertNotIn('tee ', text)
        flow = Path('.github/workflows/cloud-pressure.yml').read_text().split('  mixed:\n')[1]
        for token in ['verify_smoke_source.py','verify_certificate','sha256sum -c','api-level: 35','heap-size: 512M','path: mixed20.json']:
            self.assertIn(token, flow)
