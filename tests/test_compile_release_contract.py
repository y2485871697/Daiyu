"""Compile-only Release must never silently schedule the full validation batch."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]

class CompileReleaseContract(unittest.TestCase):
    def setUp(self):
        self.workflow = (ROOT / '.github/workflows/build.yml').read_text()
        self.release = self.workflow.split('  release:\n', 1)[1].split('  synthetic:\n', 1)[0]
        self.smoke = self.workflow.split('  smoke:\n', 1)[1]

    def test_compile_queue_is_per_checked_out_commit_and_variant(self):
        group, cancel = self.workflow.split('\nconcurrency:\n', 1)[1].split('\njobs:', 1)[0].splitlines()
        self.assertEqual('  cancel-in-progress: false', cancel)
        self.assertTrue(group.startswith('  group: daiyu-${{ inputs.mode }}-${{ github.ref }}'))
        suffix = ("${{ inputs.mode == 'compile' && (inputs.jank_diagnostics && '-diagnostic-' || '-normal-') || '' }}"
                  "${{ inputs.mode == 'compile' && github.sha || '' }}")
        self.assertEqual(1, group.count(suffix))
        for field in ('github.sha', 'inputs.jank_diagnostics', 'inputs.expected_sha',
                      'inputs.check_id', 'github.run_id'):
            self.assertNotIn(field, group.replace(suffix, ''))

    def test_task_output_cache_is_enabled_without_disabling_cloud_validation(self):
        properties = dict(line.split('=', 1) for line in
                          (ROOT / 'gradle.properties').read_text().splitlines()
                          if '=' in line and not line.lstrip().startswith('#'))
        self.assertEqual('true', properties.get('org.gradle.caching'))
        self.assertNotIn('--no-build-cache', self.workflow)
        self.assertIn(':app:testReleaseUnitTest :app:lintRelease', self.release)
        self.assertIn("inputs.mode == 'release' || inputs.mode == 'daily'", self.smoke)

    def test_compile_is_the_explicit_default_and_reuses_release_build(self):
        self.assertIn('          - compile\n', self.workflow)
        self.assertIn('        default: compile\n', self.workflow)
        self.assertIn("inputs.mode == 'daily' || inputs.mode == 'compile'", self.release)
        self.assertIn('-PdaiyuProductionRelease=true :app:assembleRelease :app:assembleReleaseAndroidTest', self.release)
        self.assertIn('scripts/prepare_signing.py', self.release)
        self.assertIn('scripts/verify_release_package.py', self.release)
        self.assertIn('scripts/verify_license_bundle.py --apk', self.release)

    def test_diagnostic_compile_is_explicit_and_not_a_production_delivery(self):
        self.assertIn('      jank_diagnostics:', self.workflow)
        self.assertIn('test "$JANK_DIAGNOSTICS" != true || test "$SMOKE_MODE" = compile', self.release)
        self.assertIn('-PdaiyuProductionRelease=true -PdaiyuJankDiagnostics=true', self.release)
        self.assertIn('diagnostic_args=(--diagnostic)', self.release)
        self.assertIn("'代鱼诊断Release包'", self.release)

    def test_compile_skips_full_tools_unit_and_lint(self):
        self.assertIn('if test "$SMOKE_MODE" != compile; then python3 scripts/acceptance/record_tool_tests.py --python python3; fi', self.release)
        self.assertIn("      - name: 单测与 Lint\n        if: inputs.mode != 'compile'", self.release)
        self.assertIn('python3 scripts/verify_boundaries.py', self.release)
        self.assertIn('if: always()', self.release)

    def test_compile_is_not_a_smoke_mode(self):
        guard = self.smoke.split('    runs-on:', 1)[0]
        self.assertIn("inputs.mode == 'release' || inputs.mode == 'daily'", guard)
        self.assertNotIn("inputs.mode == 'compile'", guard)
        self.assertNotIn('contains(', guard)

    def test_compile_artifact_records_the_actual_validation_scope(self):
        self.assertIn("'代鱼增量Release包'", self.release)
        self.assertIn('validation_scope="compile-only"', self.release)
        self.assertIn('full_regression_passed=False, unit_tests_run=False, instrumentation_run=False', self.release)
        self.assertIn('sha256sum *.apk tests/*.apk', self.release)

if __name__ == '__main__':
    unittest.main()
