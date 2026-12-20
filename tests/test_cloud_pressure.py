import copy
import json
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest
from xml.etree import ElementTree as ET

from scripts.diagnostics import cloud_pressure as cp


class CloudPressureTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name)
        self.log = self.path / 'gradle.log'
        self.log.write_text('> Task :app:testDebugUnitTest\nTest JVM: task=:app:testDebugUnitTest version=21\n'
                            '> Task :app:testDebugUnitTest\n')
        for cls, methods in cp.CASES.items():
            suite = ET.Element('testsuite', name=cls, tests=str(len(methods)), skipped='0', failures='0', errors='0')
            for method in methods:
                ET.SubElement(suite, 'testcase', classname=cls, name=method)
            stdout = ['unrelated raw output']
            common = dict(cp_mismatch_total=0, cp_retire_hit_total=0, cp_absent_total=0, private='not a metric')
            if cls == cp.DB:
                for w in cp.WIDTHS:
                    stdout.append('CP_BURST ' + json.dumps(dict(common, writers=w, cp_admitted_total=w*6,
                        cp_wait_us_total=4, cp_proven_total=5*w, cp_bound_blocks_bytes_total=13,
                        cp_history_read_bytes_total=14, cp_held_us_total=10, cp_encode_us_total=2,
                        cp_prior_us_total=1, cp_row_us_total=1, cp_write_us_total=4, recovered=w,
                        first_max_us=3, later_p95_us=2, later_max_us=3, first_admitted=w,
                        first_cp_wait_us_total=2, first_cp_held_us_total=4, first_cp_encode_us_total=1,
                        first_cp_prior_us_total=0, first_cp_row_us_total=0, first_cp_write_us_total=2,
                        **dict.fromkeys(cp.WAVE_MAX, 3), **dict.fromkeys(cp.WAVE_TAIL, 1), cp_pending=0, p50_us=1, p95_us=2, max_us=3)))
            if cls == cp.APPEND:
                stdout.extend(f'CP_APPEND n={n} old=9437184 next=1048576 full=8388608 new_full=900000 '
                              'old_ns=10 new_ns=13 hits=1' for n in range(1, 7))
            if cls == cp.ROT:
                for group, kib in cp.ROTATIONS.items():
                    w = 4 if group == 'mixed' else int(group)
                    stdout.append('CP_ROTATION ' + json.dumps(dict(common, writers=w, cp_proven_total=w*7,
                        largest_kib=7296 if group == 'mixed' else 1152, writes=8*w, output_bytes=8192*kib,
                        new_payload_bytes=2048)))
            for label in cp.LABELS:
                if cls == (cp.CARD if label.startswith('card_') else cp.PROJ):
                    stdout.append('CLOUD_NS ' + label + ' ' + ','.join(str(i) for i in range(100, 0, -1)))
            ET.SubElement(suite, 'system-out').text = '\n'.join(stdout)
            ET.ElementTree(suite).write(self.xml(cls))

    def xml(self, cls):
        return self.path / f'TEST-{cls}.xml'

    def sample(self):
        return dict(rounds=[cp.collect(self.path) for _ in range(3)], schema=cp.SCHEMA,
                    workload_id='a', source_sha='a'*40, run_id='123', attempt=1, environment={'cpu': 'one'})

    def test_nearest_rank_and_median_of_rounds(self):
        data = self.sample()
        row = data['rounds'][0]['operations']['history_50']
        self.assertEqual(row, dict(p50_ns=50, p95_ns=95, p99_ns=99, max_ns=100))
        row['p95_ns'] = 10_000
        self.assertEqual(95, cp.med(data, 'operations', 'history_50', 'p95_ns'))
        self.assertNotIn('not a metric', json.dumps(data))
        self.assertNotIn('unrelated raw output', cp.report(data))
        self.assertIn('本次建立基线', cp.report(data))

    def test_mixed_append_pairs_require_complete_order_and_actual_allocation_drop(self):
        self.assertIn('|1|9.000|1.000|', cp.report(self.sample()))
        p = self.xml(cp.APPEND)
        doc = p.read_text()
        for old, bad in [('n=6 ', 'n=1 '), ('hits=1', 'hits=0'), ('old=9437184', 'old=1'),
                         ('old_ns=10', 'old_ns=0'), ('next=1048576', 'next=9437184'),
                         ('full=8388608', 'full=0'), ('new_full=900000', 'new_full=9000000'),
                         ('CP_APPEND n=3', 'absent'), ('hits=1', 'hits=1 private')]:
            with self.subTest(old=old, bad=bad), self.assertRaises(ValueError):
                p.write_text(doc.replace(old, bad))
                cp.collect(self.path)

    def test_no_cached_or_skipped_tests(self):
        good = self.log.read_text()
        for status in ['FROM-CACHE', 'SKIPPED', 'UP-TO-DATE', 'NO-SOURCE']:
            self.log.write_text(good + '> Task :app:testDebugUnitTest ' + status)
            with self.assertRaises(ValueError):
                cp.collect(self.path)
        self.log.write_text(good)
        xml = self.xml(cp.CARD)
        xml.write_text(xml.read_text().replace('skipped="0"', 'skipped="1"'))
        with self.assertRaises(ValueError):
            cp.collect(self.path)

    def test_no_missing_repeated_or_short_samples(self):
        xml = self.xml(cp.PROJ)
        original = xml.read_text()
        for bad in [original.replace('history_50', 'history_1000'), original.replace('100,99,98', '98'),
                    original.replace('100,99,98', '100,0,98')]:
            xml.write_text(bad)
            with self.assertRaises(ValueError):
                cp.collect(self.path)
        xml.unlink()
        with self.assertRaises(ValueError):
            cp.collect(self.path)

    def test_first_and_later_monitor_times_are_separate_and_complete(self):
        data = self.sample()
        for row in data['rounds']:
            for k in cp.PHASES:
                row['sqlite']['8'][k] *= 8000
                row['sqlite']['8']['first_' + k] *= 8000
        text = cp.report(data)
        self.assertIn('|8|首波|2.000|4.000|1.000|0.000|0.000|2.000|1.000|', text)
        self.assertIn('|8|后五波|0.400|1.200|0.200|0.200|0.200|0.400|0.200|', text)
        xml = self.xml(cp.DB)
        src = xml.read_text()
        for bad in [src.replace('"first_admitted": 8', '"first_admitted": 7'),
                    src.replace('first_cp_write_us_total', 'unknown'),
                    src.replace('"first_cp_wait_us_total": 2', '"first_cp_wait_us_total": 6'),
                    src.replace('"first_cp_held_us_total": 4', '"first_cp_held_us_total": 2'),
                    src.replace('"first_cp_held_us_total": 4', '"first_cp_held_us_total": 9')]:
            xml.write_text(bad)
            with self.assertRaises(ValueError):
                cp.collect(self.path)

    def test_all_six_waves_must_account_for_tail_and_original_maximum(self):
        self.assertIn('3 / 3 / 3 / 3 / 3 / 3', cp.report(self.sample()))
        xml = self.xml(cp.DB)
        original = xml.read_text()
        for bad in [original.replace('"wave_1_max_us": 3', '"wave_1_max_us": 1'),
                    original.replace('"wave_4_tail_count": 1', '"wave_4_tail_count": 0'),
                    original.replace('wave_6_max_us', 'other'), original.replace('later_p95_us', 'p95_late')]:
            xml.write_text(bad)
            with self.assertRaises(ValueError):
                cp.collect(self.path)

    def test_bad_recovery_or_missing_time_is_not_a_zero(self):
        xml = self.xml(cp.DB)
        original = xml.read_text()
        for bad in [original.replace('"cp_held_us_total": 10', '"cp_held_us_total": 2'),
                    original.replace('cp_encode_us_total', 'wrong_counter'), original.replace('"recovered": 8', '"recovered": 4'), original.replace('p95_us', 'p99_us'),
                    original.replace('"cp_pending": 0', '"cp_pending": true')]:
            xml.write_text(bad)
            with self.assertRaises(ValueError):
                cp.collect(self.path)

    def test_allow_only_compatible_references(self):
        data = self.sample()
        prior = copy.deepcopy(data)
        prior.update(run_id='122', source_sha='b'*40)
        cp.check_baseline(data, prior, '122')
        for r in prior['rounds']:
            r['operations']['history_50']['p95_ns'] = 190
        self.assertIn('-50.0%', cp.report(data, prior))
        for key in ['schema', 'workload_id', 'environment', 'run_id', 'source_sha']:
            with self.assertRaises(ValueError):
                cp.check_baseline(data, dict(prior, **{key: 'other'}), '122')
        with self.assertRaises(ValueError):
            cp.check_baseline(data, data, '123')

    def test_incompatibility_names_fields_without_disclosing_prior_values(self):
        now = self.sample()
        prior = dict(now, environment={'cpu': 'private', 'other': 'private'}, workload_id='private')
        with self.assertRaisesRegex(ValueError, r'^incompatible reference: workload_id;environment:cpu$'):
            cp.require_same_workload(now, prior)
        for bad in [None, {}, 'one', {'cpu': 'one', 'extra': 'two'}]:
            with self.assertRaisesRegex(ValueError, 'environment'):
                cp.require_same_workload(now, dict(now, environment=bad))
        cp.require_same_workload(now, copy.deepcopy(now))

    def test_history_profile_requires_three_complete_closed_numeric_rounds(self):
        rows = [f'HISTORY_PROBE round={n} rows=6 phase={key} bytes={n*1048576} ns={n*1000000}'
                for key in cp.PROBES for n in (3, 1, 2)]
        lines = cp.history_profile('ignored private text\n' + '\n'.join(rows))
        self.assertNotIn('private', '\n'.join(lines))
        self.assertTrue(any('配对：SQL 逐段核对协议' in line for line in lines))
        self.assertTrue(any('配对：相邻大历史整列核对' in line for line in lines))
        self.assertTrue(any('配对：原始历史列解码及首次校验' in line for line in lines))
        self.assertTrue(any('配对：分组计量同一结果与协议' in line for line in lines))
        self.assertTrue(any('配对：完整解析图片字段再分块验证' in line for line in lines))
        self.assertTrue(any('配对：协议项核对后共享结果' in line for line in lines))
        self.assertIn('|1.000 / 2.000 / 3.000|2.000|2.000|', lines[-1])
        for invalid in (rows[:-1], rows + rows[:1],
                        *([rows[0].replace(a, b)] + rows[1:] for a, b in (
                            ('service', 'unknown'), ('round=3', 'round=4'), ('rows=6', 'rows=5'),
                            ('ns=3000000', 'ns=0'), ('bytes=3145728', 'bytes=-1'), ('ns=', 'name=')))):
            with self.assertRaises(ValueError):
                cp.history_profile('\n'.join(invalid))

    def test_checkpoint_soak_requires_exact_durable_counts_and_numeric_only(self):
        samples = '\n'.join(f'CP_BODY round={i} old=1048576 proof=1024 old_ns=9000000 proof_ns=3000000' for i in range(1, 7))
        row = 'CP_SOAK count=512 pending=0 mismatch=0 recovered=8 p95=75000 later=69000 max=90000 wait=512000 held=512000 write=256000'
        out = 'private\nCP_PARTS us=10000,20000,30000,40000,50000\n' + samples + '\n' + row
        out = ''.join(f'CP_DUAL n={i} split=3000000 paired=2000000 old=800 new=700\n' for i in range(1,7)) + out
        self.assertIn('分开 / 合并与流式比对 3.000 / 2.000 ms', cp.checkpoint_soak(out))
        with self.assertRaises(ValueError):
            cp.checkpoint_soak(out.replace('new=700','new=800'))
        for bad in ['n=0','n=6','n=1 extra']:
            with self.assertRaises(ValueError):
                cp.checkpoint_soak(out.replace('CP_DUAL n=1','CP_DUAL '+bad))
        extended = out.replace('count=512', 'count=2048') + '\n' + '\n'.join(f'CP_WINDOW index={i} used=104857600 p95=88000' for i in range(1,17))
        self.assertIn('|16|100.0|88.00|', cp.checkpoint_soak(extended, extended=True))
        wide = extended.replace('count=2048','count=5120').replace('recovered=8','recovered=20') + (
            '\nCP_TWENTY writers=20 waves=256 p50=45000 p99=89000 first=90000 worst=86000 hits=1000 misses=4100 encode=10000 prior=70000 row=30000')
        report = cp.checkpoint_soak(wide, extended=True, width=20)
        for word in ['5120 次提交','20 路重新恢复','320 次保存','P99 89.00','命中 1000/5100']:
            self.assertIn(word, report)
        for key in ['writers=20','count=5120','recovered=20','misses=4100','p99=89000','worst=86000','waves=256']:
            with self.assertRaises(ValueError):
                cp.checkpoint_soak(wide.replace(key, key+'0'), extended=True, width=20)
        for bad in [out, extended + ' extra', extended.replace('index=16','index=15'), extended.replace('p95=88000','p95=98000'),
                    extended.replace('used=104857600','used=0'), extended.replace('count=2048','count=512')]:
            with self.assertRaises(ValueError):
                cp.checkpoint_soak(bad, extended=True)
        self.assertNotIn('private', cp.checkpoint_soak(out))
        self.assertIn('1.000 / 0.001 MiB', cp.checkpoint_soak(out))
        for bad in [samples, row, out.replace('CP_PARTS','absent'), out.replace('10000,','999999,'), out+' extra', out+'\n'+row, out+'\n'+samples,
                    *[out.replace(a,b) for a,b in [('512 ', '511 '), ('pending=0','pending=1'), ('mismatch=0','mismatch=1'),
                    ('recovered=8','recovered=7'), ('round=1','round=6'), ('old=1048576','old=0'), ('max=90000','max=1')]]]:
            with self.assertRaises(ValueError):
                cp.checkpoint_soak(bad)

    def test_twenty_reader_width_and_natural_windows_are_proved(self):
        out = 'CONTEXT_TWENTY width=20 rows=6\n' + ''.join(
            f'CONTEXT_ALLOC round={n} reader_bytes=209715200\nCONTEXT_GC round={n} cycles=3\n'
            f'CONTEXT_VERIFY round={n} reader_gc=1 verify_gc=2 verify_bytes=52428800 verify_ns=27500000 after=314572800\n'
            f'CONTEXT_NATURAL round={n} cap=536870912 before=1000 sampled=419430400 held=2000 ms={n} shared_chars=300000000\n'
            for n in range(1,37)) + 'CONTEXT_NATURAL_END used=104857600'
        report = cp.twenty_reads('private\n'+out)
        for token in ('36/36','400.0 MiB','100.0 MiB','读取 P95 35 ms','200.0 MiB','|1|2|50.0|27.5|300.0|'):
            self.assertIn(token,report)
        self.assertNotIn('private',report)
        for a,b in [('width=20','width=4'),('sampled=419430400','sampled=888888888'),('round=36','round=35'),
                    ('rows=6','rows=1'),('used=104857600','used=0'),('cycles=3','cycles=3 private'),
                    ('reader_gc=1','reader_gc=2'),('verify_bytes=52428800','verify_bytes=0'),
                    ('verify_ns=27500000','verify_ns=0'),('after=314572800','after=536870913'),
                    ('CONTEXT_VERIFY round=36','missing')]:
            with self.assertRaises(ValueError):
                cp.twenty_reads(out.replace(a,b))

    def test_only_manual_fixed_scope_and_summary_artifacts(self):
        source = Path('.github/workflows/cloud-pressure.yml').read_text()
        self.assertIn('workflow_dispatch:', source)
        self.assertIn('checks_only.init.gradle', source)
        self.assertIn(':app:testDebugUnitTest --rerun', source)
        self.assertNotIn('secrets.', source)
        self.assertNotIn('pull_request:', source)
        self.assertNotIn('push:', source)
        self.assertNotIn('test-results', source.split('uses: actions/upload-artifact@')[1])
        # On Windows, a bare bash can resolve to the System32 WSL launcher rather
        # than the Git Bash used by the workflow. Pass LF bytes on both platforms.
        bash = Path(os.environ['ProgramFiles']) / 'Git/bin/bash.exe' if os.name == 'nt' else 'bash'
        for section in source.split('        run: |\n')[1:]:
            script = textwrap.dedent(section.split('\n      - ', 1)[0])
            subprocess.run([bash, '-n'], input=script.encode('utf-8'), check=True)
        self.assertEqual(len(cp.workload_id()), 64)
        for cls, methods in cp.CASES.items():
            file = cp.PROJ if cls == cp.CARD else cls
            src = Path('app/src/test/kotlin', file.replace('.', '/') + '.kt').read_text()
            for method in methods:
                self.assertIn('fun ' + method + '(', src)
