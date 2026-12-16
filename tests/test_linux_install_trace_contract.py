from pathlib import Path
import unittest

BASE = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
INSTALL = BASE / 'terminal/install'


class LinuxInstallTraceContract(unittest.TestCase):
    def test_export_has_a_separate_bounded_epoch_fenced_buffer_and_clear(self):
        runtime = (BASE / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        store = (BASE / 'diagnostics/DiagnosticLogStore.kt').read_text()
        self.assertIn('"linux_install_attempts", RuntimeDiagnostics.exportLinuxInstalls()', store)
        self.assertIn('LINUX_INSTALL_LIMIT = 96', runtime)
        self.assertIn('retainAttempt(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT, epoch, row)', runtime)
        self.assertIn('exportAttempts(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT)', runtime)
        self.assertIn('LINUX_INSTALL_FILE', runtime.split('fun clear()')[1])
        self.assertIn('enabled && epoch == generation.get()', runtime.split('private fun retainAttempt')[1])

    def test_each_stage_precedes_its_effect_and_failure_precedes_auto_discard(self):
        source = (INSTALL / 'RootlessLinuxInstaller.kt').read_text().split('fun install(approval:')[1]
        offsets = [source.index(text) for text in (
            'Step.DOWNLOAD', 'downloader.download(', 'Step.VERIFY', 'verifyArchive(',
            'Step.EXTRACT', 'extraction.extract(', 'Step.SHELL', 'validateShell(stage)',
            'Step.PROBE', 'probe(prepared.', 'Step.PUBLISH', 'cancellation.publish {')]
        self.assertEqual(sorted(offsets), offsets)
        coordinator = (INSTALL / 'LinuxInstallCoordinator.kt').read_text()
        worker = coordinator.split('val result = runCatching { operation(trace) }')[1]
        self.assertLess(worker.index('trace?.finish(result)'), worker.index('mutable.value = result.fold'))
        for step in ('REGISTER', 'SELECT', 'COMPLETE'):
            self.assertIn(f'trace?.enter(Step.{step})', coordinator)

    def test_probe_unknown_is_not_success_or_raw_output(self):
        trace = (INSTALL / 'LinuxInstallTrace.kt').read_text()
        self.assertIn('LinuxInstallProbeUnknown || state?.unknown == true -> "UNKNOWN"', trace)
        self.assertIn('generateSequence(failure) { it.cause }.take(5)', trace)
        self.assertIn('http.matchEntire(', trace)
        self.assertIn('else -> "UNSPECIFIED"', trace)
        for unsafe in ('.stdout', '.rootfs', '.path', '.uri', '.stackTrace', 'put("reason", failure.message',
                       'put("distribution", distribution)', 'put("startup", startup)'):
            self.assertNotIn(unsafe, trace)
