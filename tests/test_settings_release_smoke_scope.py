"""Run the actual update-dialog inventory with the opt-in pressure fixture present."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
TARGET = 'app.daiyu.android.SettingsReleaseActivityTest'
SRC = Path('app/src/androidTest/kotlin/app/daiyu/android')


class ReleaseScope(unittest.TestCase):
    def discover(self, raw=TARGET, mode='smoke', ambiguous=False):
        script = (ROOT / 'scripts/smoke_boot.sh').read_text()
        body = script.split("target_spec=$(python3 - <<'PYCOUNT'\n", 1)[1].split('\nPYCOUNT\n', 1)[0]
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / 'smoke').mkdir()
            (root / SRC).mkdir(parents=True)
            target = SRC / 'SettingsReleaseActivityTest.kt'
            text = (ROOT / target).read_text()
            if ambiguous:
                text += '\nclass OtherTest : BaseTest() {\n    fun testOther() {}\n}\n'
            (root / target).write_text(text)
            (root / SRC / 'MixedTwentyPressure.kt').write_text(
                'package app.daiyu.android\nclass MixedTwentyPressure : BaseTest() {\n    fun testTwentyMixed() {}\n}\n')
            run = subprocess.run([sys.executable, '-B', '-'], input=body, cwd=root, capture_output=True,
                text=True, timeout=15, env=dict(os.environ, SMOKE_MODE=mode, SMOKE_TEST_CLASSES=raw,
                    SMOKE_SCRIPT_DIR=str(ROOT / 'scripts'), SMOKE_API='all', SMOKE_SHARD_COUNT='1',
                    SMOKE_SHARD_INDEX='0', SMOKE_DIAGNOSTIC='', SMOKE_TEST_METHOD='', SMOKE_SOURCE_VARIANT='compile'))
            if run.returncode:
                return run.stderr
            manifest = json.loads((root / 'smoke/instrumentation-shards.json').read_text())
            self.assertEqual('targeted', manifest['discovery_scope'])
            self.assertEqual({TARGET: text.count('    fun test')}, manifest['all_classes'])
            self.assertEqual([str(manifest['total_tests']), TARGET], run.stdout.splitlines())
            return ''

    def test_only_exact_smoke_uses_target_inventory(self):
        self.assertEqual('', self.discover())
        self.assertIn('MixedTwentyPressure.kt', self.discover(raw=TARGET + ',' + TARGET))
        self.assertIn('MixedTwentyPressure.kt', self.discover(raw='', mode='release'))

    def test_target_ambiguity_still_fails(self):
        self.assertIn('Ambiguous instrumentation test declaration', self.discover(ambiguous=True))
