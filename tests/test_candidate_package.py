import json
import os
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import candidate_package as candidate


class CandidatePackageTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'tests').mkdir()
        (self.root / ('candidate-' + 'a' * 8 + '.apk')).write_bytes(b'app')
        (self.root / 'tests/platform-test.apk').write_bytes(b'test')
        self.env = dict(GITHUB_SHA='a' * 40, GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='1',
                        SMOKE_TEST_CLASSES='app.daiyu.android.FirstTest')
        self.value = candidate.record(self.root, self.env)
        (self.root / 'candidate.json').write_text(json.dumps(self.value))

    def test_exact_identity_and_hashes(self):
        candidate.verify(self.root, self.env)
        self.assertIs(self.value['formal_acceptance'], False)
        self.assertIs(self.value['production_delivery'], False)
        for key in ('GITHUB_SHA', 'GITHUB_RUN_ID', 'GITHUB_RUN_ATTEMPT', 'SMOKE_TEST_CLASSES'):
            changed = dict(self.env)
            changed[key] = 'b' * 40 if key == 'GITHUB_SHA' else 'app.daiyu.android.OtherTest' if key == 'SMOKE_TEST_CLASSES' else '2'
            with self.subTest(key=key), self.assertRaises(ValueError):
                candidate.verify(self.root, changed)
        (self.root / 'tests/platform-test.apk').write_bytes(b'changed')
        with self.assertRaises(ValueError):
            candidate.verify(self.root, self.env)

    def test_formal_record_and_extra_apk_rejected(self):
        for name in ('构建记录.json', 'extra.apk', 'tests/extra.apk'):
            path = self.root / name
            path.write_bytes(b'x')
            with self.assertRaises(ValueError):
                candidate.verify(self.root, self.env)
            path.unlink()

    def test_create_verifies_both_certificates_before_publication(self):
        output = 'Number of signers: 1\nSigner #1 certificate SHA-256 digest: ' + candidate.EXPECTED_CERT + '\nVerified using v2 scheme (APK Signature Scheme v2): true\n'
        with patch('candidate_package.subprocess.run') as run:
            run.return_value.stdout = output
            candidate.create(self.root, self.env, 'apksigner')
            self.assertEqual(run.call_count, 2)
        candidate.verify(self.root, self.env)
        (self.root / 'candidate.json').unlink()
        with patch('candidate_package.subprocess.run') as run:
            run.return_value.stdout = 'wrong certificate'
            with self.assertRaises(ValueError):
                candidate.create(self.root, self.env, 'apksigner')
        self.assertFalse((self.root / 'candidate.json').exists())

    def test_workflow_isolates_candidate_and_keeps_formal_matrix(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        body = workflow.split('  candidate:\n', 1)[1].split('  smoke:\n', 1)[0]
        self.assertIn('定向候选编译（非正式交付）', body)
        self.assertIn(':app:assembleDebug :app:assembleDebugAndroidTest', body)
        self.assertIn('--verify-revision-only', body)
        for test_class in (
                'app.daiyu.android.delegation.SavedSubAgentRuntimeBindingsTest',
                'app.daiyu.android.ui.components.subagent.SubAgentThinkingPreferenceTest',
                'app.daiyu.android.ui.screens.chat.conversation.MarkdownProjectionTest',
                'app.daiyu.android.ui.screens.terminal.TerminalTaskOutputTest'):
            self.assertIn("--tests '" + test_class + "'", body)
        self.assertIn('test -z "$SOURCE_RUN_ID"', body)
        self.assertIn('test -z "$SOURCE_SHA"', body)
        self.assertIn('test "$SOURCE_VARIANT" = debug', body)
        self.assertNotIn('代鱼开发包', body)
        self.assertNotIn('代鱼正式候选包', body)
        self.assertNotIn('assembleRelease', body)
        self.assertNotIn('record_tool_tests.py', body)
        smoke = workflow.split('  smoke:\n', 1)[1]
        # Replace each JSON literal with one marker so nested API and class || stay in their guards.
        matrix = smoke.split('include: ${{ fromJSON(', 1)[1].split(') }}', 1)[0]
        literal = re.compile(r"'(\[[^']*\])'")
        arrays = [json.loads(x) for x in literal.findall(matrix)]
        nested, remaining = re.split(r'(?<=@\))\s+\|\|\s+', literal.sub('@', matrix), maxsplit=1)
        history_index = 'app.daiyu.android.storage.HistoryIndexTimingTest'
        single_shard_filters = (
            'app.daiyu.android.ui.screens.chat.conversation.ToolOperationCardTest',
            'app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest',
            history_index,
            history_index + ',app.daiyu.android.ConversationPaneSwitchActivityTest,'
            'app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest',
        )
        routes = ' || '.join(f"inputs.smoke_classes == '{name}'" for name in single_shard_filters)
        single_shard = f"inputs.mode == 'smoke' && ({routes})"
        self.assertEqual(nested, f"{single_shard} && "
                         "(inputs.smoke_api == '26' && @ || inputs.smoke_api == '37.2' && @ || @)")
        pairs = [[(v['api'], v['shard']) for v in entries] for entries in arrays]
        both = [('26', 0), ('37.2', 0)]
        self.assertEqual(pairs[:3], [[both[0]], [both[1]], both])
        # Split the remaining top-level lanes only after an array, not inside an OR condition.
        lanes = re.split(r'(?<=@)\s+\|\|\s+', remaining)
        self.assertEqual(len(arrays), 3 + len(lanes))
        for guard, entries in zip(lanes[:-5], pairs[3:-5]):
            self.assertRegex(guard, r"^inputs\.mode == 'smoke' && inputs\.smoke_api == 'all' && "
                                    r"inputs\.smoke_classes == '[^']+' && @$")
            self.assertEqual(entries, both)
        candidate_guard = lanes[-5]
        self.assertRegex(candidate_guard, r"^inputs\.mode == 'candidate' && inputs\.smoke_api == 'all' && "
                                    r"\(inputs\.smoke_classes == '[^']+'(?: \|\| inputs\.smoke_classes == '[^']+')*\) && @$")
        shard_count = smoke.split('SMOKE_SHARD_COUNT:', 1)[1].splitlines()[0]
        self.assertIn(f"({single_shard}) && '1'", shard_count)
        self.assertIn(f"({candidate_guard.removesuffix(' && @')}) && '1'", shard_count)
        self.assertEqual(pairs[-5], both)
        self.assertEqual(lanes[-4], "inputs.mode == 'daily' && @")
        self.assertEqual(pairs[-4], both)
        for lane, api, entries in zip(lanes[-3:-1], ['26', '37.2'], pairs[-3:-1]):
            self.assertEqual(lane, f"(inputs.mode == 'smoke' || inputs.mode == 'candidate') && inputs.smoke_api == '{api}' && @")
            self.assertEqual(entries, [(api, shard) for shard in range(10)])
        self.assertEqual(lanes[-1], '@')
        self.assertEqual([len(v) for v in arrays[-4:]], [2, 10, 10, 20])
        self.assertEqual({(v['api'], v['shard']) for v in arrays[-1]},
                         {(api, shard) for api in ('26', '37.2') for shard in range(10)})
        self.assertNotIn('gradlew', smoke)
        self.assertIn("inputs.mode == 'candidate' && needs.candidate.result == 'success'", smoke)
        self.assertIn('candidate_package.py verify --directory delivery', smoke)


if __name__ == '__main__':
    unittest.main()
