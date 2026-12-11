import hashlib
import io
import json
import os
import re
from pathlib import Path
import sys
import tempfile
import shutil
import unittest
import zipfile
from unittest.mock import call, patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import candidate_package as candidate
import verify_smoke_source as source


class CandidateSourceTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        (self.root / 'tests').mkdir()
        (self.root / 'candidate-aaaaaaaa.apk').write_bytes(b'app')
        (self.root / 'tests/platform-test.apk').write_bytes(b'test')
        classes = 'app.daiyu.android.FirstTest'
        self.env = dict(SOURCE_SHA='a' * 40, SOURCE_RUN_ID='123', SOURCE_VARIANT='candidate',
                        SMOKE_MODE='smoke', SMOKE_TEST_CLASSES=classes)
        value = candidate.record(self.root, dict(GITHUB_SHA='a' * 40, GITHUB_RUN_ID='123',
                                 GITHUB_RUN_ATTEMPT='1', SMOKE_TEST_CLASSES=classes))
        (self.root / 'candidate.json').write_text(json.dumps(value))
        self.run = dict(id=123, run_attempt=1, head_sha='a' * 40, head_branch='main',
                        workflow_id=397560064, status='completed', conclusion='failure')
        self.jobs = [dict(name='定向候选编译（非正式交付）', conclusion='success')]
        self.current = (ROOT / '.github/workflows/build.yml').read_text()
        self.previous = source.candidate_workflow_inputs(self.current)

    def replace_present(self, workflow, old, new):
        self.assertIn(old, workflow)
        changed = workflow.replace(old, new)
        self.assertNotEqual(workflow, changed)
        return changed

    def historical_workflow(self):
        # These migration cases predate bounded candidate/prelaunch execution.
        # Reconstruct only their exact reviewed inputs, not today's workflow policy.
        historical = self.current
        for old, new in [
            ("timeout-minutes: ${{ fromJSON((inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '75' || '265') }}",
             'timeout-minutes: 255'),
            ("timeout-minutes: ${{ fromJSON((inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '60' || '255') }}",
             'timeout-minutes: 245'),
            ('pre-emulator-launch-script: timeout --kill-after=5 90 bash scripts/prepare_smoke_emulator.sh',
             'pre-emulator-launch-script: bash scripts/prepare_smoke_emulator.sh'),
            ('      - name: 安装模拟器宿主依赖\n        timeout-minutes: 4\n',
             '      - name: 安装模拟器宿主依赖\n'),
            ("          if ldconfig -p | grep -F 'libpulse.so.0' >/dev/null; then exit 0; fi\n"
             '          apt_options=(-o Acquire::Retries=3 -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20)\n'
             '          sudo apt-get "${apt_options[@]}" update\n'
             '          if ! apt-cache show libpulse0 >/dev/null 2>&1; then\n'
             '            # Some hosted images have only the Microsoft APT source configured.\n'
             '            . /etc/os-release\n'
             '            test "$ID" = ubuntu && test "$VERSION_CODENAME" = resolute\n'
             '            source_file=$(mktemp --suffix=.list)\n'
             '            trap \'rm -f -- "$source_file"\' EXIT\n'
             '            printf \'%s\\n\' \'deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://archive.ubuntu.com/ubuntu resolute main\' > "$source_file"\n'
             '            chmod 0644 "$source_file"\n'
             '            apt_options+=(-o "Dir::Etc::sourcelist=$source_file" -o \'Dir::Etc::sourceparts=-\')\n'
             '            sudo apt-get "${apt_options[@]}" update\n'
             '          fi\n'
             '          sudo apt-get "${apt_options[@]}" install --no-install-recommends -y libpulse0\n'
             "          ldconfig -p | grep -F 'libpulse.so.0' >/dev/null\n",
             '          sudo apt-get update\n          sudo apt-get install --no-install-recommends -y libpulse0\n'),
        ]:
            self.assertEqual(historical.count(old), 1)
            historical = self.replace_present(historical, old, new)
        return historical

    def verify(self, **overrides):
        values = dict(env=self.env, root=self.root, source_run=self.run, jobs=self.jobs,
                      changed=['.github/workflows/build.yml', 'scripts/verify_smoke_source.py',
                               'tests/test_candidate_source.py', 'docs/开发指南.md', '更新说明.md'],
                      source_workflow=self.previous, current_workflow=self.current)
        values.update(overrides)
        return source.verify_candidate(**values)

    def test_source_identity_and_original_candidate_bytes(self):
        self.verify()
        self.verify(source_run=dict(self.run, conclusion='success'))
        for key, value in [('run_attempt', 2), ('run_attempt', True), ('status', 'in_progress'),
                           ('conclusion', 'cancelled'), ('conclusion', None), ('conclusion', 'timed_out'),
                           ('conclusion', 'skipped'), ('conclusion', 'neutral'),
                           ('conclusion', 'action_required'), ('head_sha', 'b' * 40),
                           ('head_branch', 'other'), ('workflow_id', 1), ('id', 124)]:
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                self.verify(source_run=dict(self.run, **{key: value}))
        with self.assertRaises(ValueError):
            self.verify(jobs=[dict(self.jobs[0], conclusion='failure')])
        for key, value in [('SOURCE_SHA', 'b' * 40), ('SOURCE_RUN_ID', '124'),
                           ('SMOKE_MODE', 'release'), ('SMOKE_TEST_CLASSES', ''),
                           ('SMOKE_TEST_CLASSES', 'app.daiyu.android.OtherTest')]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.verify(env=dict(self.env, **{key: value}))
        for name in ['candidate-aaaaaaaa.apk', 'tests/platform-test.apk']:
            path = self.root / name
            original = path.read_bytes()
            path.write_bytes(b'changed')
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.verify()
            path.write_bytes(original)

    def test_reused_candidate_budget_and_frozen_tool_wiring_preserve_legacy_identity(self):
        previous = self.current.replace(
            "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate'))",
            "inputs.mode == 'candidate'")
        previous = previous.replace('          SMOKE_SOURCE_VARIANT: ${{ inputs.source_variant }}\n', '')
        previous = previous.replace('if test "$SMOKE_MODE" = smoke && test "$SMOKE_SOURCE_VARIANT" = candidate; then smoke_script=.smoke-validation-tools/scripts/smoke_boot.sh; fi; ', '')
        self.verify(source_workflow=previous)
        for old, new in [
            ('SMOKE_SOURCE_VARIANT: ${{ inputs.source_variant }}', 'SMOKE_SOURCE_VARIANT: candidate'),
            ('then smoke_script=.smoke-validation-tools/scripts/smoke_boot.sh; fi; test -s',
             'then smoke_script=scripts/unreviewed.sh; fi; test -s'),
        ]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(current_workflow=self.replace_present(self.current, old, new))

    def test_workflow_only_permits_reviewed_infrastructure_diff(self):
        for old, new in [(':app:assembleRelease', ':app:assembleDebug'),
                         ("-gpu ${{ matrix.api == '26' && 'swiftshader_indirect' || 'swiftshader' }}", '-gpu host'),
                         ('pre-emulator-launch-script: timeout --kill-after=5 90 bash scripts/prepare_smoke_emulator.sh',
                          'pre-emulator-launch-script: timeout --kill-after=5 90 bash scripts/unreviewed.sh'),
                         ("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '60' || '255'",
                          "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '60' || '256'"),
                         ("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '75' || '265'",
                          "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '75' || '266'"),
                         ("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '60' || '255'",
                          "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '61' || '255'"),
                         ("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '75' || '265'",
                          "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '76' || '265'"),
                         ('timeout --kill-after=5 90 bash scripts/prepare_smoke_emulator.sh',
                          'bash scripts/prepare_smoke_emulator.sh'),
                         ('      - name: 安装模拟器宿主依赖\n        timeout-minutes: 4',
                          '      - name: 安装模拟器宿主依赖\n        timeout-minutes: 5'),
                         ('"ram":4096', '"ram":8192'),
                         ('"shard":3', '"shard":4'),
                         ('needs.release.result == \'success\'', 'true')]:
            self.assertIn(old, self.current)
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(current_workflow=self.replace_present(self.current, old, new))
        for path in ['app/src/main/Test.kt', 'app/src/androidTest/Test.kt', 'app/build.gradle.kts',
                     'core-domain/src/Test.kt', 'scripts/prepare_signing.py',
                     'tests/../app/build.gradle.kts', 'scripts/new-build-input.py']:
            with self.subTest(path=path), self.assertRaises(ValueError):
                self.verify(changed=[path])
        for name in ['构建记录.json', 'extra.apk', 'tests/extra.apk']:
            target = self.root / name
            target.write_bytes(b'x')
            with self.assertRaises(ValueError):
                self.verify()
            target.unlink()

    def test_exact_prelaunch_infrastructure_migration_reuses_unchanged_candidate(self):
        # c08310cbf predates per-scope script selection. Reconstruct its fixed
        # invocation for this migration only; changing the selector is not approved.
        reviewed = self.historical_workflow()
        lines = [line for line in reviewed.splitlines() if 'script: bash -c' in line
                 and 'test -s smoke/prelaunch-ready.txt && bash "$smoke_script"' in line]
        self.assertEqual(len(lines), 1)
        begin = lines[0].index('smoke_script=scripts/smoke_boot.sh;')
        end = lines[0].index('test -s smoke/prelaunch-ready.txt', begin)
        fixed = lines[0][:begin] + lines[0][end:].replace('bash "$smoke_script"', 'bash scripts/smoke_boot.sh')
        historical = self.replace_present(reviewed, lines[0], fixed)
        with self.assertRaises(ValueError):
            self.verify(source_workflow=historical, current_workflow=reviewed)
        for snippet in (source.SMOKE_PRELAUNCH, source.SMOKE_HOST_DEPENDENCIES,
                        '          rm -f smoke/prelaunch-ready.txt\n',
                        'test -s smoke/prelaunch-ready.txt && bash scripts/smoke_boot.sh'):
            with self.subTest(snippet=snippet):
                self.assertEqual(historical.count(snippet), 1)
        previous = historical.replace(source.SMOKE_PRELAUNCH, source.LEGACY_SMOKE_PRELAUNCH)
        previous = previous.replace(source.SMOKE_HOST_DEPENDENCIES, '')
        previous = previous.replace('          rm -f smoke/prelaunch-ready.txt\n', '')
        previous = previous.replace('test -s smoke/prelaunch-ready.txt && bash scripts/smoke_boot.sh',
                                    'bash scripts/smoke_boot.sh')
        self.verify(source_workflow=previous, current_workflow=historical,
                    changed=['scripts/prepare_smoke_emulator.sh', '.github/workflows/build.yml'])
        for old, new in [('libpulse0', 'arbitrary-package'),
                         ('test -s smoke/prelaunch-ready.txt', 'true'),
                         ('rm -f smoke/prelaunch-ready.txt', 'rm -f smoke/unreviewed-marker.txt'),
                         ('prepare_smoke_emulator.sh', 'unknown.sh')]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(source_workflow=previous, current_workflow=self.replace_present(historical, old, new))
        with self.assertRaises(ValueError):
            self.verify(source_workflow=previous.replace('"hw.lcd.density":"160"',
                                                        '"hw.lcd.density":"525"'), current_workflow=historical)

    def test_uwb_transport_migration_keeps_backend_and_rejects_dropped_or_altered_device(self):
        historical = self.historical_workflow()
        self.assertEqual(historical.count(source.SMOKE_UWB_TRANSPORT), 1)
        previous = self.replace_present(historical, source.SMOKE_UWB_TRANSPORT, '')
        previous = previous.replace('timeout-minutes: 245', 'timeout-minutes: 160')
        previous = previous.replace('timeout-minutes: 255', 'timeout-minutes: 170')
        self.verify(source_workflow=previous, current_workflow=historical)
        for old, new in [('virtserialport,chardev=uwb,name=uwb', 'virtconsole,chardev=uwb,name=uwb'),
                         (' -qemu -chardev netsim,id=uwb -device virtserialport,chardev=uwb,name=uwb', ''),
                         ('netsim,id=uwb', 'null,id=uwb'),
                         ("matrix.api == '37.2' && '-feature -Uwb", "matrix.api == '26' && '-feature -Uwb"),
                         ('timeout-minutes: 245', 'timeout-minutes: 246')]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(source_workflow=previous, current_workflow=self.replace_present(historical, old, new))

    def test_full_inventory_budget_migration_preserves_candidate_bytes(self):
        historical = self.historical_workflow()
        for step, job in [(175, 185), (205, 215)]:
            previous = self.replace_present(historical, 'timeout-minutes: 245', f'timeout-minutes: {step}')
            previous = previous.replace('timeout-minutes: 255', f'timeout-minutes: {job}')
            self.verify(source_workflow=previous, current_workflow=historical)
        for old, new in [('timeout-minutes: 245', 'timeout-minutes: 246'),
                         ('timeout-minutes: 255', 'timeout-minutes: 256')]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(source_workflow=previous, current_workflow=self.replace_present(historical, old, new))

    def archive(self):
        output = io.BytesIO()
        with zipfile.ZipFile(output, 'w') as zipped:
            for path in self.root.rglob('*'):
                if path.is_file():
                    zipped.writestr(path.relative_to(self.root).as_posix(), path.read_bytes())
        return output.getvalue()

    def test_archive_digest_file_set_and_extracted_bytes_are_bound(self):
        archive = self.archive()
        artifact = dict(digest='sha256:' + hashlib.sha256(archive).hexdigest())
        source.verify_candidate_archive(self.root, artifact, archive)
        with self.assertRaises(ValueError):
            source.verify_candidate_archive(self.root, dict(digest='sha256:' + '0' * 64), archive)
        (self.root / 'tests/platform-test.apk').write_bytes(b'tampered')
        with self.assertRaises(ValueError):
            source.verify_candidate_archive(self.root, artifact, archive)
        (self.root / 'tests/platform-test.apk').write_bytes(b'test')
        source.verify_candidate_archive(self.root, artifact, archive)
        (self.root / 'extra.txt').write_bytes(b'extra')
        with self.assertRaises(ValueError):
            source.verify_candidate_archive(self.root, artifact, archive)

    def main_fixture(self, artifacts=None, archive_override=None):
        archive = self.archive()
        artifact = dict(id=456, name='代鱼定向候选包-filtered', expired=False,
                        workflow_run=dict(id=123, head_sha='a' * 40),
                        digest='sha256:' + hashlib.sha256(archive).hexdigest(),
                        archive_download_url='https://api.github.com/repos/owner/repo/actions/artifacts/456/zip')
        metadata = artifacts(artifact) if artifacts else dict(total_count=1, artifacts=[artifact])
        parent = self.root / 'main-fixture'
        parent.mkdir()
        delivery = parent / 'delivery'
        delivery.mkdir()
        for path in self.root.glob('*'):
            if path.is_file():
                shutil.copy(path, delivery / path.name)
        shutil.copytree(self.root / 'tests', delivery / 'tests')
        (parent / '.github/workflows').mkdir(parents=True)
        (parent / '.github/workflows/build.yml').write_text(self.current)
        env = dict(self.env, EXPECTED_SHA='b' * 40, GITHUB_SHA='c' * 40, GITHUB_RUN_ID='789', GITHUB_RUN_ATTEMPT='1',
                   GITHUB_REPOSITORY='owner/repo', GH_TOKEN='fixture-not-a-secret')
        responses = [self.run, dict(jobs=self.jobs), metadata]
        def open_url(request, timeout):
            if request.full_url.endswith('/zip'):
                self.assertNotIn('Authorization', request.headers)
                self.assertIn('Authorization', request.unredirected_hdrs)
                return io.BytesIO(archive if archive_override is None else archive_override)
            return io.BytesIO(json.dumps(responses.pop(0)).encode())
        previous = os.getcwd()
        try:
            os.chdir(parent)
            with patch.dict(os.environ, env, clear=True), \
                    patch.object(source.urllib.request, 'urlopen', side_effect=open_url), \
                    patch.object(source.subprocess, 'run') as run_git, \
                    patch.object(source.subprocess, 'check_output', side_effect=[
                        'b' * 40, 'c' * 40, '.github/workflows/build.yml\0scripts/verify_smoke_source.py\0', self.previous]):
                source.main()
                self.assertEqual(run_git.call_args_list, [
                    call(['git', 'merge-base', '--is-ancestor', 'b' * 40, 'c' * 40], check=True),
                    call(['git', 'merge-base', '--is-ancestor', 'a' * 40, 'b' * 40], check=True)])
            return json.loads((parent / 'smoke/source.json').read_text())
        finally:
            if sys.exc_info()[0] is not None:
                self.assertFalse((parent / 'smoke/source.json').exists())
            os.chdir(previous)

    def test_authorization_only_reaches_initial_api_not_redirect_storage(self):
        request = source.urllib.request.Request('https://api.github.com/repos/owner/repo/actions/artifacts/456/zip',
                                               headers={'Accept': 'application/vnd.github+json'})
        request.add_unredirected_header('Authorization', 'Bearer fixture-not-a-secret')
        redirected = source.urllib.request.HTTPRedirectHandler().redirect_request(
            request, None, 302, 'Found', {}, 'https://results-receiver.actions.githubusercontent.com/fixture')
        self.assertTrue(request.has_header('Authorization'))
        self.assertFalse(redirected.has_header('Authorization'))
        self.assertEqual(redirected.get_header('Accept'), 'application/vnd.github+json')

    def test_main_preserves_build_and_check_identity_and_raw_artifact_digest(self):
        receipt = self.main_fixture()
        self.assertEqual(receipt['build_sha'], 'a' * 40)
        self.assertEqual(receipt['check_sha'], 'b' * 40)
        self.assertEqual(receipt['workflow_sha'], 'c' * 40)
        self.assertEqual(receipt['validation_tools_sha'], 'c' * 40)
        self.assertEqual(receipt['build_attempt'], 1)
        self.assertIs(receipt['formal_acceptance'], False)
        self.assertEqual(receipt['source_artifact']['id'], 456)

    def test_main_rejects_wrong_artifact_run_before_archive_fetch(self):
        with self.assertRaisesRegex(ValueError, '归属不符'):
            self.main_fixture(artifacts=lambda item: dict(total_count=1, artifacts=[
                dict(item, workflow_run=dict(id=124, head_sha='a' * 40))]))

    def test_main_rejects_wrong_artifact_sha(self):
        with self.assertRaisesRegex(ValueError, '归属不符'):
            self.main_fixture(artifacts=lambda item: dict(total_count=1, artifacts=[
                dict(item, workflow_run=dict(id=123, head_sha='b' * 40))]))

    def test_main_rejects_expired_artifact(self):
        with self.assertRaisesRegex(ValueError, '不唯一'):
            self.main_fixture(artifacts=lambda item: dict(total_count=1, artifacts=[dict(item, expired=True)]))

    def test_main_rejects_incomplete_artifact_page(self):
        with self.assertRaisesRegex(ValueError, '分页不完整'):
            self.main_fixture(artifacts=lambda item: dict(total_count=2, artifacts=[item]))

    def test_main_rejects_wrong_artifact_digest(self):
        with self.assertRaisesRegex(ValueError, '归档摘要不符'):
            self.main_fixture(artifacts=lambda item: dict(total_count=1, artifacts=[
                dict(item, digest='sha256:' + '0' * 64)]))

    def test_main_rejects_ambiguous_artifact(self):
        with self.assertRaisesRegex(ValueError, '不唯一'):
            self.main_fixture(artifacts=lambda item: dict(total_count=2, artifacts=[item, dict(item, id=457)]))

    def test_legacy_single_shard_workflow_migrates_only_exact_reviewed_matrix(self):
        def matrix(api, shards):
            return json.dumps([dict(api=api, target='default' if api == '26' else 'google_apis_ps16k',
                                    ram=4096 if api == '26' else 6144, shard=i) for i in shards],
                              separators=(',', ':'))
        a, b = matrix('26', [0]), matrix('37.2', [0])
        c, d = matrix('26', range(4)), matrix('37.2', range(4))
        legacy = (f"inputs.mode == 'candidate' && inputs.smoke_api == '26' && '{a}' || "
                  f"inputs.mode == 'candidate' && inputs.smoke_api == '37.2' && '{b}' || "
                  f"inputs.mode == 'candidate' && '{a[:-1]},{b[1:]}' || "
                  f"inputs.mode == 'smoke' && inputs.smoke_api == '26' && '{c}' || "
                  f"inputs.mode == 'smoke' && inputs.smoke_api == '37.2' && '{d}' || '{c[:-1]},{d[1:]}'")
        current_matrix = re.search(r"include: \$\{\{ fromJSON\((.*?)\) \}\}", self.current).group(0)
        # Removing the new daily matrix is no longer an approved candidate migration.
        previous = self.current.replace(current_matrix, 'include: ${{ fromJSON(' + legacy + ') }}')
        with self.assertRaises(ValueError):
            self.verify(source_workflow=previous)
        # Preserve the historical one-to-four migration test in an explicit pre-daily fixture.
        parallel = (f"(inputs.mode == 'smoke' || inputs.mode == 'candidate') && inputs.smoke_api == '26' && '{c}' || "
                    f"(inputs.mode == 'smoke' || inputs.mode == 'candidate') && inputs.smoke_api == '37.2' && '{d}' || '{c[:-1]},{d[1:]}'")
        historical = self.historical_workflow().replace(current_matrix, 'include: ${{ fromJSON(' + parallel + ') }}')
        historical = re.sub(r"(?m)^([ ]*)SMOKE_SHARD_COUNT: .*?$", r"\1SMOKE_SHARD_COUNT: '4'", historical, count=1)
        previous = historical.replace('include: ${{ fromJSON(' + parallel + ') }}',
                                      'include: ${{ fromJSON(' + legacy + ') }}')
        previous = previous.replace("SMOKE_SHARD_COUNT: '4'",
                                    "SMOKE_SHARD_COUNT: ${{ inputs.mode == 'candidate' && 1 || 4 }}")
        self.verify(source_workflow=previous, current_workflow=historical)
        for old, new in [('"ram":4096', '"ram":8192'), ('"shard":0', '"shard":9'),
                         ('timeout-minutes: 245', 'timeout-minutes: 246')]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.verify(source_workflow=self.replace_present(previous, old, new), current_workflow=historical)

    def test_actual_matrix_selection_for_all_modes_and_requested_apis(self):
        smoke = self.current.split('  smoke:\n', 1)[1]
        expression = re.search(r'include: \$\{\{ fromJSON\((.*?)\) \}\}', smoke).group(1)
        count_expression = re.search(r'SMOKE_SHARD_COUNT: \$\{\{ (.*?) \}\}', smoke).group(1)
        for mode in ['build', 'release', 'daily', 'candidate', 'smoke']:
            for variant in ['debug', 'release', 'candidate', 'daily']:
                for api in ['all', '26', '37.2']:
                    value, count = expression, count_expression
                    for key, item in [('mode', mode), ('source_variant', variant), ('smoke_api', api), ('smoke_classes', '')]:
                        value = value.replace('inputs.' + key, repr(item))
                        count = count.replace('inputs.' + key, repr(item))
                    matrix = json.loads(eval(value.replace('&&', ' and ').replace('||', ' or '),
                                             {'__builtins__': {}}, {}))
                    apis = [api] if api != 'all' and mode in ['candidate', 'smoke'] else ['26', '37.2']
                    shards = range(1 if mode == 'daily' else 10)
                    self.assertEqual(len(shards), int(eval(count.replace('&&', ' and ').replace('||', ' or '),
                                                          {'__builtins__': {}}, {})))
                    self.assertEqual({(item['api'], item['shard']) for item in matrix},
                                     {(a, shard) for a in apis for shard in shards}, (mode, variant, api))
                    for item in matrix:
                        self.assertEqual(item['target'], 'google_apis' if item['api'] == '26' else 'google_apis_ps16k')
                        self.assertEqual(item['ram'], 4096 if item['api'] == '26' else 6144)

    def test_workflow_wires_candidate_download_and_four_shards_without_rebuild(self):
        smoke = self.current.split('  smoke:\n', 1)[1]
        condition = "(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate'))"
        self.assertIn(condition + " && '代鱼定向候选包-filtered'", smoke)
        self.assertNotIn('gradlew', smoke)
        self.assertIn('target: ${{ matrix.target }}', smoke)
        self.assertIn('options: [debug, release, candidate, daily, compile, diagnostic]', self.current)
        with self.assertRaises(ValueError):
            source.verify(self.env, {}, self.run, self.jobs, [])


if __name__ == '__main__':
    unittest.main()
