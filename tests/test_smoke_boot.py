"""用进程替身检查模拟器冒烟脚本的阶段和失败处理。"""
import importlib.util
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import signal
import time
import xml.etree.ElementTree as ET
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('smoke_source', ROOT / 'scripts/verify_smoke_source.py')
source = importlib.util.module_from_spec(spec)
spec.loader.exec_module(source)

JAVA_FIRST_SOURCE = (
    'package app.daiyu.android;\n'
    'public class FirstTest extends android.test.InstrumentationTestCase {\n'
    ' public void testOne() throws Exception {}\n'
    '}\n')
JAVA_SECOND_SOURCE = (
    'package app.daiyu.android.other;\n'
    'public class SecondTest extends android.test.InstrumentationTestCase {\n'
    ' public void testTwo() {}\n'
    ' public void testThree() throws Exception {}\n'
    ' public void testFour() {}\n'
    ' public void testFive() {}\n'
    ' private void testPrivateHelper() {}\n'
    ' public void testWithArgument(int ignored) {}\n'
    '}\n')


class SourceTests(unittest.TestCase):
    def test_call_clock_fixture_keeps_strict_raster_assertions(self):
        self.assertIn('app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest,app.daiyu.android.ControllerReasoningFreezeTest', (ROOT / "scripts/smoke_boot.sh").read_text())
        script = (ROOT / 'scripts/smoke_boot.sh').read_text()
        setup = script.split('  if { test "$api" = 26 || test "$api" = 37; } && test "${SMOKE_MODE:-}" = smoke &&', 1)[1].split('  instrumentation_options=()', 1)[0]
        self.assertIn('test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest"', setup)
        self.assertIn('test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest,app.daiyu.android.ControllerReasoningFreezeTest,app.daiyu.android.storage.ConversationModelBindingDatabaseTest"', setup)
        base_scope = ','.join('app.daiyu.android.ui.screens.chat.conversation.' + name for name in (
            'DoubaoCallOverlayTest', 'DoubaoCallOrbPixelsTest', 'DoubaoCallOverlayZeroDurationTest'))
        reasoning_scope = base_scope + ',app.daiyu.android.ControllerReasoningFreezeTest'
        binding_scope = reasoning_scope + ',app.daiyu.android.storage.ConversationModelBindingDatabaseTest'
        self.assertEqual([
            base_scope, reasoning_scope, binding_scope,
            'app.daiyu.android.VoiceCallFloatingWindowTest,' + binding_scope,
            'app.daiyu.android.VoiceCallFloatingWindowTest',
        ], re.findall(r'test "\$\{SMOKE_TEST_CLASSES:-\}" = "([^"]+)"', setup))
        self.assertIn('--es command enter', setup)
        self.assertIn('--es command clock --es hhmm 1200', setup)
        self.assertNotIn('date ', setup)
        self.assertNotIn('wm ', setup)
        cleanup = script.split('collect_diagnostics() {', 1)[1].split('trap collect_diagnostics EXIT', 1)[0]
        self.assertIn('--es command exit', cleanup)
        self.assertIn('settings delete global sysui_demo_allowed', cleanup)
        self.assertIn('settings put global sysui_demo_allowed "$call_clock_previous"', cleanup)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/DoubaoCallOverlayTest.kt').read_text()
        frozen = test.split('fun testRasterReallyFreezesAnimatedChildrenNotOnlyState()', 1)[1].split('fun testClosingPicture', 1)[0]
        self.assertIn('SystemClock.sleep(1_100L)', frozen)
        self.assertIn('ui.mainClock.advanceTimeBy(180L)', frozen)
        self.assertIn('for (y in 0 until first.height) for (x in 0 until first.width)', frozen)
        self.assertIn('first[x, y], second[x, y]', frozen)
        workflow = (ROOT / '.github/workflows/doubao-call-motion-checks.yml').read_text()
        self.assertIn('path: .motion-validation-tools', workflow)
        self.assertIn('python3 .motion-validation-tools/scripts/verify_smoke_source.py', workflow)
        self.assertIn('bash .motion-validation-tools/scripts/smoke_boot.sh', workflow)
        self.assertNotIn('GITHUB_SHA="$EXPECTED_SHA" python3 .motion-validation-tools/scripts/verify_smoke_source.py', workflow)

    def test_native_framebuffer_does_not_change_default_test_canvas(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        hook = (ROOT / 'scripts/prepare_smoke_emulator.sh').read_text()
        self.assertIn('"hw.lcd.width":"1216"', hook)
        self.assertIn('"hw.lcd.height":"2432"', hook)
        self.assertIn('"hw.lcd.density":"160"', hook)
        self.assertNotIn("<<", hook)  # This action executes each nonblank line in a separate shell.
        self.assertLess(hook.index('p.write_text('), hook.index('cp "$ANDROID_AVD_HOME/test.avd/config.ini"'))
        command = next(line.strip() for line in hook.splitlines() if line.strip().startswith('python3 -c '))
        with tempfile.TemporaryDirectory() as temporary:
            config = Path(temporary) / 'test.avd/config.ini'
            config.parent.mkdir()
            config.write_text('hw.lcd.width=320\nhw.lcd.width=640\nhw.lcd.height=640\nother=preserved\n')
            result = subprocess.run(['sh', '-c', command], env=dict(os.environ, ANDROID_AVD_HOME=temporary),
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            actual = config.read_text()
            self.assertEqual(actual.count('hw.lcd.width='), 1)
            for entry in ('hw.lcd.width=1216', 'hw.lcd.height=2432', 'hw.lcd.density=160',
                          'skin.name=1216x2432', 'skin.path=1216x2432', 'other=preserved'):
                self.assertIn(entry + '\n', actual)
        self.assertNotIn('          resolution:', workflow)
        script = (ROOT / 'scripts/smoke_boot.sh').read_text()
        self.assertLess(script.index('verify_display_baseline before'), script.index('adb_stage install-app'))
        self.assertLess(script.index('verify_display_baseline after'), script.index('adb_stage launch'))

    def test_smoke_nested_and_outer_budgets_cover_all_stages(self):
        script = (ROOT / 'scripts/smoke_boot.sh').read_text()
        workflow = (ROOT / '.github/workflows/build.yml').read_text().split('  smoke:', 1)[1]
        budgets = [int(seconds) for seconds in re.findall(r'(?:^ *|\) )instrumentation_budget=(\d+)', script, re.M)]
        self.assertEqual(budgets, [7200, 3000, 9600])
        self.assertIn('export ADB_COMMAND_TIMEOUT=$((instrumentation_budget + 60))', script)
        self.assertIn('adb_stage instrumentation "$instrumentation_budget" shell am instrument', script)
        stages = [(phase, int(seconds)) for phase, seconds in re.findall(r'adb_stage ([a-z-]+) (\d+) ', script)]
        # A clean installation must exercise the real chat gate before other tests run.
        self.assertEqual([s for phase, s in stages if phase == 'first-chat-mode'], [120])
        self.assertLess(script.index('adb_stage install-tests '), script.index('adb_stage first-chat-mode '))
        self.assertLess(script.index('adb_stage first-chat-mode '), script.index('adb_stage instrumentation '))
        failure_only = [seconds for phase, seconds in stages if phase == 'preinstall-system-tombstone']
        self.assertEqual(failure_only, [15])
        # Preinstall crash exits before instrumentation; those two budgets cannot overlap.
        stages = [(phase, seconds) for phase, seconds in stages if phase != 'preinstall-system-tombstone']
        stages.append(('instrumentation-or-preinstall-diagnostics', max(max(budgets), *failure_only)))
        self.assertIn('adb_stage launch 30 shell am start -S -W -n app.daiyu.android/.MainActivity', script)
        def limits(indent):
            line = next(line.strip() for line in workflow.splitlines()
                        if line.startswith(' ' * indent + "timeout-minutes: $"))
            match = re.fullmatch(r"timeout-minutes: \$\{\{ fromJSON\(\(inputs.mode == 'candidate' \|\| \(inputs.mode == 'smoke' && inputs.source_variant == 'candidate'\)\) && '(\d+)' \|\| '(\d+)'\) \}\}", line)
            self.assertIsNotNone(match)
            return tuple(int(minutes) * 60 for minutes in match.groups())
        candidate_step, step = limits(8)
        candidate_job, job = limits(4)
        self.assertEqual((step, job), (260 * 60, 270 * 60))
        self.assertEqual((candidate_step, candidate_job), (60 * 60, 75 * 60))
        self.assertLess(budgets[1], budgets[0])
        self.assertLess(candidate_step, step)
        self.assertLess(candidate_job, job)
        self.assertGreaterEqual(candidate_job - candidate_step, 10 * 60)
        self.assertGreaterEqual(candidate_step - budgets[1], 10 * 60)
        self.assertIn('run: timeout --kill-after=5 30 adb start-server', workflow)
        self.assertIn('emulator-boot-timeout: 120', workflow)
        # 600s emulator boot + all one-shot stages; loops include kill grace.
        maximum = 600 + sum(seconds + 5 for _, seconds in stages)
        maximum += 60 * (3 * (5 + 5) + 2) + 19 * (2 * (10 + 5) + 1)
        # EXIT diagnostics, two extra display-function calls, and final UI sleep.
        maximum += 240 + 80 + 1
        # The first jobscheduler probe is in stages; count its nine retry slots.
        self.assertIn('for gmail_job_poll in {1..10}; do', script)
        self.assertIn('if test "$gmail_job_poll" -lt 10; then sleep 1; fi', script)
        maximum += 9 * (15 + 5 + 1)
        self.assertGreater(step, maximum)
        self.assertGreaterEqual(job - step, 600)

    def test_workflow_safely_wires_filter_and_rejects_non_smoke_before_setup(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertIn('SMOKE_MODE: ${{ inputs.mode }}', workflow)
        self.assertIn('SMOKE_TEST_CLASSES: ${{ inputs.smoke_classes }}', workflow)
        guard = 'test -z "$SMOKE_TEST_CLASSES" || test "$SMOKE_MODE" = smoke'
        for job in ('checks', 'build', 'release', 'synthetic'):
            body = workflow.split('  ' + job + ':\n', 1)[1].split('    steps:\n', 1)[1]
            first = body.split('      - uses:', 1)[0]
            self.assertIn('shell: bash', first)
            self.assertIn('run: ' + guard, first)
        # Execute the exact workflow guard, not a copy with interpolated inputs.
        if os.name != 'nt':  # Execute bash only on the smoke runner platform.
            for mode in ('build', 'checks', 'synthetic', 'performance', 'smoke'):
                for value in ('', 'app.daiyu.android.FirstTest', '$(exit 99)'):
                    result = subprocess.run(['bash', '-c', guard], capture_output=True,
                                            env=dict(os.environ, SMOKE_MODE=mode, SMOKE_TEST_CLASSES=value))
                    self.assertEqual(result.returncode == 0, not value or mode == 'smoke')
        suffix = "${{ inputs.smoke_classes != '' && '-filtered' || '' }}"
        for name in ("    name: ${{ inputs.mode == 'daily' && '日常Release验证' || inputs.mode == 'candidate' && '定向候选验证' || '启动验证' }} API ${{ matrix.api }} 分片${{ matrix.shard }}",
                     "          name: ${{ inputs.mode == 'daily' && '代鱼日常Release证据' || inputs.mode == 'candidate' && '代鱼定向候选证据' || '代鱼启动证据' }}-API${{ matrix.api }}-分片${{ matrix.shard }}",
                     '          name: 代鱼工具证据-smoke-API${{ matrix.api }}-分片${{ matrix.shard }}'):
            self.assertIn(name + suffix, workflow)
        smoke = workflow.split('  smoke:\n', 1)[1]
        shard_count_lines = [
            line.strip() for line in smoke.splitlines()
            if line.strip().startswith('SMOKE_SHARD_COUNT:')
        ]
        self.assertEqual(shard_count_lines, [
            "SMOKE_SHARD_COUNT: ${{ (inputs.mode == 'candidate' && inputs.smoke_api == 'all' && (inputs.smoke_classes == 'app.daiyu.android.EditResendBubbleActivityTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.ChatForegroundRecoveryDiagnosticTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.MarkdownRuleInkTest' || inputs.smoke_classes == 'app.daiyu.android.DeliveryHtmlPreviewActivityTest' || inputs.smoke_classes == 'app.daiyu.android.SidebarReplyHapticsDiagnosticTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.MarkdownTableSelectionTest')) && '1' || (inputs.mode == 'smoke' && (inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.ToolOperationCardTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest' || inputs.smoke_classes == 'app.daiyu.android.storage.HistoryIndexTimingTest' || inputs.smoke_classes == 'app.daiyu.android.storage.HistoryIndexTimingTest,app.daiyu.android.ConversationPaneSwitchActivityTest,app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest')) && '1' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.ChatMediaPreviewVideoControlsUiTest') && '1' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.DeliveryPdfPreviewActivityTest') && '1' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.WorkflowDisclosureDirectionTest,app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest') && '1' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.QueuedMessagesDialogTest,app.daiyu.android.ControllerSupplementQueueTest') && '1' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.terminal.TerminalCommandPagerTest') && '1' || (inputs.mode == 'daily' || (inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == 'app.daiyu.android.terminal.TerminalScreenTest')) && '1' || '10' }}"
        ])
        matrix = re.search(r"\|\| '(\[[^']*\])'\) }}", smoke).group(1)
        self.assertEqual({(v['api'], v['shard']) for v in json.loads(matrix)},
                         {(api, index) for api in ('26', '37.2') for index in range(10)})

    def test_workflow_collapse_smoke_has_isolated_non_cancelling_queue(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        group = next(line.strip() for line in workflow.splitlines()
                     if line.startswith('  group: daiyu-'))
        classes = (
            'app.daiyu.android.ui.screens.chat.conversation.WorkflowDisclosureDirectionTest,'
            'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest'
        )
        suffix = (
            "${{ inputs.mode == 'smoke' && inputs.smoke_api == 'all' "
            "&& inputs.smoke_classes == '" + classes
            + "' && '-workflow-collapse' || '' }}"
        )
        self.assertEqual(group.count(suffix), 1, group)
        self.assertIn('\n  cancel-in-progress: false\n', workflow)

    def test_media_send_smoke_has_exact_isolated_non_cancelling_queue(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        group = next(line.strip() for line in workflow.splitlines()
                     if line.startswith('  group: daiyu-'))
        classes = (
            'app.daiyu.android.ImageChatHostActivityTest,'
            'app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentsUiTest,'
            'app.daiyu.android.ui.screens.chat.attachments.VideoAttachmentsUiTest,'
            'app.daiyu.android.ui.MessageImageRenderingTest,'
            'app.daiyu.android.RetainedToolOutcomesTest,'
            'app.daiyu.android.ToolReceiptPauseActivityTest,'
            'app.daiyu.android.ChatReferenceEntryActivityTest'
        )
        suffix = ("${{ inputs.mode == 'smoke' && inputs.smoke_classes == '" + classes
                  + "' && '-media-send' || '' }}")
        self.assertEqual(group.count(suffix), 1, group)
        self.assertIn('\n  cancel-in-progress: false\n', workflow)

    def test_api26_has_pinned_emulator_without_changing_image_or_formal_matrix(self):
        smoke = (ROOT / '.github/workflows/build.yml').read_text().split('  smoke:\n', 1)[1]
        matrices = [json.loads(value) for value in re.findall(r"'(\[[^']*\])'", smoke)]
        self.assertEqual(len(matrices), 14)
        self.assertEqual([{(item['api'], item['shard']) for item in matrix} for matrix in matrices[:3]],
                         [{('26', 0)}, {('37.2', 0)}, {('26', 0), ('37.2', 0)}])
        dual_api_single_shard = {(api, 0) for api in ('26', '37.2')}
        single_shard_json = '[{"api":"26","target":"google_apis","ram":4096,"shard":0},{"api":"37.2","target":"google_apis_ps16k","ram":6144,"shard":0}]'
        single_shard_classes = (
            'app.daiyu.android.ChatMediaPreviewVideoControlsUiTest',
            'app.daiyu.android.DeliveryPdfPreviewActivityTest',
            'app.daiyu.android.ui.screens.chat.conversation.WorkflowDisclosureDirectionTest,'
            'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest',
            'app.daiyu.android.terminal.TerminalScreenTest',
            'app.daiyu.android.ui.screens.chat.conversation.QueuedMessagesDialogTest,app.daiyu.android.ControllerSupplementQueueTest',
            'app.daiyu.android.terminal.TerminalCommandPagerTest',
        )
        tool_card_prefix = ("inputs.mode == 'smoke' && (inputs.smoke_classes == "
                            "'app.daiyu.android.ui.screens.chat.conversation.ToolOperationCardTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest' || inputs.smoke_classes == 'app.daiyu.android.storage.HistoryIndexTimingTest' || inputs.smoke_classes == 'app.daiyu.android.storage.HistoryIndexTimingTest,app.daiyu.android.ConversationPaneSwitchActivityTest,app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest') && "
                            "(inputs.smoke_api == '26' && '" + json.dumps(matrices[0], separators=(',', ':')) +
                            "' || inputs.smoke_api == '37.2' && '" + json.dumps(matrices[1], separators=(',', ':')) +
                            "' || '" + single_shard_json + "') || ")
        expected_prefix = "include: ${{ fromJSON(" + tool_card_prefix + " || ".join(
            "inputs.mode == 'smoke' && inputs.smoke_api == 'all' && inputs.smoke_classes == '"
            + classes + "' && '" + single_shard_json + "'"
            for classes in single_shard_classes
        ) + (" || inputs.mode == 'candidate' && inputs.smoke_api == 'all' && (inputs.smoke_classes == 'app.daiyu.android.EditResendBubbleActivityTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.ChatForegroundRecoveryDiagnosticTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.MarkdownRuleInkTest' || inputs.smoke_classes == 'app.daiyu.android.DeliveryHtmlPreviewActivityTest' || inputs.smoke_classes == 'app.daiyu.android.SidebarReplyHapticsDiagnosticTest' || inputs.smoke_classes == 'app.daiyu.android.ui.screens.chat.conversation.MarkdownTableSelectionTest') && '" + single_shard_json + "'")
        include_lines = [
            line.strip() for line in smoke.splitlines()
            if line.strip().startswith('include:')
        ]
        self.assertEqual(len(include_lines), 1)
        self.assertEqual(
            include_lines[0].split(" || inputs.mode == 'daily' && ", 1)[0],
            expected_prefix,
        )
        for matrix in matrices[3:11]:
            self.assertEqual({(item['api'], item['shard']) for item in matrix}, dual_api_single_shard)
        for matrix in matrices:
            for item in matrix:
                self.assertEqual(item['target'], 'google_apis' if item['api'] == '26' else 'google_apis_ps16k')
        self.assertIn("emulator-build: ${{ matrix.api == '26' && '13610412' || '' }}", smoke)
        self.assertIn("-gpu ${{ matrix.api == '26' && 'swiftshader_indirect' || 'swiftshader' }} ", smoke)
        self.assertIn("grep -Fx 'Pkg.Revision=35.6.11'", (ROOT / 'scripts/prepare_smoke_emulator.sh').read_text())
        self.assertIn("grep -Fx 'Pkg.BuildId=13610412'", (ROOT / 'scripts/prepare_smoke_emulator.sh').read_text())
        self.assertIn('"hw.lcd.density":"160"', (ROOT / 'scripts/prepare_smoke_emulator.sh').read_text())
        self.assertEqual({(item['api'], item['shard']) for item in matrices[-1]},
                         {(api, shard) for api in ('26', '37.2') for shard in range(10)})

    def test_api26_disables_only_gl_dma_transport_after_guest_kernel_panic(self):
        smoke = (ROOT / '.github/workflows/build.yml').read_text().split('  smoke:\n', 1)[1]
        options = next(line for line in smoke.splitlines() if 'emulator-options:' in line)
        self.assertIn("${{ matrix.api == '26' && '-feature -GLDMA' || '' }}", options)
        self.assertLess(options.index('-feature -GLDMA'), options.index('-qemu'))
        self.assertIn("-gpu ${{ matrix.api == '26' && 'swiftshader_indirect' || 'swiftshader' }}", options)
        self.assertIn('-no-snapshot', options)
        self.assertIn('-show-kernel', options)

    def test_prelaunch_hook_is_atomic_and_gates_smoke_after_action_catches_failure(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertIn('pre-emulator-launch-script: timeout --kill-after=5 90 bash scripts/prepare_smoke_emulator.sh "${{ matrix.api }}"', workflow)
        self.assertIn('sudo apt-get install --no-install-recommends -y libpulse0', workflow)
        self.assertLess(workflow.index('          rm -f smoke/prelaunch-ready.txt'),
                        workflow.index('      - name: 安装并检查启动'))
        self.assertLess(workflow.index('sudo apt-get install --no-install-recommends -y libpulse0'),
                        workflow.index('      - name: 安装并检查启动'))
        wrapper = re.search(r"          script: (bash -c '.*')", workflow).group(1)
        canonical = "app.daiyu.android.SearchHistoryDialogTest,app.daiyu.android.SearchHostActivityTest,app.daiyu.android.RetainedSearchDataTest,app.daiyu.android.SearchSQLiteCancellationTest"
        cases = (
            ("smoke", canonical, "frozen", 9),
            ("smoke", canonical + ",app.daiyu.android.OtherTest", "default", 7),
            ("smoke", canonical + "," + canonical.split(",")[0], "default", 7),
            ("smoke", "app.daiyu.android.OtherTest", "default", 7),
            ("candidate", canonical, "default", 7),
            ("", "", "default", 7),
        )
        for mode, classes, selected, exit_code in cases:
            with tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                (root / 'smoke').mkdir()
                for script, marker, code in (
                        ('scripts/smoke_boot.sh', 'default', 7),
                        ('.smoke-validation-tools/scripts/smoke_boot.sh', 'frozen', 9)):
                    path = root / script
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text('#!/bin/sh\ntouch ' + marker + '-invoked\nexit ' + str(code) + '\n')
                for ready in (False, True):
                    with self.subTest(mode=mode, classes=classes, ready=ready):
                        if ready:
                            (root / 'smoke/prelaunch-ready.txt').write_text('26\n')
                        result = subprocess.run(['sh', '-c', wrapper], cwd=root, capture_output=True,
                                                env=dict(os.environ, SMOKE_MODE=mode, SMOKE_TEST_CLASSES=classes))
                        expected = exit_code if ready else 1
                        self.assertEqual(result.returncode, expected, result.stderr)
                        self.assertEqual((root / (selected + '-invoked')).exists(), ready)
                        other = 'default' if selected == 'frozen' else 'frozen'
                        self.assertFalse((root / (other + '-invoked')).exists())
                        self.assertEqual((root / 'smoke/exit-code.txt').read_text().strip(), str(expected))

    def test_prelaunch_pin_checks_actual_metadata_and_version_command(self):
        script = ROOT / 'scripts/prepare_smoke_emulator.sh'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'scripts').mkdir()
            (root / 'scripts/install_bounded_adb.sh').write_text(
                '#!/bin/sh\ntouch installer-invoked\nexit "${INSTALL_EXIT:-0}"\n')
            emulator = root / 'emulator'
            emulator.mkdir()
            binary = emulator / 'emulator'
            avd = root / 'avd'
            (avd / 'test.avd').mkdir(parents=True)
            for api, revision, build, exit_code, install_exit, target, expected in (
                    ('26', '35.6.11', '13610412', 0, 0, '26', True),
                    ('26', '37.2.12', '16428233', 0, 0, '26', False),
                    ('26', '35.6.11', 'other', 0, 0, '26', False),
                    ('26', '35.6.11', '13610412', 127, 0, '26', False),
                    ('26', '35.6.11', '13610412', 0, 7, '26', False),
                    ('26', '35.6.11', '13610412', 0, 0, '37.2', False),
                    ('37.2', '37.2.12', '16428233', 0, 0, '37.2', True)):
                with self.subTest(api=api, revision=revision, build=build, exit_code=exit_code,
                                  install_exit=install_exit, target=target):
                    shutil.rmtree(root / 'smoke', ignore_errors=True)
                    (root / 'smoke').mkdir()
                    # A stale success receipt must not survive any failed preparation.
                    (root / 'smoke/prelaunch-ready.txt').write_text('stale\n')
                    (root / 'installer-invoked').unlink(missing_ok=True)
                    binary.write_text('#!/bin/sh\necho emulator-version\nexit ' + str(exit_code) + '\n')
                    binary.chmod(0o755)
                    (emulator / 'source.properties').write_text(
                        f'Pkg.Revision={revision}\nPkg.BuildId={build}\n')
                    (avd / 'test.ini').write_text(f'target=android-{target}\n')
                    (avd / 'test.avd/config.ini').write_text('hw.lcd.width=320\nhw.lcd.height=640\n')
                    result = subprocess.run(['sh', '-c', f'bash "{script.as_posix()}" "{api}"'], cwd=root,
                                            env=dict(os.environ, RUNNER_ENVIRONMENT="fixture", ANDROID_HOME=temporary,
                                                     ANDROID_AVD_HOME=str(avd), INSTALL_EXIT=str(install_exit)),
                                            capture_output=True)
                    self.assertEqual(result.returncode == 0, expected, result.stderr)
                    self.assertEqual((root / 'smoke/prelaunch-ready.txt').exists(), expected)
                    if expected:
                        self.assertEqual((root / 'smoke/prelaunch-ready.txt').read_text(), api + '\n')
                        self.assertIn('hw.lcd.width=1216\n', (root / 'smoke/avd-config.ini').read_text())
                    if exit_code:
                        self.assertFalse((root / 'installer-invoked').exists())
                        self.assertFalse((root / 'smoke/emulator-package.txt').exists())
                        self.assertNotIn('hw.lcd.width=1216', (avd / 'test.avd/config.ini').read_text())

    def test_identity_and_unchanged_application(self):
        env = dict(SOURCE_SHA='a' * 40, SOURCE_RUN_ID='123')
        record = dict(source_sha='a' * 40, run_id='123', attempt='1', application_id='app.daiyu.android', variant='debug', debuggable=True)
        run = dict(id=123, run_attempt=1, head_sha='a' * 40, head_branch='main', workflow_id=397560064, status='completed', conclusion='success')
        jobs = [dict(name='单测、检查与开发包', conclusion='success')]
        source.verify(env, record, run, jobs, ['scripts/smoke_boot.sh', 'docs/acceptance/README.md',
                                              'scripts/acceptance/cloud_report.py', 'scripts/acceptance/record_tool_tests.py',
                                              '.github/workflows/chat-workflow-checks.yml', 'tests/test_smoke_boot.py'])
        source.verify(env, record, dict(run, conclusion='failure'), jobs, [])
        for conclusion in (None, 'cancelled', 'timed_out', 'skipped', 'neutral', 'action_required'):
            with self.subTest(conclusion=conclusion), self.assertRaises(ValueError):
                source.verify(env, record, dict(run, conclusion=conclusion), jobs, [])
        with self.assertRaises(ValueError):
            source.verify(env, record, {k: v for k, v in run.items() if k != 'conclusion'}, jobs, [])
        with self.assertRaises(ValueError):
            source.verify(env, record, dict(run, run_attempt=True), jobs, [])
        for conclusion in ('failure', 'cancelled', 'skipped', None):
            with self.subTest(build_conclusion=conclusion), self.assertRaises(ValueError):
                source.verify(env, record, dict(run, conclusion='failure'), [dict(jobs[0], conclusion=conclusion)], [])
        for changed in (['app/src/androidTest/java/app/daiyu/android/ChangedTest.java'], ['app/build.gradle.kts'], ['core-domain/src/main/Foo.kt'],
                        ['scripts/prepare_signing.py'], ['scripts/verify_signing.py'],
                        ['scripts/prepare-speech-runtime.py'], ['scripts/new-build-input.py'],
                        ['scripts/cooperation/checks_only.init.gradle'], ['.github/workflows/build.yml'],
                        ['docs/开发指南.md'], ['scripts/acceptance/../prepare-speech-runtime.py'],
                        ['tests/../app/build.gradle.kts']):
            with self.assertRaises(ValueError):
                source.verify(env, record, run, jobs, changed)
        for field, value in [('run_attempt', 2), ('head_sha', 'b' * 40), ('status', 'in_progress')]:
            with self.assertRaises(ValueError):
                source.verify(env, record, dict(run, **{field: value}), jobs, [])
        with self.assertRaises(ValueError):
            source.verify(env, record, run, [], [])
        with self.assertRaises(ValueError):
            source.verify(env, dict(record, attempt='2'), run, jobs, [])

    def test_compile_source_requires_same_sha_and_explicit_targeted_scope(self):
        env = dict(SOURCE_SHA='a' * 40, SOURCE_RUN_ID='123', SOURCE_VARIANT='compile',
                   GITHUB_SHA='a' * 40, SMOKE_TEST_CLASSES='app.daiyu.android.AcceptedHistoryActivityTest')
        record = dict(source_sha='a' * 40, run_id='123', attempt='1',
                      application_id='app.daiyu.android', test_application_id='app.daiyu.android.test',
                      variant='release', debuggable=False, production_delivery=True, profileable=False,
                      validation_scope='compile-only', full_regression_passed=False,
                      unit_tests_run=False, instrumentation_run=False)
        run = dict(id=123, run_attempt=1, head_sha='a' * 40, head_branch='main',
                   workflow_id=397560064, status='completed', conclusion='success')
        jobs = [dict(name='增量Release编译（不运行全量）', conclusion='success')]
        source.verify(env, record, run, jobs, [])
        targeted = dict(env, SMOKE_MODE='smoke', SMOKE_TEST_CLASSES='app.daiyu.android.ChatStatusBarInsetsTest')
        source.verify(targeted, record, run, jobs, [])
        self.assert_chat_status_bar_singleton_discovery()
        source.verify(dict(env, GITHUB_SHA='b' * 40), record, run, jobs, ['tests/test_stream_refresh_cost_contract.py'])
        with self.assertRaises(ValueError):
            source.verify(dict(env, GITHUB_SHA='b' * 40), record, run, jobs, ['app/src/main/kotlin/Changed.kt'])
        for wrong in (dict(env, GITHUB_SHA='b' * 40), dict(env, SMOKE_TEST_CLASSES=''),
                      dict(env, SOURCE_VARIANT='release')):
            with self.assertRaises(ValueError):
                source.verify(wrong, record, run, jobs, [])
        for key, value in (('validation_scope', 'full'), ('full_regression_passed', True),
                           ('unit_tests_run', True), ('instrumentation_run', True), ('debuggable', True)):
            with self.assertRaises(ValueError):
                source.verify(env, dict(record, **{key: value}), run, jobs, [])
        with self.assertRaises(ValueError):
            source.verify(env, record, run, [dict(name='增量Release编译（不运行全量）', conclusion='failure')], [])
        smoke = (ROOT / '.github/workflows/build.yml').read_text().split('  smoke:\n', 1)[1]
        self.assertIn("inputs.source_variant == 'compile') && '代鱼增量Release包'", smoke)

    def assert_chat_status_bar_singleton_discovery(self):
        selector = (ROOT / 'scripts/smoke_boot.sh').read_text().split("<<'PYCOUNT'\n", 1)[1].split('\nPYCOUNT', 1)[0]
        target = 'app.daiyu.android.ChatStatusBarInsetsTest'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'smoke').mkdir()
            test = root / 'app/src/androidTest/kotlin/app/daiyu/android/ChatStatusBarInsetsTest.kt'
            test.parent.mkdir(parents=True)
            test.write_text('package app.daiyu.android\nclass ChatStatusBarInsetsTest : TestCase() {\n'
                            ' fun testVisibility() {}\n fun testHome() {}\n}\n')
            selected = []
            for index in range(4):
                env = dict(os.environ, SMOKE_MODE='smoke', SMOKE_TEST_CLASSES=target,
                           SMOKE_SHARD_COUNT='4', SMOKE_SHARD_INDEX=str(index),
                           SMOKE_SCRIPT_DIR=str(ROOT / 'scripts'))
                guard = "from unittest.mock import patch\nfrom pathlib import Path\n"
                guard += "with patch.object(Path, 'rglob', side_effect=AssertionError('full androidTest scan')):\n"
                guard += '    exec(' + repr(selector) + ')\n'
                result = subprocess.run([os.sys.executable, '-X', 'utf8', '-'], input=guard, encoding='utf-8', cwd=root, env=env,
                                        capture_output=True, text=True)
                self.assertEqual(0, result.returncode, result.stderr)
                manifest = json.loads((root / 'smoke/instrumentation-shards.json').read_text())
                selection = json.loads((root / 'smoke/selection.json').read_text())
                self.assertEqual('targeted', manifest['discovery_scope'])
                self.assertEqual({target: 2}, manifest['all_classes'])
                self.assertEqual([target], selection['requested_classes'])
                selected += selection['selected_classes']
                self.assertEqual(2 if selection['selected_classes'] else 0, selection['expected_tests'])
                self.assertEqual('planned' if selection['selected_classes'] else 'filtered-empty-shard', selection['status'])
            self.assertEqual([target], selected)

    def test_daily_source_is_release_but_cannot_be_relabelled_full(self):
        env = dict(SOURCE_SHA='a' * 40, SOURCE_RUN_ID='123', SOURCE_VARIANT='daily')
        record = dict(source_sha='a' * 40, run_id='123', attempt='1',
                      application_id='app.daiyu.android', test_application_id='app.daiyu.android.test',
                      variant='release', debuggable=False, production_delivery=True, profileable=False,
                      validation_profile='daily', full_regression_passed=False)
        run = dict(id=123, run_attempt=1, head_sha='a' * 40, head_branch='main',
                   workflow_id=397560064, status='completed', conclusion='success')
        jobs = [dict(name='单测、检查与生产Release', conclusion='success')]
        source.verify(env, record, run, jobs, [])
        for wrong in (dict(env, SOURCE_VARIANT='release'), dict(env, SOURCE_VARIANT='debug')):
            with self.assertRaises(ValueError):
                source.verify(wrong, record, run, jobs, [])
        for key, value in (('validation_profile', 'full'), ('full_regression_passed', True)):
            with self.assertRaises(ValueError):
                source.verify(env, dict(record, **{key: value}), run, jobs, [])

    def test_reuse_requires_explicit_matching_release_variant(self):
        env = dict(SOURCE_SHA='a' * 40, SOURCE_RUN_ID='123', SOURCE_VARIANT='release')
        record = dict(source_sha='a' * 40, run_id='123', attempt='1', application_id='app.daiyu.android',
                      variant='release', debuggable=False, production_delivery=True, profileable=False,
                      test_application_id='app.daiyu.android.test')
        run = dict(id=123, run_attempt=1, head_sha='a' * 40, head_branch='main', workflow_id=397560064,
                   status='completed', conclusion='failure')
        jobs = [dict(name='单测、检查与生产Release', conclusion='success')]
        source.verify(env, record, run, jobs, ['tests/test_release_package.py'])
        for field, value in (('variant', 'debug'), ('debuggable', True), ('debuggable', 0),
                             ('production_delivery', False), ('profileable', True),
                             ('test_application_id', 'app.daiyu.android.synthetic.test')):
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                source.verify(env, dict(record, **{field: value}), run, jobs, [])
        for variant in ('debug', 'performance', ''):
            with self.subTest(variant=variant), self.assertRaises(ValueError):
                source.verify(dict(env, SOURCE_VARIANT=variant), record, run, jobs, [])
        with self.assertRaises(ValueError):
            source.verify(env, record, run, [dict(name='单测、检查与开发包', conclusion='success')], [])
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        smoke = workflow.split('  smoke:\n', 1)[1]
        self.assertIn("inputs.mode == 'smoke' && inputs.source_variant == 'release'", smoke)
        self.assertIn('SOURCE_VARIANT: ${{ inputs.source_variant }}', smoke)


@unittest.skipIf(os.name == 'nt', 'POSIX executable/shebang fixtures; smoke runs on Ubuntu')
class ProcessTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ['PATH'])

    def executable(self, name, body):
        path = self.bin / name
        path.write_text(body, encoding='utf-8', newline='\n')
        path.chmod(0o755)
        return path

    def test_display_baseline_is_applied_and_leaks_are_rejected(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api)
                self.assertEqual(result.returncode, 0, result.stderr)
                calls = (self.root / 'smoke/adb-calls.txt').read_text()
                self.assertLess(calls.index('shell wm size 320x640'), calls.index('shell am instrument'))
                self.assertIn('Override size: 320x640', (self.root / 'smoke/display-size-after.txt').read_text())
        for case in ('display-fail', 'wrong-native-display', 'missing-display-override', 'wrong-density', 'display-leak'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text()
                self.assertNotIn('shell am start', calls)
                if case != 'display-leak':
                    self.assertNotIn('install -r', calls)
                    self.assertNotIn('shell am instrument', calls)
                else:
                    self.assertIn('shell am instrument', calls)

    def test_wrapper_timeout_and_stdout(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('adb.real', '#!/bin/sh\nif [ "$1" = hang ]; then sleep 10; else printf "1\\n"; fi\n')
        env = dict(self.env, ADB_COMMAND_TIMEOUT='1')
        result = subprocess.run([str(wrapper), 'ok'], cwd=self.root, env=env, capture_output=True, timeout=10)
        self.assertEqual((result.returncode, result.stdout), (0, b'1\n'))
        result = subprocess.run([str(wrapper), 'hang'], cwd=self.root, env=env, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 124)
        self.assertIn(b'timed out', result.stderr)
        self.assertIn('exit=124', (self.root / 'smoke/adb-commands.txt').read_text())

    def test_external_timeout_reaps_wrapped_adb_with_pipe_holding_child(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('adb.real', '#!/bin/sh\nprintf "ready\\n"; sleep 8 & wait\n')
        started = time.monotonic()
        result = subprocess.run(['timeout', '--kill-after=1', '1', str(wrapper)], cwd=self.root,
                                env=dict(self.env, ADB_OUTER_TIMEOUT='1', ADB_COMMAND_TIMEOUT='8'),
                                capture_output=True, timeout=10)
        self.assertEqual((result.returncode, result.stdout), (124, b'ready\n'))
        self.assertLess(time.monotonic() - started, 5)
        self.assertIn("timeout=external", (self.root / "smoke/adb-commands.txt").read_text())

    def test_emulator_boot_probe_and_unlock_have_separate_deadlines(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('timeout', '#!/bin/sh\nprintf "%s %s\\n" "$1" "$2"\nexit "${TEST_ADB_EXIT:-0}"\n')
        env = self.env.copy()
        env.pop('ADB_COMMAND_TIMEOUT', None)
        unlock = ('-s', 'emulator-5554', 'shell', 'input', 'keyevent', '82')
        probe = ('-s', 'emulator-5554', 'shell', 'getprop', 'sys.boot_completed')
        for args, extra, grace, limit, code in (
            (unlock, {}, 5, 45, 0),
            (unlock, {'TEST_ADB_EXIT': '124'}, 5, 45, 124),
            (unlock, {'ADB_COMMAND_TIMEOUT': '3'}, 5, 3, 0),
            ((*unlock[:-1], '4'), {}, 5, 10, 0),
            (('-s', 'physical-device', *unlock[2:]), {}, 5, 10, 0),
            (probe, {}, 1, 2, 0),
            (probe, {'TEST_ADB_EXIT': '124'}, 1, 2, 124),
            (probe, {'ADB_COMMAND_TIMEOUT': '15'}, 5, 15, 0),
            (('-s', 'physical-device', *probe[2:]), {}, 5, 10, 0),
        ):
            with self.subTest(args=args, extra=extra):
                result = subprocess.run([str(wrapper), *args], cwd=self.root, env=dict(env, **extra),
                                        capture_output=True, text=True, timeout=10)
                self.assertEqual((result.returncode, result.stdout), (code, f'--kill-after={grace} {limit}\n'))
                if code:
                    self.assertIn(f'ADB command timed out ({limit}s)', result.stderr)

    def test_stalled_first_boot_reconnects_exact_emulator_once_then_requires_real_ready_probe(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('timeout', '#!/bin/sh\nshift 2\nexec "$@"\n')
        self.executable('adb.real', '''#!/bin/sh
printf '%s\\n' "$*" >> real-calls.txt
case "$*" in
 '-s emulator-5554 reconnect') touch connected; printf 'reconnecting emulator-5554\\n' ;;
 *'shell getprop sys.boot_completed') [ -f connected ] || exit 124; printf '1\\n' ;;
esac
''')
        env = self.env.copy()
        env.pop('ADB_COMMAND_TIMEOUT', None)
        args = [str(wrapper), '-s', 'emulator-5554', 'shell', 'getprop', 'sys.boot_completed']
        for _ in range(3):
            result = self.run_process(args, env=env)
            self.assertEqual(result.returncode, 124)
            self.assertEqual(result.stdout, b'')
        result = self.run_process(args, env=env)
        self.assertEqual((result.returncode, result.stdout), (0, b'1\n'))
        calls = (self.root / 'real-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('-s emulator-5554 reconnect'), 1)
        self.assertEqual(calls.count('-s emulator-5554 shell getprop sys.boot_completed'), 4)
        self.assertIn('first-boot reconnect exit=0', (self.root / 'smoke/adb-commands.txt').read_text())

    def test_failed_first_boot_reconnect_keeps_original_failure_and_cannot_loop(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('timeout', '#!/bin/sh\nprintf "%s %s\\n" "$1" "$2" >> timeout-calls.txt\nshift 2\nexec "$@"\n')
        self.executable('adb.real', '''#!/bin/sh
printf '%s\\n' "$*" >> real-calls.txt
case "$*" in *reconnect) exit 17 ;; *) exit 124 ;; esac
''')
        env = self.env.copy()
        env.pop('ADB_COMMAND_TIMEOUT', None)
        for _ in range(6):
            result = self.run_process([str(wrapper), '-s', 'emulator-5554', 'shell', 'getprop', 'sys.boot_completed'], env=env)
            self.assertEqual(result.returncode, 124)
        calls = (self.root / 'real-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('-s emulator-5554 reconnect'), 1)
        self.assertEqual((self.root / 'timeout-calls.txt').read_text().splitlines().count('--kill-after=1 5'), 1)
        self.assertIn('first-boot reconnect exit=17', (self.root / 'smoke/adb-commands.txt').read_text())

    def test_first_boot_recovery_excludes_physical_devices_and_explicit_deadlines(self):
        wrapper = self.bin / 'adb'
        shutil.copy(ROOT / 'scripts/adb_bounded.sh', wrapper)
        wrapper.chmod(0o755)
        self.executable('timeout', '#!/bin/sh\nshift 2\nexec "$@"\n')
        self.executable('adb.real', '#!/bin/sh\nprintf "%s\\n" "$*" >> real-calls.txt\nexit 124\n')
        env = self.env.copy()
        env.pop('ADB_COMMAND_TIMEOUT', None)
        for serial, extra in [('physical-device', {}), ('emulator-5554', {'ADB_COMMAND_TIMEOUT': '15'})]:
            for _ in range(3):
                result = self.run_process([str(wrapper), '-s', serial, 'shell', 'getprop', 'sys.boot_completed'], env=dict(env, **extra))
                self.assertEqual(result.returncode, 124)
        self.assertNotIn('reconnect', (self.root / 'real-calls.txt').read_text())
        self.assertFalse(list((self.root / 'smoke').glob('adb-first-boot-*')))

    def test_installer_rejects_double_wrapping(self):
        sdk = self.root / 'sdk/platform-tools'
        sdk.mkdir(parents=True)
        adb = sdk / 'adb'
        adb.write_text('#!/bin/sh\nprintf "fake adb\\n"\n')
        adb.chmod(0o755)
        shutil.copytree(ROOT / 'scripts', self.root / 'scripts', ignore=shutil.ignore_patterns('__pycache__'))
        cmd = ['bash', 'scripts/install_bounded_adb.sh']
        env = dict(self.env, ANDROID_HOME=str(sdk.parent))
        self.assertEqual(subprocess.run(cmd, cwd=self.root, env=env, capture_output=True).returncode, 0)
        first = (sdk / 'adb.real').read_bytes()
        self.assertNotEqual(subprocess.run(cmd, cwd=self.root, env=env, capture_output=True).returncode, 0)
        self.assertEqual((sdk / 'adb.real').read_bytes(), first)

    def smoke(self, api=26, case='ok', source_text=None, extra_source=None,
              source_name='Test.kt', extra_sources=None, expected_classes=None, reported_count=None, shard_count=1, shard_index=0,
              test_classes=None, mode="smoke", source_variant=""):
        (self.root / 'delivery/tests').mkdir(parents=True, exist_ok=True)
        (self.root / 'delivery/app.apk').touch()
        (self.root / 'delivery/tests/platform-test.apk').touch()
        source_root = self.root / 'app/src/androidTest'
        shutil.rmtree(source_root, ignore_errors=True)
        source_root.mkdir(parents=True, exist_ok=True)
        for name in ('adb-calls.txt', 'instrumentation-args.txt', 'launch-args.txt', 'display-size-state', 'display-density-state'):
            (self.root / 'smoke' / name).unlink(missing_ok=True)
        sources = {
            source_name: source_text if source_text is not None else
            'package app.daiyu.android\nclass FirstTest : android.test.InstrumentationTestCase() {\n fun testOne() {}\n}\n',
            'Helper.kt': 'class SupportHelper {}\n',
            'Helper.java': 'public class SupportHelper {}\n',
        }
        if extra_source is not None:
            sources['Second.kt'] = extra_source
        sources.update(extra_sources or {})
        for name, text in sources.items():
            path = source_root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
        self.executable('sleep', '#!/bin/sh\nexit 0\n')
        self.executable('timeout', '#!/bin/sh\nif [ "$1" = --foreground ]; then shift; fi\nshift 2\nexec "$@"\n')
        # Build UI bytes once; fake adb must not launch Python at every readiness/retry step.
        ui = ET.Element('hierarchy')
        package = 'other.app' if case == 'foreign-ui' else 'app.daiyu.android'
        for description in ('打开侧边栏', '更多', '发送'):
            if case == 'missing-send' and description == '发送':
                continue
            ET.SubElement(ui, 'node', {'package': package, 'class': 'android.view.View',
                                      'content-desc': description})
        if case != 'missing-editor':
            ET.SubElement(ui, 'node', {'package': package, 'class': 'android.widget.EditText'})
        ET.SubElement(ui, 'node', {'package': package, 'class': 'android.widget.TextView', 'text': '代鱼'})
        (self.root / 'smoke/rebooted').unlink(missing_ok=True)
        (self.root / 'smoke/boot-id-polls').unlink(missing_ok=True)
        (self.root / 'smoke/framework-connected').unlink(missing_ok=True)
        (self.root / 'smoke/fixture-ime-selected').unlink(missing_ok=True)
        (self.root / 'smoke/rcs-disabled').unlink(missing_ok=True)
        (self.root / 'smoke/rcs-stopped').unlink(missing_ok=True)
        (self.root / 'smoke/video-disabled').unlink(missing_ok=True)
        (self.root / 'smoke/gmail-disabled').unlink(missing_ok=True)
        (self.root / 'smoke/gmail-stopped').unlink(missing_ok=True)
        (self.root / 'smoke/gmail-jobs-drained').unlink(missing_ok=True)
        (self.root / 'smoke/gmail-stop-count').unlink(missing_ok=True)
        (self.root / 'smoke/gmail-job-polls').unlink(missing_ok=True)
        (self.root / 'smoke/ime-enabled-corrupted').unlink(missing_ok=True)
        fake_ui = self.root / 'fake-ui.xml'
        fake_ui.write_text('<broken' if case == 'malformed-ui' else
                           '代鱼 · 聊天 发送' if case == 'old-title-only' else
                           ET.tostring(ui, encoding='unicode'), encoding='utf-8')
        self.executable('adb', r'''#!/bin/sh
printf '%s\n' "$*" >> smoke/adb-calls.txt
fake_boot_id() {
  if [ -f smoke/rebooted ] && [ "$CASE" != reboot-unchanged ]; then
   polls=0; [ ! -f smoke/boot-id-polls ] || polls=$(cat smoke/boot-id-polls)
   polls=$((polls + 1)); printf '%s' "$polls" > smoke/boot-id-polls
   if [ "$CASE" = reboot-delayed ] && [ "$polls" -le 2 ]; then
    printf '11111111-1111-1111-1111-111111111111\n'
   elif [ "$CASE" = reboot-pids-missing ]; then printf '22222222-2222-2222-2222-222222222222\n'
   else printf '22222222-2222-2222-2222-222222222222\n'; fi
  else printf '11111111-1111-1111-1111-111111111111\n'; fi
}
case "$*" in
 'shell sh')
  cat > smoke/home-fixture-script.txt
  case "$CASE" in
   launcher-package-fail|launcher-wrong-package|launcher-park-fail|launcher-park-wrong|launcher-stop-fail|launcher-not-stopped) exit 7 ;;
  esac
  printf 'package:/system/priv-app/NexusLauncherPrebuilt/NexusLauncherPrebuilt.apk=com.google.android.apps.nexuslauncher\nStatus: ok\nActivity: com.android.settings/.Settings\n    User 0: installed=true stopped=true\n' ;;
 'shell wm size 320x640') [ "$CASE" != display-fail ] || exit 7; printf '320x640' > smoke/display-size-state ;;
 'shell wm density 160') printf '160' > smoke/display-density-state ;;
 'shell wm size')
  physical=1216x2432; [ "$CASE" != wrong-native-display ] || physical=320x640
  [ "$CASE" != missing-display-override ] || { printf 'Physical size: 320x640\n'; exit 0; }
  printf 'Physical size: %s\nOverride size: %s\n' "$physical" "$(cat smoke/display-size-state)" ;;
 'shell wm density')
  density=$(cat smoke/display-density-state); [ "$CASE" != wrong-density ] || density=320
  printf 'Physical density: 160\nOverride density: %s\n' "$density" ;;
 'shell getprop ro.build.version.sdk') printf '%s\n' "$API" ;;
 'shell getprop sys.boot_completed') printf '1\n' ;;
 'shell cat /proc/sys/kernel/random/boot_id') fake_boot_id ;;
 'shell settings get secure default_input_method')
  if [ -f smoke/rebooted ] && [ "$CASE" = reboot-ime-changed ]; then printf 'other/.Ime\n'
  elif [ -f smoke/fixture-ime-selected ]; then
   if [ "$CASE" = fixture-wrong-default ]; then printf 'other/.Ime\n'
   else printf 'jp.co.omronsoft.openwnn/.OpenWnnJAJP\n'; fi
  else printf 'original/.Ime\n'; fi ;;
 'shell settings get secure enabled_input_methods')
  if [ -f smoke/ime-enabled-corrupted ]; then printf 'jp.co.omronsoft.openwnn/.OpenWnnJAJP\n'; exit 0; fi
  printf 'original/.Ime'
  if [ -f smoke/fixture-ime-selected ] && [ "$CASE" != fixture-enable-missing ]; then
   printf ':jp.co.omronsoft.openwnn/.OpenWnnJAJP'
  fi
  printf '\n' ;;
 'shell cmd package path '*)
  [ "$API" != 26 ] || { printf 'Unknown command: path\n'; exit 255; }
  case "$5" in
   android) printf 'package:/system/framework/framework-res.apk\n' ;;
   jp.co.omronsoft.openwnn) printf 'package:/system/app/OpenWnn/OpenWnn.apk\n' ;;
   com.android.chrome) printf 'package:/system/app/Chrome/Chrome.apk\n' ;;
   *) exit 17 ;;
  esac ;;
 'shell getprop ro.kernel.qemu')
  if [ "$CASE" = rcs-not-emulator ]; then printf '0\n'; else printf '1\n'; fi ;;
 'shell cmd package list packages -s -f com.google.android.apps.messaging')
  [ "$CASE" != rcs-query-fail ] || exit 7
  [ "$CASE" != rcs-absent ] || exit 0
  if [ "$CASE" = rcs-wrong-package ]; then printf 'package:/system/app/Foreign/Foreign.apk=other.messaging\n'
  else printf 'package:/system/priv-app/PrebuiltBugle/PrebuiltBugle.apk=com.google.android.apps.messaging\n'; fi ;;
 'shell cmd activity force-stop --user 0 com.google.android.apps.messaging')
  [ "$CASE" != rcs-stop-fail ] || exit 7
  touch smoke/rcs-stopped ;;
 'shell dumpsys package com.google.android.apps.messaging')
  [ "$CASE" != rcs-stop-query-fail ] || exit 7
  if [ -f smoke/rcs-stopped ] && [ "$CASE" != rcs-stop-state-fail ] && [ "$CASE" != rcs-stop-wrong-user ]; then
   printf '    User 0: installed=true hidden=false stopped=true notLaunched=false enabled=0\n'
  elif [ "$CASE" = rcs-stop-wrong-user ]; then
   printf '    User 10: installed=true stopped=true\n    User 0: installed=true stopped=false\n'
  else printf '    User 0: installed=true stopped=false\n'; fi ;;
 'shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000')
  [ "$CASE" != rcs-disable-fail ] || exit 7
  touch smoke/rcs-disabled
  printf "Result: Parcel(00000000    '....')\\n" ;;
 'shell cmd package list packages -d --user 0 com.google.android.apps.messaging')
  [ -f smoke/rcs-disabled ] || exit 8
  [ "$CASE" != rcs-state-fail ] || exit 0
  printf 'package:com.google.android.apps.messaging\n' ;;
 'shell cmd package list packages -s -f com.google.android.videos')
  [ "$CASE" != video-query-fail ] || exit 7
  case "$CASE" in video-absent|video-absent-post-crash) exit 0 ;; esac
  case "$CASE" in
   video-wrong-package) printf 'package:/system/app/Videos/Videos.apk=other.videos\n' ;;
   video-wrong-path) printf 'package:/data/app/Videos/base.apk=com.google.android.videos\n' ;;
   video-duplicate) printf 'package:/system/app/Videos/Videos.apk=com.google.android.videos\npackage:/system/app/Videos/Videos.apk=com.google.android.videos\n' ;;
   *) printf 'package:/system/app/Videos/Videos.apk=com.google.android.videos\n' ;;
  esac ;;
 'shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000')
  [ "$CASE" != video-disable-fail ] || exit 7
  touch smoke/video-disabled
  printf "Result: Parcel(00000000    '....')\n" ;;
 'shell cmd package list packages -d --user 0 com.google.android.videos')
  [ -f smoke/video-disabled ] || exit 8
  [ "$CASE" != video-state-fail ] || exit 0
  printf 'package:com.google.android.videos\n' ;;
 'shell cmd package list packages -s -f com.google.android.gm')
  [ "$CASE" != gmail-query-fail ] || exit 7
  case "$CASE" in gmail-absent|gmail-absent-post-crash) exit 0 ;; esac
  case "$CASE" in
   gmail-near-package) printf 'package:/system/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk=com.google.android.gms\n' ;;
   gmail-wrong-path) printf 'package:/data/app/PrebuiltGmail/base.apk=com.google.android.gm\n' ;;
   gmail-duplicate) printf 'package:/system/app/PrebuiltGmail/PrebuiltGmail.apk=com.google.android.gm\npackage:/system/app/PrebuiltGmail/PrebuiltGmail.apk=com.google.android.gm\n' ;;
   *) printf 'package:/system/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk=com.google.android.gms\npackage:/system/app/PrebuiltGmail/PrebuiltGmail.apk=com.google.android.gm\n' ;;
  esac ;;
 'shell cmd activity force-stop --user 0 com.google.android.gm')
  stops=$(cat smoke/gmail-stop-count 2>/dev/null || echo 0)
  stops=$((stops + 1))
  printf '%s\n' "$stops" > smoke/gmail-stop-count
  [ "$CASE" != gmail-jobs-stop-fail ] || exit 7
  [ "$CASE" != gmail-stop-fail ] || [ "$stops" -ne 2 ] || exit 7
  touch smoke/gmail-stopped
  if [ "$CASE" = gmail-job-restart-race ] && [ ! -f smoke/gmail-jobs-drained ]; then
   rm -f smoke/gmail-stopped
  fi ;;
 'shell cmd activity wait-for-broadcast-idle')
  stops=$(cat smoke/gmail-stop-count)
  [ "$CASE" != gmail-jobs-drain-fail ] || exit 7
  [ "$CASE" != gmail-final-drain-fail ] || [ "$stops" -ne 2 ] || exit 7
  [ "$CASE" != gmail-jobs-drain-invalid ] || exit 0
  [ "$CASE" != gmail-final-drain-invalid ] || [ "$stops" -ne 2 ] || exit 0
  touch smoke/gmail-jobs-drained
  printf 'All broadcast queues are idle!\n' ;;
 'shell dumpsys jobscheduler')
  [ -f smoke/gmail-jobs-drained ] || exit 9
  [ "$(cat smoke/gmail-stop-count)" -ge 2 ] || exit 9
  [ "$CASE" != gmail-jobs-query-fail ] || exit 7
  [ "$CASE" != gmail-jobs-invalid ] || exit 0
  polls=$(cat smoke/gmail-job-polls 2>/dev/null || echo 0)
  polls=$((polls + 1))
  printf '%s\n' "$polls" > smoke/gmail-job-polls
  printf 'Registered 1 jobs:\n'
  if [ "$CASE" = gmail-jobs-registered ]; then
   printf '  JOB #u0a68/2: abc com.google.android.gm/.job.ProviderCreatedJob$ProviderCreatedJobService\n'
  else printf '  JOB #u0a69/2: abc com.google.android.gms/.OtherJob\n'; fi
  printf 'Historical jobs: com.google.android.gm/.job.ProviderCreatedJob$ProviderCreatedJobService\nPending queue:\n'
  if [ "$CASE" = gmail-jobs-pending ]; then
   printf '  Pending #0: JobStatus{abc u0a68/2 com.google.android.gm/.job.ProviderCreatedJob$ProviderCreatedJobService}\n'
  fi
  printf 'Active jobs:\n'
  if [ "$CASE" = gmail-jobs-active ] || { [ "$CASE" = gmail-jobs-delayed-teardown ] && [ "$polls" -lt 3 ]; }; then
   printf '  Slot #0: JobStatus{abc u0a68/2 com.google.android.gm/.job.ProviderCreatedJob$ProviderCreatedJobService}\n'
  fi ;;
 'shell dumpsys package com.google.android.gm')
  [ "$CASE" != gmail-stop-query-fail ] || exit 7
  if [ "$CASE" = gmail-provider-restart-race ] && [ "$(cat smoke/gmail-stop-count)" -eq 2 ]; then
   rm -f smoke/gmail-stopped
  fi
  if [ -f smoke/gmail-stopped ] && [ "$CASE" != gmail-stop-state-fail ] && [ "$CASE" != gmail-stop-wrong-user ]; then
   printf '    User 0: installed=true hidden=false stopped=true notLaunched=false enabled=0\n'
  elif [ "$CASE" = gmail-stop-wrong-user ]; then
   printf '    User 10: installed=true stopped=true\n    User 0: installed=true stopped=false\n'
  else printf '    User 0: installed=true stopped=false\n'; fi ;;
 'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000')
  [ -f smoke/gmail-stopped ] || exit 9
  [ "$CASE" != gmail-disable-fail ] || exit 7
  touch smoke/gmail-disabled
  printf "Result: Parcel(00000000    '....')\n" ;;
 'shell cmd package list packages -d --user 0 com.google.android.gm')
  [ -f smoke/gmail-disabled ] || exit 8
  [ "$CASE" != gmail-state-fail ] || exit 0
  printf 'package:com.google.android.gm\n' ;;
 'shell cmd package list packages -f jp.co.omronsoft.openwnn')
  [ "$CASE" != fixture-package-missing ] || exit 0
  printf 'package:/system/app/OpenWnn/OpenWnn.apk=jp.co.omronsoft.openwnn\n' ;;
 'shell ime enable jp.co.omronsoft.openwnn/.OpenWnnJAJP')
  [ "$CASE" != fixture-enable-fail ] || exit 7 ;;
 'shell ime set jp.co.omronsoft.openwnn/.OpenWnnJAJP')
  [ "$CASE" != fixture-set-fail ] || exit 7
  touch smoke/fixture-ime-selected ;;
 'get-serialno')
  if [ "$CASE" = reboot-physical-serial ]; then printf 'physical-device\n'; else printf 'emulator-5554\n'; fi ;;
 '-s emulator-5554 reconnect')
  [ "$CASE" != reboot-reconnect-fails ] || exit 17
  touch smoke/framework-connected; printf 'reconnecting emulator-5554\n' ;;
 'reboot') [ "$CASE" != reboot-fail ] || exit 7; touch smoke/rebooted ;;

 *boot_id*system_server*surfaceflinger*)
  if [ "$CASE" = reboot-probe-fails ] ||
     { { [ "$CASE" = reboot-probe-recovers ] || [ "$CASE" = reboot-reconnect-fails ]; } && [ ! -f smoke/framework-connected ]; }; then
   printf 'adb shell transport failed\n' >&2; exit 124
  fi
  boot_id=$(fake_boot_id)
  printf 'boot_id=%s\n' "$boot_id"
  if [ "$CASE" = reboot-pids-missing ] && [ -f smoke/rebooted ]; then
   printf 'system_server=\nsurfaceflinger=\n'
  else printf 'system_server=123\nsurfaceflinger=456\n'; fi ;;
 *pidof*) fake_boot_id; printf '123\n456\n' ;;
 'shell cmd package list packages -f android')
  [ "$CASE" != framework-package-missing ] || { printf 'package:/system/framework/fake.apk=not.android\n'; exit 0; }
  printf 'package:/system/framework/framework-res.apk=android\n' ;;
 'shell getprop debug.hwui.renderer') printf '\n' ;;
 'shell dumpsys webviewupdate')
  [ "$CASE" != webview-command-fail ] || exit 8
  [ "$CASE" != webview-garbage ] || { printf 'not a service dump\n'; exit 0; }
  if [ "$CASE" = webview-null ]; then printf 'Current WebView package is null\n'
  else printf 'Current WebView package (name, version): (com.android.chrome, 61.0)\n'; fi
  dirty=false; [ "$CASE" != webview-dirty ] || dirty=true
  finished=2; [ "$CASE" != webview-relro ] || finished=1
  printf 'Any WebView package installed: true\nWebView package dirty: %s\nNumber of relros started: 2\nNumber of relros finished: %s\n' "$dirty" "$finished" ;;
 'shell cmd package list packages -f com.android.chrome')
  [ "$CASE" != webview-query-fail ] || exit 8
  if [ "$CASE" = webview-near-package ]; then printf 'package:/system/app/Chrome/Chrome.apk=com.android.chrome.beta\n'
  elif [ "$CASE" = webview-data-path ]; then printf 'package:/data/app/~~token==/com.android.chrome-token==/base.apk=com.android.chrome\n'
  elif [ "$CASE" = webview-data-path-near ]; then printf 'package:/data/app/~~token==/com.android.chrome-token==/base.apk=com.android.chrome.beta\n'
  elif [ "$CASE" = webview-data-path-mixed ]; then printf 'package:/system/app/Other/Other.apk=com.android.chrome.beta\npackage:/data/app/~~token==/com.android.chrome-token==/base.apk=com.android.chrome\npackage:/system/app/Other2/Other.apk=another.package\n'
  elif [ "$CASE" = webview-data-path-relative ]; then printf 'package:data/app/~~token==/base.apk=com.android.chrome\n'
  elif [ "$CASE" = webview-data-path-space ]; then printf 'package:/data/app/has space==/base.apk=com.android.chrome\n'
  elif [ "$CASE" = webview-data-path-wrong-extension ]; then printf 'package:/data/app/~~token==/base.apks=com.android.chrome\n'
  elif [ "$CASE" = webview-data-path-empty-name ]; then printf 'package:/data/app/~~token==/base.apk=\n'
  elif [ "$CASE" != webview-no-path ]; then printf 'package:/system/app/Chrome/Chrome.apk=com.android.chrome\n'; fi ;;

 'shell cat /proc/meminfo') printf 'MemTotal: 5000000 kB\n' ;;
 'install '*) printf 'Success\n'; [ "$CASE" != install-fail ] || exit 7 ;;
 'shell cmd package '*)
  [ "$*" = 'shell cmd package list packages' ] || { printf 'Unsupported mock package command\n'; exit 255; }
  if [ "$CASE" = unrelated-package ]; then printf 'package:app.daiyu.android\npackage:another.application\n'
  else printf 'package:app.daiyu.android\n'; fi ;;
 'shell am instrument '*)
  printf '%s\n' "$@" > smoke/instrumentation-args.txt
  [ "$4" = -w ] && [ "$5" = -r ] || exit 11
  if [ "$SMOKE_MODE" = candidate ] || { [ "$SMOKE_MODE" = smoke ] && [ "$SMOKE_SOURCE_VARIANT" = candidate ]; }; then
   [ "$#" -eq 12 ] && [ "$6" = -e ] && [ "$7" = timeout_msec ] && [ "$8" = 180000 ] || exit 11
   shift 3
  else
   [ "$#" -eq 9 ] || exit 11
  fi
  [ "$6" = -e ] && [ "$7" = class ] && [ "$8" = "$TEST_CLASSES" ] &&
   [ "$9" = app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner ] || exit 11
  if [ "$CASE" = androidx-ok ] || [ "$CASE" = androidx-error-name ] || [ "$CASE" = androidx-exception-name ]; then
   method=testOne
   [ "$CASE" != androidx-error-name ] || method=testPreferenceWriteFailureKeepsConfirmedChoiceAndShowsError
   [ "$CASE" != androidx-exception-name ] || method=testRejectsException
   printf 'INSTRUMENTATION_STATUS: id=AndroidJUnitRunner\nINSTRUMENTATION_STATUS: class=app.daiyu.android.FirstTest\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS: current=1\nINSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS_CODE: 1\n' "$method"
   printf 'INSTRUMENTATION_STATUS: id=AndroidJUnitRunner\nINSTRUMENTATION_STATUS: class=app.daiyu.android.FirstTest\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS: current=1\nINSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_RESULT: stream=\nTime: 0.01\n' "$method"
  fi
  [ "$CASE" != status-skip ] || printf 'INSTRUMENTATION_STATUS_CODE: -3\n'
  [ "$CASE" != status-ignore ] || printf 'INSTRUMENTATION_STATUS_CODE: -4\n'
  [ "$CASE" != text-skip ] || printf 'skipped\n'
  [ "$CASE" != text-ignore ] || printf 'ignored\n'
  summary="OK ($TEST_COUNT tests)"
  [ "$CASE" != terminal-before ] || printf 'INSTRUMENTATION_CODE: -1\n'
  case "$CASE" in
   substring-ok) printf 'prefix %s suffix\n' "$summary" ;;
   indented-ok) printf ' %s\n' "$summary" ;;
   *) printf '%s\n' "$summary" ;;
  esac
  [ "$CASE" != duplicate-ok ] || printf '%s\n' "$summary"
  [ "$CASE" != failure ] || printf 'FAILURES!!!\n'
  [ "$CASE" != status-fail ] || printf 'INSTRUMENTATION_STATUS_CODE: -2\n'
  case "$CASE" in
   missing-terminal) : ;;
   terminal-conflict) printf 'INSTRUMENTATION_CODE: 0\n' ;;
   *) printf 'INSTRUMENTATION_CODE: -1\n' ;;
  esac
  [ "$CASE" != duplicate-terminal ] || printf 'INSTRUMENTATION_CODE: -1\n'
  [ "$CASE" != after-terminal ] || printf 'INSTRUMENTATION_STATUS_CODE: 0\n'
  case "$CASE" in instrument-timeout) exit 124 ;; instrument-fail) exit 9 ;; esac
  [ "$CASE" != display-leak ] || printf '1216x2432' > smoke/display-size-state
  [ "$CASE" != fixture-enabled-leak ] || touch smoke/ime-enabled-corrupted
  : > smoke/fake-app-running ;;
 'shell am start '*)
  printf '%s\n' "$@" > smoke/launch-args.txt
  [ "$#" -eq 7 ] && [ "$4" = -S ] && [ "$5" = -W ] && [ "$6" = -n ] &&
    [ "$7" = app.daiyu.android/.MainActivity ] || exit 12
  rm -f smoke/fake-app-running
  case "$CASE" in
   launch-bad-status) printf 'Status: timeout\n' ;;
   *) printf 'Status: ok\n' ;;
  esac
  case "$CASE" in launch-timeout) exit 124 ;; launch-fail) exit 9 ;; esac ;;
 'shell uiautomator dump '*) [ "$CASE" != dump-fail ] || exit 8 ;;
 'pull /sdcard/Android/data/app.daiyu.android/files/settings-ui '*)
  case "$CASE" in
   status-fail|instrument-fail|instrument-timeout)
    mkdir -p "$3"; printf '\211PNG\r\n\032\n' > "$3/busy-test.png" ;;
   *) printf 'remote diagnostics missing\n' >&2; exit 1 ;;
  esac ;;
 'pull '*) [ "$CASE" != pull-fail ] || exit 8; cat "$FAKE_UI" > "$3" ;;
 'shell dumpsys dropbox --print SYSTEM_TOMBSTONE')
  case "$CASE" in
   reboot-crash) printf 'tombstone detail\n' ;;
   reboot-crash-dropbox-unavailable) printf 'tombstone unavailable\n' >&2; exit 9 ;;
  esac ;;
 'logcat '*)
  case "$CASE" in
   pre-crash) printf 'FATAL EXCEPTION\n' ;;
   rcs-provider-race) [ ! -f smoke/rcs-disabled ] || [ -f smoke/rcs-stopped ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.apps.messaging\nUnable to get provider android.support.v4.content.FileProvider\n' ;;
   rcs-stop-crash) [ ! -f smoke/rcs-stopped ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: during SMS receiver stop\n' ;;
   rcs-disable-crash) [ ! -f smoke/rcs-disabled ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: after disable before reboot\n' ;;
   rcs-reboot-crash) [ ! -f smoke/rebooted ] || [ -f smoke/rcs-disabled ] || printf 'FATAL EXCEPTION: AsyncTask #2\nProcess: com.google.android.apps.messaging:rcs\n' ;;
   video-absent-post-crash) [ ! -f smoke/rebooted ] || printf 'FATAL EXCEPTION: unrelated post reboot crash\n' ;;
   video-first-boot-crash) [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.videos\n' ;;
   video-disable-crash) [ ! -f smoke/video-disabled ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: after videos disable before reboot\n' ;;
   video-reboot-crash) [ ! -f smoke/rebooted ] || [ -f smoke/video-disabled ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.videos\njava.util.concurrent.RejectedExecutionException\n' ;;
   gmail-absent-post-crash) [ ! -f smoke/rebooted ] || printf 'FATAL EXCEPTION: unrelated post reboot crash\n' ;;
   gmail-first-boot-crash) [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.gm\n' ;;
   gmail-jobs-cancel-crash) [ ! -f smoke/gmail-jobs-drained ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: during Gmail job cancellation\n' ;;
   gmail-stop-crash) [ ! -f smoke/gmail-stopped ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: during Gmail stop before disable\n' ;;
   gmail-receiver-race) [ -f smoke/gmail-stopped ] || [ ! -f smoke/gmail-disabled ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.gm\njava.lang.IllegalArgumentException: No such service ProviderCreatedJobService\n' ;;
   gmail-disable-crash) [ ! -f smoke/gmail-disabled ] || [ -f smoke/rebooted ] || printf 'FATAL EXCEPTION: after Gmail disable before reboot\n' ;;
   gmail-reboot-crash) [ ! -f smoke/rebooted ] || [ -f smoke/gmail-disabled ] || printf 'FATAL EXCEPTION: main\nProcess: com.google.android.gm\njava.lang.SecurityException: Failed to find PID 3255\n' ;;
   reboot-crash|reboot-crash-dropbox-unavailable) [ ! -f smoke/rebooted ] || printf 'Fatal signal 6 (SIGABRT)\n' ;;

   pre-native-crash) printf 'Fatal signal 6 (SIGABRT)\n' ;;
   late-pre-native-crash) grep -q 'shell cmd package list packages -f android' smoke/adb-calls.txt && printf 'Fatal signal 6 (SIGABRT)\n'; true ;;
   pre-gl-crash) printf 'GL errors! frameworks/base/libs/hwui/pipeline/skia/SkiaOpenGLPipeline.cpp:110\n' ;;
   crash) [ ! -f smoke/launch-args.txt ] || printf 'FATAL EXCEPTION\n' ;;
   native-crash) [ ! -f smoke/launch-args.txt ] || printf 'Fatal signal 6 (SIGABRT)\n' ;;
  esac ;;
 'exec-out '*)
  if [ "$CASE" = png ]; then printf bad; else printf '\211PNG\r\n\032\n'; fi ;;
 'emu screenrecord screenshot '*) printf '\211PNG\r\n\032\n' > "$4/Screenshot_fake.png" ;;
esac
exit 0
''')
        if expected_classes is None:
            expected_classes = ('app.daiyu.android.FirstTest,app.daiyu.android.other.SecondTest'
                                if case == 'multi' else 'app.daiyu.android.FirstTest')
        if reported_count is None:
            reported_count = 3 if case == 'multi' else 2 if case == 'count' else 1
        env = dict(self.env, API=str(api), CASE=case,
                   TEST_CLASSES=expected_classes, TEST_COUNT=str(reported_count), FAKE_UI=str(fake_ui),
                   SMOKE_SHARD_COUNT=str(shard_count), SMOKE_SHARD_INDEX=str(shard_index), SMOKE_MODE=mode,
                   SMOKE_SOURCE_VARIANT=source_variant)
        env.pop('SMOKE_TEST_CLASSES', None)
        if test_classes is not None:
            env['SMOKE_TEST_CLASSES'] = test_classes
        return self.run_process(['bash', str(ROOT / 'scripts/smoke_boot.sh')], env=env)

    def run_process(self, argv, env=None, timeout=15):
        with subprocess.Popen(argv, cwd=self.root, env=env or self.env,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              start_new_session=True) as process:
            try:
                stdout, stderr = process.communicate(timeout=timeout)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.communicate()
                raise
            return subprocess.CompletedProcess(process.args, process.returncode, stdout, stderr)

    def test_fixture_timeout_reaps_pipe_holding_descendants(self):
        started = time.monotonic()
        with self.assertRaises(subprocess.TimeoutExpired):
            self.run_process(['/bin/sh', '-c', '/bin/sleep 30 & wait'], timeout=0.2)
        self.assertLess(time.monotonic() - started, 5)


    def test_api26_success_and_png_isolation(self):
        result = self.smoke()
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertEqual((self.root / 'smoke/启动.png').read_bytes(), b'\x89PNG\r\n\x1a\n')
        self.assertIn('phase=instrumentation exit=0', (self.root / 'smoke/stages.txt').read_text())
        self.assertIn('phase=instrumentation budget=7200s', (self.root / 'smoke/stages.txt').read_text())
        args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
        self.assertEqual(args[3:8], ['-w', '-r', '-e', 'class', 'app.daiyu.android.FirstTest'])
        self.assertEqual(args[8], 'app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner')

    def test_release_instrumentation_uses_longer_budget_with_same_strict_report(self):
        result = self.smoke(mode='release')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertIn('phase=instrumentation budget=9600s', (self.root / 'smoke/stages.txt').read_text())
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_webview_ready_and_renderer_observed_without_framework_restart(self):
        for api in (26, 37):
            result = self.smoke(api=api)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
            probe = calls.index('shell dumpsys webviewupdate')
            install = next(i for i, value in enumerate(calls) if value.startswith('install '))
            self.assertLess(probe, install)
            self.assertIn('shell cmd package list packages -f com.android.chrome', calls)
            self.assertNotIn('root', calls)
            self.assertFalse(any('setprop debug.hwui.renderer' in value or 'stop &&' in value for value in calls))
            self.assertLess(calls.index('shell getprop debug.hwui.renderer'), probe)
            self.assertEqual((self.root / 'smoke/hwui-renderer.txt').read_text(), '\n')

    def test_api26_parks_and_stops_verified_launcher_before_resizing_without_disabling_it(self):
        result = self.smoke()
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        ordered = ['logcat -d -b all', 'shell sh', 'shell wm size 320x640', 'reboot']
        self.assertEqual([calls.index(c) for c in ordered], sorted(calls.index(c) for c in ordered))
        script = (self.root / 'smoke/home-fixture-script.txt').read_text()
        commands = ["test \"$package\" = 'package:/system/priv-app/NexusLauncherPrebuilt/NexusLauncherPrebuilt.apk=com.google.android.apps.nexuslauncher'",
                    'am start -W -a android.settings.SETTINGS', "grep -Fx 'Status: ok'",
                    "grep -E '^Activity: com\\.android\\.settings/'",
                    'settings --user 0 get secure enabled_notification_listeners',
                    'settings --user 0 put secure enabled_notification_listeners "$retained"',
                    'dumpsys notification --package com.google.android.apps.nexuslauncher',
                    'test "$listener_clear" = true',
                    'am force-stop --user 0 com.google.android.apps.nexuslauncher',
                    'dumpsys package com.google.android.apps.nexuslauncher', "User 0:.*stopped=true"]
        self.assertEqual([script.index(c) for c in commands], sorted(script.index(c) for c in commands))
        self.assertNotIn('disable', script)
        self.assertTrue(script.startswith('set -e\n'))
        self.assertTrue((self.root / 'smoke/logcat-before.txt').exists())
        for case in ('launcher-package-fail', 'launcher-wrong-package', 'launcher-park-fail',
                     'launcher-park-wrong', 'launcher-stop-fail', 'launcher-not-stopped'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                failed_calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('shell wm size 320x640', failed_calls)
                self.assertNotIn('reboot', failed_calls)
                self.assertFalse(any(c.startswith('install ') for c in failed_calls))

    def launcher_fixture(self, case):
        script = (ROOT / 'scripts/smoke_boot.sh').read_text().split("<<'HOMEPREP'\n", 1)[1].split('\nHOMEPREP', 1)[0]
        work = self.root / case
        work.mkdir()
        self.executable('cmd', r'''#!/bin/sh
printf '%s\n' 'package:/system/priv-app/NexusLauncherPrebuilt/NexusLauncherPrebuilt.apk=com.google.android.apps.nexuslauncher'
''')
        self.executable('am', r'''#!/bin/sh
printf 'am %s\n' "$*" >> calls.txt
case "$1" in
 start) printf 'Status: ok\nActivity: com.android.settings/.Settings\n' ;;
 force-stop) [ "$CASE" != stop-failure ] || exit 7; touch stopped ;;
esac
''')
        self.executable('settings', r'''#!/bin/sh
printf 'settings %s\n' "$*" >> calls.txt
case "$3" in
 get)
  [ "$CASE" != read-failure ] || exit 7
  if [ -f retained ]; then
   if [ "$CASE" = wrong-readback ]; then printf 'wrong/.Listener\n'; else cat retained; fi
  elif [ "$CASE" = absent ]; then printf 'null\n'
  elif [ "$CASE" = unrelated-only ]; then printf 'first/.Listener:last/.Listener\n'
  elif [ "$CASE" = unknown-launcher ]; then printf 'com.google.android.apps.nexuslauncher/.OtherListener\n'
  elif [ "$CASE" = sole ]; then printf 'com.google.android.apps.nexuslauncher/com.android.launcher3.notification.NotificationListener\n'
  else printf 'first/.Listener:com.google.android.apps.nexuslauncher/com.android.launcher3.notification.NotificationListener:last/.Listener\n'; fi ;;
 put) [ "$CASE" != write-failure ] || exit 7; printf '%s\n' "$6" > retained ;;
esac
''')
        self.executable('dumpsys', r'''#!/bin/sh
printf 'dumpsys %s\n' "$*" >> calls.txt
case "$1" in
 notification)
  [ "$CASE" != service-failure ] || exit 7
  if [ "$CASE" = malformed-service ]; then printf 'service unavailable\n'; exit 0; fi
  count=0; [ ! -f polls ] || count=$(cat polls)
  count=$((count + 1)); printf '%s' "$count" > polls
  printf '  Notification listeners:\n    All notification listeners (2) enabled for current profiles:\n'
  if [ "$CASE" = live-binding ] || { [ "$CASE" != absent ] && [ "$CASE" != unrelated-only ] && [ "$count" -eq 1 ]; }; then
   printf '      ComponentInfo{com.google.android.apps.nexuslauncher/com.android.launcher3.notification.NotificationListener}\n'
  fi
  printf '    Live notification listeners (1):\n    Snoozed notification listeners (0):\n' ;;
 package)
  [ -f stopped ] || exit 9
  if [ "$CASE" = not-stopped ]; then printf '    User 0: installed=true stopped=false\n'
  else printf '    User 0: installed=true stopped=true\n'; fi ;;
esac
''')
        self.executable('sleep', '#!/bin/sh\nexit 0\n')
        result = subprocess.run(['sh', '-c', script], cwd=work,
                                env=dict(self.env, CASE=case), capture_output=True, timeout=5)
        return result, work

    def test_launcher_notification_rebind_is_drained_before_one_stop_without_changing_other_listeners(self):
        result, work = self.launcher_fixture('present')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((work / 'retained').read_text(), 'first/.Listener:last/.Listener\n')
        calls = (work / 'calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('dumpsys notification --package com.google.android.apps.nexuslauncher'), 2)
        stop = 'am force-stop --user 0 com.google.android.apps.nexuslauncher'
        self.assertEqual(calls.count(stop), 1)
        self.assertLess(max(i for i, call in enumerate(calls) if call.startswith('dumpsys notification')), calls.index(stop))
        self.assertLess(calls.index(stop), calls.index('dumpsys package com.google.android.apps.nexuslauncher'))
        result, work = self.launcher_fixture('sole')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((work / 'retained').read_text(), '\n')
        self.assertTrue((work / 'stopped').exists())

    def test_launcher_notification_absence_preserves_setting_without_a_write(self):
        for case in ('absent', 'unrelated-only'):
            with self.subTest(case=case):
                result, work = self.launcher_fixture(case)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertFalse((work / 'retained').exists())
                self.assertEqual((work / 'polls').read_text(), '1')
                self.assertTrue((work / 'stopped').exists())

    def test_launcher_notification_failures_never_bypass_binding_or_stopped_validation(self):
        for case in ('unknown-launcher', 'read-failure', 'write-failure', 'wrong-readback', 'service-failure',
                     'malformed-service', 'live-binding', 'stop-failure', 'not-stopped'):
            with self.subTest(case=case):
                result, work = self.launcher_fixture(case)
                self.assertNotEqual(result.returncode, 0)
                calls = (work / 'calls.txt').read_text()
                if case not in ('stop-failure', 'not-stopped'):
                    self.assertNotIn('am force-stop', calls)
                if case == 'live-binding':
                    self.assertEqual((work / 'polls').read_text(), '10')
                self.assertNotIn('reboot', calls)
                self.assertNotIn('wm size', calls)
                self.assertNotIn('disable', calls)

    def test_api26_reboots_once_after_override_without_losing_first_boot_crashes(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertEqual(calls.count('reboot'), int(api == 26))
                if api == 26:
                    restart = calls.index('reboot')
                    self.assertLess(calls.index('shell wm size 320x640'), restart)
                    self.assertLess(calls.index('logcat -d -b all'), restart)
                    self.assertLess(restart, next(i for i, c in enumerate(calls) if c.startswith('install ')))
                    self.assertTrue((self.root / 'smoke/logcat-first-boot.txt').exists())
                    self.assertEqual((self.root / 'smoke/ime-default-before.txt').read_bytes(),
                                     (self.root / 'smoke/ime-default-restored.txt').read_bytes())
                self.assertFalse(any('logcat -c' in c for c in calls))
                self.assertEqual([c for c in calls if 'force-stop' in c],
                                 ['shell cmd activity force-stop --user 0 com.google.android.apps.messaging'] +
                                 ['shell cmd activity force-stop --user 0 com.google.android.gm'] * 2 if api == 26 else [])

    def test_api26_isolates_only_exact_preinstalled_rcs_before_reboot(self):
        result = self.smoke(case='rcs-reboot-crash')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        disable = 'shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000'
        self.assertLess(calls.index('logcat -d -b all'), calls.index(disable))
        self.assertLess(calls.index(disable), calls.index('reboot'))
        self.assertEqual(calls.count(disable), 1)
        self.assertEqual((self.root / 'smoke/rcs-fixture-disabled.txt').read_text(),
                         'package:com.google.android.apps.messaging\n')
        self.assertFalse(any('logcat -c' in call for call in calls))
        self.assertEqual([call for call in calls if 'force-stop' in call],
                         ['shell cmd activity force-stop --user 0 com.google.android.apps.messaging'] +
                         ['shell cmd activity force-stop --user 0 com.google.android.gm'] * 2)
        for api, case in ((37, 'ok'), (26, 'rcs-absent')):
            with self.subTest(api=api, case=case):
                result = self.smoke(api=api, case=case)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn(disable, calls)

    def test_rcs_live_provider_is_stopped_before_package_metadata_changes(self):
        result = self.smoke(case='rcs-provider-race')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        query = 'shell cmd package list packages -s -f com.google.android.apps.messaging'
        stop = 'shell cmd activity force-stop --user 0 com.google.android.apps.messaging'
        stopped = 'shell dumpsys package com.google.android.apps.messaging'
        disable = 'shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000'
        self.assertLess(calls.index('logcat -d -b all'), calls.index(query))
        self.assertEqual(calls[calls.index(query):calls.index(disable) + 1],
                         [query, stop, stopped, disable])
        self.assertEqual(calls.count(stop), 1)
        self.assertIn('User 0: installed=true hidden=false stopped=true',
                      (self.root / 'smoke/rcs-fixture-stopped.txt').read_text())
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])
        self.assertFalse(any('logcat -c' in call for call in calls))

    def test_rcs_stop_command_and_exact_user_readback_fail_closed(self):
        for case in ('rcs-stop-fail', 'rcs-stop-query-fail', 'rcs-stop-state-fail', 'rcs-stop-wrong-user'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertEqual(calls.count('shell cmd activity force-stop --user 0 com.google.android.apps.messaging'), 1)
                self.assertNotIn('shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000', calls)
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))

    def test_rcs_stop_is_scoped_to_verified_api26_system_package(self):
        stop = 'shell cmd activity force-stop --user 0 com.google.android.apps.messaging'
        for api, case, success in ((37, 'ok', True), (26, 'rcs-absent', True),
                                   (26, 'rcs-not-emulator', False), (26, 'rcs-query-fail', False),
                                   (26, 'rcs-wrong-package', False)):
            with self.subTest(api=api, case=case):
                result = self.smoke(api=api, case=case)
                self.assertEqual(result.returncode == 0, success, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn(stop, calls)
                self.assertNotIn('shell dumpsys package com.google.android.apps.messaging', calls)

    def test_rcs_stop_interval_crash_is_retained_before_reboot(self):
        result = self.smoke(case='rcs-stop-crash')
        self.assertNotEqual(result.returncode, 0)
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertIn('shell cmd activity force-stop --user 0 com.google.android.apps.messaging', calls)
        self.assertIn('FATAL EXCEPTION: during SMS receiver stop',
                      (self.root / 'smoke/logcat-pre-reboot.txt').read_text())
        self.assertNotIn('reboot', calls)
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
        self.assertFalse(any('logcat -c' in call for call in calls))

    def test_api26_isolates_exact_preinstalled_videos_before_single_reboot(self):
        result = self.smoke(case='video-reboot-crash')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        query = 'shell cmd package list packages -s -f com.google.android.videos'
        disable = 'shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000'
        self.assertLess(calls.index('shell getprop ro.kernel.qemu'), calls.index(query))
        self.assertLess(calls.index('logcat -d -b all'), calls.index(query))
        self.assertLess(calls.index(query), calls.index(disable))
        self.assertLess(calls.index(disable), calls.index('reboot'))
        self.assertEqual(calls.count(disable), 1)
        self.assertEqual(calls.count('reboot'), 1)
        self.assertEqual((self.root / 'smoke/video-fixture-disabled.txt').read_text(),
                         'package:com.google.android.videos\n')
        self.assertFalse(any('logcat -c' in call for call in calls))
        self.assertEqual([call for call in calls if 'force-stop' in call],
                         ['shell cmd activity force-stop --user 0 com.google.android.apps.messaging'] +
                         ['shell cmd activity force-stop --user 0 com.google.android.gm'] * 2)
        for api, case in ((37, 'ok'), (26, 'video-absent')):
            with self.subTest(api=api, case=case):
                result = self.smoke(api=api, case=case)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn(disable, calls)
                if api == 37:
                    self.assertNotIn(query, calls)

    def test_videos_identity_command_and_readback_failures_stop_before_reboot(self):
        for case in ('video-query-fail', 'video-wrong-package', 'video-wrong-path',
                     'video-duplicate', 'video-disable-fail', 'video-state-fail'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                if case in ('video-query-fail', 'video-wrong-package', 'video-wrong-path', 'video-duplicate'):
                    self.assertNotIn('shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000', calls)

    def test_videos_first_boot_and_disable_interval_crashes_remain_fatal(self):
        for case in ('video-first-boot-crash', 'video-disable-crash'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                log = 'logcat-before.txt' if case == 'video-first-boot-crash' else 'logcat-pre-reboot.txt'
                self.assertIn('FATAL EXCEPTION', (self.root / 'smoke' / log).read_text())

    def test_absent_videos_cannot_hide_post_reboot_crashes(self):
        result = self.smoke(case='video-absent-post-crash')
        self.assertNotEqual(result.returncode, 0)
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertIn('reboot', calls)
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
        self.assertIn('FATAL EXCEPTION', (self.root / 'smoke/logcat-before.txt').read_text())
        self.assertNotIn('shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000', calls)

    def test_videos_receipts_are_removed_before_following_api37_run(self):
        self.assertEqual(self.smoke().returncode, 0)
        self.assertTrue((self.root / 'smoke/video-fixture-disabled.txt').exists())
        self.assertEqual(self.smoke(api=37).returncode, 0)
        for name in ('before', 'disable', 'disabled'):
            self.assertFalse((self.root / f'smoke/video-fixture-{name}.txt').exists())

    def test_api26_isolates_exact_preinstalled_gmail_before_single_reboot(self):
        result = self.smoke(case='gmail-reboot-crash')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        query = 'shell cmd package list packages -s -f com.google.android.gm'
        stop = 'shell cmd activity force-stop --user 0 com.google.android.gm'
        stopped = 'shell dumpsys package com.google.android.gm'
        disable = 'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000'
        self.assertLess(calls.index('shell getprop ro.kernel.qemu'), calls.index(query))
        self.assertLess(calls.index('logcat -d -b all'), calls.index(query))
        self.assertLess(calls.index(query), calls.index(stop))
        self.assertLess(calls.index(stop), calls.index(stopped))
        self.assertLess(calls.index(stopped), calls.index(disable))
        self.assertEqual(calls.count(stop), 2)
        self.assertLess(calls.index(disable), calls.index('reboot'))
        self.assertEqual(calls.count(disable), 1)
        self.assertEqual(calls.count('reboot'), 1)
        self.assertEqual((self.root / 'smoke/gmail-fixture-disabled.txt').read_text(),
                         'package:com.google.android.gm\n')
        self.assertIn('=com.google.android.gms', (self.root / 'smoke/gmail-fixture-query.txt').read_text())
        self.assertEqual((self.root / 'smoke/gmail-fixture-before.txt').read_text(),
                         'package:/system/app/PrebuiltGmail/PrebuiltGmail.apk=com.google.android.gm\n')
        self.assertFalse(any('logcat -c' in call for call in calls))
        self.assertEqual([call for call in calls if 'force-stop' in call],
                         ['shell cmd activity force-stop --user 0 com.google.android.apps.messaging'] +
                         ['shell cmd activity force-stop --user 0 com.google.android.gm'] * 2)
        for api, case in ((37, 'ok'), (26, 'gmail-absent'), (26, 'gmail-near-package')):
            with self.subTest(api=api, case=case):
                result = self.smoke(api=api, case=case)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn(disable, calls)
                self.assertNotIn(stop, calls)
                self.assertNotIn(stopped, calls)
                self.assertNotIn('shell cmd activity wait-for-broadcast-idle', calls)
                self.assertNotIn('shell dumpsys jobscheduler', calls)
                if api == 37:
                    self.assertNotIn(query, calls)

    def test_gmail_identity_command_and_readback_failures_stop_before_reboot(self):
        for case in ('gmail-query-fail', 'gmail-wrong-path',
                     'gmail-duplicate', 'gmail-disable-fail', 'gmail-state-fail'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                if case in ('gmail-query-fail', 'gmail-wrong-path', 'gmail-duplicate'):
                    self.assertNotIn('shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000', calls)
                    self.assertNotIn('shell cmd activity force-stop --user 0 com.google.android.gm', calls)
                    self.assertNotIn('shell cmd activity wait-for-broadcast-idle', calls)
                    self.assertNotIn('shell dumpsys jobscheduler', calls)

    def test_gmail_boot_receiver_is_stopped_before_services_are_disabled(self):
        result = self.smoke(case='gmail-receiver-race')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        stop = 'shell cmd activity force-stop --user 0 com.google.android.gm'
        disable = 'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000'
        self.assertLess(calls.index('logcat -d -b all'), calls.index(stop))
        self.assertLess(calls.index(stop), calls.index(disable))
        self.assertIn('User 0: installed=true hidden=false stopped=true',
                      (self.root / 'smoke/gmail-fixture-stopped.txt').read_text())
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_gmail_broadcast_drain_has_bounded_boot_backlog_budget(self):
        script = (ROOT / 'scripts/smoke_boot.sh').read_text()
        for phase, receipt in (('gmail-fixture-jobs-drained', 'gmail-fixture-jobs-drained.txt'),
                              ('gmail-fixture-stop-drained', 'gmail-fixture-stop-drained.txt')):
            self.assertIn(f'adb_stage {phase} 180 shell cmd activity wait-for-broadcast-idle', script)
            self.assertIn(f"grep -Fx 'All broadcast queues are idle!' smoke/{receipt}", script)
        self.assertEqual(script.count('shell cmd activity wait-for-broadcast-idle'), 2)

    def test_gmail_queued_job_restart_is_cancelled_before_final_stop(self):
        result = self.smoke(case='gmail-job-restart-race')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        stop = 'shell cmd activity force-stop --user 0 com.google.android.gm'
        drain = 'shell cmd activity wait-for-broadcast-idle'
        jobs = 'shell dumpsys jobscheduler'
        stopped = 'shell dumpsys package com.google.android.gm'
        disable = 'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000'
        first = calls.index(stop)
        self.assertEqual(calls[first:first + 6], [stop, drain, stop, drain, jobs, stopped])
        self.assertLess(calls.index(stopped), calls.index(disable))
        self.assertEqual(calls.count(stop), 2)
        self.assertEqual(calls.count(drain), 2)
        for receipt in ('jobs-drained', 'stop-drained'):
            self.assertEqual((self.root / f'smoke/gmail-fixture-{receipt}.txt').read_text(),
                             'All broadcast queues are idle!\n')
        self.assertIn('User 0: installed=true hidden=false stopped=true',
                      (self.root / 'smoke/gmail-fixture-stopped.txt').read_text())
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])
        self.assertFalse(any('logcat -c' in call for call in calls))
        self.assertEqual([call for call in calls if 'force-stop' in call],
                         ['shell cmd activity force-stop --user 0 com.google.android.apps.messaging', stop, stop])

    def test_gmail_job_cancellation_failures_stop_before_disable_and_reboot(self):
        for case in ('gmail-jobs-stop-fail', 'gmail-jobs-drain-fail', 'gmail-jobs-drain-invalid',
                     'gmail-final-drain-fail', 'gmail-final-drain-invalid',
                     'gmail-jobs-query-fail', 'gmail-jobs-invalid',
                     'gmail-jobs-registered', 'gmail-jobs-pending', 'gmail-jobs-active'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000', calls)
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                if case in ('gmail-jobs-registered', 'gmail-jobs-pending', 'gmail-jobs-active'):
                    self.assertEqual(calls.count('shell dumpsys jobscheduler'), 10)
                if case in ('gmail-jobs-drain-fail', 'gmail-jobs-drain-invalid'):
                    self.assertEqual(calls.count('shell cmd activity force-stop --user 0 com.google.android.gm'), 1)

    def test_gmail_active_job_teardown_is_polled_without_repeating_stop(self):
        result = self.smoke(case='gmail-jobs-delayed-teardown')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('shell dumpsys jobscheduler'), 3)
        self.assertEqual(calls.count('shell cmd activity force-stop --user 0 com.google.android.gm'), 2)
        self.assertEqual(calls.count('shell cmd activity wait-for-broadcast-idle'), 2)
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_gmail_provider_restart_after_final_stop_retries_before_disable(self):
        result = self.smoke(case='gmail-provider-restart-race')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        stop = 'shell cmd activity force-stop --user 0 com.google.android.gm'
        drain = 'shell cmd activity wait-for-broadcast-idle'
        jobs = 'shell dumpsys jobscheduler'
        stopped = 'shell dumpsys package com.google.android.gm'
        disable = 'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000'
        first_check = calls.index(stopped)
        self.assertEqual(calls[first_check:first_check + 6], [stopped, stop, drain, jobs, stopped, disable])
        self.assertEqual(calls.count(stop), 3)
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_gmail_stop_command_and_exact_user_readback_fail_closed(self):
        for case in ('gmail-stop-fail', 'gmail-stop-query-fail', 'gmail-stop-state-fail', 'gmail-stop-wrong-user'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000', calls)
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                if case in ('gmail-stop-state-fail', 'gmail-stop-wrong-user'):
                    self.assertEqual(calls.count('shell cmd activity force-stop --user 0 com.google.android.gm'), 4)

    def test_gmail_first_boot_and_disable_interval_crashes_remain_fatal(self):
        for case in ('gmail-first-boot-crash', 'gmail-jobs-cancel-crash', 'gmail-stop-crash', 'gmail-disable-crash'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
                log = 'logcat-before.txt' if case == 'gmail-first-boot-crash' else 'logcat-pre-reboot.txt'
                self.assertIn('FATAL EXCEPTION', (self.root / 'smoke' / log).read_text())

    def test_absent_gmail_cannot_hide_post_reboot_crashes(self):
        result = self.smoke(case='gmail-absent-post-crash')
        self.assertNotEqual(result.returncode, 0)
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertIn('reboot', calls)
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
        self.assertIn('FATAL EXCEPTION', (self.root / 'smoke/logcat-before.txt').read_text())
        self.assertNotIn('shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000', calls)

    def test_gmail_receipts_are_removed_before_following_api37_run(self):
        self.assertEqual(self.smoke().returncode, 0)
        self.assertTrue((self.root / 'smoke/gmail-fixture-disabled.txt').exists())
        self.assertEqual(self.smoke(api=37).returncode, 0)
        for name in ('query', 'before', 'jobs-stop', 'jobs-drained', 'stop', 'stop-drained', 'jobs', 'stopped', 'disable', 'disabled'):
            self.assertFalse((self.root / f'smoke/gmail-fixture-{name}.txt').exists())

    def test_rcs_disable_interval_crash_is_retained_and_stops_before_reboot(self):
        result = self.smoke(case='rcs-disable-crash')
        self.assertNotEqual(result.returncode, 0)
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertIn('shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000', calls)
        self.assertNotIn('reboot', calls)
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))
        self.assertIn('FATAL EXCEPTION', (self.root / 'smoke/logcat-pre-reboot.txt').read_text())

    def test_rcs_receipts_are_cleaned_before_following_api37_run(self):
        self.assertEqual(self.smoke().returncode, 0)
        self.assertTrue((self.root / 'smoke/rcs-fixture-disabled.txt').exists())
        self.assertEqual(self.smoke(api=37).returncode, 0)
        for name in ('emulator', 'before', 'stop', 'stopped', 'disable', 'disabled'):
            self.assertFalse((self.root / f'smoke/rcs-fixture-{name}.txt').exists())
        self.assertFalse((self.root / 'smoke/logcat-pre-reboot.txt').exists())

    def test_rcs_fixture_identity_command_and_state_failures_stop_before_reboot(self):
        for case in ('rcs-not-emulator', 'rcs-query-fail', 'rcs-wrong-package', 'rcs-disable-fail', 'rcs-state-fail'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertNotIn('reboot', calls)
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))

    def test_api26_waits_for_new_boot_even_when_old_pids_stay_stable(self):
        result = self.smoke(case='reboot-delayed')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        readiness = [row for row in (self.root / 'smoke/readiness.txt').read_text().splitlines()
                     if ' attempt=' in row]
        self.assertEqual(len(readiness), 17)
        self.assertTrue(all('stable=0 boot_changed=0' in row for row in readiness[:2]))
        self.assertIn('stable=15 boot_changed=1', readiness[-1])
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('reboot'), 1)
        self.assertLess(calls.index('reboot'), calls.index('install delivery/app.apk'))

    def test_api26_fails_fast_when_new_boot_has_no_framework_pids(self):
        result = self.smoke(case='reboot-pids-missing')
        self.assertNotEqual(result.returncode, 0)
        readiness = [row for row in (self.root / 'smoke/readiness.txt').read_text().splitlines()
                     if ' attempt=' in row]
        self.assertEqual(len(readiness), 15, result.stderr.decode())
        self.assertIn('readiness abort', (self.root / 'smoke/readiness.txt').read_text())
        self.assertTrue((self.root / 'smoke/readiness-command.txt').exists())

    def test_api26_aborts_after_repeated_framework_probe_transport_timeouts(self):
        result = self.smoke(case='reboot-probe-fails')
        self.assertNotEqual(result.returncode, 0)
        readiness = [row for row in (self.root / 'smoke/readiness.txt').read_text().splitlines()
                     if ' attempt=' in row]
        self.assertEqual(len(readiness), 6)
        self.assertTrue(all('probe_exit=124' in row for row in readiness))
        self.assertIn('ADB framework probe failed', (self.root / 'smoke/readiness.txt').read_text())
        self.assertIn('adb shell transport failed', (self.root / 'smoke/readiness-command.txt').read_text())
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('-s emulator-5554 reconnect'), 1)
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))

    def test_api26_transport_reconnect_still_requires_a_new_boot_and_fifteen_stable_samples(self):
        result = self.smoke(case='reboot-probe-recovers')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        readiness = [row for row in (self.root / 'smoke/readiness.txt').read_text().splitlines()
                     if ' attempt=' in row]
        self.assertEqual(len(readiness), 19)
        self.assertTrue(all('probe_exit=124' in row for row in readiness[:3]))
        self.assertIn('stable=0 boot_changed=1 probe_exit=0', readiness[3])
        self.assertIn('stable=15 boot_changed=1 probe_exit=0', readiness[-1])
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('-s emulator-5554 reconnect'), 1)
        self.assertEqual(calls.count('reboot'), 1)
        self.assertLess(calls.index('get-serialno'), calls.index('reboot'))
        self.assertLess(calls.index('-s emulator-5554 reconnect'), calls.index('install delivery/app.apk'))
        self.assertFalse(any('kill-server' in call or 'logcat -c' in call for call in calls))
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_api26_reconnect_failure_preserves_evidence_and_never_installs(self):
        result = self.smoke(case='reboot-reconnect-fails')
        self.assertNotEqual(result.returncode, 0)
        calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
        self.assertEqual(calls.count('-s emulator-5554 reconnect'), 1)
        self.assertEqual(calls.count('reboot'), 1)
        self.assertIn('phase=framework-reconnect exit=17', (self.root / 'smoke/stages.txt').read_text())
        self.assertIn('probe_exit=124', (self.root / 'smoke/readiness.txt').read_text())
        self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))

    def test_framework_reconnect_excludes_non_emulator_serials_and_api37(self):
        for api, case in ((26, 'reboot-physical-serial'), (37, 'reboot-probe-fails')):
            with self.subTest(api=api, case=case):
                result = self.smoke(api=api, case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertFalse(any('reconnect' in call or call == 'reboot' for call in calls))
                self.assertFalse(any(call.startswith('install ') or 'am instrument' in call for call in calls))

    def test_framework_reconnect_receipts_are_cleaned_before_following_api37_run(self):
        self.assertEqual(self.smoke(case='reboot-probe-recovers').returncode, 0)
        self.assertTrue((self.root / 'smoke/framework-reconnect.txt').exists())
        self.assertEqual(self.smoke(api=37).returncode, 0)
        self.assertFalse((self.root / 'smoke/framework-serial.txt').exists())
        self.assertFalse((self.root / 'smoke/framework-reconnect.txt').exists())

    def test_api26_selects_one_preinstalled_real_ime_before_tests_without_disabling_original(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                switch = 'shell ime set jp.co.omronsoft.openwnn/.OpenWnnJAJP'
                self.assertEqual(calls.count(switch), int(api == 26))
                self.assertFalse(any('ime disable' in call for call in calls))
                if api == 26:
                    self.assertLess(calls.index('reboot'), calls.index(switch))
                    self.assertLess(calls.index(switch), calls.index('install delivery/app.apk'))
                    self.assertEqual((self.root / 'smoke/ime-default-restored.txt').read_text(), 'original/.Ime\n')
                    self.assertEqual((self.root / 'smoke/ime-fixture-selected.txt').read_text(),
                                     'jp.co.omronsoft.openwnn/.OpenWnnJAJP\n')

    def test_api26_rejects_enabled_ime_leak_even_when_default_fixture_is_unchanged(self):
        result = self.smoke(case='fixture-enabled-leak')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.root / 'smoke/ime-fixture-selected.txt').read_bytes(),
                         (self.root / 'smoke/ime-fixture-after.txt').read_bytes())
        self.assertNotEqual((self.root / 'smoke/ime-enabled-selected.txt').read_bytes(),
                            (self.root / 'smoke/ime-enabled-after.txt').read_bytes())
        calls = (self.root / 'smoke/adb-calls.txt').read_text()
        self.assertIn('shell am instrument ', calls)
        self.assertNotIn('shell am start ', calls)
        self.assertEqual(calls.count('shell ime set '), 1)

    def test_invalid_explicit_ime_fixture_fails_before_installation_without_fallback(self):
        for case in ('fixture-package-missing', 'fixture-enable-fail', 'fixture-set-fail',
                     'fixture-wrong-default', 'fixture-enable-missing'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text()
                self.assertNotIn('install delivery/app.apk', calls)
                self.assertNotIn('ime disable', calls)
                self.assertLessEqual(calls.count('shell ime set '), 1)

    def test_api26_reboot_failure_identity_ime_and_new_crashes_fail_closed(self):
        for case in ('reboot-fail', 'reboot-unchanged', 'reboot-ime-changed', 'reboot-crash'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertFalse(any(c.startswith('install ') or 'am instrument' in c for c in calls))
                self.assertTrue((self.root / 'smoke/logcat-first-boot.txt').exists())
                self.assertFalse(any('logcat -c' in c for c in calls))

    def test_package_probes_use_cmd_without_spawning_legacy_pm_runtime(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertIn('shell cmd package list packages -f com.android.chrome', calls)
                if api == 26:
                    self.assertIn('shell cmd package list packages -f android', calls)
                    self.assertIn('shell cmd package list packages -f jp.co.omronsoft.openwnn', calls)
                else:
                    self.assertNotIn('shell cmd package list packages -f jp.co.omronsoft.openwnn', calls)
                self.assertTrue(any(call.startswith('shell cmd package list packages') for call in calls))
                self.assertEqual([call for call in calls if call.startswith('shell pm ')], [])
                self.assertEqual([call for call in calls if call.startswith('shell service call ')],
                                 ['shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000',
                                  'shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000',
                                  'shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000'] if api == 26 else [])
                self.assertFalse(any(call.startswith('shell cmd package path ') for call in calls))
                self.assertTrue((self.root / 'smoke/instrumentation-args.txt').exists())
                if api == 26:
                    self.assertIn('stable=15 boot_changed=1', (self.root / 'smoke/readiness.txt').read_text())
                self.assertFalse(any('logcat -c' in call for call in calls))

    def test_webview_randomized_data_apk_paths_reach_instrumentation(self):
        for api in (26, 37):
            for case in ('webview-data-path', 'webview-data-path-mixed'):
                with self.subTest(api=api, case=case):
                    result = self.smoke(case=case, api=api)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertTrue((self.root / 'smoke/instrumentation-args.txt').exists())
                    self.assertIn('/~~token==/', (self.root / 'smoke/webview-package.txt').read_text())

    def test_webview_randomized_path_keeps_exact_name_and_apk_shape_gates(self):
        for api in (26, 37):
            for case in ('webview-data-path-near', 'webview-data-path-relative',
                         'webview-data-path-space', 'webview-data-path-wrong-extension',
                         'webview-data-path-empty-name'):
                with self.subTest(api=api, case=case):
                    result = self.smoke(case=case, api=api)
                    self.assertNotEqual(result.returncode, 0)
                    calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                    self.assertFalse(any(call.startswith('install ') for call in calls))
                    self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_package_filter_cannot_substitute_another_framework_package(self):
        result = self.smoke(case='framework-package-missing')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())
        self.assertIn('stable=0 boot_changed=1', (self.root / 'smoke/readiness.txt').read_text())

    def test_startup_java_and_native_crashes_cannot_start_tests(self):
        for case in ('pre-crash', 'pre-native-crash', 'pre-gl-crash', 'late-pre-native-crash'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertFalse(any(value.startswith('install ') for value in calls))
                self.assertFalse(any('am instrument' in value for value in calls))
                self.assertTrue((self.root / 'smoke/logcat-before.txt').read_text())
                self.assertFalse(any('logcat -c' in value for value in calls))

    def test_restored_native_crash_preserves_evidence_and_blocks_install_even_without_tombstone(self):
        for case, detail, diagnostic_exit in (
            ('reboot-crash', 'tombstone detail', 0),
            ('reboot-crash-dropbox-unavailable', 'tombstone unavailable', 9),
        ):
            with self.subTest(case=case):
                result = self.smoke(case=case, api=26)
                smoke = self.root / 'smoke'
                self.assertEqual(result.returncode, 1)
                self.assertIn(b'startup crash phase=restored', result.stderr)
                self.assertIn('Fatal signal 6', (smoke / 'logcat-before.txt').read_text())
                self.assertIn('Fatal signal 6', (smoke / 'preinstall-crash-restored.txt').read_text())
                self.assertIn(detail, (smoke / 'preinstall-system-tombstone.txt').read_text())
                self.assertIn(f'phase=preinstall-system-tombstone exit={diagnostic_exit}',
                              (smoke / 'stages.txt').read_text())
                calls = (smoke / 'adb-calls.txt').read_text().splitlines()
                self.assertFalse(any(call.startswith('install ') or 'logcat -c' in call for call in calls))

    def test_unready_webview_cannot_start_tests(self):
        for case in ('webview-command-fail', 'webview-garbage', 'webview-null',
                     'webview-dirty', 'webview-relro', 'webview-no-path', 'webview-near-package', 'webview-query-fail'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                self.assertFalse(any(value.startswith('install ') for value in calls))
                self.assertFalse(any('am instrument' in value for value in calls))
                self.assertTrue((self.root / 'smoke/logcat-exit.txt').exists())

    def test_launch_isolated_from_instrumentation_on_both_apis(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                self.assertEqual((self.root / 'smoke/launch-args.txt').read_text().splitlines(),
                                 ['shell', 'am', 'start', '-S', '-W', '-n', 'app.daiyu.android/.MainActivity'])
                self.assertFalse((self.root / 'smoke/fake-app-running').exists())
                self.assertTrue((self.root / 'smoke/启动.png').is_file())

    def test_launch_timeout_preserved_even_with_ok_status(self):
        result = self.smoke(case='launch-timeout')
        self.assertEqual(result.returncode, 124)
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])
        self.assertIn('Status: ok', (self.root / 'smoke/start.txt').read_text())
        self.assertIn('phase=launch exit=124', (self.root / 'smoke/stages.txt').read_text())
        self.assertFalse((self.root / 'smoke/boot.xml').exists())
        self.assertFalse((self.root / 'smoke/启动.png').exists())

    def test_launch_failure_is_not_hidden(self):
        result = self.smoke(case='launch-fail')
        self.assertEqual(result.returncode, 9)
        self.assertFalse((self.root / 'smoke/启动.png').exists())

    def test_launch_requires_ok_status(self):
        result = self.smoke(case='launch-bad-status')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/启动.png').exists())

    def test_androidx_junit3_status_frames_are_accepted_on_both_apis(self):
        for api in (26, 37):
            with self.subTest(api=api):
                result = self.smoke(api=api, case='androidx-ok')
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                self.assertTrue((self.root / 'smoke/启动.png').is_file())

    def test_error_and_exception_method_names_pass_live_smoke_on_both_apis(self):
        for api in (26, 37):
            for case in ('androidx-error-name', 'androidx-exception-name'):
                with self.subTest(api=api, case=case):
                    result = self.smoke(api=api, case=case)
                    self.assertEqual(result.returncode, 0, result.stderr.decode())
                    self.assertTrue((self.root / 'smoke/启动.png').is_file())

    def test_pretty_ok_cannot_replace_the_raw_terminal_receipt(self):
        output = self.root / 'pretty-or-raw.txt'
        parser = ROOT / 'scripts/acceptance/instrumentation_result.py'
        for raw in (False, True):
            with self.subTest(raw=raw):
                output.write_text('Time: 394.412\n\nOK (419 tests)\n\n' +
                                  ('INSTRUMENTATION_CODE: -1\n' if raw else ''))
                result = subprocess.run([os.sys.executable, str(parser), '--output', str(output),
                                         '--expected-tests', '419'], capture_output=True, text=True)
                self.assertEqual(result.returncode, 0 if raw else 2)
                report = json.loads(result.stdout)
                self.assertEqual(report['valid'], raw)
                if raw:
                    self.assertEqual(report['tests_passed'], 419)
                else:
                    self.assertEqual(report['error'], 'instrumentation_terminal_conflict')

    def test_strict_shared_result_rejects_ambiguous_and_failed_protocol(self):
        for case in ('substring-ok', 'indented-ok', 'duplicate-ok', 'missing-terminal',
                     'terminal-conflict', 'duplicate-terminal', 'terminal-before',
                     'after-terminal', 'status-fail', 'status-skip', 'status-ignore', 'text-skip', 'text-ignore'):
            with self.subTest(case=case):
                result = self.smoke(case=case)
                self.assertNotEqual(result.returncode, 0)
                raw = (self.root / 'smoke/platform-tests.txt').read_bytes()
                self.assertIn(b'OK (1 tests)', raw)
                self.assertNotIn(b'phase=instrumentation', raw)
                # Failure occurs before any UI/launch evidence can be created.
                self.assertFalse((self.root / 'smoke/启动.png').exists())

    def test_four_shards_are_disjoint_deterministic_and_complete(self):
        sources = {f"Extra{i}.kt": f"package app.daiyu.android\nclass Extra{i}Test : android.test.InstrumentationTestCase() {{\n fun testOne() {{}}\n}}\n" for i in range(8)}
        all_names = sorted(["app.daiyu.android.FirstTest"] + [f"app.daiyu.android.Extra{i}Test" for i in range(8)])
        groups = [all_names[i::4] for i in range(4)]
        observed, previous = set(), None
        for index in range(4):
            result = self.smoke(extra_sources=sources, expected_classes=",".join(groups[index]),
                                reported_count=len(groups[index]), shard_count=4, shard_index=index)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            manifest = json.loads((self.root / "smoke/instrumentation-shards.json").read_text())
            canonical = {k: v for k, v in manifest.items() if k != "shard_index"}
            if previous is not None:
                self.assertEqual(canonical, previous)
            previous = canonical
            self.assertEqual(manifest["shard_index"], index)
            names = manifest["shards"][index]["classes"]
            self.assertEqual(names, groups[index])
            self.assertFalse(observed.intersection(names))
            observed.update(names)
        self.assertEqual(observed, set(all_names))
        self.assertEqual(manifest["total_tests"], 9)

    def test_ten_shards_execute_disjoint_complete_inventory_on_both_apis(self):
        sources = {f"Extra{i}.kt": f"package app.daiyu.android\nclass Extra{i}Test : android.test.InstrumentationTestCase() {{\n fun testOne() {{}}\n}}\n" for i in range(20)}
        names = sorted(["app.daiyu.android.FirstTest"] + [f"app.daiyu.android.Extra{i}Test" for i in range(20)])
        groups = [names[i::10] for i in range(10)]
        for api in (26, 37):
            observed = set()
            for index, group in enumerate(groups):
                result = self.smoke(api=api, mode='candidate', extra_sources=sources,
                    test_classes=','.join(names), expected_classes=','.join(group),
                    reported_count=len(group), shard_count=10, shard_index=index)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
                self.assertEqual(inventory['shard_count'], 10)
                self.assertEqual(inventory['total_tests'], len(names))
                selected = inventory['shards'][index]['classes']
                self.assertFalse(observed.intersection(selected))
                observed.update(selected)
            self.assertEqual(observed, set(names))

    def test_duration_plan_is_identical_on_both_apis_and_preserves_inventory(self):
        import hashlib
        sources = {f"Extra{i}.kt": f"package app.daiyu.android\nclass Extra{i}Test : android.test.InstrumentationTestCase() {{\n fun testOne() {{}}\n}}\n" for i in range(8)}
        rows = {f'app.daiyu.android.Extra{i}Test': dict(tests=1,
                milliseconds=900 if i == 4 else 100,
                source_path=f'app/src/androidTest/Extra{i}.kt',
                source_sha256=hashlib.sha256(sources[f'Extra{i}.kt'].encode()).hexdigest())
                for i in range(8)}
        data = self.root / 'scripts/acceptance/instrumentation-durations.json'
        data.parent.mkdir(parents=True, exist_ok=True)
        data.write_text(json.dumps(dict(schema_version=1, classes=rows)))
        # FirstTest is unmeasured and receives the measured median (100ms).
        expected = [[4], [0, 3, 7], [1, 5], [2, 6]]
        groups = [[f'app.daiyu.android.Extra{i}Test' for i in group] for group in expected]
        groups[2].append('app.daiyu.android.FirstTest')
        reference = None
        for api, index in [(26, i) for i in range(4)] + [(37, i) for i in range(4)]:
            result = self.smoke(api=api, mode='candidate', extra_sources=sources,
                                test_classes=','.join(sorted(rows) + ['app.daiyu.android.FirstTest']),
                                expected_classes=','.join(groups[index]),
                                reported_count=len(groups[index]), shard_count=4, shard_index=index)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
            self.assertEqual([shard['classes'] for shard in inventory['shards']], groups)
            self.assertEqual(inventory['total_tests'], 9)
            receipt = json.loads((self.root / 'smoke/shard-plan.json').read_text())
            self.assertEqual(receipt['strategy'], 'duration_lpt')
            self.assertEqual(receipt['estimated_shard_ms'], [900, 300, 300, 200])
            self.assertEqual(receipt['duration_data_sha256'], hashlib.sha256(data.read_bytes()).hexdigest())
            self.assertTrue(receipt['estimates_only'])
            self.assertFalse(receipt['formal_acceptance'])
            if reference is not None:
                self.assertEqual(receipt, reference)
            reference = receipt

    def test_candidate_instrumentation_has_a_shorter_budget_with_the_same_strict_report(self):
        result = self.smoke(mode="candidate", test_classes='app.daiyu.android.FirstTest')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertIn('phase=instrumentation budget=3000s', (self.root / 'smoke/stages.txt').read_text())
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_reused_candidate_keeps_original_stage_and_method_budgets(self):
        result = self.smoke(mode='smoke', source_variant='candidate',
                            test_classes='app.daiyu.android.FirstTest')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertIn('phase=instrumentation budget=3000s',
                      (self.root / 'smoke/stages.txt').read_text())
        args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
        self.assertEqual(args[5:9], ['-e', 'timeout_msec', '180000', '-e'])
        selection = json.loads((self.root / 'smoke/selection.json').read_text())
        self.assertEqual(selection['mode'], 'candidate')
        self.assertFalse(selection['formal_acceptance'])
        self.assertFalse(selection['full_regression_passed'])
        self.assertTrue(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])

    def test_candidate_runs_new_selected_class_on_both_apis(self):
        selected = 'app.daiyu.android.other.SecondTest'
        for api in (26, 37):
            result = self.smoke(api=api, mode='candidate',
                extra_sources={'Second.java': JAVA_SECOND_SOURCE}, test_classes=selected,
                expected_classes=selected, reported_count=4)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
            self.assertEqual(args, ['shell', 'am', 'instrument', '-w', '-r',
                '-e', 'timeout_msec', '180000', '-e', 'class', selected,
                'app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner'])
            selection = self.selection()
            self.assertEqual(selection['mode'], 'candidate')
            self.assertIs(selection['formal_acceptance'], False)
            self.assertEqual(selection['selected_classes'], [selected])
            self.assertEqual(selection['expected_tests'], 4)
            self.assertEqual(selection['status'], 'completed')
            inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
            self.assertEqual(inventory['shard_count'], 1)
            self.assertEqual(inventory['total_tests'], 5)

    def test_candidate_page_back_filter_skips_ambiguous_unrelated_source(self):
        targets = (
            'app.daiyu.android.ui.navigation.PageBackGesturesActivityTest',
            'app.daiyu.android.ui.navigation.PageBackStackActivityTest',
            'app.daiyu.android.ui.navigation.PageEnterActivityTest',
            'app.daiyu.android.ui.navigation.PageRetainedContentActivityTest',
            'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest',
        )
        sources = {
            'kotlin/' + name.replace('.', '/') + '.kt': (
                'package ' + name.rsplit('.', 1)[0] + '\n'
                'class ' + name.rsplit('.', 1)[1] +
                ' : android.test.InstrumentationTestCase() {\n'
                ' fun testOne() {}\n}\n')
            for name in targets
        }
        unrelated = 'kotlin/app/daiyu/android/ui/screens/chat/conversation/DoubaoCallOverlayTest.kt'
        sources[unrelated] = (
            'package app.daiyu.android.ui.screens.chat.conversation\n'
            'class DoubaoCallOverlayTest : android.test.InstrumentationTestCase() {\n'
            ' fun testOne() {}\n}\n'
            'class DoubaoCallOverlaySecondaryTest : android.test.InstrumentationTestCase() {\n'
            ' fun testTwo() {}\n}\n')
        selected = ','.join(sorted(targets))
        result = self.smoke(api=26, mode='candidate', extra_sources=sources,
                            test_classes=selected, expected_classes=selected,
                            reported_count=len(targets))
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        selection = self.selection()
        self.assertEqual(selection['mode'], 'candidate')
        self.assertEqual(selection['selected_classes'], list(sorted(targets)))
        self.assertEqual(selection['expected_tests'], len(targets))
        inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
        self.assertEqual(inventory['discovery_scope'], 'targeted')
        self.assertEqual(inventory['all_classes'], {name: 1 for name in targets})
        self.assertNotIn('app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest',
                         inventory['all_classes'])

    def test_candidate_rejects_empty_invalid_filter_before_adb(self):
        for value in (None, '', ' ', 'app.daiyu.android.MissingTest',
                      'app.daiyu.android.FirstTest#testOne', '$(touch bad)'):
            result = self.smoke(mode='candidate', test_classes=value)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((self.root / 'smoke/adb-calls.txt').exists())

    def test_candidate_rejects_invalid_shards_before_adb(self):
        for count, index in ((2, 0), (3, 1), (1, 1), (4, 4)):
            result = self.smoke(mode='candidate', test_classes='app.daiyu.android.FirstTest',
                                shard_count=count, shard_index=index)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((self.root / 'smoke/adb-calls.txt').exists())

    def test_candidate_failure_is_not_completed(self):
        for case in ('count', 'instrument-timeout', 'instrument-fail'):
            result = self.smoke(mode='candidate', test_classes='app.daiyu.android.FirstTest', case=case)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(self.selection()['status'], 'planned')
            self.assertFalse((self.root / 'smoke/launch-args.txt').exists())

    def selection(self):
        return json.loads((self.root / 'smoke/selection.json').read_text())

    def test_unset_and_empty_filter_preserve_original_inventory(self):
        manifests = []
        for value in (None, ''):
            result = self.smoke(test_classes=value, mode='build')
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            manifests.append((self.root / 'smoke/instrumentation-shards.json').read_bytes())
            selection = self.selection()
            self.assertEqual(selection['scope'], 'full')
            self.assertEqual(selection['requested_classes'], [])
            self.assertEqual(selection['selected_classes'], ['app.daiyu.android.FirstTest'])
            self.assertEqual(selection['status'], 'completed')
        self.assertEqual(*manifests)

    def test_filtered_subset_deduplicates_but_keeps_real_count_and_runner(self):
        for api in (26, 37):
            selected = 'app.daiyu.android.other.SecondTest'
            result = self.smoke(api=api, extra_sources={'Second.java': JAVA_SECOND_SOURCE},
                                test_classes=selected + ',' + selected,
                                expected_classes=selected, reported_count=4)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines(), ['4', selected])
            selection = self.selection()
            self.assertEqual(selection['scope'], 'targeted')
            self.assertEqual(selection['requested_classes'], [selected])
            self.assertEqual(selection['selected_classes'], [selected])
            self.assertEqual(selection['expected_tests'], 4)
            self.assertEqual(selection['status'], 'completed')
            for role in ('inventory', 'instrumentation'):
                ref = selection[role]
                self.assertEqual(ref['sha256'], hashlib.sha256((self.root / 'smoke' / ref['path']).read_bytes()).hexdigest())
            inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
            self.assertEqual(inventory['total_tests'], 5)
            self.assertEqual(len(inventory['all_classes']), 2)

    def test_selecting_all_classes_is_still_targeted(self):
        result = self.smoke(test_classes='app.daiyu.android.FirstTest')
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertEqual(self.selection()['scope'], 'targeted')
        self.assertEqual(self.selection()['requested_classes'], self.selection()['selected_classes'])

    def test_invalid_or_unknown_filters_fail_before_any_adb(self):
        known = 'app.daiyu.android.FirstTest'
        for value in (' ', known + ',', ',' + known, known + ', ' + known,
                      known + '#testOne', 'app.daiyu.android', known + '*',
                      'app.daiyu.android.MissingTest', known + ',app.daiyu.android.MissingTest',
                      known + '\n', '$(touch bad)', 'app.daiyu.android.Foo;echo bad'):
            with self.subTest(value=value):
                result = self.smoke(test_classes=value)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / 'smoke/adb-calls.txt').exists())
                self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())
                self.assertFalse((self.root / 'smoke/selection.json').exists())
        result = self.smoke(test_classes=known, source_text='class Helper {}')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/adb-calls.txt').exists())

    def test_non_smoke_filter_is_rejected_before_any_adb(self):
        for mode in ('build', 'checks', 'synthetic', 'performance', ''):
            result = self.smoke(mode=mode, test_classes='app.daiyu.android.FirstTest')
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((self.root / 'smoke/adb-calls.txt').exists())

    def test_filter_balances_requested_classes_preserves_inventory_and_empty_shards_still_launch(self):
        sources = {f"Extra{i}.kt": f"package app.daiyu.android\nclass Extra{i}Test : android.test.InstrumentationTestCase() {{\n fun testOne() {{}}\n}}\n" for i in range(8)}
        all_names = sorted(['app.daiyu.android.FirstTest'] + [f'app.daiyu.android.Extra{i}Test' for i in range(8)])
        groups = [all_names[i::4] for i in range(4)]
        requested = [all_names[0], all_names[-1]]
        remaining = [name for name in all_names if name not in requested]
        groups = [sorted(([requested[i]] if i < len(requested) else []) + remaining[i::4]) for i in range(4)]
        for api in (26, 37):
            observed = set()
            for index in range(4):
                selected = sorted(set(groups[index]).intersection(requested))
                # Seed stale success files to prove the script itself removes them.
                (self.root / 'smoke').mkdir(exist_ok=True)
                (self.root / 'smoke/stages.txt').write_text('stale-instrumentation-success\n')
                (self.root / 'smoke/settings-ui').mkdir(exist_ok=True)
                (self.root / 'smoke/settings-ui/old.png').write_text('stale settings preview')
                for name in ('platform-tests.txt', 'instrumentation-result.json'):
                    (self.root / 'smoke' / name).write_text('stale success')
                result = self.smoke(api=api, extra_sources=sources, shard_count=4, shard_index=index,
                                    test_classes=','.join(reversed(requested)),
                                    expected_classes=','.join(selected), reported_count=len(selected))
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
                self.assertEqual(inventory['shards'][index]['classes'], groups[index])
                selection = self.selection()
                self.assertEqual(selection['requested_classes'], requested)
                self.assertEqual(selection['selected_classes'], selected)
                self.assertEqual(selection['expected_tests'], len(selected))
                observed.update(selected)
                self.assertNotIn('stale-instrumentation-success', (self.root / 'smoke/stages.txt').read_text())
                self.assertFalse((self.root / 'smoke/settings-ui').exists())
                if not selected:
                    self.assertEqual(selection['status'], 'filtered-empty-shard')
                    self.assertNotIn('instrumentation', selection)
                    for name in ('platform-tests.txt', 'instrumentation-result.json', 'instrumentation-args.txt'):
                        self.assertFalse((self.root / 'smoke' / name).exists())
                    self.assertIn('reason=filtered-empty-shard', (self.root / 'smoke/stages.txt').read_text())
                    self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text(), '0\n\n')
                self.assertTrue((self.root / 'smoke/launch-args.txt').exists())
                self.assertTrue((self.root / 'smoke/启动.png').exists())
            self.assertEqual(observed, set(requested))

    def test_targeted_count_mismatch_or_runner_failure_is_not_success(self):
        for case in ('count', 'instrument-timeout', 'instrument-fail'):
            result = self.smoke(case=case, test_classes='app.daiyu.android.FirstTest')
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(self.selection()['status'], 'planned')
            self.assertNotIn('instrumentation', self.selection())
            self.assertFalse((self.root / 'smoke/launch-args.txt').exists())

    def test_failed_instrumentation_collects_original_png_without_changing_failure(self):
        for api in (26, 37):
            for case, expected in (("status-fail", 2), ("instrument-fail", 9), ("instrument-timeout", 124), ("count", 2)):
                with self.subTest(api=api, case=case):
                    result = self.smoke(api=api, case=case, mode="candidate",
                                        test_classes="app.daiyu.android.FirstTest")
                    self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                    calls = (self.root / 'smoke/adb-calls.txt').read_text().splitlines()
                    pull = 'pull /sdcard/Android/data/app.daiyu.android/files/settings-ui smoke/settings-ui'
                    self.assertEqual(calls.count(pull), 1)
                    self.assertTrue((self.root / 'smoke/settings-ui-pull.txt').is_file())
                    png = self.root / 'smoke/settings-ui/busy-test.png'
                    self.assertEqual(png.exists(), case != 'count')
                    if png.exists():
                        self.assertEqual(png.read_bytes(), b'\x89PNG\r\n\x1a\n')
                    self.assertEqual(self.selection()['status'], 'planned')
                    self.assertNotIn('phase=settings-previews', (self.root / 'smoke/stages.txt').read_text())
                    if case in ('status-fail', 'count'):
                        self.assertFalse(json.loads((self.root / 'smoke/instrumentation-result.json').read_text())['valid'])
                    self.assertFalse((self.root / 'smoke/launch-args.txt').exists())

    def test_invalid_shard_parameters_fail_before_instrumentation(self):
        for count, index in [(0, 0), (4, -1), (4, 4), (17, 0), (4, 0), ("bad", 0)]:
            result = self.smoke(shard_count=count, shard_index=index)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((self.root / "smoke/instrumentation-args.txt").exists())

    def test_all_source_classes_are_selected(self):
        result = self.smoke(case='multi', extra_source=(
            'package app.daiyu.android.other\nclass SecondTest : android.test.InstrumentationTestCase() {\n fun testTwo() {}\n fun testThree() {}\n}\n'))
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
        self.assertEqual(args[7], 'app.daiyu.android.FirstTest,app.daiyu.android.other.SecondTest')
        self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines()[0], '3')

    def test_java_only_classes_are_selected_on_both_apis(self):
        classes = 'app.daiyu.android.FirstTest,app.daiyu.android.other.SecondTest'
        for api in (26, 37):  # API 37.2 images report integer SDK 37 to adb.
            with self.subTest(api=api):
                result = self.smoke(
                    api=api, source_name='java/FirstTest.java', source_text=JAVA_FIRST_SOURCE,
                    extra_sources={'java/other/SecondTest.java': JAVA_SECOND_SOURCE},
                    expected_classes=classes, reported_count=5)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
                self.assertEqual(args[3:8], ['-w', '-r', '-e', 'class', classes])
                self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines(),
                                 ['5', classes])

    def test_kotlin_and_java_classes_are_selected(self):
        classes = 'app.daiyu.android.FirstTest,app.daiyu.android.other.SecondTest'
        result = self.smoke(
            extra_sources={'java/other/SecondTest.java': JAVA_SECOND_SOURCE},
            expected_classes=classes, reported_count=5)
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        args = (self.root / 'smoke/instrumentation-args.txt').read_text().splitlines()
        self.assertEqual(args[3:8], ['-w', '-r', '-e', 'class', classes])
        self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines(),
                         ['5', classes])

    def test_final_java_test_class_is_discovered(self):
        result = self.smoke(source_name="FinalTest.java",
                            source_text=JAVA_FIRST_SOURCE.replace("public class", "public final class"))
        self.assertEqual(result.returncode, 0, result.stderr.decode())

    def test_java_source_count_must_match_instrumentation(self):
        result = self.smoke(
            source_name='FirstTest.java', source_text=JAVA_FIRST_SOURCE, reported_count=2)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines(),
                         ['1', 'app.daiyu.android.FirstTest'])
        self.assertIn('OK (2 tests)', (self.root / 'smoke/platform-tests.txt').read_text())

    def test_mixed_source_count_must_include_java_methods(self):
        classes = 'app.daiyu.android.FirstTest,app.daiyu.android.other.SecondTest'
        result = self.smoke(
            extra_sources={'SecondTest.java': JAVA_SECOND_SOURCE},
            expected_classes=classes, reported_count=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.root / 'smoke/instrumentation-targets.txt').read_text().splitlines(),
                         ['5', classes])
        self.assertIn('OK (1 tests)', (self.root / 'smoke/platform-tests.txt').read_text())

    def test_java_discovery_rejects_missing_or_ambiguous_declarations(self):
        for text in (
                JAVA_FIRST_SOURCE.replace('package app.daiyu.android;\n', ''),
                'package another;\n' + JAVA_FIRST_SOURCE,
                JAVA_FIRST_SOURCE + 'public class AnotherTest extends android.test.InstrumentationTestCase {}\n'):
            with self.subTest(source=text):
                result = self.smoke(source_name='FirstTest.java', source_text=text)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Ambiguous instrumentation test declaration', result.stderr.decode())
                self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_java_discovery_rejects_duplicate_class(self):
        result = self.smoke(
            source_name='java/FirstTest.java', source_text=JAVA_FIRST_SOURCE,
            extra_sources={'other/FirstTest.java': JAVA_FIRST_SOURCE})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Duplicate instrumentation test class: app.daiyu.android.FirstTest', result.stderr.decode())
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_mixed_discovery_rejects_duplicate_class(self):
        result = self.smoke(extra_sources={'FirstTest.java': JAVA_FIRST_SOURCE})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Duplicate instrumentation test class: app.daiyu.android.FirstTest', result.stderr.decode())
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_discovery_rejects_missing_package(self):
        result = self.smoke(source_text='class FirstTest : android.test.InstrumentationTestCase() {\n fun testOne() {}\n}\n')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_kotlin_private_multiline_constructor_preserves_complete_inventory(self):
        text = ('package app.daiyu.android\n'
                'class FirstTest private constructor(\n'
                '    private val scale: MotionScale,\n'
                ') : android.test.InstrumentationTestCase() {\n'
                '    constructor() : this(MotionScale())\n'
                '    fun testOne() {}\n'
                '}\n')
        result = self.smoke(source_text=text)
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        inventory = json.loads((self.root / 'smoke/instrumentation-shards.json').read_text())
        self.assertEqual(inventory['all_classes'], {'app.daiyu.android.FirstTest': 1})
        self.assertEqual(inventory['total_tests'], 1)
        self.assertEqual(inventory['shards'][0]['classes'], ['app.daiyu.android.FirstTest'])

    def test_discovery_rejects_ambiguous_class(self):
        result = self.smoke(extra_source=(
            'package app.daiyu.android\nclass SecondTest : android.test.InstrumentationTestCase() {\n fun testTwo() {}\n}\n'
            'class ThirdTest : android.test.InstrumentationTestCase() {}\n'))
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_discovery_rejects_duplicate_class(self):
        result = self.smoke(extra_source=(
            'package app.daiyu.android\nclass FirstTest : android.test.InstrumentationTestCase() {\n fun testTwo() {}\n}\n'))
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'smoke/instrumentation-args.txt').exists())

    def test_high_api_screenshot(self):
        result = self.smoke(api=37)
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        self.assertTrue((self.root / 'smoke/启动.png').exists())

    def test_pipefail_preserves_install_failure(self):
        self.assertEqual(self.smoke(case='install-fail').returncode, 7)

    def test_instrumentation_timeout_rejects_even_complete_ok_text(self):
        result = self.smoke(case='instrument-timeout')
        self.assertEqual(result.returncode, 124)
        self.assertIn('OK (1 tests)', (self.root / 'smoke/platform-tests.txt').read_text())
        self.assertFalse((self.root / 'smoke/instrumentation-result.json').exists())
        self.assertFalse((self.root / 'smoke/start.txt').exists())
        self.assertFalse((self.root / 'smoke/启动.png').exists())

    def test_pipefail_preserves_instrumentation_failure(self):
        self.assertEqual(self.smoke(case='instrument-fail').returncode, 9)

    def test_failed_dump_or_pull_cannot_reuse_local_xml(self):
        result = self.smoke()
        self.assertEqual(result.returncode, 0, result.stderr.decode())
        for case in ['dump-fail', 'pull-fail']:
            with self.subTest(case=case):
                self.assertNotEqual(self.smoke(case=case).returncode, 0)
                self.assertFalse((self.root / 'smoke/boot.xml').exists())

    def test_unrelated_installed_application_does_not_couple_boot_to_another_project(self):
        self.assertEqual(self.smoke(case='unrelated-package').returncode, 0)

    def test_business_gates_remain(self):
        for case in ['count', 'failure', 'crash', 'native-crash', 'png', 'foreign-ui',
                     'missing-send', 'missing-editor', 'malformed-ui', 'old-title-only']:
            result = self.smoke(case=case)
            with self.subTest(case=case):
                self.assertNotEqual(result.returncode, 0)


if __name__ == '__main__':
    unittest.main()
